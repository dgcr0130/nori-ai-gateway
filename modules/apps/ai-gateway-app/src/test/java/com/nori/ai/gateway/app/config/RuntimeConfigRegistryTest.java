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
}
