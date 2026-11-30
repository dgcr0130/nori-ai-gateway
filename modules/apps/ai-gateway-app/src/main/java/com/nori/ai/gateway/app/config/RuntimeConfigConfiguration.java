package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.repository.DocumentIndexRepository;
import java.util.*;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods=false)
public class RuntimeConfigConfiguration {
    @Bean RuntimeConfigCoordinator runtimeConfigCoordinator(RuntimeConfigRepository repository,RuntimeConfigRegistry registry,
            DocumentIndexRepository indexes,DocumentKeywordIndex keywords,DocumentExtractor extractor,
            com.nori.ai.gateway.app.security.ScopeAssembler scopes,com.nori.ai.gateway.app.security.SecurityCredentialFiles credentials,
            Optional<com.nori.ai.gateway.integration.inference.InferenceReadinessService> readiness,org.springframework.context.ApplicationEventPublisher events,com.nori.ai.gateway.integration.system.HttpOutboundLimiter http){
        return new RuntimeConfigCoordinator(repository,registry,(revision,bundle)->{
            var prepared=new ArrayList<VerifiedSystemScope>();var environment=bundle.environment();
            var limits=new DocumentCorpus.Limits(environment.getProperty("ai.gateway.documents.maxFileBytes",Integer.class,1048576),environment.getProperty("ai.gateway.documents.childMaxChars",Integer.class,200),environment.getProperty("ai.gateway.documents.parentMaxChars",Integer.class,450),environment.getProperty("ai.gateway.documents.headingMaxChars",Integer.class,60));
            try(var objects=new DocumentConfiguration().documentObjectStore(bundle.systems(),environment)){
                for(var entry:new TreeMap<>(bundle.systems().systems()).entrySet()){
                    var scope=scopes.forDocumentStartup(OwnerSystem.valueOf(entry.getKey()),credentials);
                    var sources=entry.getValue().documents().stream().map(d->new DocumentCorpus.Source(d.bucket(),d.prefix(),Set.copyOf(d.requiredPermissions()))).toList();
                    if(sources.isEmpty()&&!indexes.hasActiveIndex(scope)&&indexes.activeAnswers(scope).isEmpty())continue;
                    var space=bundle.embeddingSpace().orElseThrow();
                    String fingerprint=com.nori.ai.gateway.app.knowledge.DocumentStartupRunner.documentFingerprint(sources,limits,environment);
                    new DocumentSynchronization(objects,extractor,indexes,keywords,bundle.inference().orElseThrow()).prepare(scope,sources,limits,bundle.embeddingProfile().orElseThrow().serverModel(),fingerprint,space,revision);
                    prepared.add(scope);
                }
            }
            return ()->prepared.forEach(scope->indexes.activatePrepared(scope,revision));
        },readiness,events).httpChanges(http::changed);
    }
    @Bean org.springframework.boot.actuate.info.InfoContributor runtimeHttpInfo(com.nori.ai.gateway.integration.system.HttpOutboundLimiter http){return builder->builder.withDetail("gatewayHttpOutbound",http.snapshot());}
    @Bean RuntimeConfigReloadService runtimeConfigReloadService(RuntimeConfigCoordinator coordinator,RuntimeReservationRepository reservations,org.springframework.transaction.support.TransactionTemplate tx,org.springframework.beans.factory.ObjectProvider<com.nori.ai.gateway.app.job.recovery.ReadinessGate> readiness){
        return new RuntimeConfigReloadService(coordinator,()->tx.executeWithoutResult(status->reservations.normalizeUnused(256)),()->readiness.getObject().resumePreparation());
    }
}
