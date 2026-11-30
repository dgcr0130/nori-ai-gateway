package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.port.RuntimeReservationPort;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class RuntimeReservationRepository implements RuntimeReservationPort {
    public record LegacyPolicy(long queueWaitSeconds,long lifetimeSeconds,String sourceHash){
        public LegacyPolicy{if(queueWaitSeconds<1||lifetimeSeconds<1||sourceHash==null||!sourceHash.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("기존 시간 정책 근거가 잘못되었습니다");}
    }
    private final JdbcClient jdbc;
    public RuntimeReservationRepository(JdbcClient jdbc){this.jdbc=jdbc;}
    private void requireTx(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("예약 변경은 같은 Job 트랜잭션이어야 합니다");}
    private Map<String,Object> active(){return jdbc.sql("SELECT revision,admission_open,limit_epoch,normalization_pending,worker_protocol,guard_request_id FROM gw.runtime_active WHERE id=1 FOR UPDATE").query().singleRow();}
    private Map<String,Object> policy(String revision){return jdbc.sql("SELECT queue_wait_seconds,job_lifetime_seconds,(document->>'derivationContractVersion'='3' AND document#>>'{inference,mode}'='enabled') AS revision_readiness_required FROM gw.config_revision WHERE revision=:id").param("id",revision).query().singleRow();}
    private Map<String,Map<String,Object>> pools(){
        var result=new HashMap<String,Map<String,Object>>();
        for(var row:jdbc.sql("SELECT pool_key,desired,held FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB') ORDER BY pool_key FOR UPDATE").query().listOfRows())result.put((String)row.get("pool_key"),row);
        return result;
    }
    private long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    @Override public Reservation reserve(VerifiedSystemScope scope,String jobId){
        requireTx();
        var a=active();if(a.get("revision")==null||!Boolean.TRUE.equals(a.get("admission_open"))||Boolean.TRUE.equals(a.get("normalization_pending"))||number(a,"worker_protocol")!=RuntimeConfigRepository.WORKER_PROTOCOL)throw new Unavailable(false);
        if(!RuntimeRegistration.current(jdbc,scope.boundSystem().name(),false))throw new Unavailable(false);
        var p=pools();if(number(p.get("ADMISSION"),"held")>=number(p.get("ADMISSION"),"desired"))throw new Unavailable(true);
        var rows=jdbc.sql("SELECT conversation_id,created_at FROM gw.job WHERE id=:id AND owner_system=:system AND actor_ref=:actor AND status='QUEUED'")
            .param("id",jobId).param("system",scope.boundSystem().name()).param("actor",scope.actorRef().value()).query().listOfRows();
        if(rows.size()!=1)throw new IllegalStateException("접수 Job 범위가 일치하지 않습니다");
        var row=rows.getFirst();
        boolean blocked=jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job WHERE conversation_id=:conversation AND id<>:id AND status IN ('QUEUED','RUNNING'))")
            .param("conversation",row.get("conversation_id")).param("id",jobId).query(Boolean.class).single();
        boolean run=!blocked&&!Boolean.TRUE.equals(a.get("normalization_pending"))&&number(p.get("JOB"),"held")<number(p.get("JOB"),"desired");
        if(!run&&jdbc.sql("SELECT count(*) FROM gw.job_runtime WHERE admission_held AND reservation_kind='WAIT_RESERVED'").query(Long.class).single()>=number(p.get("ADMISSION"),"desired")-number(p.get("JOB"),"desired"))throw new Unavailable(true);
        var policy=policy((String)a.get("revision"));
        String kind=run?"RUN_RESERVED":"WAIT_RESERVED";
        jdbc.sql("""
            INSERT INTO gw.job_runtime(job_id,owner_system,actor_ref,conversation_id,config_revision,reservation_kind,limit_epoch,job_held,queue_deadline,job_deadline)
            SELECT id,owner_system,actor_ref,conversation_id,:revision,:kind,:epoch,:run,created_at+:queueSeconds*interval '1 second',created_at+:jobSeconds*interval '1 second'
            FROM gw.job WHERE id=:id
            """).param("revision",a.get("revision")).param("kind",kind).param("epoch",a.get("limit_epoch")).param("run",run)
            .param("queueSeconds",policy.get("queue_wait_seconds")).param("jobSeconds",policy.get("job_lifetime_seconds")).param("id",jobId).update();
        jdbc.sql("UPDATE gw.capacity_pool SET held=held+1,updated_at=clock_timestamp() WHERE pool_key='ADMISSION' OR (:run AND pool_key='JOB')").param("run",run).update();
        jdbc.sql("INSERT INTO gw.dispatch_actor(owner_system,actor_ref,last_dispatch_seq) SELECT :owner,:actor,coalesce(max(last_dispatch_seq),0) FROM gw.dispatch_actor ON CONFLICT(owner_system,actor_ref) DO NOTHING")
            .param("owner",scope.boundSystem().name()).param("actor",scope.actorRef().value()).update();
        return new Reservation((String)a.get("revision"),kind,number(a,"limit_epoch"),Boolean.TRUE.equals(policy.get("revision_readiness_required")));
    }
    /** Job→대화→active→정렬 pool 순서. 실제 실행 중인 예약은 축소 정규화에서 제외합니다. */
    public int normalizeUnused(int batch){
        requireTx();if(batch<1||batch>256)throw new IllegalArgumentException("예약 정규화 묶음이 잘못되었습니다");
        var ids=jdbc.sql("""
            SELECT j.id FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id
            WHERE j.status='QUEUED' AND r.job_held AND r.owner_instance IS NULL AND
            (r.limit_epoch<>(SELECT limit_epoch FROM gw.runtime_active WHERE id=1)
             OR EXISTS(SELECT 1 FROM gw.job older WHERE older.conversation_id=j.conversation_id AND older.seq<j.seq AND older.status IN ('QUEUED','RUNNING')))
            ORDER BY j.seq LIMIT :batch FOR UPDATE OF j SKIP LOCKED
            """).param("batch",batch).query(String.class).list();
        lockConversations(ids);
        var a=active();pools();
        int changed=0;
        for(String id:ids)changed+=jdbc.sql("UPDATE gw.job_runtime SET job_held=false,reservation_kind='WAIT_RESERVED',limit_epoch=:epoch WHERE job_id=:id AND job_held AND owner_instance IS NULL")
            .param("epoch",a.get("limit_epoch")).param("id",id).update();
        if(changed>0)jdbc.sql("UPDATE gw.capacity_pool SET held=held-:count,updated_at=clock_timestamp() WHERE pool_key='JOB'").param("count",changed).update();
        jdbc.sql("""
            UPDATE gw.runtime_active SET normalization_pending=false WHERE id=1 AND normalization_pending AND NOT EXISTS(
            SELECT 1 FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE j.status='QUEUED' AND r.job_held AND r.owner_instance IS NULL AND r.limit_epoch<>gw.runtime_active.limit_epoch)
            """).update();return changed;
    }
    public boolean claim(String jobId,java.time.Instant now){
        return claim(jobId,now,List.of());
    }
    public boolean claim(String jobId,java.time.Instant now,List<String> lockedJobs){
        requireTx();
        jdbc.sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",jobId).query(String.class).optional();
        var rows=jdbc.sql("SELECT j.status,j.owner_system,j.cancel_requested_at,r.job_held,r.admission_held,r.limit_epoch,r.queue_deadline,r.job_deadline FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.id=:id FOR UPDATE OF r")
            .param("id",jobId).query().listOfRows();if(rows.isEmpty())return false;
        var r=rows.getFirst();if(!"QUEUED".equals(r.get("status"))||r.get("cancel_requested_at")!=null||!Boolean.TRUE.equals(r.get("admission_held")))return false;
        // JDBC의 microsecond 저장 정밀도로 현재 시각을 내리기 전에 실제 정책 경계를 판정합니다.
        if(now.isAfter(((java.sql.Timestamp)r.get("queue_deadline")).toInstant())||now.isAfter(((java.sql.Timestamp)r.get("job_deadline")).toInstant()))return false;
        lockConversation(jobId);var a=active();var p=pools();
        if(a.get("revision")==null||Boolean.TRUE.equals(a.get("normalization_pending")))return false;
        if(!RuntimeRegistration.current(jdbc,(String)r.get("owner_system"),false))return false;
        if(jdbc.sql("""
            SELECT EXISTS(SELECT 1 FROM gw.conversation_execution e JOIN gw.job j ON j.conversation_id=e.conversation_id WHERE j.id=:id)
            OR EXISTS(SELECT 1 FROM gw.job j JOIN gw.job older ON older.conversation_id=j.conversation_id AND older.seq<j.seq WHERE j.id=:id AND older.status IN ('QUEUED','RUNNING'))
            """).param("id",jobId).query(Boolean.class).single())return false;
        boolean held=Boolean.TRUE.equals(r.get("job_held"));
        if(held&&number(r,"limit_epoch")!=number(a,"limit_epoch"))return false;
        if(!held){
            if(number(p.get("JOB"),"held")>=number(p.get("JOB"),"desired")){
                if(number(p.get("JOB"),"held")>number(p.get("JOB"),"desired")||lockedJobs.isEmpty())return false;
                // 후보 선택 전에 잠근 미사용 예약만 이전합니다. active/pool 뒤 다른 Job 잠금을 기다리지 않습니다.
                var donor=jdbc.sql("SELECT r.job_id FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.job_id IN (:locked) AND r.job_id<>:id AND j.status='QUEUED' AND r.admission_held AND r.job_held AND r.owner_instance IS NULL ORDER BY j.seq DESC LIMIT 1")
                    .param("locked",lockedJobs).param("id",jobId).query(String.class).optional();if(donor.isEmpty())return false;
                jdbc.sql("UPDATE gw.job_runtime SET job_held=false,reservation_kind='WAIT_RESERVED',limit_epoch=:epoch WHERE job_id=:id").param("epoch",a.get("limit_epoch")).param("id",donor.get()).update();
            }else jdbc.sql("UPDATE gw.capacity_pool SET held=held+1,updated_at=clock_timestamp() WHERE pool_key='JOB'").update();
            jdbc.sql("UPDATE gw.job_runtime SET job_held=true,reservation_kind='RUN_RESERVED',limit_epoch=:epoch WHERE job_id=:id").param("epoch",a.get("limit_epoch")).param("id",jobId).update();
        }else if(number(p.get("JOB"),"held")>number(p.get("JOB"),"desired"))return false;
        jdbc.sql("INSERT INTO gw.conversation_execution(owner_system,actor_ref,conversation_id,job_id,attempt) SELECT owner_system,actor_ref,conversation_id,id,0 FROM gw.job WHERE id=:id").param("id",jobId).update();return true;
    }
    public void release(String jobId){
        requireTx();
        jdbc.sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",jobId).query(String.class).optional();
        var rows=jdbc.sql("SELECT r.job_held FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.job_id=:id AND r.admission_held AND j.status NOT IN ('QUEUED','RUNNING') FOR UPDATE OF r")
            .param("id",jobId).query(Boolean.class).list();if(rows.isEmpty())return;
        lockConversation(jobId);pools();
        jdbc.sql("UPDATE gw.capacity_pool SET held=held-1,updated_at=clock_timestamp() WHERE pool_key='ADMISSION' OR (:run AND pool_key='JOB')").param("run",rows.getFirst()).update();
        jdbc.sql("UPDATE gw.job_runtime SET admission_held=false,job_held=false,released_at=clock_timestamp() WHERE job_id=:id AND admission_held").param("id",jobId).update();
        jdbc.sql("DELETE FROM gw.conversation_execution WHERE job_id=:id").param("id",jobId).update();
    }
    /** 구형식 실행이 모두 drain된 뒤, gate를 닫은 상태에서만 원래 접수 시각으로 대기를 결속합니다. */
    public int bindLegacyWaiting(String revision,LegacyPolicy original,int batch){
        requireTx();if(batch<1||batch>256)throw new IllegalArgumentException("전환 묶음이 잘못되었습니다");
        var ids=jdbc.sql("SELECT j.id FROM gw.job j WHERE status='QUEUED' AND NOT EXISTS(SELECT 1 FROM gw.job_runtime r WHERE r.job_id=j.id) ORDER BY seq LIMIT :batch FOR UPDATE OF j SKIP LOCKED")
            .param("batch",batch).query(String.class).list();lockConversations(ids);
        var a=active();if(Boolean.TRUE.equals(a.get("admission_open"))||a.get("guard_request_id")!=null||jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job WHERE status='RUNNING')").query(Boolean.class).single())throw new IllegalStateException("구형식 실행이 아직 종료되지 않았습니다");
        if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.runtime_operation WHERE operation_id=(SELECT operation_id FROM gw.runtime_active WHERE id=1) AND base_revision IS NULL AND target_revision=:revision AND stage='PREPARE_REQUESTED')").param("revision",revision).query(Boolean.class).single())throw new IllegalStateException("최초 전환 revision이 아닙니다");
        var policy=policy(revision);
        if(number(policy,"queue_wait_seconds")!=original.queueWaitSeconds()||number(policy,"job_lifetime_seconds")!=original.lifetimeSeconds())throw new IllegalStateException("최초 전환은 기존 시간 정책을 보존해야 합니다");
        int bound=jdbc.sql("""
            UPDATE gw.runtime_operation SET legacy_queue_wait_seconds=:queue,legacy_job_lifetime_seconds=:lifetime,legacy_policy_sha256=:hash
            WHERE operation_id=:operation AND (legacy_policy_sha256 IS NULL OR
            (legacy_policy_sha256=:hash AND legacy_queue_wait_seconds=:queue AND legacy_job_lifetime_seconds=:lifetime))
            """).param("queue",original.queueWaitSeconds()).param("lifetime",original.lifetimeSeconds()).param("hash",original.sourceHash()).param("operation",jdbc.sql("SELECT operation_id FROM gw.runtime_active WHERE id=1").query(String.class).single()).update();
        if(bound!=1)throw new IllegalStateException("기존 시간 정책의 전환 근거가 변경되었습니다");
        pools();for(String id:ids){jdbc.sql("""
            INSERT INTO gw.job_runtime(job_id,owner_system,actor_ref,conversation_id,config_revision,reservation_kind,limit_epoch,job_held,queue_deadline,job_deadline)
            SELECT id,owner_system,actor_ref,conversation_id,:revision,'WAIT_RESERVED',:epoch,false,created_at+:q*interval '1 second',created_at+:ttl*interval '1 second' FROM gw.job WHERE id=:id
            """).param("revision",revision).param("epoch",a.get("limit_epoch")).param("q",policy.get("queue_wait_seconds")).param("ttl",policy.get("job_lifetime_seconds")).param("id",id).update();}
        if(!ids.isEmpty())jdbc.sql("UPDATE gw.capacity_pool SET held=held+:count WHERE pool_key='ADMISSION'").param("count",ids.size()).update();return ids.size();
    }
    private void lockConversation(String id){jdbc.sql("SELECT c.id FROM gw.conversation c JOIN gw.job j ON j.conversation_id=c.id WHERE j.id=:id FOR UPDATE OF c").param("id",id).query(String.class).single();}
    private void lockConversations(List<String> ids){if(!ids.isEmpty())jdbc.sql("SELECT c.id FROM gw.conversation c WHERE c.id IN (SELECT conversation_id FROM gw.job WHERE id IN (:ids)) ORDER BY c.id FOR UPDATE OF c").param("ids",ids).query(String.class).list();}
}
