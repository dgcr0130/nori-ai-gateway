package com.nori.ai.gateway.persistence.queue;

import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** 전환의 DB 경계만 소유합니다. 실제 Pod/배포/ACK의 검증과 재조회는 coordinator가 TX 밖에서 수행합니다. */
public final class RuntimeConfigRepository {
    public static final int WORKER_PROTOCOL=2;
    public record Revision(String id,String contentHash,String document,String project,String pipeline,String job,String commit,
            String artifactHash,String relayHash,String helmHash,String budgetHash,String relayProtocol,long jobs,long admission,long queueWaitSeconds,long lifetimeSeconds,Map<String,Long> resourceLimits) {
        public Revision {
            for(String value:List.of(id,document,project,pipeline,job,commit,relayProtocol)) if(value.isBlank())throw new IllegalArgumentException("설정 출처가 비어 있습니다");
            for(String hash:List.of(contentHash,artifactHash,relayHash,helmHash,budgetHash))requireHash(hash);
            if(jobs<1||admission<jobs||queueWaitSeconds<1||lifetimeSeconds<1)throw new IllegalArgumentException("설정 정원이 잘못되었습니다");
            resourceLimits=Map.copyOf(resourceLimits);
            for(var entry:resourceLimits.entrySet())if(!entry.getKey().matches("(?:ENDPOINT|GROUP):[A-Za-z0-9_.-]+")||entry.getValue()<0)throw new IllegalArgumentException("자원 정원이 잘못되었습니다");
        }
        public Revision(String id,String contentHash,String document,String project,String pipeline,String job,String commit,String artifactHash,String relayHash,String helmHash,String budgetHash,String relayProtocol,long jobs,long admission,long queueWaitSeconds,long lifetimeSeconds){this(id,contentHash,document,project,pipeline,job,commit,artifactHash,relayHash,helmHash,budgetHash,relayProtocol,jobs,admission,queueWaitSeconds,lifetimeSeconds,Map.of());}
    }
    public record Snapshot(String revision,long version,String operation,String stage,long operationVersion,boolean admissionOpen,long epoch,boolean normalizationPending,String guard) {}
    public record Ack(String request,long operationVersion,String revision,String relayHash,String evidenceHash) {
        public Ack { requireHash(relayHash);requireHash(evidenceHash); }
    }
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    public RuntimeConfigRepository(JdbcClient jdbc,TransactionTemplate tx){this.jdbc=jdbc;this.tx=tx;}
    private static void requireHash(String value){if(value==null||!value.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("설정 지문이 잘못되었습니다");}
    public void prepare(Revision r){
        jdbc.sql("""
            INSERT INTO gw.config_revision(revision,content_sha256,document,state,source_project,source_pipeline,source_job,source_commit,
            artifact_sha256,relay_sha256,helm_sha256,budget_sha256,schema_version,worker_protocol,relay_protocol,desired_jobs,desired_admission,queue_wait_seconds,job_lifetime_seconds,resource_limits)
            VALUES(:id,:hash,CAST(:document AS jsonb),'PREPARED',:project,:pipeline,:job,:commit,:artifact,:relay,:helm,:budget,9,2,:protocol,:jobs,:admission,:queueWait,:lifetime,CAST(:limits AS jsonb)) ON CONFLICT(revision) DO NOTHING
            """).param("id",r.id()).param("hash",r.contentHash()).param("document",r.document()).param("project",r.project()).param("pipeline",r.pipeline())
            .param("job",r.job()).param("commit",r.commit()).param("artifact",r.artifactHash()).param("relay",r.relayHash()).param("helm",r.helmHash())
            .param("budget",r.budgetHash()).param("protocol",r.relayProtocol()).param("jobs",r.jobs()).param("admission",r.admission()).param("queueWait",r.queueWaitSeconds()).param("lifetime",r.lifetimeSeconds()).param("limits",com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(r.resourceLimits())).update();
        if(!jdbc.sql("SELECT content_sha256=:hash AND document=CAST(:document AS jsonb) AND desired_jobs=:jobs AND desired_admission=:admission AND queue_wait_seconds=:wait AND job_lifetime_seconds=:ttl AND resource_limits=CAST(:limits AS jsonb) AND relay_sha256=:relay AS same FROM gw.config_revision WHERE revision=:id")
                .param("id",r.id()).param("hash",r.contentHash()).param("document",r.document()).param("jobs",r.jobs()).param("admission",r.admission()).param("wait",r.queueWaitSeconds()).param("ttl",r.lifetimeSeconds()).param("limits",com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(r.resourceLimits())).param("relay",r.relayHash()).query(Boolean.class).single())throw new IllegalStateException("같은 revision의 불변 입력이 다릅니다");
    }
    public Snapshot snapshot(){return read(false);}
    public boolean containsRevision(String revision){return jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.config_revision WHERE revision=:id)").param("id",revision).query(Boolean.class).single();}
    /** 로컬 HTTP 정원의 현재 설정만 읽습니다. 원격 TC 실행 점유를 추정하지 않습니다. */
    public Optional<Map<String,Object>> outboundSettings(String system){return jdbc.sql("SELECT (document->'systemQuery'->:system)::text FROM gw.config_revision WHERE revision=(SELECT revision FROM gw.runtime_active WHERE id=1)").param("system",system).query(String.class).optional().map(value->com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readValue(value,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));}
    public void preparationFailed(String revision){jdbc.sql("UPDATE gw.config_revision SET preparation_reason='CONFIG_PREPARATION_FAILED' WHERE revision=:id").param("id",revision).update();}
    /** 명시 apply만 새 의도를 게시합니다. replica 재기동/관측은 이 메서드를 호출하지 않습니다. */
    public boolean requestGateway(String request,long expectedVersion,String target){
        if(request==null||!request.matches("[A-Za-z0-9_.:-]{1,128}"))throw new IllegalArgumentException("설정 요청 식별자가 잘못되었습니다");
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);
            var replay=jdbc.sql("SELECT target_revision FROM gw.runtime_operation WHERE request_id=:request").param("request",request).query(String.class).optional();
            if(replay.isPresent())return replay.get().equals(target);
            if(a.version()!=expectedVersion)return false;
            if(!jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.config_revision WHERE revision=:id AND document->>'derivationContractVersion'='3' AND state IN ('PREPARED','ACTIVE'))").param("id",target).query(Boolean.class).single())throw new IllegalStateException("Gateway 후보가 유효하지 않습니다");
            if(a.operation()!=null&&"PREPARE_REQUESTED".equals(a.stage()))jdbc.sql("UPDATE gw.runtime_operation SET stage='FAILED',version=version+1,failure_reason='SUPERSEDED' WHERE operation_id=:id").param("id",a.operation()).update();
            else if(a.stage()!=null&&!Set.of("COMPLETED","FAILED").contains(a.stage()))return false;
            String operation=UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO gw.runtime_operation(operation_id,request_id,source_sha256,base_revision,target_revision,stage) SELECT :operation,:request,content_sha256,:base,revision,'PREPARE_REQUESTED' FROM gw.config_revision WHERE revision=:target").param("operation",operation).param("request",request).param("base",a.revision()).param("target",target).update();
            jdbc.sql("UPDATE gw.runtime_active SET operation_id=:operation,version=version+1 WHERE id=1").param("operation",operation).update();return true;
        }));
    }
    /** TC ACK/배포와 독립인 Gateway 전환입니다. 색인 활성도 같은 CAS TX 안에서만 실행합니다. */
    public boolean activateGateway(String request,long expectedVersion,String target,Runnable indexes){
        if(request==null||!request.matches("[A-Za-z0-9_.:-]{1,128}"))throw new IllegalArgumentException("설정 요청 식별자가 잘못되었습니다");
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);
            if(a.operation()==null)return false;
            var operation=operationDetails(a.operation());
            if(!request.equals(operation.get("request_id"))||!target.equals(operation.get("target_revision")))return false;
            if("COMPLETED".equals(a.stage()))return target.equals(a.revision());
            if(a.version()!=expectedVersion||!"PREPARE_REQUESTED".equals(a.stage()))return false;
            var r=jdbc.sql("SELECT content_sha256,document->>'derivationContractVersion' AS contract FROM gw.config_revision WHERE revision=:id AND state IN ('PREPARED','ACTIVE') AND EXISTS(SELECT 1 FROM gw.runtime_execution_bundle WHERE config_revision=:id)").param("id",target).query().listOfRows();
            if(r.size()!=1||!"3".equals(r.getFirst().get("contract")))throw new IllegalStateException("Gateway 준비 묶음이 유효하지 않습니다");
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.legacy_runtime_jobs)").query(Boolean.class).single())return false;
            setActive(target,true,true);indexes.run();
            jdbc.sql("UPDATE gw.config_revision SET preparation_reason=NULL WHERE revision=:id").param("id",target).update();
            jdbc.sql("UPDATE gw.runtime_operation SET stage='COMPLETED',version=version+1,failure_reason=NULL WHERE operation_id=:operation").param("operation",a.operation()).update();return true;
        }));
    }
    public Map<String,Object> operationDetails(String id){return jdbc.sql("SELECT operation_id,request_id,source_sha256,base_revision,limit_revision,target_revision,stage,version,ack_sha256,drain_sha256,limit_ack_sha256,target_ack_sha256,failure_reason,(SELECT preparation_reason FROM gw.config_revision WHERE revision=target_revision) AS preparation_reason FROM gw.runtime_operation WHERE operation_id=:id").param("id",id).query().singleRow();}
    public Map<String,Object> artifactDetails(String revision){return jdbc.sql("SELECT revision,content_sha256,source_project,source_pipeline,source_job,source_commit,artifact_sha256,relay_sha256,helm_sha256,budget_sha256,schema_version,worker_protocol,relay_protocol,desired_jobs,desired_admission FROM gw.config_revision WHERE revision=:id").param("id",revision).query().singleRow();}
    private List<String> referencedRuntimeDocuments(){return jdbc.sql("SELECT document::text FROM gw.config_revision c WHERE EXISTS(SELECT 1 FROM gw.runtime_active a WHERE a.revision=c.revision) OR EXISTS(SELECT 1 FROM gw.runtime_active a JOIN gw.runtime_operation o ON o.operation_id=a.operation_id WHERE o.stage='PREPARE_REQUESTED' AND o.target_revision=c.revision) OR EXISTS(SELECT 1 FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.config_revision=c.revision AND j.status IN ('QUEUED','RUNNING')) OR EXISTS(SELECT 1 FROM gw.inference_call i WHERE i.config_revision=c.revision AND i.held_count=1)").query(String.class).list();}
    public Map<String,List<String>> referencedSystemBackends(){
        var result=new TreeMap<String,TreeSet<String>>();for(String value:referencedRuntimeDocuments()){var systems=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(value).path("systems");systems.properties().forEach(entry->{if(entry.getValue().path("backendUrl").isString())result.computeIfAbsent(entry.getKey(),key->new TreeSet<>()).add(entry.getValue().path("backendUrl").asString());});}var copied=new TreeMap<String,List<String>>();result.forEach((key,value)->copied.put(key,List.copyOf(value)));return Collections.unmodifiableMap(copied);
    }
    public List<String> referencedRuntimeUrls(){
        var documents=referencedRuntimeDocuments();

        var urls=new TreeSet<String>();for(String value:documents){var document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(value);if(document.path("documents").path("s3Endpoint").isString())urls.add(document.path("documents").path("s3Endpoint").asString());if(document.path("llm").path("baseUrl").isString())urls.add(document.path("llm").path("baseUrl").asString());for(String role:List.of("generation","embedding"))for(var endpoint:document.path("inference").path(role).path("endpoints"))if(endpoint.path("baseUrl").isString())urls.add(endpoint.path("baseUrl").asString());}return List.copyOf(urls);
    }
    public Map<String,Object> guardDetails(String request){return jdbc.sql("SELECT request_id,version,active_revision,active_version,operation_version,relay_sha256,image_digest,execution_request,state,ack_sha256 FROM gw.tc_deployment_guard WHERE request_id=:id").param("id",request).query().singleRow();}
    public Map<String,Object> drainSnapshot(){return jdbc.sql("""
        SELECT (SELECT count(*) FROM gw.job WHERE status='QUEUED') AS queued,
        (SELECT count(*) FROM gw.job WHERE status='RUNNING') AS running,
        (SELECT coalesce(sum(held),0) FROM gw.capacity_pool WHERE pool_key='ADMISSION') AS admission_held,
        (SELECT coalesce(sum(held),0) FROM gw.capacity_pool WHERE pool_key='JOB') AS job_held,
        (SELECT count(*) FROM gw.inference_call WHERE held_count=1) AS inference_held,
        (SELECT count(*) FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE j.status IN ('QUEUED','RUNNING')) AS execution_references
        """).query().singleRow();}
    public record ExecutionRevision(String document,String contentHash,String bundle,String bundleHash){}
    public String revisionDocument(String revision){return jdbc.sql("SELECT document::text FROM gw.config_revision WHERE revision=:id AND state IN ('PREPARED','ACTIVE')").param("id",revision).query(String.class).single();}
    public boolean executionReferenced(String revision){return jdbc.sql("""
        SELECT EXISTS(SELECT 1 FROM gw.runtime_active WHERE revision=:id)
        OR EXISTS(SELECT 1 FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.config_revision=:id AND j.status IN ('QUEUED','RUNNING'))
        OR EXISTS(SELECT 1 FROM gw.inference_call WHERE config_revision=:id AND held_count=1)
        """).param("id",revision).query(Boolean.class).single();}
    /** 안전 참조는 inference_call에 남기고 sender/Job 참조가 끝난 무거운 Java 묶음은 회수할 수 있습니다. */
    public boolean executionObjectsReferenced(String revision){return jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.runtime_active WHERE revision=:id) OR EXISTS(SELECT 1 FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.config_revision=:id AND j.status IN ('QUEUED','RUNNING'))").param("id",revision).query(Boolean.class).single();}
    public ExecutionRevision executionRevision(String revision){return jdbc.sql("SELECT r.document::text,r.content_sha256,b.payload::text,b.payload_sha256 FROM gw.config_revision r JOIN gw.runtime_execution_bundle b ON b.config_revision=r.revision WHERE r.revision=:id AND r.state IN ('PREPARED','ACTIVE')").param("id",revision).query((rs,n)->new ExecutionRevision(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4))).single();}
    public void prepareExecutionBundle(String revision,String payload,String hash){
        requireHash(hash);tx.executeWithoutResult(status->{
            jdbc.sql("SELECT revision FROM gw.config_revision WHERE revision=:id FOR UPDATE").param("id",revision).query(String.class).single();
            var existing=jdbc.sql("SELECT payload_sha256,payload=CAST(:payload AS jsonb) AS same FROM gw.runtime_execution_bundle WHERE config_revision=:id").param("payload",payload).param("id",revision).query().listOfRows();
            if(!existing.isEmpty()){if(!hash.equals(existing.getFirst().get("payload_sha256"))||!Boolean.TRUE.equals(existing.getFirst().get("same")))throw new IllegalStateException("같은 revision의 실행 묶음이 다릅니다");return;}
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job_runtime WHERE config_revision=:id)").param("id",revision).query(Boolean.class).single())throw new IllegalStateException("접수된 revision에 실행 묶음을 새로 결속할 수 없습니다");
            jdbc.sql("INSERT INTO gw.runtime_execution_bundle(config_revision,payload,payload_sha256) VALUES(:id,CAST(:payload AS jsonb),:hash)").param("id",revision).param("payload",payload).param("hash",hash).update();
        });
    }
    private Snapshot read(boolean lock){
        return jdbc.sql("""
            SELECT a.revision,a.version,a.operation_id,o.stage,coalesce(o.version,0),a.admission_open,a.limit_epoch,a.normalization_pending,a.guard_request_id
            FROM gw.runtime_active a LEFT JOIN gw.runtime_operation o ON o.operation_id=a.operation_id WHERE a.id=1
            """+(lock?" FOR UPDATE OF a":"")).query((rs,n)->new Snapshot(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getLong(5),rs.getBoolean(6),rs.getLong(7),rs.getBoolean(8),rs.getString(9))).single();
    }
    public boolean begin(String operation,String request,long expectedVersion,String target,String limit){
        if(operation==null||operation.isBlank()||request==null||request.isBlank())throw new IllegalArgumentException("전환 요청 식별자가 비어 있습니다");
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);
            if(a.version()!=expectedVersion||a.guard()!=null||(a.stage()!=null&&!a.stage().equals("COMPLETED")))return false;
            var r=revision(target);if(!r.get("state").equals("PREPARED"))return false;
            if(limit!=null){var l=revision(limit);if(a.revision()==null||!l.get("state").equals("PREPARED"))return false;
                var b=revision(a.revision());if(number(l,"desired_jobs")!=Math.min(number(b,"desired_jobs"),number(r,"desired_jobs"))
                    ||number(l,"desired_admission")!=Math.addExact(number(l,"desired_jobs"),Math.min(queued(b),queued(r)))||!l.get("relay_sha256").equals(b.get("relay_sha256"))
                    ||number(l,"queue_wait_seconds")!=number(b,"queue_wait_seconds")||number(l,"job_lifetime_seconds")!=number(b,"job_lifetime_seconds"))return false;
                var expected=new TreeMap<>(limits(b));expected.replaceAll((key,value)->Math.min(value,limits(r).getOrDefault(key,0L)));if(!limits(l).equals(expected))return false;}
            else if(a.revision()!=null){var b=revision(a.revision());if(number(r,"desired_jobs")<number(b,"desired_jobs")||queued(r)<queued(b)||limits(b).entrySet().stream().anyMatch(e->limits(r).getOrDefault(e.getKey(),0L)<e.getValue()))return false;}
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.runtime_operation WHERE operation_id=:operation OR request_id=:request)").param("operation",operation).param("request",request).query(Boolean.class).single())return false;
            jdbc.sql("""
                INSERT INTO gw.runtime_operation(operation_id,request_id,source_sha256,base_revision,limit_revision,target_revision,stage)
                VALUES(:operation,:request,:hash,:base,:limit,:target,:stage)
                """).param("operation",operation).param("request",request).param("hash",r.get("content_sha256")).param("base",a.revision()).param("limit",limit).param("target",target)
                .param("stage",limit==null?"PREPARE_REQUESTED":"LIMIT_REQUESTED").update();
            jdbc.sql("UPDATE gw.runtime_active SET operation_id=:operation,version=version+1 WHERE id=1").param("operation",operation).update();return true;
        }));
    }
    public boolean activateLimit(String operation,long expectedVersion,Ack ack){
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);if(!matches(a,operation,expectedVersion,"LIMIT_REQUESTED",ack))return false;
            var o=operation(operation);if(!ackMatches(ack,(String)o.get("base_revision")))return false;
            setActive((String)o.get("limit_revision"),false,true);
            jdbc.sql("UPDATE gw.runtime_operation SET stage='LIMIT_ACTIVE_DRAINING',version=version+1,ack_sha256=:ack,limit_ack_sha256=:ack WHERE operation_id=:id").param("ack",ack.evidenceHash()).param("id",operation).update();return true;
        }));
    }
    public boolean advanceDrain(String operation,long expectedVersion,String stage,String evidenceHash){
        requireHash(evidenceHash);
        if(!Set.of("LIMIT_ACTIVE_DRAINING","GATEWAY_DRAINED").contains(stage))throw new IllegalArgumentException("전환 단계가 잘못되었습니다");
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);if(a.guard()!=null||!Objects.equals(a.operation(),operation)||a.operationVersion()!=expectedVersion||!Objects.equals(a.stage(),stage)||a.admissionOpen()||a.normalizationPending())return false;
            lockPools();
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job WHERE status IN ('QUEUED','RUNNING')) OR EXISTS(SELECT 1 FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB') AND held<>0)").query(Boolean.class).single()||blockingCalls(operation))return false;
            jdbc.sql("UPDATE gw.runtime_operation SET stage=:next,version=version+1,drain_sha256=:hash WHERE operation_id=:id")
                .param("next",stage.equals("LIMIT_ACTIVE_DRAINING")?"GATEWAY_DRAINED":"TC_APPLY_PENDING").param("hash",evidenceHash).param("id",operation).update();
            jdbc.sql("UPDATE gw.runtime_active SET version=version+1 WHERE id=1").update();return true;
        }));
    }
    public boolean activateTarget(String operation,long expectedVersion,Ack ack){
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);if(!Set.of("PREPARE_REQUESTED","TC_APPLY_PENDING").contains(Objects.toString(a.stage(),""))||!matches(a,operation,expectedVersion,a.stage(),ack))return false;
            var o=operation(operation);String target=(String)o.get("target_revision");if(!ackMatches(ack,target))return false;
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.legacy_runtime_jobs)").query(Boolean.class).single())return false;
            if(a.stage().equals("TC_APPLY_PENDING")&&(a.normalizationPending()||jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB') AND held<>0)").query(Boolean.class).single()||blockingCalls(operation)))return false;
            setActive(target,true,false);
            jdbc.sql("UPDATE gw.runtime_operation SET stage='COMPLETED',version=version+1,ack_sha256=:ack,target_ack_sha256=:ack WHERE operation_id=:id").param("ack",ack.evidenceHash()).param("id",operation).update();return true;
        }));
    }
    private boolean matches(Snapshot a,String id,long version,String stage,Ack ack){
        return a.guard()==null&&Objects.equals(a.operation(),id)&&a.operationVersion()==version&&Objects.equals(a.stage(),stage)
            &&version==ack.operationVersion()&&Objects.equals(operation(id).get("request_id"),ack.request());
    }
    private boolean ackMatches(Ack ack,String revision){return Objects.equals(ack.revision(),revision)&&Objects.equals(revision(revision).get("relay_sha256"),ack.relayHash());}
    private void setActive(String id,boolean open,boolean normalize){
        var r=revision(id);if(!Set.of("PREPARED","ACTIVE").contains(r.get("state")))throw new IllegalStateException("준비한 설정이 아닙니다");
        lockPools();
        jdbc.sql("UPDATE gw.capacity_pool SET desired=0,revision=:id,updated_at=clock_timestamp() WHERE pool_key NOT IN ('ADMISSION','JOB')").param("id",id).update();
        jdbc.sql("""
            INSERT INTO gw.capacity_pool(pool_key,desired,revision)
            SELECT key,value::bigint,:id FROM jsonb_each_text(CAST(:limits AS jsonb)) ORDER BY key
            ON CONFLICT(pool_key) DO UPDATE SET desired=excluded.desired,revision=excluded.revision,updated_at=clock_timestamp()
            """).param("id",id).param("limits",r.get("resource_limits")).update();
        jdbc.sql("UPDATE gw.capacity_pool SET desired=CASE pool_key WHEN 'ADMISSION' THEN :admission ELSE :jobs END,revision=:id,updated_at=clock_timestamp() WHERE pool_key IN ('ADMISSION','JOB')")
            .param("admission",r.get("desired_admission")).param("jobs",r.get("desired_jobs")).param("id",id).update();
        jdbc.sql("UPDATE gw.config_revision SET state='ACTIVE' WHERE revision=:id").param("id",id).update();
        jdbc.sql("UPDATE gw.runtime_active SET revision=:id,version=version+1,admission_open=:open,limit_epoch=limit_epoch+CASE WHEN :normalize OR revision IS NULL THEN 1 ELSE 0 END,normalization_pending=:normalize WHERE id=1")
            .param("id",id).param("open",open).param("normalize",normalize).update();
    }
    public boolean acquireGuard(String request,long activeVersion,long operationVersion,String revision,String relayHash,String image,String executionRequest){
        requireHash(relayHash);if(!image.matches("sha256:[0-9a-f]{64}")||request.isBlank()||executionRequest.isBlank())throw new IllegalArgumentException("배포 요청이 잘못되었습니다");
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);if(a.version()!=activeVersion||a.operationVersion()!=operationVersion||a.guard()!=null||!Objects.equals(a.revision(),revision)||!"COMPLETED".equals(a.stage())||!a.admissionOpen()||!revision(revision).get("relay_sha256").equals(relayHash))return false;
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.tc_deployment_guard WHERE request_id=:id)").param("id",request).query(Boolean.class).single())return false;
            jdbc.sql("""
                INSERT INTO gw.tc_deployment_guard(request_id,version,active_revision,active_version,operation_version,relay_sha256,image_digest,execution_request,state)
                VALUES(:id,:version,:revision,:activeVersion,:operationVersion,:relay,:image,:execution,'APPLYING')
                """).param("id",request).param("version",activeVersion+1).param("activeVersion",activeVersion).param("revision",revision).param("operationVersion",operationVersion).param("relay",relayHash).param("image",image).param("execution",executionRequest).update();
            jdbc.sql("UPDATE gw.runtime_active SET guard_request_id=:id,version=version+1 WHERE id=1").param("id",request).update();return true;
        }));
    }
    public boolean completeGuard(String request,long guardVersion,String executionRequest,String image,Ack ack,boolean senderQuiescent){
        if(!senderQuiescent)return false;
        return Boolean.TRUE.equals(tx.execute(status->{
            var a=read(true);if(!Objects.equals(a.guard(),request)||a.version()!=guardVersion)return false;
            var g=jdbc.sql("SELECT version,execution_request,image_digest FROM gw.tc_deployment_guard WHERE request_id=:id").param("id",request).query().singleRow();
            if(number(g,"version")!=guardVersion||!Objects.equals(g.get("execution_request"),executionRequest)||!Objects.equals(g.get("image_digest"),image)||!Objects.equals(ack.request(),request)||ack.operationVersion()!=a.operationVersion()||!ackMatches(ack,a.revision()))return false;
            jdbc.sql("UPDATE gw.tc_deployment_guard SET state='COMPLETED',ack_sha256=:ack WHERE request_id=:id AND state='APPLYING'").param("ack",ack.evidenceHash()).param("id",request).update();
            jdbc.sql("UPDATE gw.runtime_active SET guard_request_id=NULL,version=version+1 WHERE id=1").update();return true;
        }));
    }
    private Map<String,Object> revision(String id){return jdbc.sql("SELECT revision,state,content_sha256,relay_sha256,desired_jobs,desired_admission,queue_wait_seconds,job_lifetime_seconds,resource_limits::text AS resource_limits FROM gw.config_revision WHERE revision=:id").param("id",id).query().singleRow();}
    private Map<String,Long> limits(Map<String,Object> row){return com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readValue((String)row.get("resource_limits"),new tools.jackson.core.type.TypeReference<Map<String,Long>>(){});}
    private boolean blockingCalls(String operation){
        return jdbc.sql("""
            SELECT EXISTS(SELECT 1 FROM gw.inference_call c JOIN gw.runtime_operation o ON o.operation_id=:operation
            JOIN gw.config_revision t ON t.revision=o.target_revision LEFT JOIN gw.config_revision b ON b.revision=o.base_revision
            WHERE c.held_count=1 AND (
            coalesce((t.resource_limits->>('ENDPOINT:'||c.endpoint_key))::bigint,-1)<coalesce((b.resource_limits->>('ENDPOINT:'||c.endpoint_key))::bigint,0)
            OR coalesce((t.resource_limits->>('GROUP:'||c.physical_group))::bigint,-1)<coalesce((b.resource_limits->>('GROUP:'||c.physical_group))::bigint,0)))
            """).param("operation",operation).query(Boolean.class).single();
    }
    private Map<String,Object> operation(String id){return jdbc.sql("SELECT request_id,base_revision,limit_revision,target_revision FROM gw.runtime_operation WHERE operation_id=:id").param("id",id).query().singleRow();}
    private static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    private static long queued(Map<String,Object> row){return number(row,"desired_admission")-number(row,"desired_jobs");}
    private void lockPools(){jdbc.sql("SELECT pool_key FROM gw.capacity_pool ORDER BY pool_key FOR UPDATE").query(String.class).list();}
}
