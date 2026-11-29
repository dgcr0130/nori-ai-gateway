package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.audit.AuditEventType;
import com.nori.ai.gateway.core.job.TerminalSpec;
import com.nori.ai.gateway.core.result.JobStatus;
import com.nori.ai.gateway.persistence.repository.*;
import tools.jackson.databind.json.JsonMapper;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

public final class JobTerminalCommitter {
    private final JdbcClient jdbc;
    private final PlatformTransactionManager manager;
    private final Clock clock;
    private final JobEventPublisher publisher;
    private final List<TerminalCommitObserver> observers;
    private final Duration lifetime;
    private final java.util.function.Predicate<String> runningCallTerminated;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ConversationRepository conversations;
    private final MessageRepository messages;
    private final EvidenceRepository evidence;
    private final ToolExecutionRepository executions;
    public JobTerminalCommitter(JdbcClient jdbc, PlatformTransactionManager manager, Clock clock,
            JobEventPublisher publisher, List<TerminalCommitObserver> observers, Duration lifetime,
            java.util.function.Predicate<String> runningCallTerminated) {
        this(jdbc,manager,clock,publisher,observers,lifetime,runningCallTerminated,null,null,null,null);
    }
    public JobTerminalCommitter(JdbcClient jdbc,PlatformTransactionManager manager,Clock clock,
            JobEventPublisher publisher,List<TerminalCommitObserver> observers,Duration lifetime,
            java.util.function.Predicate<String> runningCallTerminated,ConversationRepository conversations,MessageRepository messages,
            EvidenceRepository evidence,ToolExecutionRepository executions) {
        this.jdbc=jdbc;this.manager=manager;this.clock=clock;this.publisher=publisher;this.observers=List.copyOf(observers);this.lifetime=lifetime;this.runningCallTerminated=Objects.requireNonNull(runningCallTerminated);
        this.conversations=conversations;this.messages=messages;this.evidence=evidence;this.executions=executions;
    }
    public boolean commit(String jobId, TerminalSpec requested) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("외부 트랜잭션 안에서는 종결할 수 없습니다");
        return commitAttempt(jobId,requested,null);
    }
    public boolean commit(com.nori.ai.gateway.core.job.JobExecution execution,TerminalSpec requested) {
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("외부 트랜잭션 안에서는 종결할 수 없습니다");
        return commitAttempt(execution.jobId(),requested,execution);
    }
    private boolean commitAttempt(String jobId,TerminalSpec requested,com.nori.ai.gateway.core.job.JobExecution execution) {
        long[] event = {0};
        boolean won = Boolean.TRUE.equals(new TransactionTemplate(manager).execute(tx -> {
            var rows = jdbc.sql("SELECT j.owner_system,j.actor_ref,j.conversation_id,j.created_at,j.status,j.cancel_requested_at,j.request_message_id,j.seq,r.job_deadline FROM gw.job j JOIN gw.conversation c ON c.id=j.conversation_id AND c.owner_system=j.owner_system LEFT JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.id=:id AND j.status IN ('QUEUED','RUNNING') AND (:queuedOnly=false OR j.status='QUEUED') FOR UPDATE OF j")
                .param("queuedOnly",requested.terminalCause()==TerminalSpec.Cause.QUEUE_TIMEOUT)
                .param("id",jobId).query((rs,n) -> new Object[]{rs.getString(1),rs.getString(2),rs.getString(3),rs.getTimestamp(4).toInstant(),rs.getString(5),rs.getTimestamp(6),rs.getString(7),rs.getLong(8),rs.getTimestamp(9)==null?null:rs.getTimestamp(9).toInstant()}).list();
            if (rows.isEmpty()) {
                // 재종결은 새 이벤트를 만들지 않지만 같은 소유 Job의 스냅샷 내용은 검증합니다.
                if(execution==null)requested.commitData().filter(d->d.snapshot().isPresent()).ifPresent(d->{
                    boolean owned=jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job j JOIN gw.conversation c ON c.id=j.conversation_id AND c.owner_system=j.owner_system WHERE j.id=:job AND j.actor_ref=:actor AND c.owner_actor_ref=:actor AND j.owner_system=:owner AND j.status NOT IN ('QUEUED','RUNNING'))")
                        .param("job",jobId).param("actor",d.scope().actorRef().value()).param("owner",d.scope().boundSystem().name()).query(Boolean.class).single();
                    if(!owned||!jobId.equals(d.jobId())||!jobId.equals(d.scope().requestId()))throw new IllegalArgumentException("재종결 소유 결속이 다릅니다");
                    snapshots().assertSame(d.scope(),jobId,d.snapshot().orElseThrow());
                });
                return false;
            }
            var row=rows.getFirst(); Instant policyNow=clock.instant();
            var runtime=jdbc.sql("SELECT owner_instance,attempt,config_revision,lease_until>clock_timestamp() AS live FROM gw.job_runtime WHERE job_id=:id FOR UPDATE").param("id",jobId).query().listOfRows().stream().findFirst();
            if(execution!=null){
                if(runtime.isEmpty()||!"RUNNING".equals(row[4]))return false;
                var r=runtime.get();
                if(!execution.instanceId().equals(r.get("owner_instance"))||execution.attempt()!=((Number)r.get("attempt")).longValue()
                    ||!execution.configRevision().equals(r.get("config_revision"))||execution.jobSeq()!=((Long)row[7]).longValue()||!Boolean.TRUE.equals(r.get("live")))return false;
            }else if("RUNNING".equals(row[4])){
                var cause=requested.terminalCause();
                if(cause==TerminalSpec.Cause.CANCELLED){if(row[5]==null)return false;}
                else if(cause==TerminalSpec.Cause.JOB_TIMEOUT){if(!policyNow.isAfter(row[8]==null?((Instant)row[3]).plus(lifetime):(Instant)row[8]))return false;}
                else if(cause==TerminalSpec.Cause.WORKER_INTERRUPTED){if(runtime.isPresent()&&Boolean.TRUE.equals(runtime.get().get("live")))return false;}
                else if(runtime.isPresent()&&runtime.get().get("owner_instance")!=null)return false;
            }
            jdbc.sql("SELECT id FROM gw.conversation WHERE id=:id FOR UPDATE").param("id",row[2]).query(String.class).single();
            if(requested.terminalCause()==TerminalSpec.Cause.START_GATE_DENIED&&"QUEUED".equals(row[4])&&RuntimeRegistration.current(jdbc,(String)row[0],true))return false;
            if(requested.terminalCause()==TerminalSpec.Cause.JOB_TIMEOUT&&!policyNow.isAfter(row[8]==null?((Instant)row[3]).plus(lifetime):(Instant)row[8]))return false;
            if(requested.terminalCause()==TerminalSpec.Cause.CANCELLED&&"RUNNING".equals(row[4])&&row[5]==null)return false;
            // 저장 정밀도로 내리기 전에 정책을 판정하여 180초 직후의 나노초 경계를 보존합니다.
            Instant now=policyNow.truncatedTo(ChronoUnit.MICROS);
            // QUEUED 취소 판단 뒤 디스패치가 먼저 이겼으면 진행 호출을 먼저 종료시킵니다.
            TerminalSpec spec=requested;
            if(spec.terminalCause()==TerminalSpec.Cause.WORKER_INTERRUPTED&&row[5]!=null)spec=TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED);
            if(Set.of(TerminalSpec.Cause.NORMAL,TerminalSpec.Cause.START_GATE_DENIED,TerminalSpec.Cause.START_GATE_UNAVAILABLE).contains(spec.terminalCause())){
                if(row[5]!=null)spec=TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED);
                else if("RUNNING".equals(row[4])&&policyNow.isAfter(row[8]==null?((Instant)row[3]).plus(lifetime):(Instant)row[8]))spec=TerminalSpec.forCause(TerminalSpec.Cause.JOB_TIMEOUT);
            }
            var terminal=spec;
            var data=spec.terminalCause()==TerminalSpec.Cause.NORMAL?spec.commitData():Optional.<TerminalSpec.CommitData>empty();
            data.ifPresent(value->validateData(jobId,row,value));
            // 현재 시도의 자료 쓰기도 RUNNING·lease 검사를 공유합니다. 종결 상태보다 먼저 저장하며 전체가 같은 TX입니다.
            data.ifPresent(value->{
                value.snapshot().ifPresent(snapshot->{
                    if(!snapshot.answer().equals(com.nori.ai.gateway.core.registry.SchemaContracts.JSON.valueToTree(terminal.resultPayload().get("answer"))))throw new IllegalArgumentException("답변과 스냅샷 결속이 다릅니다");
                    snapshots().save(value.scope(),jobId,snapshot);
                });
                storeData(jobId,row,value);
            });
            int updated=jdbc.sql("""
                UPDATE gw.job SET status=:status,terminal_at=:now,error_code=:error,result_ref=:result,delegation_id=NULL
                WHERE id=:id AND status IN ('QUEUED','RUNNING')
                """).param("status",spec.jobStatus().name()).param("now",Timestamp.from(now)).param("error",spec.errorCode()==null?null:spec.errorCode().name())
                .param("result",spec.resultStatus()==null?null:jobId).param("id",jobId).update();
            if (updated==0) return false;
            // 제어 메타만 닫으며 실제 TC handler 정원은 TC의 finally가 소유합니다.
            jdbc.sql("DELETE FROM gw.system_query_call WHERE job_id=:id").param("id",jobId).update();
            new RuntimeReservationRepository(jdbc).release(jobId);
            // Job 종결은 늦은 sender/원격 연산의 종료 근거가 아닙니다. 추론 점유와 최소 참조를 보존합니다.
            jdbc.sql("UPDATE gw.inference_call SET state='HELD_UNKNOWN',updated_at=clock_timestamp() WHERE job_id=:id AND held_count=1 AND state IN ('RESERVED','ARMED')").param("id",jobId).update();
            if (spec.resultStatus()!=null) jdbc.sql("INSERT INTO gw.result(job_id,owner_system,status,error_code,payload,result_source_deps,created_at) VALUES (:id,:owner,:status,:error,CAST(:payload AS jsonb),CAST(:deps AS jsonb),:now)")
                .param("id",jobId).param("owner",row[0]).param("status",spec.resultStatus().name()).param("error",spec.errorCode()==null?null:spec.errorCode().name())
                .param("payload",encode(spec.resultPayload())).param("deps",encode(spec.resultSourceDeps())).param("now",Timestamp.from(now)).update();
            event[0]=jdbc.sql("INSERT INTO gw.job_event(job_id,owner_system,type,payload,created_at,external_suppressed) VALUES (:id,:owner,:type,CAST(:payload AS jsonb),:now,:suppressed) RETURNING id")
                .param("id",jobId).param("owner",row[0]).param("type",spec.eventType())
                .param("payload",encode(eventPayload(jobId,spec))).param("now",Timestamp.from(now)).param("suppressed",spec.externalSuppressed()).query(Long.class).single();
            // 원래 요청의 request_id·trace_id는 같은 owner·actor·Job의 접수 감사에서 파생합니다. 원점이 없으면 종결 전체를 되돌립니다.
            int audited=jdbc.sql("""
                INSERT INTO gw.audit_event(recorded_at,owner_system,actor_ref,request_id,conversation_id,job_id,trace_id,event_type,status,error_code,decision,result_status)
                SELECT :now,:owner,:actor,origin.request_id,:conversation,:id,origin.trace_id,:event,:status,:error,:decision,:resultStatus
                FROM gw.audit_event origin WHERE origin.event_type='JOB_ACCEPTED' AND origin.job_id=:id AND origin.owner_system=:owner AND origin.actor_ref=:actor
                """).param("now",Timestamp.from(now)).param("owner",row[0]).param("actor",row[1]).param("id",jobId).param("conversation",row[2])
                .param("event",AuditEventType.JOB_TERMINAL.name()).param("status",spec.jobStatus().name()).param("error",spec.errorCode()==null?null:spec.errorCode().name()).param("decision",spec.terminalCause().name())
                .param("resultStatus",spec.resultStatus()==null?null:spec.resultStatus().name()).update();
            if(audited!=1)throw new IllegalStateException("Job 접수 감사 원점을 확인할 수 없습니다");
            for (var observer:observers) observer.beforeCommit(jobId);
            return true;
        }));
        // 직접 소유한 tx가 완전히 끝난 다음에만 발행과 슬롯 신호를 보냅니다.
        if (won) {
            try { for (var observer:observers) observer.afterCommit(jobId); publisher.publish(event[0]); }
            finally { publisher.terminalCommitted(jobId); }
        }
        return won;
    }
    private void validateData(String jobId,Object[] row,TerminalSpec.CommitData data) {
        if(conversations==null||messages==null||evidence==null||executions==null)throw new IllegalStateException("최종 자료 저장 의존성이 없습니다");
        var scope=data.scope();
        if(!scope.validAt(clock.instant())) {throw new IllegalArgumentException("최종 자료 인증 범위가 만료되었습니다");}
        if(!scope.boundSystem().name().equals(row[0])||!scope.actorRef().value().equals(row[1])
                ||!scope.requestId().equals(jobId)||!jobId.equals(data.jobId())||!row[2].equals(data.conversationId())
                ||!row[6].equals(data.requestMessageId())||((Long)row[7]).longValue()!=data.jobSeq())throw new IllegalArgumentException("최종 자료 결속이 다릅니다");
        boolean matched=jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.message WHERE id=:message AND conversation_id=:conversation AND owner_system=:owner AND role='user')")
            .param("message",data.requestMessageId()).param("conversation",data.conversationId()).param("owner",row[0]).query(Boolean.class).single();
        if(!matched)throw new IllegalArgumentException("요청 메시지 결속이 다릅니다");
        Set<String> ids=new HashSet<>();
        for(var stored:data.evidence()) {
            var value=stored.value();
            if(!ids.add(value.evidenceId())||!java.util.Objects.equals(value.ownerSystem(),scope.boundSystem())||!scope.actorRef().equals(value.actorAccessScope())
                    ||value.sourceRef()==null||!value.sourceRef().belongsTo(scope.boundSystem())
                    ||stored.source().filter(source->!java.util.Objects.equals(source.ownerSystem(),scope.boundSystem())).isPresent())throw new IllegalArgumentException("근거 결속이 다릅니다");
        }
        data.assistantMessage().ifPresent(message->{
            if(!jobId.equals(message.responseRef())||message.resourceRefs().stream().anyMatch(ref->ref.ref().startsWith("system://")&&!new com.nori.ai.gateway.core.scope.OwnedReference(scope.boundSystem(),ref.ref()).belongsTo(scope.boundSystem()))
                    ||new HashSet<>(message.toolExecutionRefs()).size()!=message.toolExecutionRefs().size())throw new IllegalArgumentException("응답 메시지 결속이 다릅니다");
            for(String id:message.toolExecutionRefs())if(executions.find(scope,jobId,id).isEmpty()) {throw new IllegalArgumentException("실행 참조 결속이 다릅니다");}
        });
    }
    private AnswerSnapshotRepository snapshots(){return new AnswerSnapshotRepository(jdbc,new TransactionTemplate(manager),clock);}
    private void stored(boolean stored) {
        if(!stored){throw new IllegalStateException("최종 자료를 저장할 수 없습니다");}
    }
    private void storeData(String jobId,Object[] row,TerminalSpec.CommitData data) {
        var scope=data.scope();
        for(var item:data.evidence()) {
            var value=item.value();var source=item.source();
            stored(evidence.insert(scope,jobId,new EvidenceRepository.Entry(value.evidenceId(),source.map(com.nori.ai.gateway.core.result.EvidenceSourceRef::sourceRef).orElse(value.sourceRef().ref()),
                source.map(com.nori.ai.gateway.core.result.EvidenceSourceRef::chunkId).orElse(null),source.map(com.nori.ai.gateway.core.result.EvidenceSourceRef::expectedRevision).orElse(null),encode(value))));
        }
        data.assistantMessage().ifPresent(message->stored(messages.insert(scope,data.conversationId(),new MessageRepository.Message(message.messageId(),"assistant",message.contentMasked(),encode(message.resourceRefs()),encode(message.toolExecutionRefs()),message.responseRef(),null))));
        data.context().ifPresent(context->stored(conversations.saveContext(scope,data.conversationId(),encode(context))));
        data.summary().ifPresent(summary->stored(conversations.saveSummary(scope,data.conversationId(),encode(summary))));

    }
    private Map<String,Object> eventPayload(String jobId,TerminalSpec spec) {
        var payload=new LinkedHashMap<String,Object>();payload.put("jobId",jobId);payload.put("jobStatus",spec.jobStatus().name());
        if(spec.errorCode()!=null)payload.put("errorCode",spec.errorCode().name());return payload;
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (RuntimeException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(JobTerminalCommitter.class.getName()),"JOB_TERMINAL_COMMITTER_FAILED",failure); throw new IllegalArgumentException("종결 자료를 직렬화할 수 없습니다"); }
    }
}
