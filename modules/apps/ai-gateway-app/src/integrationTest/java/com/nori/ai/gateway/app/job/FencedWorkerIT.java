package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.persistence.queue.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.*;
import org.springframework.transaction.support.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FencedWorkerIT extends P09QueueSupport {
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 120;}
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,BarrierConfiguration.class,P02JdbcProbe.class};}
    static final class Barrier {
        volatile boolean enabled;final CountDownLatch entered=new CountDownLatch(5),release=new CountDownLatch(1);
        final List<JobContext> jobs=new CopyOnWriteArrayList<>();final List<Boolean> transactions=new CopyOnWriteArrayList<>();
    }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    static class BarrierConfiguration {
        @Bean Barrier workflowBarrier(){return new Barrier();}
        @Bean P09TestPorts.WorkflowObserver workflowBarrierObserver(Barrier barrier){return job->{if(barrier.enabled){barrier.jobs.add(job);barrier.transactions.add(TransactionSynchronizationManager.isActualTransactionActive());barrier.entered.countDown();if(!barrier.release.await(15,TimeUnit.SECONDS))throw new IllegalStateException("Workflow barrier 대기 실패");}};}
    }
    private QueueJobRepository queue(){return context.getBean(QueueJobRepository.class);}
    private List<JobScopeRecord> claim(String owner,int batch){return context.getBean(TransactionTemplate.class).execute(tx->queue().claimBatch(owner,Duration.ofSeconds(30),clock().instant(),batch));}
    private TerminalSpec success(){return TerminalSpec.outcome(JobStatus.SUCCEEDED,ResultStatus.SUCCESS,null,Map.of());}
    @Test void fiveActualWorkflowsOverlapWithoutHoldingTransactionsAndKeepIndependentBindings()throws Exception{
        var barrier=context.getBean(Barrier.class);barrier.enabled=true;var jobs=new ArrayList<JobAdmissionService.Accepted>();
        for(int i=0;i<5;i++)jobs.add(admit("parallel-"+i,"same-question",Set.of()));
        try{assertThat(barrier.entered.await(15,TimeUnit.SECONDS)).isTrue();assertThat(barrier.jobs).hasSize(5);assertThat(barrier.transactions).containsOnly(false);
            assertThat(barrier.jobs.stream().map(JobContext::conversationId).distinct()).hasSize(5);assertThat(barrier.jobs.stream().map(j->j.scope().actorRef()).distinct()).hasSize(5);
            for(var job:barrier.jobs){assertThat(job.execution()).isNotNull();assertThat(job.execution().attempt()).isOne();assertThat(job.execution().jobSeq()).isEqualTo(job.requestInput().jobSeq());}
            assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'").query(Long.class).single()).isEqualTo(5);
        }finally{barrier.release.countDown();}
        await(()->jobs.stream().allMatch(job->state(job.jobId()).equals("SUCCEEDED")));await(()->context.getBean(SlotLedger.class).activeCount()==0);
        assertThat(count("result")).isEqualTo(5);assertThat(context.getBean(RuntimeConfigRegistry.class).referencedRevisions()).isOne();
    }
    @Test void singleSlotRotatesActorsAndSkipsBlockedConversationWithOldestWithinActor()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        var first=admit("A","first",Set.of());var blocked=accept("A","blocked","후속",first.conversationId(),dlg());
        var otherA=admit("A","other",Set.of());var b=admit("B","first",Set.of());
        // RUN 예약 다섯 중 네 개가 비어 있어도 claim batch 1의 사용자 순환이 관측되어야 합니다.
        var one=claim("manual",1).getFirst();assertThat(one.jobId()).isEqualTo(first.jobId());
        var two=claim("manual",1).getFirst();assertThat(two.jobId()).isEqualTo(b.jobId());
        var three=claim("manual",1).getFirst();assertThat(three.jobId()).isEqualTo(otherA.jobId());
        assertThat(claim("manual",1)).isEmpty();
        assertThat(context.getBean(JobTerminalCommitter.class).commit(one.execution(),success())).isTrue();
        assertThat(claim("manual",1).getFirst().jobId()).isEqualTo(blocked.jobId());
    }
    @Test void oneHundredClaimsUseOneBoundedBatchAndReconcileAllPoolHolds()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var repo=context.getBean(RuntimeConfigRepository.class);String id=RuntimeTestSnapshots.prepare(context,"hundred",100,120,60,180);
        assertThat(repo.begin(id,id,repo.snapshot().version(),id,null)).isTrue();assertThat(repo.activateTarget(id,0,new RuntimeConfigRepository.Ack(id,0,id,"c".repeat(64),"a".repeat(64)))).isTrue();
        var measurements=context.getBean(P02JdbcProbe.Measurements.class);long admissionBefore=measurements.currentThreadQueries(),admissionStarted=System.nanoTime();for(int i=0;i<100;i++)admit("actor-"+i,"key",Set.of());long admissionSql=measurements.currentThreadQueries()-admissionBefore,admissionMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-admissionStarted);
        long sqlBefore=measurements.currentThreadQueries(),dispatchBefore=measurements.dispatchQueries.get();long started=System.nanoTime();var claimed=claim("manual",100);assertThat(claimed).hasSize(100);
        long claimElapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),claimSql=measurements.currentThreadQueries()-sqlBefore,dispatchQueries=measurements.dispatchQueries.get()-dispatchBefore;
        assertThat(dispatchQueries).isOne();
        for(var job:claimed)assertThat(context.getBean(JobTerminalCommitter.class).commit(job.execution(),success())).isTrue();
        assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB')").query(Long.class).single()).isZero();
        assertThat(jdbc().sql("SELECT count(*) FROM gw.conversation_execution").query(Integer.class).single()).isZero();
        System.out.println("P03_BATCH claims=100 callerThreadAdmissionPreparedExecutions="+admissionSql+" admissionElapsedMs="+admissionMs+" measuredDispatchQueries="+dispatchQueries+" callerThreadClaimPreparedExecutions="+claimSql+" claimElapsedMs="+claimElapsedMs+" claimAndTerminalElapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)+" "+measurements.report());
        var plan=jdbc().sql("EXPLAIN (FORMAT TEXT) "+measurements.dispatchSql.get()).params(java.sql.Timestamp.from(clock().instant()),java.sql.Timestamp.from(clock().instant()),100).query(String.class).list();System.out.println("P03_CLAIM_PLAN after-terminal estimates-only\n"+String.join("\n",plan));
    }
    @Test void actualSingleJobCapacityRotatesBeforeSameActorBacklog()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var a=admit("A","first",Set.of());admit("A","second",Set.of());var b=admit("B","first",Set.of());
        jdbc().sql("UPDATE gw.capacity_pool SET desired=1 WHERE pool_key='JOB'").update();jdbc().sql("UPDATE gw.runtime_active SET limit_epoch=limit_epoch+1,normalization_pending=true WHERE id=1").update();
        context.getBean(TransactionTemplate.class).executeWithoutResult(tx->context.getBean(RuntimeReservationRepository.class).normalizeUnused(256));
        var first=claim("manual",100);assertThat(first).hasSize(1);assertThat(first.getFirst().jobId()).isEqualTo(a.jobId());
        assertThat(claim("manual",100)).isEmpty();context.getBean(JobTerminalCommitter.class).commit(first.getFirst().execution(),success());
        var second=claim("manual",100);assertThat(second).hasSize(1);assertThat(second.getFirst().jobId()).isEqualTo(b.jobId());
    }
    @Test void competingOwnersClaimDistinctJobsWithinTheSameGlobalCapacity()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");for(int i=0;i<10;i++)admit("actor-"+i,"compete",Set.of());
        var barrier=new CyclicBarrier(2);var all=new ArrayList<JobScopeRecord>();try(var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var first=workers.submit(()->{barrier.await();return claim("replica-one",5);});var second=workers.submit(()->{barrier.await();return claim("replica-two",5);});all.addAll(first.get());all.addAll(second.get());
        }assertThat(all).hasSize(5);assertThat(all.stream().map(JobScopeRecord::jobId).distinct()).hasSize(5);assertThat(all.stream().map(row->row.execution().attempt())).containsOnly(1L);
        assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'").query(Long.class).single()).isEqualTo(5);for(var job:all)assertThat(context.getBean(JobTerminalCommitter.class).commit(job.execution(),success())).isTrue();
    }
    @Test void failedNotificationAndLostLocalWakeStillFinishThroughFallbackPoll()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var measurements=context.getBean(P02JdbcProbe.Measurements.class);measurements.failNotifications=true;
        var job=admit("actor","lost-hint",Set.of());assertThat(state(job.jobId())).isEqualTo("QUEUED");
        pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");await(()->state(job.jobId()).equals("SUCCEEDED"));assertThat(context.getBean(JobDispatcher.class).failure()).isEmpty();
    }
    @Test void laterNewActorDoesNotResetItsPriorityAheadOfAnOlderActorsBacklog()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var first=admit("A","first",Set.of());var older=admit("A","older",Set.of());
        jdbc().sql("UPDATE gw.capacity_pool SET desired=1 WHERE pool_key='JOB'").update();jdbc().sql("UPDATE gw.runtime_active SET limit_epoch=limit_epoch+1,normalization_pending=true WHERE id=1").update();context.getBean(TransactionTemplate.class).executeWithoutResult(tx->context.getBean(RuntimeReservationRepository.class).normalizeUnused(256));
        var running=claim("manual",1).getFirst();assertThat(running.jobId()).isEqualTo(first.jobId());assertThat(context.getBean(JobTerminalCommitter.class).commit(running.execution(),success())).isTrue();var newcomer=admit("new","arrival",Set.of());
        var next=claim("manual",1).getFirst();assertThat(next.jobId()).isEqualTo(older.jobId());assertThat(context.getBean(JobTerminalCommitter.class).commit(next.execution(),success())).isTrue();assertThat(claim("manual",1).getFirst().jobId()).isEqualTo(newcomer.jobId());
    }
    @Test void actorRegistrationSharesAcceptanceRollbackAndDoesNotAdvanceOnReplayOrRejection()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var accepted=admit("A","first",Set.of());
        jdbc().sql("ALTER TABLE gw.job_event ADD CONSTRAINT p03_reject_queued CHECK(type<>'job.queued') NOT VALID").update();
        try{assertThatThrownBy(()->admit("rollback","first",Set.of())).isInstanceOf(org.springframework.dao.DataAccessException.class);}finally{jdbc().sql("ALTER TABLE gw.job_event DROP CONSTRAINT p03_reject_queued").update();}
        assertThat(jdbc().sql("SELECT count(*) FROM gw.dispatch_actor WHERE actor_ref='rollback'").query(Integer.class).single()).isZero();assertThat(count("job")).isOne();
        var running=claim("manual",1).getFirst();long before=jdbc().sql("SELECT last_dispatch_seq FROM gw.dispatch_actor WHERE actor_ref='A'").query(Long.class).single();assertThat(accept("A","first","질문",null,dlg()).jobId()).isEqualTo(accepted.jobId());
        jdbc().sql("UPDATE gw.capacity_pool SET desired=1 WHERE pool_key IN ('ADMISSION','JOB')").update();assertThatThrownBy(()->admit("rejected","first",Set.of())).isInstanceOf(JobAdmissionService.Rejected.class);
        assertThat(jdbc().sql("SELECT count(*) FROM gw.dispatch_actor").query(Integer.class).single()).isOne();assertThat(jdbc().sql("SELECT last_dispatch_seq FROM gw.dispatch_actor WHERE actor_ref='A'").query(Long.class).single()).isEqualTo(before);assertThat(count("job")).isOne();assertThat(context.getBean(JobTerminalCommitter.class).commit(running.execution(),success())).isTrue();
    }
    @Test void oneJobOneWaitingSlotAcceptsNewArrivalAndTransfersOnlyTheUnusedReservation()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");jdbc().sql("UPDATE gw.capacity_pool SET desired=CASE pool_key WHEN 'JOB' THEN 1 ELSE 2 END WHERE pool_key IN ('ADMISSION','JOB')").update();
        var a=admit("A","first",Set.of());var b=admit("B","waiting",Set.of());var first=claim("replica-one",1).getFirst();assertThat(first.jobId()).isEqualTo(a.jobId());assertThat(context.getBean(JobTerminalCommitter.class).commit(first.execution(),success())).isTrue();
        var c=admit("C","arrival",Set.of());assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='ADMISSION'").query(Long.class).single()).isEqualTo(2);var second=claim("replica-two",1).getFirst();assertThat(second.jobId()).isEqualTo(b.jobId());
        assertThat(jdbc().sql("SELECT reservation_kind,job_held FROM gw.job_runtime WHERE job_id=:id").param("id",c.jobId()).query().singleRow()).containsEntry("reservation_kind","WAIT_RESERVED").containsEntry("job_held",false);assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'").query(Long.class).single()).isOne();
        assertThat(context.getBean(JobTerminalCommitter.class).commit(second.execution(),success())).isTrue();var last=claim("replica-one",1).getFirst();assertThat(last.jobId()).isEqualTo(c.jobId());assertThat(context.getBean(JobTerminalCommitter.class).commit(last.execution(),success())).isTrue();assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB')").query(Long.class).single()).isZero();
    }
}
