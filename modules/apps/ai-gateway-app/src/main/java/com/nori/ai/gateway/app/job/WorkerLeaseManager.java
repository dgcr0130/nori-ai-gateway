package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.job.recovery.ReadinessGate;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.persistence.queue.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.event.EventListener;

/** 로컬 자료는 취소 신호 전달에만 쓰며 정원·소유권은 DB가 결정합니다. */
public final class WorkerLeaseManager implements AutoCloseable {
    public static final Duration LEASE=Duration.ofSeconds(30);
    private final String instanceId=UUID.randomUUID().toString();
    private final WorkerLeaseRepository repository;
    private final JobTerminalCommitter terminal;
    private final SlotLedger slots;
    private final java.time.Clock clock;
    private final com.nori.ai.gateway.app.config.RuntimeConfigRegistry configs;
    private final ScheduledExecutorService scheduler=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("job-lease-",0).factory());
    private volatile boolean started;
    private final java.util.concurrent.atomic.AtomicBoolean cancelHintPending=new java.util.concurrent.atomic.AtomicBoolean();
    private final ConcurrentMap<String,JobExecution> bindings=new ConcurrentHashMap<>();
    public WorkerLeaseManager(WorkerLeaseRepository repository,JobTerminalCommitter terminal,SlotLedger slots,java.time.Clock clock,com.nori.ai.gateway.app.config.RuntimeConfigRegistry configs){this.repository=repository;this.terminal=terminal;this.slots=slots;this.clock=clock;this.configs=configs;}
    public String instanceId(){return instanceId;}
    public void bind(JobExecution execution,CancellationToken token){
        bindings.put(execution.jobId(),execution);
        token.ownership(()->{if(!repository.current(execution,clock.instant())){token.signal(repository.cancelled(execution)?CancellationToken.Reason.CANCELLED:CancellationToken.Reason.OWNER_LOST);throw new IllegalStateException("담당 실행권이 유실되었습니다");}});
    }
    @EventListener public void start(ReadinessGate.RecoveryCompleted event){if(!started){started=true;scheduler.scheduleWithFixedDelay(this::tickSafely,ThreadLocalRandom.current().nextLong(1000),10000,TimeUnit.MILLISECONDS);}}
    private void tickSafely(){try{renewNow();recoverExpired();configs.evictUnused();}catch(RuntimeException failure){
        for(String id:slots.jobIds())slots.signalIfActive(id,CancellationToken.Reason.OWNER_LOST);
        com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),System.Logger.Level.ERROR,"JOB_LEASE_RENEWAL_FAILED",failure);
    }}
    public void renewNow(){
        bindings.entrySet().removeIf(entry->slots.token(entry.getKey()).isEmpty());
        var executions=List.copyOf(bindings.values());
        try{for(int offset=0;offset<executions.size();offset+=256){var batch=executions.subList(offset,Math.min(executions.size(),offset+256));
            var renewed=repository.renew(instanceId,batch,LEASE);
            for(var execution:batch)if(!renewed.contains(execution.jobId()))slots.signalIfActive(execution.jobId(),repository.cancelled(execution)?CancellationToken.Reason.CANCELLED:CancellationToken.Reason.OWNER_LOST);
        }}catch(RuntimeException failure){for(var execution:executions)slots.signalIfActive(execution.jobId(),CancellationToken.Reason.OWNER_LOST);throw failure;}
    }
    @EventListener public void finished(JobEventPublisher.TerminalCommitted event){bindings.remove(event.jobId());}
    @EventListener public void notified(RuntimeNotificationListener.Hint hint){
        if(!started||!Set.of("*","aigw_cancel").contains(hint.channel())||!hint.key().isEmpty()&&!bindings.containsKey(hint.key())||!cancelHintPending.compareAndSet(false,true))return;
        try{scheduler.execute(()->{try{renewNow();}catch(RuntimeException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"JOB_CANCEL_HINT_FAILED",failure);}finally{cancelHintPending.set(false);}});}
        catch(RejectedExecutionException closing){cancelHintPending.set(false);if(started)throw closing;}
    }
    public int recoverExpired(){int count=0;for(String id:repository.expired(256))if(terminal.commit(id,TerminalSpec.forCause(TerminalSpec.Cause.WORKER_INTERRUPTED)))count++;return count;}
    @Override public void close(){started=false;scheduler.shutdownNow();for(String id:slots.jobIds())slots.signalIfActive(id,CancellationToken.Reason.OWNER_LOST);}
}
