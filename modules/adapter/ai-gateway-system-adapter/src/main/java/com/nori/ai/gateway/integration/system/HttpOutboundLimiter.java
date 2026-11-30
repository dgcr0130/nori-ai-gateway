package com.nori.ai.gateway.integration.system;

import com.nori.ai.gateway.core.job.CancellationToken;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import java.net.http.HttpClient;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.*;
import java.util.function.Function;

/** 한 Gateway 인스턴스의 실제 HTTP 자원입니다. TC 원격 handler 정원을 소유하지 않습니다. */
public final class HttpOutboundLimiter implements AutoCloseable {
    public record Limits(int concurrent,int queued,Duration waitLimit){public Limits{if(concurrent<1||queued<0||waitLimit==null||waitLimit.isNegative()||waitLimit.isZero())throw new IllegalArgumentException("HTTP 송신 정원이 잘못되었습니다");}}
    public static final class Busy extends RuntimeException {}
    public static final class Expired extends RuntimeException {}
    // 현재 정본 조회는 DB를 기다릴 수 있으므로 VT carrier를 고정하는 monitor를 보유하지 않습니다.
    private static final class Pool {int active;Limits limits;final ArrayDeque<Object> waiting=new ArrayDeque<>();final ReentrantLock lock=new ReentrantLock();final Condition changed=lock.newCondition();}
    public final class Permit implements AutoCloseable {private final Pool pool;private volatile boolean closed;private volatile HttpClient client;private Permit(Pool pool){this.pool=pool;live.add(this);}
        @Override public void close(){pool.lock.lock();try{if(closed)return;closed=true;pool.active--;live.remove(this);pool.changed.signalAll();}finally{pool.lock.unlock();}}
    }
    private record Pending(HttpClient client,Permit permit){}
    private final ConcurrentMap<OwnerSystem,Pool> pools=new ConcurrentHashMap<>();
    private final Function<OwnerSystem,Optional<Limits>> current;
    private final Set<Pending> pending=ConcurrentHashMap.newKeySet();
    private final Set<Permit> live=ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService cleaner;private volatile boolean closed;
    public HttpOutboundLimiter(){this(system->Optional.empty());}
    public HttpOutboundLimiter(Function<OwnerSystem,Optional<Limits>> current){this.current=current;}
    public Permit acquire(OwnerSystem system,SystemQuerySettings.Endpoint endpoint,CancellationToken cancellation,Instant deadline,Clock clock){
        var pool=pools.computeIfAbsent(system,key->new Pool());Object ticket=new Object();
        var frozen=new Limits(endpoint.maxConcurrentRequestsPerInstance(),endpoint.maxQueuedRequests(),endpoint.queueWaitLimit());
        long remaining=Math.min(endpoint.queueWaitLimit().toNanos(),Math.max(0,Duration.between(clock.instant(),deadline).toNanos()));long end=System.nanoTime()+remaining;
        try{while(!pool.lock.tryLock(Math.min(250_000_000L,Math.max(1,end-System.nanoTime())),TimeUnit.NANOSECONDS)){
            if(closed||cancellation.reason().isPresent()||!clock.instant().isBefore(deadline)||end-System.nanoTime()<=0)throw new Expired();
        }}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new Expired();}
        try{
            pool.limits=current.apply(system).orElse(frozen);
            if(closed)throw new IllegalStateException("HTTP 송신이 종료 중입니다");
            if(Thread.currentThread().isInterrupted()||cancellation.reason().isPresent()||!clock.instant().isBefore(deadline)||end-System.nanoTime()<=0)throw new Expired();
            if(pool.waiting.isEmpty()&&pool.active<pool.limits.concurrent())return reserve(pool);
            if(pool.waiting.size()>=pool.limits.queued())throw new Busy();pool.waiting.addLast(ticket);
            try{for(;;){
                if(closed||Thread.currentThread().isInterrupted()||cancellation.reason().isPresent()||!clock.instant().isBefore(deadline)||end-System.nanoTime()<=0)throw new Expired();
                if(pool.waiting.peekFirst()==ticket){pool.limits=current.apply(system).orElse(frozen);if(pool.active<pool.limits.concurrent()){pool.waiting.removeFirst();pool.changed.signalAll();return reserve(pool);}}
                try{pool.changed.awaitNanos(Math.min(250_000_000L,Math.max(1,end-System.nanoTime())));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new Expired();}
            }}finally{if(pool.waiting.remove(ticket))pool.changed.signalAll();}
        }finally{pool.lock.unlock();}
    }
    private synchronized Permit reserve(Pool pool){if(closed)throw new IllegalStateException("HTTP 송신이 종료 중입니다");pool.active++;return new Permit(pool);}
    /** Future/소켓 취소만으로 반환하지 않고 JDK client의 실제 종료를 관측합니다. */
    public synchronized boolean attach(HttpClient client,Permit permit){permit.client=client;if(closed||permit.closed){client.shutdownNow();return false;}return true;}
    public void releaseWhenTerminated(HttpClient client,Permit permit){
        if(client.isTerminated()){permit.close();return;}
        synchronized(this){if(!closed){pending.add(new Pending(client,permit));if(cleaner==null){cleaner=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("gateway-http-close").factory());cleaner.scheduleWithFixedDelay(this::collect,0,100,TimeUnit.MILLISECONDS);}return;}}
        client.shutdownNow();boolean interrupted=Thread.interrupted();try{if(client.awaitTermination(Duration.ofSeconds(5)))permit.close();else throw new IllegalStateException("종료 후 실제 HTTP client 정리가 확인되지 않았습니다");}catch(InterruptedException failure){interrupted=true;throw new IllegalStateException("HTTP client 종료 확인 중단",failure);}finally{if(interrupted)Thread.currentThread().interrupt();}
    }
    private void collect(){for(var value:pending)if(value.client().isTerminated()&&pending.remove(value))value.permit().close();if(pending.isEmpty())synchronized(this){if(pending.isEmpty()&&cleaner!=null){cleaner.shutdown();cleaner=null;}}}
    public void changed(){pools.values().forEach(pool->{pool.lock.lock();try{pool.changed.signalAll();}finally{pool.lock.unlock();}});}
    public Map<String,Object> snapshot(){var result=new TreeMap<String,Object>();pools.forEach((system,pool)->{pool.lock.lock();try{result.put(system.name(),Map.of("instanceOwned",true,"activeHttp",pool.active,"queuedHttp",pool.waiting.size(),"desiredHttp",pool.limits==null?0:pool.limits.concurrent()));}finally{pool.lock.unlock();}});return Collections.unmodifiableMap(result);}
    @Override public void close(){List<Permit> stopping;synchronized(this){closed=true;stopping=List.copyOf(live);}changed();stopping.forEach(value->{if(value.client==null)value.close();else value.client.shutdownNow();});long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while((!pending.isEmpty()||!live.isEmpty())&&System.nanoTime()<end){collect();live.forEach(value->{if(value.client!=null&&value.client.isTerminated())value.close();});if(!pending.isEmpty()||!live.isEmpty())try{Thread.sleep(10);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}}
        ScheduledExecutorService previous;synchronized(this){previous=cleaner;cleaner=null;}if(previous!=null){previous.shutdownNow();try{if(!previous.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("HTTP 정리 소비자의 종료 미확인");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("HTTP 정리 소비자 종료 중단",interrupted);}}
        if(!pending.isEmpty()||!live.isEmpty())throw new IllegalStateException("실제 HTTP client 종료가 확인되지 않았습니다");
    }
}
