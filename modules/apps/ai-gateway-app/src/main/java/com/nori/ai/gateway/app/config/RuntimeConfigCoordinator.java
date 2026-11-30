package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener;
import com.nori.ai.gateway.integration.inference.*;
import java.util.*;

/** 준비 I/O와 활성 CAS를 분리합니다. Gateway 전환에 TC 배포나 ACK를 요구하지 않습니다. */
public final class RuntimeConfigCoordinator {
    public record Source(String requestId,String project,String pipeline,String job,String commit) {}
    @FunctionalInterface public interface Preparation {Runnable prepare(String revision,RuntimeConfigRegistry.Bundle bundle);}
    private final RuntimeConfigRepository repository;private final RuntimeConfigRegistry registry;
    private final Preparation preparation;private final Optional<InferenceReadinessService> readiness;
    private final org.springframework.context.ApplicationEventPublisher events;
    private volatile String observed;
    private Runnable httpChanges=()->{};
    public RuntimeConfigCoordinator httpChanges(Runnable callback){httpChanges=callback;return this;}
    public RuntimeConfigCoordinator(RuntimeConfigRepository repository,RuntimeConfigRegistry registry,Preparation preparation,
            Optional<InferenceReadinessService> readiness,org.springframework.context.ApplicationEventPublisher events){
        this.repository=repository;this.registry=registry;this.preparation=preparation;this.readiness=readiness;this.events=events;
    }
    public synchronized String apply(RuntimeConfigDocument input,Source source) throws java.io.IOException {
        String revision=stage(input,source,repository,repository.snapshot().version());reconcile();return revision;
    }
    /** CLI가 동일 정본을 한 번 검증·등록하고 새 전환 ID를 게시하는 유일한 쓰기 진입점입니다. */
    public static String stage(RuntimeConfigDocument input,Source source,RuntimeConfigRepository repository,long expectedVersion) throws java.io.IOException {
        if(input.derivationVersion()!=3)throw new IllegalArgumentException("새 적용에는 Gateway 계약3이 필요합니다");
        var generated=RuntimeConfigGenerator.generate(input);
        var gateway=new LinkedHashMap<>(RuntimeConfigDocument.child(RuntimeConfigDocument.child(generated.gateway(),"ai"),"gateway"));gateway.remove("runtime");
        String document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(gateway);
        var limits=RuntimeConfigGenerator.pools(gateway);limits.remove("JOB");limits.remove("ADMISSION");
        String empty=RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(Map.of()));
        repository.prepare(new RuntimeConfigRepository.Revision(generated.revision(),generated.normalizedSha256(),document,
            source.project(),source.pipeline(),source.job(),source.commit(),generated.normalizedSha256(),empty,empty,empty,"gateway-only-v3",input.capacity().running(),
            Math.addExact((long)input.capacity().running(),input.capacity().queued()),input.capacity().queueWait().getSeconds(),input.capacity().lifetime().getSeconds(),limits));
        if(!repository.requestGateway(source.requestId(),expectedVersion,generated.revision()))throw new IllegalStateException("설정 의도의 기준 버전이 변경되었습니다");
        return generated.revision();
    }
    public synchronized void reconcile(){
        var expected=repository.snapshot();
        if(!"PREPARE_REQUESTED".equals(expected.stage())){refreshCurrent();return;}
        var operation=repository.operationDetails(expected.operation());String revision=(String)operation.get("target_revision");
        var document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(repository.revisionDocument(revision));
        if(document.path("derivationContractVersion").asInt(0)!=3){refreshCurrent();return;}
        try {
            registry.prepare(revision);
            try(var handle=registry.acquireRevision(revision)){
                var bundle=handle.bundle();
                if(bundle.mode()==com.nori.ai.gateway.core.job.InferenceMode.ENABLED&&bundle.probe().state()!=OpenAiReadinessProbe.State.READY)
                    throw new IllegalStateException("새 모델 계약이 준비되지 않았습니다");
                Runnable indexes=preparation.prepare(revision,bundle);
                if(!repository.activateGateway((String)operation.get("request_id"),expected.version(),revision,indexes)&&!revision.equals(repository.snapshot().revision()))throw new IllegalStateException("설정 활성 버전이 변경되었거나 구형식 작업이 남아 있습니다");
            }
        }catch(RuntimeException failure){repository.preparationFailed(revision);throw failure;}
        events.publishEvent(new RuntimeNotificationListener.Committed("aigw_runtime",revision));refreshCurrent();registry.evictUnused();
    }
    /** 각 관측은 현재 저장 묶음을 pin하며 activation 직전·직후의 다른 revision을 섞지 않습니다. */
    public synchronized void refreshCurrent(){
        String revision=repository.snapshot().revision();if(revision==null||revision.equals(observed))return;
        var gateway=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(repository.revisionDocument(revision));
        if(gateway.path("derivationContractVersion").asInt(0)!=3)return;
        try(var handle=registry.acquireRevision(revision)){
            var bundle=handle.bundle();
            if(bundle.mode()==com.nori.ai.gateway.core.job.InferenceMode.ENABLED){
                var profile=ModelProfileSettings.selected(bundle.environment());
                var identity=new InferenceReadinessService.RevisionIdentity(revision,profile.generation().id(),profile.generation().revision(),profile.embedding().id(),profile.embedding().revision());
                readiness.orElseThrow().revisionSource(identity,()->{
                    try(var pinned=registry.acquireRevision(revision)){
                        if(!revision.equals(repository.snapshot().revision()))throw new IllegalStateException("준비 관측의 활성 revision이 변경되었습니다");
                        return pinned.bundle().probe();
                    }
                });readiness.orElseThrow().refresh();
            }
            observed=revision;
            httpChanges.run();
        }
    }
}
