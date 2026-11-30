package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.core.job.JobExecution;
import com.nori.ai.gateway.core.llm.ClassificationService;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.util.*;

/** 작업의 저장 revision으로만 묶음을 확보합니다. 활성 포인터나 ThreadLocal을 입력으로 사용하지 않습니다. */
public final class RuntimeConfigRegistry implements AutoCloseable {
    public interface Bundle extends AutoCloseable {
        GatewaySystemsProperties systems();
        Optional<ClassificationService> classifier();
        com.nori.ai.gateway.core.job.InferenceMode mode();
        com.nori.ai.gateway.core.job.WorkflowExecutor workflow();
        default Optional<com.nori.ai.gateway.core.port.InferenceClient> inference(){return Optional.empty();}
        default org.springframework.core.env.Environment environment(){throw new IllegalStateException("저장 설정 환경이 없습니다");}
        default Optional<com.nori.ai.gateway.core.llm.EmbeddingProfile> embeddingProfile(){return Optional.empty();}
        default Optional<com.nori.ai.gateway.core.knowledge.EmbeddingSpace> embeddingSpace(){return Optional.empty();}
        default com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.Observation probe(){throw new IllegalStateException("저장 모델 준비 관측이 없습니다");}
        default Reference bindKnowledge(com.nori.ai.gateway.core.scope.VerifiedSystemScope scope){return ()->{};}
        default Reference bindKnowledge(com.nori.ai.gateway.core.scope.VerifiedSystemScope scope,com.nori.ai.gateway.core.job.CancellationToken cancellation){return bindKnowledge(scope);}
        @Override void close();
    }
    public interface Reference extends AutoCloseable {@Override void close();}
    public interface Factory {
        Bundle create(String revision,Map<String,Object> gateway,Map<String,Object> resources);
        default Map<String,Object> resources(Map<String,Object> gateway){return resourceSnapshot();}
    }
    private static final class Entry { final Bundle bundle;int references;boolean retired;Entry(Bundle bundle){this.bundle=bundle;} }
    public final class Handle implements AutoCloseable {
        private final String revision;private final Entry entry;private boolean closed;
        private Handle(String revision,Entry entry){this.revision=revision;this.entry=entry;}
        public Bundle bundle(){if(closed)throw new IllegalStateException("설정 참조가 종료되었습니다");return entry.bundle;}
        @Override public void close(){synchronized(entry){if(closed)return;closed=true;entry.references--;}retireUnused(revision,entry);}
    }
    private final RuntimeConfigRepository repository;private final Factory factory;
    private final java.util.concurrent.ConcurrentHashMap<String,java.util.concurrent.CompletableFuture<Entry>> entries=new java.util.concurrent.ConcurrentHashMap<>();
    private final Object lifecycle=new Object();private boolean closed;
    public RuntimeConfigRegistry(RuntimeConfigRepository repository,Factory factory){this.repository=repository;this.factory=factory;}
    public Handle acquire(JobExecution execution){
        return acquireRevision(execution.configRevision());
    }
    /** 준비·문서·검토의 신뢰된 내부 호출도 가짜 Job 없이 저장 revision의 동일 묶음을 확보합니다. */
    public Handle acquireRevision(String revision){
        for(;;){var created=new java.util.concurrent.CompletableFuture<Entry>();java.util.concurrent.CompletableFuture<Entry> future;
        synchronized(lifecycle){if(closed)throw new IllegalStateException("설정 저장소가 종료되었습니다");future=entries.putIfAbsent(revision,created);}
        if(future==null){future=created;try{var stored=repository.executionRevision(revision);
            var gateway=SchemaContracts.JSON.readValue(stored.document(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
            if(!RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(gateway)).equals(stored.contentHash()))throw new IllegalStateException("저장 설정 지문이 일치하지 않습니다");
            var resources=SchemaContracts.JSON.readValue(stored.bundle(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
            if(!RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(resources)).equals(stored.bundleHash()))throw new IllegalStateException("저장 실행 묶음 지문이 다릅니다");
            var entry=new Entry(factory.create(revision,com.nori.ai.gateway.core.job.JobRequestInput.immutableFields(gateway),com.nori.ai.gateway.core.job.JobRequestInput.immutableFields(resources)));
            synchronized(lifecycle){if(!closed)created.complete(entry);}
            if(!created.isDone()||created.isCompletedExceptionally()){
                var failure=new IllegalStateException("종료된 설정 저장소에 묶음을 게시할 수 없습니다");
                try{entry.bundle.close();}catch(RuntimeException|Error cleanup){failure.addSuppressed(cleanup);}throw failure;
            }
        }catch(RuntimeException|Error failure){created.completeExceptionally(failure);entries.remove(revision,created);throw failure;}
        }
        var entry=future.join();synchronized(lifecycle){if(closed)throw new IllegalStateException("설정 저장소가 종료되었습니다");synchronized(entry){if(entry.retired)continue;entry.references++;return new Handle(revision,entry);}}}
    }
    public int referencedRevisions(){return entries.size();}
    private void retireUnused(String revision,Entry entry){
        synchronized(entry){if(entry.references!=0||entry.retired)return;}
        if(repository.executionObjectsReferenced(revision))return;
        boolean close=false;synchronized(entry){if(entry.references==0&&!entry.retired){entry.retired=true;entries.remove(revision);close=true;}}
        if(close)entry.bundle.close();
    }
    public void evictUnused(){entries.forEach((id,future)->{if(future.isDone()&&!future.isCompletedExceptionally())retireUnused(id,future.join());});}
    /** P08 준비 주체가 활성화/접수 전에 호출합니다. 이미 결속된 revision의 내용 교체는 저장소가 거절합니다. */
    public void prepare(String revision){var gateway=SchemaContracts.JSON.readValue(repository.revisionDocument(revision),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});var payload=factory.resources(gateway);repository.prepareExecutionBundle(revision,SchemaContracts.JSON.writeValueAsString(payload),RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(payload)));}
    public static Map<String,Object> resourceSnapshot(){return Map.of("version",1,"classify",JobConfiguration.resource(JobConfiguration.CLASSIFY_PROMPT),"compose",JobConfiguration.resource(com.nori.ai.gateway.app.job.WorkflowExecutionConfiguration.COMPOSE_PROMPT),"grounded",com.nori.ai.gateway.core.llm.GroundedFacts.prompt());}
    @Override public void close(){
        final List<java.util.concurrent.CompletableFuture<Entry>> values;
        synchronized(lifecycle){if(closed)return;closed=true;values=List.copyOf(entries.values());entries.clear();
            // 대기자는 즉시 닫고 진행 중 생성자는 반환한 묶음을 직접 정리합니다.
            for(var future:values)if(!future.isDone())future.completeExceptionally(new IllegalStateException("설정 저장소가 종료되었습니다"));}
        Throwable failure=null;
        for(var future:values)if(!future.isCompletedExceptionally()){
            var entry=future.join();synchronized(entry){if(entry.retired)continue;entry.retired=true;}
            try{entry.bundle.close();}catch(RuntimeException|Error cleanup){if(failure==null)failure=cleanup;else if(failure!=cleanup)failure.addSuppressed(cleanup);}
        }
        if(failure instanceof RuntimeException runtime)throw runtime;if(failure instanceof Error error)throw error;
    }
}
