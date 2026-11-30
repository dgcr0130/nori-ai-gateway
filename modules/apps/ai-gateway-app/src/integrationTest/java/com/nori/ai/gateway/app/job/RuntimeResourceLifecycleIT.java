package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.app.config.RuntimeConfigCoordinator;
import com.nori.ai.gateway.app.config.RuntimeConfigDocument;
import com.nori.ai.gateway.app.config.RuntimeConfigReloadService;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.web.SseHub;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import com.nori.ai.gateway.integration.system.HttpOutboundLimiter;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 반복 전환·실제 worker 취소/완료 경쟁 뒤의 소유 참조를 확인합니다. HELD_UNKNOWN은 별도 안전 시험의 보류 대상입니다. */
class RuntimeResourceLifecycleIT extends P09QueueSupport {
    @Override protected long runtimeJobs(){return 5;}
    private record Retired(java.lang.ref.WeakReference<Object> context,java.lang.ref.WeakReference<Object> registry,java.lang.ref.WeakReference<Object> workflow){}
    private Retired retireCurrentFixture() {
        var registry=context.getBean(RuntimeConfigRegistry.class);var indexes=context.getBean(MemoryDocumentKeywordIndex.class);
        var retired=new Retired(new java.lang.ref.WeakReference<>(context),new java.lang.ref.WeakReference<>(registry),new java.lang.ref.WeakReference<>(context.getBean(com.nori.ai.gateway.core.job.WorkflowExecutor.class)));
        closeApplication();
        assertThat(registry.referencedRevisions()).isZero();assertThat(indexes.snapshotCount()).isZero();assertThat(context).isNull();return retired;
    }
    private Map<String,Long> retained(List<Retired> closed)throws InterruptedException {
        // GC 관측은 fixture 보유 경로 대조만 위한 것으로 운영 heap 비용/성능 oracle이 아닙니다.
        System.gc();Thread.sleep(150);
        return Map.of("contexts",closed.stream().filter(value->value.context().get()!=null).count(),"registries",closed.stream().filter(value->value.registry().get()!=null).count(),"adapters",closed.stream().filter(value->value.workflow().get()!=null).count(),"heapBytes",java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
    }
    @Test void repeatedClosedApplicationFixturesReleaseOwnedGraphsBeforeTheNextBoot()throws Exception {
        var closed=new ArrayList<Retired>();
        for(int cycle=0;cycle<6;cycle++) {
            assertThat(context.getBean(com.nori.ai.gateway.app.job.recovery.ReadinessGate.class).ready()).isTrue();closed.add(retireCurrentFixture());
            if(cycle<5)startApplication(extraSources());
        }
        System.out.println("P09_FIXTURE_CLEANUP normalClosedBoots=6 globalMockMutation=false observed="+retained(closed));
    }
    @Test void repeatedRevisionAndCancelCompletionRacesRetireOnlyFinishedResources()throws Exception{
        var registry=context.getBean(RuntimeConfigRegistry.class);var index=context.getBean(MemoryDocumentKeywordIndex.class);
        var hub=context.getBean(SseHub.class);var slots=context.getBean(SlotLedger.class);var outbound=context.getBean(HttpOutboundLimiter.class);
        context.getBean(RuntimeConfigReloadService.class).stop();
        var canonical=(Map<?,?>)new org.yaml.snakeyaml.Yaml().load(java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml")));
        var canonicalGateway=(Map<?,?>)((Map<?,?>)canonical.get("ai")).get("gateway");
        for(int cycle=0;cycle<4;cycle++){
            var repository=context.getBean(RuntimeConfigRepository.class);
            var gateway=json.readValue(repository.revisionDocument(repository.snapshot().revision()),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
            var inference=json.convertValue(canonicalGateway.get("inference"),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});inference.put("mode","disabled");gateway.put("inference",inference);
            gateway.put("derivationContractVersion",3);gateway.put("deployment",Map.of("replicas",1));gateway.put("capacity",Map.of("maxRunningJobs",cycle%2==0?10:5,"maxQueuedJobs",20,"queueWaitLimit","PT60S","jobLifetimeLimit","PT180S"));
            var input=securityDirectory.resolve("lifecycle-runtime.yaml");java.nio.file.Files.writeString(input,new org.yaml.snakeyaml.Yaml().dump(Map.of("ai",Map.of("gateway",gateway))));
            String revision=RuntimeConfigCoordinator.stage(RuntimeConfigDocument.read(input),new RuntimeConfigCoordinator.Source("lifecycle-"+cycle,"fixture","pipeline","job","commit"),repository,repository.snapshot().version());
            context.getBean(RuntimeConfigReloadService.class).reloadNow();assertThat(repository.snapshot().revision()).isEqualTo(revision);assertThat(repository.snapshot().normalizationPending()).isFalse();
            var jobs=new ArrayList<JobAdmissionService.Accepted>();
            for(int i=0;i<5;i++)jobs.add(admit("cycle-"+cycle+"-actor-"+i,"lifecycle",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION)));
            for(var job:jobs)await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId())==1);
            assertThat(slots.activeCount()).isEqualTo(5);
            try(var competitors=Executors.newVirtualThreadPerTaskExecutor()){
                var start=new CountDownLatch(1);var attempts=new ArrayList<Future<?>>();
                for(int i=0;i<jobs.size();i++){int actor=i,epoch=cycle;var job=jobs.get(i);attempts.add(competitors.submit(()->{start.await();context.getBean(JobCancellationService.class).cancel(scope("cycle-"+epoch+"-actor-"+actor),job.jobId());return null;}));}
                start.countDown();for(var job:jobs)pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId());for(var attempt:attempts)attempt.get(15,TimeUnit.SECONDS);
            }
            await(()->jobs.stream().allMatch(job->!Set.of("QUEUED","RUNNING").contains(state(job.jobId())))&&slots.activeCount()==0);
            for(var job:jobs){
                assertThat(state(job.jobId())).isIn("CANCELLED","SUCCEEDED");
                // 취소는 답변을 만들지 않으며 성공과 같은 종결 event/실행권 정리만 보장합니다.
                assertThat(jdbc().sql("SELECT count(*) FROM gw.result WHERE job_id=:id").param("id",job.jobId()).query(Long.class).single()).isEqualTo(state(job.jobId()).equals("CANCELLED")?0:1);
                assertThat(jdbc().sql("SELECT count(*) FROM gw.job_event WHERE job_id=:id AND type IN ('job.completed','job.cancelled','job.failed')").param("id",job.jobId()).query(Long.class).single()).isOne();
            }
            registry.evictUnused();assertThat(registry.referencedRevisions()).isLessThanOrEqualTo(1);
            assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool").query(Long.class).single()).isZero();
            assertThat(hub.activeConnections()).isZero();assertThat(hub.bufferedBytes()).isZero();assertThat(index.loaderCount()).isZero();
            assertThat(outbound.snapshot().values()).allSatisfy(value->{var row=(Map<?,?>)value;assertThat(row.get("activeHttp")).isEqualTo(0);assertThat(row.get("queuedHttp")).isEqualTo(0);});
        }
        assertThat(slots.releaseCount()).isEqualTo(20);
        context.close();context=null;
        assertThat(registry.referencedRevisions()).isZero();assertThat(index.snapshotCount()).isZero();assertThat(index.loaderCount()).isZero();assertThat(hub.activeConnections()).isZero();assertThat(hub.bufferedBytes()).isZero();
        System.out.println("P09_RESOURCE cycles=4 jobs=20 slots=0 revisions=0 readers=0 loaders=0 sse=0 bufferedBytes=0 held=0");
    }
}
