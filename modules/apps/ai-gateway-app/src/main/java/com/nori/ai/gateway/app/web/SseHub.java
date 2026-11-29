package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import com.nori.ai.gateway.persistence.queue.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.context.event.EventListener;

/** 알림은 bounded 신호만 남기며 각 연결의 DB 재생/비동기 출력은 독립 수명을 갖습니다. */
public final class SseHub implements AutoCloseable {
    public record Limits(int connections,int bufferBytes,Duration lifetime){
        public Limits{if(connections<1||bufferBytes<1||lifetime.isNegative()||lifetime.isZero())throw new IllegalArgumentException("SSE 자원 예산이 잘못되었습니다");}
    }
    private final EventReplayService replay;
    private final Clock clock;
    private final Duration heartbeat;
    private final Supplier<Limits> limits;
    private final Set<Subscription> subscriptions=ConcurrentHashMap.newKeySet();
    private boolean closed;
    private int reserved;
    private final java.util.concurrent.atomic.AtomicLong notificationWakes=new java.util.concurrent.atomic.AtomicLong();
    public SseHub(EventReplayService replay,Clock clock,Duration heartbeat,Supplier<Limits> limits){
        if(heartbeat.isNegative()||heartbeat.isZero())throw new IllegalArgumentException("heartbeat 간격이 잘못되었습니다");
        this.replay=replay;this.clock=clock;this.heartbeat=heartbeat;this.limits=limits;
    }
    public void connect(VerifiedSystemScope scope,String job,String lastEventId,HttpServletRequest request,HttpServletResponse response)throws java.io.IOException{
        // 잘못된/타 소유/숨겨진 cursor는 응답 commit 전에 기존 빈 404로 거절합니다.
        long cursor=replay.cursor(scope,job,lastEventId);var budget=limits.get();
        synchronized(this){if(closed||reserved>=budget.connections())throw new com.nori.ai.gateway.app.job.JobAdmissionService.Rejected(503,"INFERENCE_UNAVAILABLE",1);reserved++;}
        Subscription subscription=null;
        AsyncContext started=null;
        try{
            response.setContentType("text/event-stream");response.setCharacterEncoding("UTF-8");response.setBufferSize(1);
            started=request.startAsync();var async=started;
            long remaining=Math.min(budget.lifetime().toMillis(),Duration.between(clock.instant(),scope.expiresAt()).toMillis());
            async.setTimeout(Math.max(1,remaining));
            subscription=new Subscription(scope,job,cursor,async,response.getOutputStream(),budget.bufferBytes());
            subscriptions.add(subscription);async.addListener(subscription);subscription.attach();
        }catch(java.io.IOException|RuntimeException failure){
            if(subscription!=null)subscription.close();else{
                synchronized(this){reserved--;}
                if(started!=null)try{started.complete();}catch(IllegalStateException completed){failure.addSuppressed(completed);}
            }
            throw failure;
        }
    }
    @EventListener public void published(JobEventPublisher.Published event){for(var subscription:subscriptions)if(subscription.job.equals(event.jobId()))subscription.wake();}
    @EventListener public void notified(RuntimeNotificationListener.Hint hint){if(Set.of("*","aigw_events").contains(hint.channel()))for(var subscription:subscriptions)if(hint.key().isEmpty()||subscription.job.equals(hint.key())){notificationWakes.incrementAndGet();subscription.wake();}}
    public long notificationWakes(){return notificationWakes.get();}
    public int activeConnections(){return subscriptions.size();}
    public int bufferedBytes(){return subscriptions.stream().mapToInt(value->value.writer.bufferedBytes()).sum();}
    private final class Subscription implements AsyncListener,AutoCloseable {
        private final VerifiedSystemScope scope;
        private final String job;
        private final AsyncContext async;
        private final ServletOutputStream output;
        private final GuardedSseWriter writer;
        private final Semaphore wake=new Semaphore(0);
        private final AtomicBoolean stopped=new AtomicBoolean();
        private final AtomicBoolean released=new AtomicBoolean();
        private final CountDownLatch finished=new CountDownLatch(1);
        private final Map<String,String> context=org.slf4j.MDC.getCopyOfContextMap();
        private Thread task;
        private final int maximumBytes;
        private long cursor;
        Subscription(VerifiedSystemScope scope,String job,long cursor,AsyncContext async,ServletOutputStream output,int bytes){
            this.scope=scope;this.job=job;this.cursor=cursor;this.async=async;this.output=output;
            this.maximumBytes=bytes;
            writer=new GuardedSseWriter(output,bytes,()->{if(stopped.get()||!scope.validAt(clock.instant()))throw new UniformNotFound();},this::start,this::close);
        }
        void attach(){output.setWriteListener(writer);}
        synchronized void start(){if(task==null&&!stopped.get()){task=Thread.ofVirtual().name("sse-replay-"+job).unstarted(this::run);task.start();}wake();}
        void wake(){synchronized(wake){if(wake.availablePermits()==0)wake.release();}}
        void run(){
            try(var ignored=com.nori.ai.gateway.app.observability.LogContext.open(context)){
                replay.assertAccess(scope,job);if(!writer.connected())return;
                long lastHeartbeat=System.nanoTime();
                while(!stopped.get()){
                    // DB 검사는 출력 callback/monitor 밖이며 취소 뒤 복귀한 검사로 새 쓰기를 허용하지 않습니다.
                    replay.assertAccess(scope,job);writer.flushReady();if(stopped.get())return;
                    var rows=replay.next(scope,job,cursor,maximumBytes);
                    if(!rows.isEmpty()){
                        var event=rows.getFirst();if(!writer.send(job,event))return;cursor=event.id();
                        if(Set.of("job.completed","job.partial","job.failed","job.cancelled").contains(event.type())){
                            // 비차단 output이 아직 준비되지 않았으면 마지막 프레임도 실제 인계까지 보존합니다.
                            while(!stopped.get()){replay.assertAccess(scope,job);writer.flushReady();wake.tryAcquire(Math.max(1,Math.min(1000,heartbeat.toMillis())),TimeUnit.MILLISECONDS);}
                            return;
                        }
                        continue;
                    }
                    // 종결과 이벤트 조회 사이 commit 경계도 다시 조회하여 빠진 종결을 찾습니다.
                    if(replay.terminal(scope,job)&&replay.next(scope,job,cursor,maximumBytes).isEmpty()){close();return;}
                    if(System.nanoTime()-lastHeartbeat>=heartbeat.toNanos()){
                        replay.assertAccess(scope,job);if(!writer.heartbeat())return;lastHeartbeat=System.nanoTime();
                    }
                    wake.tryAcquire(Math.max(1,Math.min(1000,heartbeat.toMillis())),TimeUnit.MILLISECONDS);
                }
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            catch(UniformNotFound denied){/* 유효기간/열람 소유권 상실 뒤 추가 프레임 없이 닫습니다. */}
            catch(RuntimeException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"SSE_HUB_FAILED",failure);}
            finally{close();release();}
        }
        @Override public void close(){
            if(!stopped.compareAndSet(false,true))return;
            writer.close();Thread current;synchronized(this){current=task;}
            if(current==null)release();else if(current!=Thread.currentThread())current.interrupt();
            try{async.complete();}catch(IllegalStateException alreadyClosed){/* 컨테이너 종료 callback과의 경쟁은 멱등 종료입니다. */}
        }
        void release(){if(released.compareAndSet(false,true)){subscriptions.remove(this);synchronized(SseHub.this){reserved--;}finished.countDown();}}
        @Override public void onComplete(AsyncEvent event){close();}
        @Override public void onTimeout(AsyncEvent event){close();}
        @Override public void onError(AsyncEvent event){SseFailureLog.record(System.getLogger(SseHub.class.getName()),"SSE_CONNECTION_DISCONNECTED",event.getThrowable());close();}
        @Override public void onStartAsync(AsyncEvent event){close();}
    }
    @Override public void close(){
        synchronized(this){closed=true;}var active=List.copyOf(subscriptions);active.forEach(Subscription::close);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        for(var subscription:active)try{if(!subscription.finished.await(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS))throw new IllegalStateException("SSE 재생 작업의 종료를 확인할 수 없습니다");}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("SSE 재생 종료 대기가 중단되었습니다",interrupted);}
    }
}
