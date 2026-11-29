package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.CapacityProfile;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.job.recovery.ReadinessGate;
import com.nori.ai.gateway.core.job.InferenceReadiness;
import com.nori.ai.gateway.persistence.maintenance.QueueMaintenanceRepository;
import com.nori.ai.gateway.persistence.queue.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionTemplate;

public final class JobDispatcher implements AutoCloseable {
    private final ScheduledExecutorService scheduler=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("job-dispatch-",0).factory());
    private final ExecutorService workers=Executors.newVirtualThreadPerTaskExecutor();
    private final TransactionTemplate transactions;
    private final QueueMaintenanceRepository control;
    private final QueueJobRepository queue;
    private final JobWorker worker;
    private final InferenceReadiness inference;
    private final ReadinessGate gate;
    private final CapacityProfile capacity;
    private final Clock clock;
    private final SlotLedger slots;
    private final Optional<PausePointRegistry> pauses;
    private final JobEventPublisher publisher;
    private final WorkerLeaseManager leases;
    private final int batch;
    private final long pollMillis;
    private final RuntimeNotificationListener notifications;
    private final int poolSize;
    private final java.util.concurrent.atomic.AtomicBoolean wakePending=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean notifyPending=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean started;
    private volatile Throwable failure;
    public JobDispatcher(TransactionTemplate transactions,QueueMaintenanceRepository control,QueueJobRepository queue,JobWorker worker,
            InferenceReadiness inference,ReadinessGate gate,CapacityProfile capacity,Clock clock,SlotLedger slots,Optional<PausePointRegistry> pauses,JobEventPublisher publisher,WorkerLeaseManager leases,int poolSize,int replicas,RuntimeNotificationListener notifications){
        this.transactions=transactions;this.control=control;this.queue=queue;this.worker=worker;this.inference=inference;this.gate=gate;
        this.capacity=capacity;this.clock=clock;this.slots=slots;this.pauses=pauses;this.publisher=publisher;
        this.leases=leases;this.notifications=notifications;if(poolSize<1)throw new IllegalArgumentException("DB 연결 예산이 잘못되었습니다");this.poolSize=poolSize;this.batch=Math.max(1,Math.min(256,Math.multiplyExact(Math.max(1,poolSize-1),16)));
        this.pollMillis=Math.max(100,Math.min(1000,1000L*replicas/Math.max(1,capacity.maxRunningJobs())));
    }
    @EventListener public void start(ReadinessGate.RecoveryCompleted event){if(!started){started=true;notifications.start(poolSize);scheduler.scheduleWithFixedDelay(this::dispatchSafely,ThreadLocalRandom.current().nextLong(pollMillis),pollMillis,TimeUnit.MILLISECONDS);}}
    @EventListener public void notified(RuntimeNotificationListener.Hint hint){if(Set.of("*","aigw_jobs","aigw_cancel","aigw_runtime").contains(hint.channel()))wakeHint();}
    public void wakeHint(){if(started&&wakePending.compareAndSet(false,true))scheduler.execute(()->{wakePending.set(false);dispatchSafely();});}
    // afterCommit의 원래 연결이 정리되기 전에 추가 연결을 기다리지 않습니다. 기존 scheduler가 hint를 합쳐 전송합니다.
    @EventListener public void wake(JobAdmissionService.AdmissionCommitted event){notifyPending.set(true);wakeHint();}
    @EventListener public void finished(JobEventPublisher.TerminalCommitted event){notifyPending.set(true);wakeHint();}
    private void dispatchSafely(){
        if(notifyPending.getAndSet(false))try{queue.notifyReady();}catch(RuntimeException failed){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(JobDispatcher.class.getName()),System.Logger.Level.WARNING,"JOB_WAKE_HINT_FAILED",failed);}
        try{dispatch();}catch(RuntimeException failed){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(JobDispatcher.class.getName()),System.Logger.Level.ERROR,"JOB_DISPATCHER_FAILED",failed);failure=failed;gate.down();}}
    private void dispatch(){
        if(!gate.ready()||!inference.ready()||pauses.map(p->p.held(PausePointRegistry.Point.DISPATCH_HOLD)).orElse(false))return;
        transactions.executeWithoutResult(tx->queue.normalize(batch));
        var selected=transactions.execute(tx->queue.claimBatch(leases.instanceId(),WorkerLeaseManager.LEASE,clock.instant(),batch));
        if(selected!=null)selected.forEach(job->{
            try(var logContext=com.nori.ai.gateway.app.observability.LogContext.open(org.slf4j.MDC.getCopyOfContextMap())) {
            if(!job.jobId().equals(org.slf4j.MDC.get("jobId"))){org.slf4j.MDC.remove("requestId");org.slf4j.MDC.remove("traceId");}
            org.slf4j.MDC.put("jobId",job.jobId());org.slf4j.MDC.put("ownerSystem",job.ownerSystem().name());org.slf4j.MDC.put("conversationId",job.conversationId());
            com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.INFO,"JOB_DISPATCHED","jobId",job.jobId(),"waitMs",java.time.Duration.between(job.createdAt(),clock.instant()).toMillis(),"running",slots.activeCount()+1);
            publisher.publishQueued(job.jobId());publisher.publishStarted(job.jobId());
            var token=slots.claim(job.jobId());token.deadline(job.jobDeadline(capacity.jobLifetimeLimit()).plusNanos(1),clock);leases.bind(job.execution(),token);workers.execute(com.nori.ai.gateway.app.observability.LogContext.capture(()->worker.run(job,token)));
            }
        });
    }
    public boolean started(){return started;}
    public Optional<Throwable> failure(){return Optional.ofNullable(failure);}
    @Override public void close(){started=false;notifications.close();scheduler.shutdownNow();leases.close();workers.shutdownNow();}
}
