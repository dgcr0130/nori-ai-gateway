package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.job.InferenceCallContext;
import com.nori.ai.gateway.core.port.InferencePermitPort;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** 짧은 allocator TX 외에는 연결·잠금을 보유하지 않으며 불명 호출을 시간만으로 반환하지 않습니다. */
public final class InferencePermitRepository implements InferencePermitPort,AutoCloseable {
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private record Completion(Permit permit,boolean senderClosed,boolean remoteEnded,boolean unsent) {}
    private final java.util.concurrent.ConcurrentHashMap<UUID,Completion> pending=new java.util.concurrent.ConcurrentHashMap<>();
    private java.util.concurrent.ScheduledExecutorService completionRetries;
    private boolean closing;
    private record Unsent(UUID id,String instance,List<Endpoint> endpoints) {}
    private final java.util.concurrent.ConcurrentHashMap<UUID,Unsent> abandoned=new java.util.concurrent.ConcurrentHashMap<>();
    public InferencePermitRepository(JdbcClient jdbc, TransactionTemplate tx) { this.jdbc=jdbc; this.tx=tx; }
    @Override public String bindRevision(String preferred,String document) {
        var rows=jdbc.sql("SELECT revision FROM gw.config_revision WHERE state IN ('PREPARED','ACTIVE') AND document->'inference'=CAST(:document AS jsonb) AND (:preferred IS NULL OR revision=:preferred) ORDER BY revision")
            .param("document",document).param("preferred",preferred,java.sql.Types.VARCHAR).query(String.class).list();
        if(rows.size()!=1) throw new IllegalStateException("추론 프로필과 일치하는 준비 revision을 확정할 수 없습니다");
        return rows.getFirst();
    }
    @Override public void enqueue(Request r) {
        tx.executeWithoutResult(status->{
            if(!live(r))throw new IllegalStateException("추론 소유 또는 기한이 유효하지 않습니다");
            // 물리 ID를 새 이름으로 나누어 이전 점유를 숨기는 등록은 영속적으로 거절합니다.
            for(var endpoint:r.endpoints()){
                jdbc.sql("INSERT INTO gw.inference_group_identity(group_key,physical_resource) VALUES(:key,:physical) ON CONFLICT DO NOTHING")
                    .param("key",endpoint.group()).param("physical",endpoint.physicalResource()).update();
                if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.inference_group_identity WHERE group_key=:key AND physical_resource=:physical)")
                    .param("key",endpoint.group()).param("physical",endpoint.physicalResource()).query(Boolean.class).single())throw new IllegalStateException("기존 물리 자원의 식별자가 다릅니다");
                jdbc.sql("INSERT INTO gw.inference_destination_identity(address,physical_resource) VALUES(:address,:physical) ON CONFLICT DO NOTHING")
                    .param("address",endpoint.address()).param("physical",endpoint.physicalResource()).update();
                if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.inference_destination_identity WHERE address=:address AND physical_resource=:physical)")
                    .param("address",endpoint.address()).param("physical",endpoint.physicalResource()).query(Boolean.class).single())throw new IllegalStateException("같은 추론 주소의 물리 자원이 다릅니다");
            }
            var keys=new TreeSet<String>();for(var endpoint:r.endpoints()){keys.add("ENDPOINT:"+endpoint.id());keys.add("GROUP:"+endpoint.group());}
            for(String key:keys)jdbc.sql("INSERT INTO gw.capacity_pool(pool_key,desired,revision) VALUES(:key,0,:revision) ON CONFLICT DO NOTHING").param("key",key).param("revision",r.revision()).update();
            var context=r.context();String operation=context.execution()==null?context.ownerKey():null;
            if(operation!=null)jdbc.sql("INSERT INTO gw.inference_operation(operation_id,config_revision,instance_id,owner_kind,lease_until,deadline) VALUES(:id,:revision,:instance,:kind,clock_timestamp()+:seconds*interval '1 second',clock_timestamp()+:seconds*interval '1 second')")
                .param("id",operation).param("revision",r.revision()).param("instance",r.instance()).param("kind",context.ownerKind().name()).param("seconds",seconds(r)).update();
            jdbc.sql("INSERT INTO gw.inference_waiter(call_id,instance_id,config_revision,purpose,endpoints,deadline,operation_id,job_id,attempt) VALUES(:id,:instance,:revision,:purpose,CAST(:endpoints AS jsonb),clock_timestamp()+:seconds*interval '1 second',:operation,:job,:attempt)")
                .param("id",r.id()).param("instance",r.instance()).param("revision",r.revision()).param("purpose",context.purpose().name()).param("endpoints",SchemaContracts.JSON.writeValueAsString(r.endpoints()))
                .param("seconds",seconds(r)).param("operation",operation).param("job",context.execution()==null?null:context.execution().jobId()).param("attempt",attempt(r)).update();
        });
    }
    private static double seconds(Request r){return r.remaining().toNanos()/1_000_000_000d;}
    private static long attempt(Request r){return r.context().execution()==null?0:r.context().execution().attempt();}
    private boolean live(Request r){
        if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.config_revision WHERE revision=:revision AND state IN ('PREPARED','ACTIVE'))").param("revision",r.revision()).query(Boolean.class).single())return false;
        var e=r.context().execution();if(e==null)return true;
        jdbc.sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",e.jobId()).query(String.class).optional();
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.id=:id AND j.owner_system=:system AND j.status='RUNNING' AND j.cancel_requested_at IS NULL AND r.config_revision=:revision AND r.owner_instance=:instance AND r.attempt=:attempt AND r.lease_until>clock_timestamp() AND r.job_held AND r.admission_held)")
            .param("id",e.jobId()).param("system",r.context().system()).param("revision",r.revision()).param("instance",e.instanceId()).param("attempt",e.attempt()).query(Boolean.class).single();
    }
    private record Pool(long limit,long held) {}
    private record Waiting(UUID id,long seq,String purpose,List<Endpoint> endpoints) {}
    @Override public Optional<UUID> nextWaiting(Collection<UUID> local){
        if(local.isEmpty())return Optional.empty();
        record Eligible(Waiting waiting,String lastPurpose) {}
        var eligible=jdbc.sql("""
            SELECT w.call_id,w.seq,w.purpose,available.endpoints::text,s.last_purpose
            FROM gw.inference_waiter w JOIN gw.config_revision c ON c.revision=w.config_revision
            CROSS JOIN gw.inference_scheduler s CROSS JOIN gw.runtime_active ra LEFT JOIN gw.config_revision a ON a.revision=ra.revision
            LEFT JOIN gw.inference_operation o ON o.operation_id=w.operation_id LEFT JOIN gw.job_runtime jr ON jr.job_id=w.job_id LEFT JOIN gw.job j ON j.id=w.job_id
            JOIN LATERAL (SELECT jsonb_agg(e) AS endpoints FROM jsonb_array_elements(w.endpoints) e
                JOIN gw.capacity_pool ep ON ep.pool_key='ENDPOINT:'||(e->>'id') JOIN gw.capacity_pool gp ON gp.pool_key='GROUP:'||(e->>'group')
                WHERE ep.held<coalesce((a.resource_limits->>ep.pool_key)::bigint,(c.resource_limits->>ep.pool_key)::bigint,0)
                AND gp.held<coalesce((a.resource_limits->>gp.pool_key)::bigint,(c.resource_limits->>gp.pool_key)::bigint,0)) available ON available.endpoints IS NOT NULL
            WHERE s.id=1 AND ra.id=1 AND w.deadline>clock_timestamp() AND ((w.operation_id IS NOT NULL AND o.closed_at IS NULL AND o.lease_until>clock_timestamp() AND o.deadline>clock_timestamp())
            OR (w.job_id IS NOT NULL AND j.status='RUNNING' AND j.cancel_requested_at IS NULL AND jr.attempt=w.attempt AND jr.lease_until>clock_timestamp())) ORDER BY w.seq
            """).query((rs,n)->new Eligible(new Waiting(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),SchemaContracts.JSON.readValue(rs.getString(4),new tools.jackson.core.type.TypeReference<List<Endpoint>>(){})),rs.getString(5))).list();
        for(var item:eligible){var candidate=item.waiting();if(!local.contains(candidate.id()))continue;
            var groups=candidate.endpoints().stream().map(Endpoint::group).collect(java.util.stream.Collectors.toSet());
            var competing=eligible.stream().map(Eligible::waiting).filter(w->w.endpoints().stream().anyMatch(e->groups.contains(e.group()))).toList();
            var interactive=competing.stream().filter(w->!low(w.purpose())).toList();if(!interactive.isEmpty())competing=interactive;
            var chosen=competing.getFirst();
            if(Set.of("CLASSIFY","COMPOSER").contains(chosen.purpose())&&chosen.purpose().equals(item.lastPurpose())){String opposite=chosen.purpose().equals("CLASSIFY")?"COMPOSER":"CLASSIFY";chosen=competing.stream().filter(w->w.purpose().equals(opposite)).findFirst().orElse(chosen);}
            if(chosen.id().equals(candidate.id()))return Optional.of(candidate.id());
        }
        return Optional.empty();
    }
    @Override public Optional<Permit> tryAcquire(Request r) {
        return tx.execute(status->{
            // 다른 Job allocator/종결과 lock 순서를 공유합니다. try lock 실패는 TX 밖의 유한 대기로 돌아갑니다.
            if(!live(r))return Optional.empty();
            if(!jdbc.sql("SELECT pg_try_advisory_xact_lock(8400811)").query(Boolean.class).single())return Optional.empty();
            jdbc.sql("SELECT id FROM gw.runtime_active WHERE id=1 FOR SHARE").query(Integer.class).single();
            var limits=jdbc.sql("SELECT resource_limits::text FROM gw.config_revision WHERE revision=:id").param("id",r.revision()).query(String.class).single();
            Map<String,Long> declared=SchemaContracts.JSON.readValue(limits,new tools.jackson.core.type.TypeReference<Map<String,Long>>(){});
            for(var endpoint:r.endpoints())for(String key:List.of("ENDPOINT:"+endpoint.id(),"GROUP:"+endpoint.group())){
                if(!declared.containsKey(key)||declared.get(key)<1)throw new IllegalStateException("추론 정원의 불변 출처가 없습니다");
                jdbc.sql("INSERT INTO gw.capacity_pool(pool_key,desired,revision) VALUES(:key,0,:revision) ON CONFLICT DO NOTHING").param("key",key).param("revision",r.revision()).update();
            }
            // 활성 단계의 C가 있으면 그 값이 우선입니다. 목표 C가 작아도 활성 전 준비가 옛 held 전체의 축소를 기다리지 않습니다.
            var pools=new HashMap<String,Pool>();
            jdbc.sql("SELECT p.pool_key,p.desired,p.held,coalesce(jsonb_exists(a.resource_limits,p.pool_key),false) AS active FROM gw.capacity_pool p LEFT JOIN gw.runtime_active r ON r.id=1 LEFT JOIN gw.config_revision a ON a.revision=r.revision WHERE p.pool_key NOT IN ('JOB','ADMISSION') ORDER BY p.pool_key FOR UPDATE OF p")
                .query((rs,n)->{String key=rs.getString(1);pools.put(key,new Pool(rs.getBoolean(4)?rs.getLong(2):declared.getOrDefault(key,0L),rs.getLong(3)));return key;}).list();
            var candidates=r.endpoints().stream().filter(e->available(e,pools)).toList();if(candidates.isEmpty())return Optional.empty();
            var waiters=jdbc.sql("""
                SELECT w.call_id,w.seq,w.purpose,w.endpoints::text FROM gw.inference_waiter w
                LEFT JOIN gw.inference_operation o ON o.operation_id=w.operation_id
                LEFT JOIN gw.job_runtime jr ON jr.job_id=w.job_id LEFT JOIN gw.job j ON j.id=w.job_id
                WHERE w.deadline>clock_timestamp() AND
                ((w.operation_id IS NOT NULL AND o.closed_at IS NULL AND o.lease_until>clock_timestamp() AND o.deadline>clock_timestamp())
                  OR (w.job_id IS NOT NULL AND j.status='RUNNING' AND j.cancel_requested_at IS NULL AND jr.attempt=w.attempt AND jr.lease_until>clock_timestamp())) ORDER BY w.seq
                """).query((rs,n)->new Waiting(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),SchemaContracts.JSON.readValue(rs.getString(4),new tools.jackson.core.type.TypeReference<List<Endpoint>>(){}))).list();
            Set<String> groups=new HashSet<>();candidates.forEach(e->groups.add(e.group()));
            var competing=waiters.stream().filter(w->w.endpoints().stream().anyMatch(e->groups.contains(e.group())&&available(e,pools))).toList();
            if(competing.isEmpty())return Optional.empty();
            var interactive=competing.stream().filter(w->!low(w.purpose())).toList();if(!interactive.isEmpty())competing=interactive;
            var scheduler=jdbc.sql("SELECT last_purpose,last_endpoint FROM gw.inference_scheduler WHERE id=1 FOR UPDATE").query().singleRow();
            jdbc.sql("INSERT INTO gw.inference_route_cursor(routing_key) VALUES(:key) ON CONFLICT DO NOTHING").param("key",r.routingKey()).update();
            String previous=jdbc.sql("SELECT coalesce(last_endpoint,'') FROM gw.inference_route_cursor WHERE routing_key=:key FOR UPDATE").param("key",r.routingKey()).query(String.class).single();
            Waiting chosen=competing.getFirst();
            if(Set.of("CLASSIFY","COMPOSER").contains(chosen.purpose())&&chosen.purpose().equals(scheduler.get("last_purpose"))){String opposite=chosen.purpose().equals("CLASSIFY")?"COMPOSER":"CLASSIFY";chosen=competing.stream().filter(w->w.purpose().equals(opposite)).findFirst().orElse(chosen);}
            if(!chosen.id().equals(r.id()))return Optional.empty();
            var sorted=new ArrayList<>(candidates);sorted.sort((a,b)->{var pa=pools.get("ENDPOINT:"+a.id());var pb=pools.get("ENDPOINT:"+b.id());int ratio=java.math.BigInteger.valueOf(pa.held()).multiply(java.math.BigInteger.valueOf(pb.limit())).compareTo(java.math.BigInteger.valueOf(pb.held()).multiply(java.math.BigInteger.valueOf(pa.limit())));return ratio!=0?ratio:a.id().compareTo(b.id());});
            Endpoint selected=sorted.getFirst();var first=pools.get("ENDPOINT:"+selected.id());
            var ties=sorted.stream().filter(e->{var p=pools.get("ENDPOINT:"+e.id());return java.math.BigInteger.valueOf(p.held()).multiply(java.math.BigInteger.valueOf(first.limit())).equals(java.math.BigInteger.valueOf(first.held()).multiply(java.math.BigInteger.valueOf(p.limit())));}).toList();
            selected=ties.stream().filter(e->e.id().compareTo(previous)>0).findFirst().orElse(ties.getFirst());
            var context=r.context();
            jdbc.sql("""
                INSERT INTO gw.inference_call(call_id,job_id,owner_system,owner_key,owner_kind,instance_id,attempt,endpoint_key,physical_group,config_revision,model_revision,purpose,state,held_count,operation_id)
                VALUES(:id,:job,:system,:owner,:kind,:instance,:attempt,:endpoint,:group,:revision,:model,:purpose,'RESERVED',1,:operation)
                """).param("id",r.id()).param("job",context.execution()==null?null:context.execution().jobId()).param("system",context.system()).param("owner",context.ownerKey()).param("kind",context.ownerKind().name())
                .param("instance",r.instance()).param("attempt",attempt(r)).param("endpoint",selected.id()).param("group",selected.group()).param("revision",r.revision()).param("model",r.modelRevision()).param("purpose",context.purpose().name()).param("operation",context.execution()==null?context.ownerKey():null).update();
            for(String key:new TreeSet<>(List.of("ENDPOINT:"+selected.id(),"GROUP:"+selected.group())))jdbc.sql("UPDATE gw.capacity_pool SET held=held+1,updated_at=clock_timestamp() WHERE pool_key=:key").param("key",key).update();
            jdbc.sql("DELETE FROM gw.inference_waiter WHERE call_id=:id").param("id",r.id()).update();
            jdbc.sql("UPDATE gw.inference_scheduler SET last_purpose=:purpose,last_endpoint=:endpoint WHERE id=1").param("purpose",context.purpose().name()).param("endpoint",selected.id()).update();
            jdbc.sql("UPDATE gw.inference_route_cursor SET last_endpoint=:endpoint WHERE routing_key=:key").param("endpoint",selected.id()).param("key",r.routingKey()).update();
            return Optional.of(new Permit(r.id(),r.instance(),attempt(r),r.revision(),selected));
        });
    }
    private static boolean low(String purpose){return Set.of("INDEX_EMBEDDING","READINESS").contains(purpose);}
    private static boolean available(Endpoint e,Map<String,Pool> pools){var endpoint=pools.get("ENDPOINT:"+e.id());var group=pools.get("GROUP:"+e.group());return endpoint!=null&&group!=null&&endpoint.held()<endpoint.limit()&&group.held()<group.limit();}
    @Override public boolean arm(Permit p) {
        return Boolean.TRUE.equals(tx.execute(status->{
            var row=jdbc.sql("SELECT job_id,operation_id FROM gw.inference_call WHERE call_id=:id AND instance_id=:instance AND attempt=:attempt AND state='RESERVED'").param("id",p.id()).param("instance",p.instance()).param("attempt",p.attempt()).query().listOfRows();
            if(row.isEmpty())return false;
            if(row.getFirst().get("job_id")!=null){String job=(String)row.getFirst().get("job_id");jdbc.sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",job).query(String.class).optional();
                if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.id=:id AND j.status='RUNNING' AND j.cancel_requested_at IS NULL AND r.owner_instance=:instance AND r.attempt=:attempt AND r.lease_until>clock_timestamp() AND r.config_revision=:revision)")
                    .param("id",job).param("instance",p.instance()).param("attempt",p.attempt()).param("revision",p.revision()).query(Boolean.class).single())return false;
            }else if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.inference_operation WHERE operation_id=:id AND instance_id=:instance AND closed_at IS NULL AND lease_until>clock_timestamp() AND deadline>clock_timestamp())").param("id",row.getFirst().get("operation_id")).param("instance",p.instance()).query(Boolean.class).single())return false;
            return jdbc.sql("UPDATE gw.inference_call SET state='ARMED',send_evidence='{"+"\"boundary\":\"EXECUTE_ARMED\""+"}',updated_at=clock_timestamp() WHERE call_id=:id AND instance_id=:instance AND attempt=:attempt AND state='RESERVED'").param("id",p.id()).param("instance",p.instance()).param("attempt",p.attempt()).update()==1;
        }));
    }
    @Override public boolean finish(Permit p,boolean senderClosed,boolean remoteEnded,boolean provenUnsent) {
        var proof=new Completion(p,senderClosed,remoteEnded,provenUnsent);
        var existing=pending.get(p.id());if(existing!=null)proof=merge(existing,proof);
        try{boolean result=persist(proof);pending.remove(p.id(),proof);return result;}
        catch(org.springframework.dao.DataAccessResourceFailureException|org.springframework.dao.TransientDataAccessException|org.springframework.dao.RecoverableDataAccessException|org.springframework.transaction.TransactionException unavailable){
            pending.merge(p.id(),proof,InferencePermitRepository::merge);startRetries();return false;
        }
    }
    private static Completion merge(Completion a,Completion b){if(!a.permit().equals(b.permit()))throw new IllegalStateException("추론 종료 근거의 소유가 다릅니다");return new Completion(a.permit(),a.senderClosed()||b.senderClosed(),a.remoteEnded()||b.remoteEnded(),a.unsent()||b.unsent());}
    private synchronized void startRetries(){if(closing||completionRetries!=null)return;completionRetries=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("inference-completion-proof").factory());completionRetries.scheduleWithFixedDelay(this::retryCompletions,1,1,java.util.concurrent.TimeUnit.SECONDS);}
    /** DB 장애 동안 permit/proof 값만 보존하며 client/tokenizer/Job/본문을 보유하지 않습니다. */
    public void retryCompletions(){for(var proof:List.copyOf(pending.values()))try{persist(proof);pending.remove(proof.permit().id(),proof);}catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.WARNING,"INFERENCE_COMPLETION_PROOF_PENDING","callId",proof.permit().id());}for(var unsent:List.copyOf(abandoned.values()))try{completeUnsent(unsent);abandoned.remove(unsent.id(),unsent);}catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.WARNING,"INFERENCE_UNSENT_PROOF_PENDING","callId",unsent.id());}}
    public int pendingCompletions(){return pending.size();}
    @Override public synchronized void close(){closing=true;retryCompletions();if(completionRetries!=null){completionRetries.shutdownNow();completionRetries=null;}if(!pending.isEmpty())com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.WARNING,"INFERENCE_SHUTDOWN_PROOF_UNPERSISTED","calls",pending.size());}
    private boolean persist(Completion proof) {
        var p=proof.permit();boolean senderClosed=proof.senderClosed(),remoteEnded=proof.remoteEnded(),provenUnsent=proof.unsent();
        return Boolean.TRUE.equals(tx.execute(status->{
            var rows=jdbc.sql("SELECT state,held_count,sender_fenced_evidence IS NOT NULL AS sender_known,remote_ended_evidence IS NOT NULL AS remote_known FROM gw.inference_call WHERE call_id=:id AND instance_id=:instance AND attempt=:attempt AND config_revision=:revision AND endpoint_key=:endpoint AND physical_group=:group FOR UPDATE")
                .param("id",p.id()).param("instance",p.instance()).param("attempt",p.attempt()).param("revision",p.revision()).param("endpoint",p.endpoint().id()).param("group",p.endpoint().group()).query().listOfRows();
            if(rows.isEmpty()||((Number)rows.getFirst().get("held_count")).intValue()==0)return false;
            boolean senderKnown=senderClosed||Boolean.TRUE.equals(rows.getFirst().get("sender_known")),remoteKnown=remoteEnded||provenUnsent||Boolean.TRUE.equals(rows.getFirst().get("remote_known"));
            boolean safe=senderKnown&&remoteKnown;
            if(senderClosed)jdbc.sql("UPDATE gw.inference_operation SET closed_at=coalesce(closed_at,clock_timestamp()) WHERE operation_id=(SELECT operation_id FROM gw.inference_call WHERE call_id=:id)").param("id",p.id()).update();
            if(safe&&remoteEnded)jdbc.sql("UPDATE gw.inference_call SET state='COMPLETED' WHERE call_id=:id AND held_count=1").param("id",p.id()).update();
            jdbc.sql("UPDATE gw.inference_call SET state=:state,held_count=:held,sender_fenced_evidence=coalesce(sender_fenced_evidence,CAST(:sender AS jsonb)),remote_ended_evidence=coalesce(remote_ended_evidence,CAST(:remote AS jsonb)),response_evidence=coalesce(response_evidence,CAST(:response AS jsonb)),updated_at=clock_timestamp() WHERE call_id=:id")
                .param("state",safe?"RELEASED":"HELD_UNKNOWN").param("held",safe?0:1).param("sender",senderClosed?"{\"oneShotClosed\":true}":null).param("remote",remoteEnded?"{\"completeNonStreamingResponse\":true}":provenUnsent?"{\"provenUnsent\":true}":null).param("response",remoteEnded?"{\"complete\":true}":null).param("id",p.id()).update();
            if(safe)for(String key:new TreeSet<>(List.of("ENDPOINT:"+p.endpoint().id(),"GROUP:"+p.endpoint().group()))){if(jdbc.sql("UPDATE gw.capacity_pool SET held=held-1,updated_at=clock_timestamp() WHERE pool_key=:key AND held>0").param("key",key).update()!=1)throw new IllegalStateException("추론 점유 대사가 일치하지 않습니다");}
            return safe;
        }));
    }
    @Override public void abandon(UUID id,String instance) {
        tx.executeWithoutResult(status->{jdbc.sql("UPDATE gw.inference_operation SET closed_at=clock_timestamp() WHERE operation_id IN (SELECT operation_id FROM gw.inference_waiter WHERE call_id=:id AND instance_id=:instance) AND instance_id=:instance").param("id",id).param("instance",instance).update();jdbc.sql("DELETE FROM gw.inference_waiter WHERE call_id=:id AND instance_id=:instance").param("id",id).param("instance",instance).update();});
    }
    @Override public void abandon(Request request){
        var unsent=new Unsent(request.id(),request.instance(),request.endpoints());
        try{completeUnsent(unsent);}catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException unavailable){abandoned.put(unsent.id(),unsent);startRetries();}
    }
    private void completeUnsent(Unsent unsent){
        var rows=jdbc.sql("SELECT attempt,config_revision,endpoint_key FROM gw.inference_call WHERE call_id=:id AND instance_id=:instance AND state='RESERVED' AND held_count=1").param("id",unsent.id()).param("instance",unsent.instance()).query().listOfRows();
        if(!rows.isEmpty()){var row=rows.getFirst();var endpoint=unsent.endpoints().stream().filter(value->value.id().equals(row.get("endpoint_key"))).findFirst().orElseThrow();finish(new Permit(unsent.id(),unsent.instance(),((Number)row.get("attempt")).longValue(),(String)row.get("config_revision"),endpoint),true,false,true);}
        abandon(unsent.id(),unsent.instance());
    }
}
