package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.registry.TaskType;
import com.nori.ai.gateway.persistence.queue.JobTerminalCommitter;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import com.nori.ai.gateway.persistence.repository.JobRepository;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobQueueIT extends P09QueueSupport {
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,WorkflowSourceFixture.class};}
    @Test void startedTransitionEventAndPublicationAreAtomicAndLosingOrRolledBackStartsStaySilent() throws Exception {
        var published=new CopyOnWriteArrayList<com.nori.ai.gateway.persistence.queue.JobEventPublisher.Published>();
        context.addApplicationListener(event->{if(event instanceof org.springframework.context.PayloadApplicationEvent<?> payload&&payload.getPayload() instanceof com.nori.ai.gateway.persistence.queue.JobEventPublisher.Published value)published.add(value);});
        var running=admit("actor","started",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,running.jobId())==1);
        var times=jdbc().sql("SELECT j.started_at,e.created_at FROM gw.job j JOIN gw.job_event e ON e.job_id=j.id WHERE j.id=:job AND e.type='job.started'").param("job",running.jobId()).query().singleRow();
        assertThat(times.get("started_at")).isEqualTo(times.get("created_at"));assertThat(startedCount(running.jobId())).isOne();
        assertThat(published.stream().filter(e->e.jobId().equals(running.jobId())).map(com.nori.ai.gateway.persistence.queue.JobEventPublisher.Published::type)).containsExactly("job.queued","job.started");
        var queue=context.getBean(com.nori.ai.gateway.persistence.queue.QueueJobRepository.class);var tx=context.getBean(TransactionTemplate.class);
        assertThatThrownBy(()->queue.start(running.jobId(),NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(tx.<Boolean>execute(status->queue.start(running.jobId(),NOW))).isFalse();assertThat(startedCount(running.jobId())).isOne();
        var cancelled=admit("actor","cancel-before-start",Set.of());assertThat(context.getBean(JobCancellationService.class).cancel(scope("actor"),cancelled.jobId())).isTrue();
        assertThat(tx.<Boolean>execute(status->queue.start(cancelled.jobId(),NOW))).isFalse();assertThat(startedCount(cancelled.jobId())).isZero();
        // 이미 실행 중인 1개와 별개로 rollback 대상의 실제 실행 여유를 명시적으로 준비합니다.
        var runtime=context.getBean(RuntimeConfigRepository.class);String hash="a".repeat(64),relay="c".repeat(64);
        RuntimeTestSnapshots.prepare(context,"rollback-runtime",2,4,60,180);
        assertThat(runtime.begin("rollback-expand","rollback-request",runtime.snapshot().version(),"rollback-runtime",null)).isTrue();
        assertThat(runtime.activateTarget("rollback-expand",0,new RuntimeConfigRepository.Ack("rollback-request",0,"rollback-runtime",relay,hash))).isTrue();
        var rollback=admit("actor","rollback-start",Set.of());
        tx.executeWithoutResult(status->{assertThat(queue.start(rollback.jobId(),NOW)).isTrue();status.setRollbackOnly();});
        assertThat(state(rollback.jobId())).isEqualTo("QUEUED");assertThat(startedCount(rollback.jobId())).isZero();
        assertThat(published.stream().filter(e->e.jobId().equals(rollback.jobId())&&e.type().equals("job.started"))).isEmpty();
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,running.jobId());
    }
    private int startedCount(String job) {return jdbc().sql("SELECT count(*) FROM gw.job_event WHERE job_id=:job AND type='job.started'").param("job",job).query(Integer.class).single();}
    @Test @Tag("AC-28-FIFO") @Tag("AC-28-DEPTH") @Tag("AC-28-FULL") void fifoDepthAndFullQueue()throws Exception{
        var first=admit("actor","first",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->state(first.jobId()).equals("RUNNING"));
        var ids=new ArrayList<String>();for(int i=0;i<4;i++)ids.add(admit("actor","q"+i,Set.of()).jobId());
        assertThat(context.getBean(com.nori.ai.gateway.persistence.queue.QueueJobRepository.class).count("QUEUED")).isEqualTo(4);
        assertThatThrownBy(()->accept("actor","overflow","질문",null,dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->{assertThat(e.status()).isEqualTo(503);assertThat(e.error()).isEqualTo("QUEUE_FULL");assertThat(e.retryAfter()).isEqualTo(60);});
        assertThat(count("conversation")).isEqualTo(5);assertThat(count("job")).isEqualTo(5);
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,first.jobId());await(()->ids.stream().allMatch(id->state(id).equals("SUCCEEDED")));
        assertThat(observations().workflows.stream().map(JobContext::jobId)).containsExactlyElementsOf(java.util.stream.Stream.concat(java.util.stream.Stream.of(first.jobId()),ids.stream()).toList());
    }
    @Test @Tag("AC-28-QTIMEOUT") void queuedSixtyIsAllowedSixtyOneFailsAndOneEightyOneStillQueueTimeout()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");
        var first=admit("actor","sixty",Set.of());clock().advance(60);pauses().release(PausePointRegistry.Point.SWEEPER_HOLD,"*");
        context.getBean(JobTimeoutSweeper.class).sweepNow();assertThat(state(first.jobId())).isEqualTo("QUEUED");
        clock().advance(1);context.getBean(JobTimeoutSweeper.class).sweepNow();assertThat(state(first.jobId())).isEqualTo("FAILED");assertResult(first.jobId(),"FAILED","QUEUE_TIMEOUT","QUEUE_TIMEOUT");
        var second=admit("actor","late",Set.of());clock().advance(181);context.getBean(JobTimeoutSweeper.class).sweepNow();assertResult(second.jobId(),"FAILED","QUEUE_TIMEOUT","QUEUE_TIMEOUT");assertThat(calls().requests.size()).isEqualTo(0);
    }
    @Test @Tag("AC-28-JOBLIMIT") @Tag("AC-28-SLOT") void exactLifetimeBoundaryAndOneSlotRelease()throws Exception{
        pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");var job=admit("actor","lifetime",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId())==1);
        clock().advance(180);pauses().release(PausePointRegistry.Point.SWEEPER_HOLD,"*");context.getBean(JobTimeoutSweeper.class).sweepNow();assertThat(state(job.jobId())).isEqualTo("RUNNING");
        clock().advance(1);context.getBean(JobTimeoutSweeper.class).sweepNow();await(()->state(job.jobId()).equals("TIMED_OUT"));assertResult(job.jobId(),"TIMEOUT",null,"JOB_TIMEOUT");
        var ledger=context.getBean(SlotLedger.class);await(()->ledger.activeCount()==0);assertThat(ledger.releaseCount()).isOne();ledger.release(job.jobId());assertThat(ledger.releaseCount()).isOne();
        assertThat(context.getBean(JobTerminalCommitter.class).commit(job.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.JOB_TIMEOUT))).isFalse();assertThat(count("result")).isOne();
    }
    @Test @Tag("AC-28-JOBLIMIT-Q") void queueTimeIsPartOfWholeLifetime()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");var job=admit("actor","combined",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));
        clock().advance(50);pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId())==1);
        clock().advance(140);pauses().release(PausePointRegistry.Point.SWEEPER_HOLD,"*");context.getBean(JobTimeoutSweeper.class).sweepNow();await(()->state(job.jobId()).equals("TIMED_OUT"));assertResult(job.jobId(),"TIMEOUT",null,"JOB_TIMEOUT");
    }
    @Test @Tag("AC-28-CANCEL") void queuedCancelAndRunningAbortFinishWithoutWaitingForRemoteTermination()throws Exception{
        var call=context.getBean(WorkflowSourceFixture.Server.class);call.blockNextBody();
        var running=incident("cancel-running",Set.of());assertThat(call.entered.await(10,TimeUnit.SECONDS)).isTrue();
        var ledger=context.getBean(SlotLedger.class);var token=ledger.token(running.jobId()).orElseThrow();
        var queued=admit("actor","cancel-queued",Set.of());var cancel=context.getBean(JobCancellationService.class);
        assertThat(context.getBean(JobTerminalCommitter.class).commit(running.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED))).isFalse();
        assertThat(cancel.cancel(scope("other"),running.jobId())).isFalse();assertThat(cancel.cancel(scope("actor"),queued.jobId())).isTrue();
        assertThat(cancel.cancel(scope("actor"),running.jobId())).isTrue();assertThat(state(running.jobId())).isEqualTo("CANCELLED");assertThat(state(queued.jobId())).isEqualTo("CANCELLED");
        assertThat(token.reason()).contains(CancellationToken.Reason.CANCELLED);assertThat(call.ended.getCount()).isOne();assertThat(count("result")).isZero();
        assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB')").query(Long.class).single()).isZero();
        await(()->ledger.activeCount()==0);assertThat(call.ended.getCount()).isOne();
        var registry=context.getBean(com.nori.ai.gateway.app.config.RuntimeConfigRegistry.class);RuntimeTestSnapshots.activate(context,1,4);registry.evictUnused();assertThat(registry.referencedRevisions()).isZero();
        call.release.countDown();await(()->call.ended.getCount()==0);
        assertThat(ledger.releaseCount()).isOne();assertThat(count("result")).isZero();
        for(String id:List.of(queued.jobId(),running.jobId()))assertJobAuditLineage(id,true);
        assertThat(jdbc().sql("SELECT count(*) FROM gw.job_event WHERE type='job.cancelled'").query(Integer.class).single()).isEqualTo(2);
    }
    @Test @Tag("AC-28-ATOMIC") void twoAdmissionsAtLastQueuePlaceProduceExactlyOneAcceptance()throws Exception{
        var running=admit("actor","running",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->state(running.jobId()).equals("RUNNING"));for(int i=0;i<3;i++)admit("actor","fill"+i,Set.of());
        var barrier=new CyclicBarrier(2);try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var tasks=new ArrayList<Future<Integer>>();for(String key:List.of("a","b")){hooks().arm("actor",key,new TestHookRegistry.Scenario(TaskType.GENERAL_QUERY,Set.of(),null,false,java.util.Optional.empty(),java.util.List.of(),java.util.Optional.empty(),com.nori.ai.gateway.app.job.StandardSystemConfiguration.calls(TaskType.GENERAL_QUERY)));tasks.add(executor.submit(()->{barrier.await();try{accept("actor",key,"질문",null,dlg());return 202;}catch(JobAdmissionService.Rejected e){return e.status();}}));}
            assertThat(List.of(tasks.get(0).get(),tasks.get(1).get())).containsExactlyInAnyOrder(202,503);
        }assertThat(count("job")).isEqualTo(5);assertThat(count("message")).isEqualTo(5);pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,running.jobId());
    }
    @Test void generalQueriesDoNotCallTheRemovedRemotePreflight()throws Exception {
        var job=admit("actor","no-preflight",Set.of());await(()->state(job.jobId()).equals("SUCCEEDED"));assertThat(observations().workflows).hasSize(1);assertThat(calls().requests).isEmpty();
    }
    @Test void terminalRejectsOuterTransactionAndLosingRaceCreatesNoDuplicate()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var job=admit("actor","terminal-race",Set.of());var committer=context.getBean(JobTerminalCommitter.class);
        assertThatThrownBy(()->context.getBean(TransactionTemplate.class).execute(s->committer.commit(job.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED)))).isInstanceOf(IllegalStateException.class);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){var one=pool.submit(()->committer.commit(job.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED)));var two=pool.submit(()->committer.commit(job.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED)));assertThat(List.of(one.get(),two.get())).containsExactlyInAnyOrder(true,false);}
        assertThat(assertJobAuditLineage(job.jobId(),true)).containsExactly("JOB_ACCEPTED","JOB_TERMINAL");assertThat(count("audit_event")).isEqualTo(2);assertThat(count("job_event")).isEqualTo(2);
    }
    private void assertResult(String id,String status,String error,String decision){
        var row=jdbc().sql("SELECT r.status,r.error_code,a.decision FROM gw.result r JOIN gw.audit_event a ON a.job_id=r.job_id WHERE r.job_id=:id AND a.event_type='JOB_TERMINAL'").param("id",id).query().singleRow();
        assertThat(row.get("status")).isEqualTo(status);assertThat(row.get("error_code")).isEqualTo(error);assertThat(row.get("decision")).isEqualTo(decision);
        assertThat(jdbc().sql("SELECT delegation_id IS NULL FROM gw.job WHERE id=:id").param("id",id).query(Boolean.class).single()).isTrue();
    }
}
