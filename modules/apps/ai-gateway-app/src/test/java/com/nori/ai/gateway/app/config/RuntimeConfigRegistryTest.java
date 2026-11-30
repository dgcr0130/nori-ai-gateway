package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.core.job.JobExecution;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeConfigRegistryTest {
    private final RuntimeConfigRepository repository=mock(RuntimeConfigRepository.class);
    private void stored(String id){String value="{}",hash=RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(Map.of()));when(repository.executionRevision(id)).thenReturn(new RuntimeConfigRepository.ExecutionRevision(value,hash,value,hash));when(repository.executionObjectsReferenced(id)).thenReturn(true);}
    private JobExecution execution(String revision){return new JobExecution("job","owner",1,revision,1);}
    @Test void fatalBuilderFailureDoesNotLeaveAnUnfinishedFlightAndCanRetry(){
        stored("fatal");var failure=new AssertionError("fixture-builder-error");var attempts=new AtomicInteger();var bundle=mock(RuntimeConfigRegistry.Bundle.class);
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String id,Map<String,Object> gateway,Map<String,Object> resources){if(attempts.getAndIncrement()==0)throw failure;return bundle;}};
        try(var registry=new RuntimeConfigRegistry(repository,factory)){
            assertThatThrownBy(()->registry.acquire(execution("fatal"))).isSameAs(failure);
            // 소유자가 이미 끝났으므로 대기 중인 single-flight가 남아서는 안 됩니다.
            assertThat(registry.referencedRevisions()).isZero();
            try(var handle=registry.acquire(execution("fatal"))){assertThat(handle.bundle()).isSameAs(bundle);}
            assertThat(attempts).hasValue(2);
        }
        verify(bundle).close();
    }
    @Test void concurrentAndSequentialJobsReuseOneBundleUntilDurableReferencesEnd()throws Exception{
        stored("A");var made=new AtomicInteger();var bundle=mock(RuntimeConfigRegistry.Bundle.class);
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String id,Map<String,Object> gateway,Map<String,Object> resources){made.incrementAndGet();return bundle;}};
        try(var registry=new RuntimeConfigRegistry(repository,factory);var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var barrier=new CyclicBarrier(5);var futures=new ArrayList<Future<?>>();for(int i=0;i<5;i++)futures.add(executor.submit(()->{barrier.await();try(var handle=registry.acquire(execution("A"))){assertThat(handle.bundle()).isSameAs(bundle);}return null;}));for(var future:futures)future.get();
            for(int i=0;i<5;i++)try(var handle=registry.acquire(execution("A"))){assertThat(handle.bundle()).isSameAs(bundle);}
            assertThat(made).hasValue(1);verify(bundle,never()).close();when(repository.executionObjectsReferenced("A")).thenReturn(false);registry.evictUnused();verify(bundle,times(1)).close();assertThat(registry.referencedRevisions()).isZero();
        }verify(bundle,times(1)).close();
    }
    @Test void slowRevisionConstructionDoesNotBlockAnotherRevision()throws Exception{
        stored("slow");stored("fast");var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String id,Map<String,Object> gateway,Map<String,Object> resources){if(id.equals("slow")){entered.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}}return mock(RuntimeConfigRegistry.Bundle.class);}};
        try(var registry=new RuntimeConfigRegistry(repository,factory);var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var slow=executor.submit(()->{try(var handle=registry.acquire(execution("slow"))){return handle.bundle();}});assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            var fast=executor.submit(()->{try(var handle=registry.acquire(execution("fast"))){return handle.bundle();}});assertThat(fast.get(10,TimeUnit.SECONDS)).isNotNull();release.countDown();assertThat(slow.get()).isNotNull();
        }finally{release.countDown();}
    }
    @SuppressWarnings("unchecked") private CompletableFuture<?> flight(RuntimeConfigRegistry registry,String revision)throws Exception{
        var field=RuntimeConfigRegistry.class.getDeclaredField("entries");field.setAccessible(true);
        return ((Map<String,CompletableFuture<?>>)field.get(registry)).get(revision);
    }
    private void joined(CompletableFuture<?> flight)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(flight.getNumberOfDependents()==0&&System.nanoTime()<deadline)Thread.sleep(5);
        assertThat(flight.getNumberOfDependents()).as("같은 생성 future에 실제 join한 대기자").isPositive();
    }
    @Test void fatalFailureReachesExistingWaitersAndTheNextOwnerCanRetry()throws Exception{
        stored("A");var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var attempts=new AtomicInteger();var failure=new AssertionError("fixture-fatal-owner");var bundle=mock(RuntimeConfigRegistry.Bundle.class);
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String id,Map<String,Object> gateway,Map<String,Object> resources){if(attempts.getAndIncrement()==0){entered.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}throw failure;}return bundle;}};
        try(var registry=new RuntimeConfigRegistry(repository,factory);var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var owner=executor.submit(()->registry.acquire(execution("A")));assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var existing=flight(registry,"A");var waiter=executor.submit(()->registry.acquire(execution("A")));joined(existing);release.countDown();
            assertThatThrownBy(()->owner.get(5,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCause(failure);
            assertThatThrownBy(()->waiter.get(5,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasRootCause(failure);
            assertThat(registry.referencedRevisions()).isZero();
            try(var handle=registry.acquire(execution("A"))){assertThat(handle.bundle()).isSameAs(bundle);}
            assertThat(attempts).hasValue(2);
        }finally{release.countDown();}
        verify(bundle).close();
    }
    @Test void closeReleasesWaitersAndClosesALateBundleOnceWithoutPublishingIt()throws Exception{
        stored("A");var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var bundle=mock(RuntimeConfigRegistry.Bundle.class);
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String id,Map<String,Object> gateway,Map<String,Object> resources){entered.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return bundle;}};
        var registry=new RuntimeConfigRegistry(repository,factory);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var owner=executor.submit(()->registry.acquire(execution("A")));assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var existing=flight(registry,"A");var waiter=executor.submit(()->registry.acquire(execution("A")));joined(existing);
            registry.close();assertThat(registry.referencedRevisions()).isZero();
            assertThatThrownBy(()->waiter.get(5,TimeUnit.SECONDS)).hasRootCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->registry.acquire(execution("A"))).isInstanceOf(IllegalStateException.class);
            verify(bundle,never()).close();release.countDown();
            assertThatThrownBy(()->owner.get(5,TimeUnit.SECONDS)).hasRootCauseInstanceOf(IllegalStateException.class);
            registry.close();verify(bundle,times(1)).close();
        }finally{release.countDown();registry.close();}
    }
    @Test void closeAttemptsEveryCompletedBundleAndPreservesCleanupFailures(){
        stored("A");stored("B");var first=mock(RuntimeConfigRegistry.Bundle.class);var second=mock(RuntimeConfigRegistry.Bundle.class);
        var failure=new IllegalStateException("fixture-close-A");var other=new IllegalStateException("fixture-close-B");doThrow(failure).when(first).close();doThrow(other).when(second).close();
        var factory=new RuntimeConfigRegistry.Factory(){public RuntimeConfigRegistry.Bundle create(String id,Map<String,Object> gateway,Map<String,Object> resources){return id.equals("A")?first:second;}};
        var registry=new RuntimeConfigRegistry(repository,factory);
        try(var handle=registry.acquire(execution("A"))){assertThat(handle.bundle()).isSameAs(first);}
        try(var handle=registry.acquire(execution("B"))){assertThat(handle.bundle()).isSameAs(second);}
        assertThatThrownBy(registry::close).satisfies(actual->{assertThat(actual).isIn(failure,other);assertThat(actual.getSuppressed()).containsExactly(actual==failure?other:failure);});
        registry.close();verify(first,times(1)).close();verify(second,times(1)).close();
    }
}
