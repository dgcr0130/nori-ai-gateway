package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.persistence.queue.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class ParallelAdmissionIT extends P09QueueSupport {
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 0;}
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,P02JdbcProbe.class};}
    private static final String HASH="a".repeat(64),RELAY="c".repeat(64);
    private RuntimeConfigRepository config(){return context.getBean(RuntimeConfigRepository.class);}
    private void expand(String id,long n,long q,long wait,long lifetime){
        RuntimeTestSnapshots.prepare(context,id,n,q,wait,lifetime);
        assertThat(config().begin(id,"request-"+id,config().snapshot().version(),id,null)).isTrue();
        assertThat(config().activateTarget(id,0,new RuntimeConfigRepository.Ack("request-"+id,0,id,RELAY,HASH))).isTrue();
    }
    private long held(String pool){return jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key=:pool").param("pool",pool).query(Long.class).single();}
    @Test void emptyFiveZeroQueueAcceptsFiveConcurrentRequestsAndOverflowLeavesNoRows()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var barrier=new CyclicBarrier(5);long started=System.nanoTime();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var futures=new ArrayList<Future<JobAdmissionService.Accepted>>();
            for(int i=0;i<5;i++){String actor="actor"+i;futures.add(executor.submit(()->{barrier.await();var response=postQuery(actor,"key","질문");assertThat(response.statusCode()).isEqualTo(202);var body=json.readTree(response.body());return new JobAdmissionService.Accepted(body.path("jobId").asString(),body.path("conversationId").asString(),body.path("messageId").asString(),body.path("queuePosition").asInt());}));}
            var accepted=new ArrayList<JobAdmissionService.Accepted>();for(var f:futures)accepted.add(f.get(15,TimeUnit.SECONDS));
            assertThat(accepted.stream().map(JobAdmissionService.Accepted::jobId).distinct()).hasSize(5);assertThat(accepted.stream().map(JobAdmissionService.Accepted::queuePosition)).containsExactlyInAnyOrder(1,2,3,4,5);
        }
        assertThat(held("ADMISSION")).isEqualTo(5);assertThat(held("JOB")).isEqualTo(5);assertThat(count("job")).isEqualTo(5);assertThat(count("message")).isEqualTo(5);
        assertThatThrownBy(()->accept("overflow","overflow","질문",null,dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->{assertThat(e.status()).isEqualTo(503);assertThat(e.retryAfter()).isEqualTo(60);});
        assertThat(count("conversation")).isEqualTo(5);assertThat(jdbc().sql("SELECT count(*) FROM gw.job_runtime WHERE reservation_kind='RUN_RESERVED' AND owner_instance IS NULL AND lease_until IS NULL").query(Integer.class).single()).isEqualTo(5);
        assertThat(jdbc().sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND state='idle in transaction'").query(Integer.class).single()).isZero();
        System.out.println("P02_ADMISSION fiveConcurrentMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)+" heldAdmission="+held("ADMISSION")+" heldJob="+held("JOB"));
        System.out.println("P02_JDBC "+context.getBean(P02JdbcProbe.Measurements.class).report());
    }
    @Test void zeroQueueRejectsBlockedConversationAndCrossActorRemainsHidden()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var first=accept("actor","first","질문",null,dlg());
        assertThatThrownBy(()->accept("actor","second","후속 질문",first.conversationId(),dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->assertThat(e.error()).isEqualTo("QUEUE_FULL"));
        assertThatThrownBy(()->accept("other","hidden","질문",first.conversationId(),dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->{assertThat(e.status()).isEqualTo(404);assertThat(e.error()).isNull();});
        var get=java.net.http.HttpRequest.newBuilder(uri("/v1/analyses/"+first.jobId())).header("Authorization","Bearer "+serviceToken).header("X-Actor-Assertion",signer.sign(claims("other",null),clock().instant())).GET().build();
        var hidden=java.net.http.HttpClient.newHttpClient().send(get,java.net.http.HttpResponse.BodyHandlers.ofString());assertThat(hidden.statusCode()).isEqualTo(404);assertThat(hidden.body()).isEmpty();
        assertThat(count("job")).isOne();assertThat(count("message")).isOne();assertThat(held("ADMISSION")).isOne();assertThat(held("JOB")).isOne();
    }
    @Test void replayRacePreservesOriginalInputDelegationDeadlinesAndWorksBehindClosedGate()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var barrier=new CyclicBarrier(2);var results=new ArrayList<JobAdmissionService.Accepted>();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var one=executor.submit(()->{barrier.await();return accept("actor","same","질문",null,dlg());});var two=executor.submit(()->{barrier.await();return accept("actor","same","질문",null,dlg());});results.add(one.get());results.add(two.get());
        }
        assertThat(results.get(0).jobId()).isEqualTo(results.get(1).jobId());var before=jdbc().sql("SELECT j.created_at,j.delegation_id,r.config_revision,r.queue_deadline,r.job_deadline FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id").query().singleRow();
        jdbc().sql("UPDATE gw.runtime_active SET admission_open=false WHERE id=1").update();clock().advance(30);
        assertThat(accept("actor","same","질문",null,dlg()).jobId()).isEqualTo(results.getFirst().jobId());
        assertThat(jdbc().sql("SELECT j.created_at,j.delegation_id,r.config_revision,r.queue_deadline,r.job_deadline FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id").query().singleRow()).isEqualTo(before);
        assertThatThrownBy(()->accept("actor","same","다른 질문",null,dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->assertThat(e.status()).isEqualTo(409));
        assertThat(count("job")).isOne();assertThat(held("ADMISSION")).isOne();
    }
    @Test void absentNullAndValuesRemainDistinctAndNPlusQueueBoundaryIsAtomic()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");expand("larger",5,2,60,180);
        var fields=new HashMap<String,Object>();fields.put("analysisOptions",null);
        var request=new JobAdmissionService.AdmissionRequest("/v1/query",null,"질문",fields,"input",registeredDlg("actor"));
        var accepted=inRequestSpan(()->context.getBean(JobAdmissionService.class).accept(scope("actor"),request));
        assertThat(jdbc().sql("SELECT request_input::text FROM gw.job WHERE id=:id").param("id",accepted.jobId()).query(String.class).single()).contains("\"analysisOptions\": null");
        assertThatThrownBy(()->accept("actor","input","질문",null,dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->assertThat(e.status()).isEqualTo(409));
        var follow=accept("actor","follow","후속",accepted.conversationId(),dlg());assertThat(jdbc().sql("SELECT reservation_kind FROM gw.job_runtime WHERE job_id=:id").param("id",follow.jobId()).query(String.class).single()).isEqualTo("WAIT_RESERVED");
        for(int i=0;i<5;i++)accept("other"+i,"key","질문",null,dlg());
        assertThat(held("ADMISSION")).isEqualTo(7);assertThat(held("JOB")).isEqualTo(5);assertThatThrownBy(()->accept("extra","key","질문",null,dlg())).isInstanceOf(JobAdmissionService.Rejected.class);assertThat(count("job")).isEqualTo(7);
    }
    @Test void missingActiveRevisionRejectsAtomicallyAndQueuedCancelReturnsReservationsExactlyOnce()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var accepted=accept("actor","cancel","질문",null,dlg());
        assertThat(context.getBean(JobCancellationService.class).cancel(scope("actor"),accepted.jobId())).isTrue();assertThat(held("ADMISSION")).isZero();assertThat(held("JOB")).isZero();
        assertThat(context.getBean(JobCancellationService.class).cancel(scope("actor"),accepted.jobId())).isFalse();assertThat(held("ADMISSION")).isZero();
        jdbc().sql("UPDATE gw.runtime_active SET revision=NULL,admission_open=false WHERE id=1").update();
        assertThatThrownBy(()->accept("actor","missing","질문",null,dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->assertThat(e.status()).isEqualTo(503));assertThat(count("job")).isOne();assertThat(count("message")).isOne();
        var rejected=postQuery("actor","missing-http","질문");assertThat(rejected.statusCode()).isEqualTo(503);assertThat(rejected.headers().firstValue("Retry-After")).contains("60");assertThat(count("job")).isOne();assertThat(count("message")).isOne();
    }
    @Test void revisionDeadlinesDriveSweeperAndTerminalInsteadOfSingletonCapacity()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");
        var old=accept("actor","old","질문",null,dlg());expand("longer",5,0,600,600);var newer=accept("other","new","질문",null,dlg());
        var tx=context.getBean(TransactionTemplate.class);var queue=context.getBean(QueueJobRepository.class);
        assertThat(tx.<Boolean>execute(s->queue.start(old.jobId(),NOW))).isTrue();assertThat(tx.<Boolean>execute(s->queue.start(newer.jobId(),NOW))).isTrue();clock().advance(181);
        var terminal=context.getBean(JobTerminalCommitter.class);var normal=com.nori.ai.gateway.core.job.TerminalSpec.outcome(com.nori.ai.gateway.core.result.JobStatus.SUCCEEDED,com.nori.ai.gateway.core.result.ResultStatus.SUCCESS,null,Map.of());
        assertThat(terminal.commit(old.jobId(),normal)).isTrue();assertThat(terminal.commit(newer.jobId(),normal)).isTrue();assertThat(state(old.jobId())).isEqualTo("TIMED_OUT");assertThat(state(newer.jobId())).isEqualTo("SUCCEEDED");
        expand("shorter",5,0,10,30);var shortJob=accept("third","short","질문",null,dlg());clock().advance(11);pauses().release(PausePointRegistry.Point.SWEEPER_HOLD,"*");context.getBean(JobTimeoutSweeper.class).sweepNow();assertThat(state(shortJob.jobId())).isEqualTo("FAILED");assertThat(held("ADMISSION")).isZero();
    }
    @Test void actualGeneratedMixedLimitAndTargetPersistWithMatchingAdmissionBudget()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        var base=generated(100,0);var target=generated(10,100);var limit=com.nori.ai.gateway.app.config.RuntimeConfigGenerator.limit(base,target);
        store(base);assertThat(config().begin("generated-base","generated-base-request",config().snapshot().version(),base.revision(),null)).isTrue();
        assertThat(config().activateTarget("generated-base",0,new RuntimeConfigRepository.Ack("generated-base-request",0,base.revision(),base.relayPayloadSha256(),HASH))).isTrue();
        store(target);store(limit);assertThat(config().begin("generated-shrink","generated-shrink-request",config().snapshot().version(),target.revision(),limit.revision())).isTrue();
        assertThat(config().activateLimit("generated-shrink",0,new RuntimeConfigRepository.Ack("generated-shrink-request",0,base.revision(),base.relayPayloadSha256(),HASH))).isTrue();
        assertThat(jdbc().sql("SELECT desired FROM gw.capacity_pool WHERE pool_key='ADMISSION'").query(Long.class).single()).isEqualTo(10);
        var directory=securityDirectory.resolve("generated-limit");com.nori.ai.gateway.app.config.RuntimeConfigGenerator.write(limit,directory);com.nori.ai.gateway.app.config.RuntimeConfigDocument.readCandidate(directory.resolve("gateway.yaml"));
        context.getBean(TransactionTemplate.class).executeWithoutResult(s->context.getBean(RuntimeReservationRepository.class).normalizeUnused(1));
        assertThat(config().advanceDrain("generated-shrink",1,"LIMIT_ACTIVE_DRAINING",HASH)).isTrue();assertThat(config().advanceDrain("generated-shrink",2,"GATEWAY_DRAINED",HASH)).isTrue();
        assertThat(config().activateTarget("generated-shrink",3,new RuntimeConfigRepository.Ack("generated-shrink-request",3,target.revision(),target.relayPayloadSha256(),HASH))).isTrue();
        assertThat(jdbc().sql("SELECT desired FROM gw.capacity_pool WHERE pool_key='ADMISSION'").query(Long.class).single()).isEqualTo(110);
    }
    @Test void workflowRunsOutsideClaimTransactionAndConnectionsReturnAfterCompletion()throws Exception{
        var job=admit("actor","outside-tx",Set.of());await(()->state(job.jobId()).equals("SUCCEEDED"));
        var measurements=context.getBean(P02JdbcProbe.Measurements.class);await(()->measurements.inUse.get()<=1);
        assertThat(measurements.workflows.get()).isPositive();assertThat(measurements.workflowsInTx.get()).isZero();assertThat(held("ADMISSION")).isZero();assertThat(held("JOB")).isZero();
        assertThat(measurements.txNanos.get()).isPositive();assertThat(measurements.lockSqlNanos.get()).isPositive();System.out.println("P02_JDBC "+measurements.report());
    }
    @Test void actualStartupGuardRejectsUnconvertedLegacyJobsBeforeRecoveryWrites()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");context.close();context=null;
        var parent=org.springframework.jdbc.core.simple.JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(database.jdbcUrl(),database.user(),database.passwordFor(database.user())));
        parent.sql("INSERT INTO gw.conversation(id,owner_system,owner_actor_ref,created_at,updated_at,status) VALUES('legacy-conversation','TC','actor',:now,:now,'ACTIVE')").param("now",java.sql.Timestamp.from(NOW)).update();
        for(String status:List.of("QUEUED","RUNNING")){
            parent.sql("INSERT INTO gw.message(id,conversation_id,owner_system,role,created_at,content_masked,resource_refs,tool_execution_refs) VALUES(:id,'legacy-conversation','TC','user',:now,'기존 질문','[]','[]')").param("id","legacy-message-"+status).param("now",java.sql.Timestamp.from(NOW)).update();
            parent.sql("""
                INSERT INTO gw.job(id,conversation_id,owner_system,actor_ref,status,created_at,request_digest,expected_path,request_perm,request_pdg,request_message_id,request_input)
                VALUES(:id,'legacy-conversation','TC','actor',:status,:now,'legacy','/v1/query','{}',:pdg,:message,'{}')
                """).param("id","legacy-"+status).param("status",status).param("now",java.sql.Timestamp.from(NOW)).param("pdg",HASH).param("message","legacy-message-"+status).update();
        }
        parent.sql("INSERT INTO gw.cache_entry(key_digest,owner_system,actor_ref,pdg,conversation_id,capability_id,value,source_deps,expires_at) VALUES('legacy-cache','TC','actor',:pdg,'legacy-conversation','fixture','{}','{}',:expiry)").param("pdg",HASH).param("expiry",java.sql.Timestamp.from(NOW.plusSeconds(1000))).update();
        var before=parent.sql("SELECT id,status,created_at,terminal_at FROM gw.job ORDER BY id").query().listOfRows();
        assertThatThrownBy(()->startApplication(extraSources())).hasStackTraceContaining("기존 대기 전환과 실행 drain이 완료되지 않았습니다");
        assertThat(parent.sql("SELECT id,status,created_at,terminal_at FROM gw.job ORDER BY id").query().listOfRows()).isEqualTo(before);
        assertThat(parent.sql("SELECT count(*) FROM gw.cache_entry").query(Integer.class).single()).isOne();
        assertThat(parent.sql("SELECT count(*) FROM gw.job_event").query(Integer.class).single()).isZero();assertThat(parent.sql("SELECT count(*) FROM gw.result").query(Integer.class).single()).isZero();
    }
    @SuppressWarnings("unchecked") private void store(com.nori.ai.gateway.app.config.RuntimeConfigGenerator.Generated generated){
        var ai=(Map<String,Object>)generated.gateway().get("ai");var gateway=(Map<String,Object>)ai.get("gateway");var capacity=(Map<String,Object>)gateway.get("capacity");
        long n=((Number)capacity.get("maxRunningJobs")).longValue(),q=((Number)capacity.get("maxQueuedJobs")).longValue();
        config().prepare(new RuntimeConfigRepository.Revision(generated.revision(),generated.normalizedSha256(),json.writeValueAsString(generated.gateway()),"generated-fixture","pipeline","job","commit",HASH,generated.relayPayloadSha256(),HASH,HASH,"fixture-v2",n,n+q,60,180));
    }
    private com.nori.ai.gateway.app.config.RuntimeConfigGenerator.Generated generated(int n,int q)throws Exception{
        String evidence="{\"schemaVersion\":1,\"peakConcurrentPods\":8,\"namespace\":\"tc\",\"deployment\":\"tc-ui-backend\",\"scopeSha256\":\""+HASH+"\",\"assurance\":\"ENFORCED_WITH_OLD_EXECUTOR_FENCING\"}";
        java.nio.file.Files.writeString(securityDirectory.resolve("peak.json"),evidence);
        String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(evidence.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String yaml="""
            ai:
              gateway:
                capacity: {maxRunningJobs: %d, maxQueuedJobs: %d, queueWaitLimit: 60s, jobLifetimeLimit: 180s}
                deployment: {replicas: 1}
                tcDeployment:
                  replicas: 2
                  autoscaling: {enabled: true, minReplicas: 2, maxReplicas: 6, targetCPUUtilizationPercentage: 70}
                  rollout: {maxSurge: 1, maxUnavailable: 0}
                  peakConcurrentPods: 8
                  peakBoundEvidence: {file: peak.json, sha256: %s}
                tcDatabase: {connectionBudget: 160, existingWorkloadReservePerPod: 10, maxConnectionsPerTool: 1, minimumIdle: 2}
                tcTool: {maxConcurrentTotal: 80, maxQueuedTotal: 1000, queueWaitLimit: 60s}
                relay: {reconnectMarginPerPod: 5, bufferBytesPerConnection: 1024, memoryBudgetBytesPerPod: 1048576, containerMemoryBytesPerPod: 1073741824, existingWorkloadReserveBytesPerPod: 268435456}
                gatewayDatabase: {connectionBudget: 20, peakConcurrentInstances: 2, maximumPoolSize: 10, minimumIdle: 2}
            """.formatted(n,q,digest);
        var stored=json.readValue(json.writeValueAsString(new org.yaml.snakeyaml.Yaml().load(yaml)),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        var gateway=(Map<String,Object>)((Map<String,Object>)stored.get("ai")).get("gateway");gateway.put("derivationContractVersion",1);
        String hash=com.nori.ai.gateway.core.result.AnswerSnapshot.sha(com.nori.ai.gateway.core.registry.SchemaContracts.canonicalize(json.writeValueAsString(gateway)));
        gateway.put("runtime",Map.of("configRevision",hash,"normalizedSha256",hash,"activationRequiresFreshRuntimeVerification",true));
        var path=securityDirectory.resolve("stored-legacy-"+n+"-"+q+".yaml");java.nio.file.Files.writeString(path,new org.yaml.snakeyaml.Yaml().dump(stored));
        return com.nori.ai.gateway.app.config.RuntimeConfigGenerator.generate(com.nori.ai.gateway.app.config.RuntimeConfigDocument.readCandidate(path));
    }
}
