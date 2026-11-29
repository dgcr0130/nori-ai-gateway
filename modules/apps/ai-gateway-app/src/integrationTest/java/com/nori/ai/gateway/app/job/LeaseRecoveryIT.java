package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.security.ScopeAssembler;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.repository.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class LeaseRecoveryIT extends P09QueueSupport {
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    private List<JobScopeRecord> claim(String owner,int batch){return context.getBean(TransactionTemplate.class).execute(tx->context.getBean(QueueJobRepository.class).claimBatch(owner,Duration.ofSeconds(30),clock().instant(),batch));}
    private TerminalSpec success(){return TerminalSpec.outcome(JobStatus.SUCCEEDED,ResultStatus.SUCCESS,null,Map.of());}
    @Test void onlyExpiredOwnerTerminatesAndLateResultEventsCacheAndAuditAreRejected()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");admit("lost","key",Set.of());admit("live","key",Set.of());
        var lost=claim("lost-instance",1).getFirst();var live=claim("live-instance",1).getFirst();var waiting=admit("waiting","key",Set.of());
        jdbc().sql("UPDATE gw.job_runtime SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id").param("id",lost.jobId()).update();
        assertThat(context.getBean(WorkerLeaseManager.class).recoverExpired()).isOne();assertThat(state(lost.jobId())).isEqualTo("FAILED");assertThat(state(live.jobId())).isEqualTo("RUNNING");assertThat(state(waiting.jobId())).isEqualTo("QUEUED");
        assertThat(context.getBean(JobTerminalCommitter.class).commit(lost.execution(),success())).isFalse();
        var scope=context.getBean(ScopeAssembler.class).forWorker(lost);
        assertThatThrownBy(()->context.getBean(JobEventRepository.class).insert(scope,lost.jobId(),"job.progress","{}",false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->context.getBean(CacheRepository.class).put(scope,lost.conversationId(),"late",scope.pdg(),new CacheRepository.Entry("fixture","{}","{}",clock().instant().plusSeconds(60)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->context.getBean(MessageRepository.class).updateResolvedTimeWindow(scope,lost.jobId(),context.getBean(JobRepository.class).findRequestInput(scope,lost.jobId()).orElseThrow().messageId(),Map.of("from","2026-11-05T00:00:00Z","to","2026-11-05T01:00:00Z"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->context.getBean(com.nori.ai.gateway.app.observability.AuditRecorder.class).writeForJob(com.nori.ai.gateway.core.audit.AuditEvent.jobClassified(scope,lost.conversationId(),lost.jobId(),com.nori.ai.gateway.core.registry.TaskType.GENERAL_QUERY))).isInstanceOf(IllegalStateException.class);
        assertThat(context.getBean(WorkerLeaseManager.class).recoverExpired()).isZero();assertThat(count("result")).isOne();
    }
    @Test void cancellationAndTimeoutCanFinishWithoutWaitingForRemoteThreadAndOldOwnerCannotWrite()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var accepted=admit("actor","cancel",Set.of());var running=claim("manual",1).getFirst();
        assertThat(context.getBean(JobTerminalCommitter.class).commit(running.jobId(),success())).isFalse();
        assertThat(context.getBean(JobCancellationService.class).cancel(scope("actor"),accepted.jobId())).isTrue();assertThat(state(accepted.jobId())).isEqualTo("CANCELLED");assertThat(context.getBean(JobTerminalCommitter.class).commit(running.execution(),success())).isFalse();
        var timeout=admit("timeout","key",Set.of());var expiring=claim("manual",1).getFirst();clock().advance(181);context.getBean(JobTimeoutSweeper.class).sweepNow();assertThat(state(timeout.jobId())).isEqualTo("TIMED_OUT");assertThat(context.getBean(JobTerminalCommitter.class).commit(expiring.execution(),success())).isFalse();
        assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='ADMISSION'").query(Long.class).single()).isZero();
    }
    @Test void renewDoesNotResurrectExpiredLeaseAndCompetingRecoveryHasOneWinner()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");admit("actor","key",Set.of());var job=claim("manual",1).getFirst();var leases=context.getBean(WorkerLeaseRepository.class);
        assertThat(leases.renew("other",List.of(job.execution()),Duration.ofSeconds(30))).isEmpty();
        assertThat(leases.renew("manual",List.of(job.execution()),Duration.ofSeconds(30))).containsExactly(job.jobId());
        var stale=new JobExecution(job.jobId(),"manual",job.execution().attempt()+1,job.execution().configRevision(),job.execution().jobSeq());assertThat(leases.renew("manual",List.of(stale),Duration.ofSeconds(30))).isEmpty();
        jdbc().sql("UPDATE gw.job_runtime SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id").param("id",job.jobId()).update();assertThat(leases.renew("manual",List.of(job.execution()),Duration.ofSeconds(30))).isEmpty();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){var one=executor.submit(()->context.getBean(WorkerLeaseManager.class).recoverExpired());var two=executor.submit(()->context.getBean(WorkerLeaseManager.class).recoverExpired());assertThat(one.get()+two.get()).isOne();}
        assertThat(count("result")).isOne();
    }
    @Test void storedPromptBundleSurvivesNewRegistryAndRejectsDifferentPayloadForSameRevision()throws Exception{
        var repository=context.getBean(RuntimeConfigRepository.class);String revision=repository.snapshot().revision();var stored=repository.executionRevision(revision);
        var resources=json.readValue(stored.bundle(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});assertThat(resources).containsKeys("classify","compose","grounded","resolvedGateway");
        assertThatThrownBy(()->repository.prepareExecutionBundle(revision,"{}","f".repeat(64))).isInstanceOf(IllegalStateException.class);
        var registry=new RuntimeConfigRegistry(repository,context.getBean(com.nori.ai.gateway.app.config.RuntimeWorkflowFactory.class));
        try(var handle=registry.acquire(new JobExecution("fixture","new-build",1,revision,1))){assertThat(handle.bundle().systems().systems()).containsKey("TC");}
        assertThat(registry.referencedRevisions()).isOne();registry.close();
    }
    @Test void startupRecoveryPreservesLiveOwnerWaitingAndValidCache()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");admit("lost","key",Set.of());admit("live","key",Set.of());
        var lost=claim("lost",1).getFirst();var live=claim("live",1).getFirst();var wait=admit("waiting","key",Set.of());
        assertThat(context.getBean(CacheRepository.class).put(scope("live"),live.conversationId(),"cache","a".repeat(64),new CacheRepository.Entry("fixture","{}","{}",clock().instant().plusSeconds(60)))).isTrue();
        jdbc().sql("UPDATE gw.job_runtime SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id").param("id",lost.jobId()).update();
        context.getBean(com.nori.ai.gateway.app.job.recovery.StartupRecoveryRunner.class).run();
        assertThat(state(lost.jobId())).isEqualTo("FAILED");assertThat(state(live.jobId())).isEqualTo("RUNNING");assertThat(state(wait.jobId())).isEqualTo("QUEUED");assertThat(count("cache_entry")).isOne();assertThat(observations().workflows).isEmpty();
    }
    @Test void actualCompletionCancellationAndTimeoutRaceHasOneTerminal()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var accepted=admit("actor","race",Set.of());var job=claim("manual",1).getFirst();clock().advance(181);
        var barrier=new CyclicBarrier(3);var terminal=context.getBean(JobTerminalCommitter.class);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var normal=executor.submit(()->{barrier.await();return terminal.commit(job.execution(),success());});
            var cancel=executor.submit(()->{barrier.await();return context.getBean(JobCancellationService.class).cancel(scope("actor"),accepted.jobId());});
            var timeout=executor.submit(()->{barrier.await();return terminal.commit(job.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.JOB_TIMEOUT));});normal.get();cancel.get();timeout.get();
        }
        assertThat(state(job.jobId())).isIn("CANCELLED","TIMED_OUT");assertThat(count("result")).isEqualTo(state(job.jobId()).equals("CANCELLED")?0:1);assertThat(jdbc().sql("SELECT count(*) FROM gw.audit_event WHERE event_type='JOB_TERMINAL'").query(Integer.class).single()).isOne();
    }
    @Test void expiredOwnerCompletionAndRecoveryCompeteWithoutLateSuccess()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");admit("actor","race",Set.of());var job=claim("manual",1).getFirst();jdbc().sql("UPDATE gw.job_runtime SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id").param("id",job.jobId()).update();
        var barrier=new CyclicBarrier(2);try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var complete=executor.submit(()->{barrier.await();return context.getBean(JobTerminalCommitter.class).commit(job.execution(),success());});var recover=executor.submit(()->{barrier.await();return context.getBean(WorkerLeaseManager.class).recoverExpired();});
            assertThat(complete.get()).isFalse();assertThat(recover.get()).isOne();
        }assertThat(state(job.jobId())).isEqualTo("FAILED");assertThat(count("result")).isOne();
    }
    @Test void renewalFailureSignalsTokenAndPreventsNextExternalStage()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");admit("actor","renew",Set.of());
        var repository=org.mockito.Mockito.spy(context.getBean(WorkerLeaseRepository.class));var slots=new SlotLedger();var manager=new WorkerLeaseManager(repository,context.getBean(JobTerminalCommitter.class),slots,clock(),context.getBean(RuntimeConfigRegistry.class));
        var job=claim(manager.instanceId(),1).getFirst();var token=slots.claim(job.jobId());token.deadline(job.jobDeadline(),clock());manager.bind(job.execution(),token);
        org.mockito.Mockito.doThrow(new IllegalStateException("격리 갱신 실패")).when(repository).renew(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyCollection(),org.mockito.ArgumentMatchers.any());
        assertThatThrownBy(manager::renewNow).isInstanceOf(IllegalStateException.class);assertThat(token.reason()).contains(CancellationToken.Reason.OWNER_LOST);
        var calls=new java.util.concurrent.atomic.AtomicInteger();assertThatThrownBy(()->{new com.nori.ai.gateway.core.expiry.ExpiryCheckpoint().assertLive(token);calls.incrementAndGet();}).isInstanceOf(IllegalStateException.class);assertThat(calls).hasValue(0);manager.close();slots.release(job.jobId());
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){executor.submit(()->context.getBean(JobWorker.class).run(job,token)).get();}
        assertThat(state(job.jobId())).isEqualTo("FAILED");assertThat(jdbc().sql("SELECT error_code FROM gw.result WHERE job_id=:id").param("id",job.jobId()).query(String.class).single()).isEqualTo("WORKER_INTERRUPTED");assertThat(observations().workflows).isEmpty();assertThat(calls().requests).isEmpty();
    }
    @Test void registryRetainsWaitingAndUnknownInferenceReferencesAcrossActiveSwitch()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var accepted=admit("actor","waiting",Set.of());var repository=context.getBean(RuntimeConfigRepository.class);String old=repository.snapshot().revision();
        var made=new java.util.concurrent.atomic.AtomicInteger();var closed=new java.util.concurrent.atomic.AtomicInteger();
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String revision,Map<String,Object> gateway,Map<String,Object> resources){made.incrementAndGet();var bundle=org.mockito.Mockito.mock(RuntimeConfigRegistry.Bundle.class);org.mockito.Mockito.doAnswer(call->{closed.incrementAndGet();return null;}).when(bundle).close();return bundle;}};
        try(var registry=new RuntimeConfigRegistry(repository,factory)){
            for(int i=0;i<5;i++)try(var handle=registry.acquire(new JobExecution(accepted.jobId(),"fixture",1,old,1))){assertThat(handle.bundle()).isNotNull();}
            assertThat(made).hasValue(1);assertThat(closed).hasValue(0);RuntimeTestSnapshots.activate(context,5,20);registry.evictUnused();assertThat(registry.referencedRevisions()).isOne();
            jdbc().sql("INSERT INTO gw.capacity_pool(pool_key,desired,held,revision) VALUES('ENDPOINT:held-fixture',1,1,:revision),('GROUP:held-fixture',1,1,:revision)").param("revision",old).update();
            jdbc().sql("INSERT INTO gw.inference_call(call_id,job_id,owner_system,owner_key,owner_kind,instance_id,attempt,endpoint_key,physical_group,config_revision,model_revision,purpose,state,held_count) VALUES(:call,:job,'TC',:job,'JOB','fixture',1,'held-fixture','held-fixture',:revision,'fixture','CLASSIFY','HELD_UNKNOWN',1)").param("call",UUID.randomUUID()).param("job",accepted.jobId()).param("revision",old).update();
            context.getBean(JobCancellationService.class).cancel(scope("actor"),accepted.jobId());registry.evictUnused();assertThat(registry.referencedRevisions()).isZero();assertThat(closed).hasValue(1);assertThat(context.getBean(RuntimeConfigRepository.class).executionReferenced(old)).isTrue();
            jdbc().sql("UPDATE gw.inference_call SET held_count=0,state='RELEASED' WHERE config_revision=:revision").param("revision",old).update();jdbc().sql("UPDATE gw.capacity_pool SET held=0 WHERE pool_key IN ('ENDPOINT:held-fixture','GROUP:held-fixture')").update();registry.evictUnused();assertThat(registry.referencedRevisions()).isZero();assertThat(closed).hasValue(1);
        }assertThat(closed).hasValue(1);
    }
    @Test void exactDeadlineAllowsFencedWriteAndOneNanosecondLaterRejectsBeforeJdbcPrecisionLoss()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var accepted=admit("actor","boundary",Set.of());var job=claim("manual",1).getFirst();var waiting=admit("wait","boundary",Set.of());
        var scope=context.getBean(ScopeAssembler.class).forWorker(job);var tx=context.getBean(TransactionTemplate.class);var deadline=job.jobDeadline();
        var exact=new JobEventRepository(jdbc(),tx,java.time.Clock.fixed(deadline,java.time.ZoneOffset.UTC));assertThat(exact.insert(scope,job.jobId(),"job.progress","{}",false)).isTrue();
        var late=new JobEventRepository(jdbc(),tx,java.time.Clock.fixed(deadline.plusNanos(1),java.time.ZoneOffset.UTC));assertThatThrownBy(()->late.insert(scope,job.jobId(),"job.progress","{}",false)).isInstanceOf(IllegalStateException.class);
        var queue=context.getBean(QueueJobRepository.class);assertThat(queue.maintenanceCandidates(NOW.plusSeconds(60),256)).isEmpty();assertThat(queue.maintenanceCandidates(NOW.plusSeconds(60).plusNanos(1),256).stream().map(JobScopeRecord::jobId)).containsExactly(waiting.jobId());
    }
    @Test void writerRechecksDatabaseLeaseAfterActuallyWaitingForTheJobLock()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");admit("actor","blocked-write",Set.of());var job=claim("manual",1).getFirst();var scope=context.getBean(ScopeAssembler.class).forWorker(job);var held=new CountDownLatch(1);var release=new CountDownLatch(1);var holderPid=new java.util.concurrent.atomic.AtomicInteger();
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var holder=workers.submit(()->{context.getBean(TransactionTemplate.class).executeWithoutResult(tx->{jdbc().sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",job.jobId()).query(String.class).single();holderPid.set(jdbc().sql("SELECT pg_backend_pid()").query(Integer.class).single());held.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}jdbc().sql("UPDATE gw.job_runtime SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id").param("id",job.jobId()).update();});return true;});
            assertThat(held.await(5,TimeUnit.SECONDS)).isTrue();var writer=workers.submit(()->{try{context.getBean(JobEventRepository.class).insert(scope,job.jobId(),"job.progress","{}",false);return false;}catch(IllegalStateException fenced){return true;}});
            try{await(()->jdbc().sql("SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE :pid=ANY(pg_blocking_pids(pid)))").param("pid",holderPid.get()).query(Boolean.class).single());}finally{release.countDown();}
            assertThat(holder.get()).isTrue();assertThat(writer.get()).isTrue();assertThat(jdbc().sql("SELECT count(*) FROM gw.job_event WHERE job_id=:id AND type='job.progress'").param("id",job.jobId()).query(Integer.class).single()).isZero();
        }finally{release.countDown();}
    }
}
