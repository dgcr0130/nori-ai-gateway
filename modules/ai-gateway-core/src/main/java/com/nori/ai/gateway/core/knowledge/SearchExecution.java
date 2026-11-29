package com.nori.ai.gateway.core.knowledge;

import com.nori.ai.gateway.core.job.CancellationToken;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** CPU 실행과 대기를 함께 제한합니다. 취소된 대기는 executor queue에서 즉시 제거합니다. */
public final class SearchExecution implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    public SearchExecution(int parallelism,int queued){
        if(parallelism<1||queued<0)throw new IllegalArgumentException("검색 자원 예산이 잘못되었습니다");
        executor=new ThreadPoolExecutor(parallelism,parallelism,0,TimeUnit.MILLISECONDS,queued==0?new SynchronousQueue<>():new ArrayBlockingQueue<>(queued),Thread.ofPlatform().daemon().name("rag-cpu-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    }
    public <T>T execute(CancellationToken cancellation,Supplier<T> action){return execute(cancellation,action,false);}
    /** 이미 전역 N에서 접수한 Job만 호출합니다. queue 밖 대기는 최대 그 admitted Job 수이고 DB/CPU 슬롯을 잡지 않습니다. */
    public <T>T executeAdmitted(com.nori.ai.gateway.core.scope.VerifiedSystemScope scope,CancellationToken cancellation,Supplier<T> action){
        return execute(cancellation,action,scope.execution()!=null);
    }
    private <T>T execute(CancellationToken cancellation,Supplier<T> action,boolean admitted){
        cancellation.assertLive();var task=new FutureTask<T>(()->{cancellation.assertLive();return action.get();});
        for(;;){try{executor.execute(task);break;}catch(RejectedExecutionException full){
            if(!admitted||executor.isShutdown())throw new IllegalStateException("검색 실행·대기 예산이 포화되었습니다",full);
            long remaining=cancellation.localRemaining(Duration.ofMillis(100)).toMillis();if(remaining<=0)throw new IllegalStateException("검색 대기가 취소·만료되었습니다");
            try{Thread.sleep(Math.max(1,remaining));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("검색 대기가 중단되었습니다",interrupted);}
        }}
        try{for(;;){if(cancellation.localRemaining(Duration.ofDays(1)).isZero())throw new IllegalStateException("검색 대기가 취소·만료되었습니다");try{return task.get(Math.max(1,cancellation.localRemaining(Duration.ofMillis(100)).toMillis()),TimeUnit.MILLISECONDS);}catch(TimeoutException waiting){/* 남은 기한과 취소를 다시 확인합니다. */}}}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("검색 대기가 중단되었습니다",interrupted);}
        catch(ExecutionException failure){if(failure.getCause() instanceof RuntimeException runtime)throw runtime;throw new IllegalStateException("검색 실행에 실패했습니다",failure.getCause());}
        finally{if(!task.isDone())task.cancel(true);executor.remove(task);}
    }
    public int running(){return executor.getActiveCount();}
    public int queued(){return executor.getQueue().size();}
    @Override public void close(){for(var abandoned:executor.shutdownNow())if(abandoned instanceof Future<?> future)future.cancel(true);try{if(!executor.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("검색 실행기가 종료되지 않았습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("검색 종료가 중단되었습니다",interrupted);}}
}
