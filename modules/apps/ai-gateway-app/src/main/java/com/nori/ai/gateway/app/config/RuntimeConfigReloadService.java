package com.nori.ai.gateway.app.config;

import java.util.concurrent.*;
import com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener;

/** 영속 desired만 소비합니다. replica의 오래된 로컬 파일은 새 의도를 만들 수 없습니다. */
public final class RuntimeConfigReloadService implements org.springframework.context.SmartLifecycle {
    private final RuntimeConfigCoordinator coordinator;private final Runnable normalize;
    private final Runnable resumeStartup;
    private volatile ScheduledExecutorService executor;private volatile String failure;
    private final java.util.concurrent.atomic.AtomicBoolean queued=new java.util.concurrent.atomic.AtomicBoolean();
    private long retryAt;private long backoff=1;
    public RuntimeConfigReloadService(RuntimeConfigCoordinator coordinator,Runnable normalize){this(coordinator,normalize,()->{});}
    public RuntimeConfigReloadService(RuntimeConfigCoordinator coordinator,Runnable normalize,Runnable resumeStartup){this.coordinator=coordinator;this.normalize=normalize;this.resumeStartup=resumeStartup;}
    public void reloadNow(){coordinator.reconcile();normalize.run();coordinator.refreshCurrent();resumeStartup.run();}
    public String failure(){return failure;}
    @org.springframework.context.event.EventListener public void hint(RuntimeNotificationListener.Hint hint){if(hint.channel().equals("aigw_runtime")||hint.channel().equals("*")){var current=executor;if(current!=null&&queued.compareAndSet(false,true))try{current.execute(()->{try{safeRefresh();}finally{queued.set(false);}});}catch(RejectedExecutionException stopped){queued.set(false);if(isRunning())throw stopped;}}}
    private void safeRefresh(){if(System.nanoTime()<retryAt)return;try{reloadNow();failure=null;retryAt=0;backoff=1;}catch(RuntimeException unavailable){failure="CONFIG_PREPARATION_FAILED";retryAt=System.nanoTime()+TimeUnit.SECONDS.toNanos(backoff);backoff=Math.min(30,backoff*2);com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"RUNTIME_CONFIG_REFRESH_FAILED",unavailable);}}
    @Override public synchronized void start(){if(executor!=null)return;executor=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("runtime-config-reload").factory());executor.scheduleWithFixedDelay(this::safeRefresh,0,1,TimeUnit.SECONDS);}
    @Override public void stop(){ScheduledExecutorService previous;synchronized(this){previous=executor;executor=null;}if(previous!=null){previous.shutdownNow();try{if(!previous.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("설정 적용 소비자 종료 미확인");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("설정 적용 소비자 종료 중단",interrupted);}}}
    @Override public synchronized boolean isRunning(){return executor!=null;}
}
