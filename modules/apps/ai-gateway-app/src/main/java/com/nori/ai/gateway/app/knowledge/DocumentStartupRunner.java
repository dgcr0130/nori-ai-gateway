package com.nori.ai.gateway.app.knowledge;

import static com.nori.ai.gateway.core.logging.DiagnosticLog.*;
import static java.lang.System.Logger.Level.*;
import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
import com.nori.ai.gateway.app.job.recovery.ReadinessPrecondition;
import com.nori.ai.gateway.app.security.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import com.nori.ai.gateway.integration.inference.*;
import org.springframework.core.env.Environment;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.function.Supplier;

public final class DocumentStartupRunner implements ReadinessPrecondition {
    private final GatewaySystemsProperties systems;private final DocumentIndexStore store;private final Supplier<DocumentSynchronization> synchronization;
    private final Optional<InferenceReadinessService> readiness;private final ScopeAssembler scopes;private final SecurityCredentialFiles credentials;
    private final LlmSettings settings;private final Environment environment;
    private com.nori.ai.gateway.app.config.RuntimeConfigRegistry configs;
    private com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository revisions;
    private DocumentKeywordIndex keywords;private DocumentExtractor extractor;
    public DocumentStartupRunner runtime(com.nori.ai.gateway.app.config.RuntimeConfigRegistry configs,com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository revisions,DocumentKeywordIndex keywords,DocumentExtractor extractor){this.configs=configs;this.revisions=revisions;this.keywords=keywords;this.extractor=extractor;return this;}
    private final DocumentCorpus.Limits limits;
    public DocumentStartupRunner(GatewaySystemsProperties systems,DocumentIndexStore store,Supplier<DocumentSynchronization> synchronization,
            Optional<InferenceReadinessService> readiness,ScopeAssembler scopes,SecurityCredentialFiles credentials,LlmSettings settings,Environment environment,DocumentCorpus.Limits limits) {
        this.systems=systems;this.store=store;this.synchronization=synchronization;this.readiness=readiness;this.scopes=scopes;this.credentials=credentials;this.settings=settings;this.environment=environment;
        this.limits=limits;
    }
    @Override public int order() { return 0; }
    @Override public void run() {
        if(configs!=null){runRevision();return;}
        try {
            for(var system:new TreeMap<>(systems.systems()).entrySet()) {
                var scope=scopes.forDocumentStartup(OwnerSystem.valueOf(system.getKey()),credentials);
                var sources=system.getValue().documents().stream().map(d->new DocumentCorpus.Source(d.bucket(),d.prefix(),Set.copyOf(d.requiredPermissions()))).toList();
                // 문서가 없는 독립 도구 시스템에는 S3·임베딩 자격과 요청을 요구하지 않습니다.
                // 이전 자료가 있으면 빈 새 묶음으로 전환하여 제거한 원천을 재사용하지 못하게 합니다.
                if(sources.isEmpty() && !store.hasActiveIndex(scope) && store.activeAnswers(scope).isEmpty())continue;
                var probe=readiness.orElseThrow().refresh();
                if(probe.state()!=OpenAiReadinessProbe.State.READY || probe.embeddingDimension()==null)throw new PreparationFailed();
                String fingerprint=fingerprint(sources,limits);
                synchronization.get().synchronize(scope,sources,limits,settings.embeddingModel(),fingerprint,probe.embeddingDimension());
            }
        } catch(RuntimeException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(DocumentStartupRunner.class.getName()),"DOCUMENT_STARTUP_RUNNER_FAILED",failure); throw new PreparationFailed(); }
    }
    private void runRevision(){
        String revision=revisions.snapshot().revision();
        if(revision==null){if(systems.systems().values().stream().allMatch(system->system.documents().isEmpty()))return;throw new PreparationFailed();}
        var stored=SchemaContracts.JSON.readTree(revisions.revisionDocument(revision)).path("systems");
        boolean noSources=stored.isObject()&&stored.properties().stream().allMatch(entry->entry.getValue().path("documents").isMissingNode()||entry.getValue().path("documents").isArray()&&entry.getValue().path("documents").isEmpty());
        if(noSources&&stored.propertyNames().equals(systems.systems().keySet())&&systems.systems().keySet().stream().allMatch(system->{var scope=scopes.forDocumentStartup(OwnerSystem.valueOf(system),credentials);return !store.hasActiveIndex(scope)&&store.activeAnswers(scope).isEmpty();}))return;
        // 하나의 batch 전체가 같은 저장 revision/client/profile을 사용합니다.
        try(var handle=configs.acquireRevision(revision)){
            var bundle=handle.bundle();var env=bundle.environment();var selected=bundle.systems();
            var batchLimits=new DocumentCorpus.Limits(env.getProperty("ai.gateway.documents.maxFileBytes",Integer.class,1048576),env.getProperty("ai.gateway.documents.childMaxChars",Integer.class,200),env.getProperty("ai.gateway.documents.parentMaxChars",Integer.class,450),env.getProperty("ai.gateway.documents.headingMaxChars",Integer.class,60));
            try(var objects=new com.nori.ai.gateway.app.config.DocumentConfiguration().documentObjectStore(selected,env)){
                for(var system:new TreeMap<>(selected.systems()).entrySet()){
                    var scope=scopes.forDocumentStartup(OwnerSystem.valueOf(system.getKey()),credentials);
                    var sources=system.getValue().documents().stream().map(d->new DocumentCorpus.Source(d.bucket(),d.prefix(),Set.copyOf(d.requiredPermissions()))).toList();
                    if(sources.isEmpty()&&!store.hasActiveIndex(scope)&&store.activeAnswers(scope).isEmpty())continue;
                    var space=bundle.embeddingSpace().orElseThrow(PreparationFailed::new);var client=bundle.inference().orElseThrow(PreparationFailed::new);
                    String fingerprint=documentFingerprint(sources,batchLimits,env);
                    var model=bundle.embeddingProfile().orElseThrow(PreparationFailed::new).serverModel();
                    new DocumentSynchronization(objects,extractor,store,keywords,client).synchronize(scope,sources,batchLimits,model,fingerprint,space.dimension(),space,revision);
                }
            }
        }catch(RuntimeException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"DOCUMENT_STARTUP_RUNNER_FAILED",failure);throw new PreparationFailed();}
    }
    private static String documentFingerprint(List<DocumentCorpus.Source> sources,DocumentCorpus.Limits limits,Environment environment){
        var normalized=sources.stream().map(s->Map.of("bucket",s.bucket(),"prefix",s.prefix(),"permissions",new TreeSet<>(s.permissions()))).toList();
        return EmbeddingSpace.digest(SchemaContracts.JSON.writeValueAsString(ordered(Map.of("sources",normalized,"limits",limits,"mask","mask-v1","s3Endpoint",environment.getProperty("ai.gateway.documents.s3Endpoint","")))));
    }
    private String fingerprint(List<DocumentCorpus.Source> sources,DocumentCorpus.Limits limits) {
        return documentFingerprint(sources,limits,environment);
    }
    private static Object ordered(Object value) {
        if(value instanceof Map<?,?> map) { var sorted=new TreeMap<String,Object>();map.forEach((key,item)->sorted.put(key.toString(),ordered(item)));return sorted; }
        if(value instanceof List<?> list)return list.stream().map(DocumentStartupRunner::ordered).toList();
        return value;
    }
}
