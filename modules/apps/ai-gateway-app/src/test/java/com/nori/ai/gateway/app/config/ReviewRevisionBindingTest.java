package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.app.knowledge.FeedbackKnowledge;
import com.nori.ai.gateway.app.job.recovery.ReadinessGate;
import com.nori.ai.gateway.core.feedback.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class ReviewRevisionBindingTest {
    @Test void nonInferenceReviewsAndMissingMaterialPreserveTheirExistingChecksWithoutActiveRevision(){
        var scope=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("actor"),"actor",Set.of("READ"),"pdg",Instant.MIN,Instant.MAX,"request");var store=mock(FeedbackStore.class);var configs=mock(RuntimeConfigRegistry.class);var revisions=mock(RuntimeConfigRepository.class);var knowledge=mock(FeedbackKnowledge.class);ObjectProvider<ReadinessGate> readiness=mock(ObjectProvider.class);
        var id=UUID.randomUUID();var feedback=new FeedbackStore.Feedback(id,1,"OPEN","DOWN","지적",Instant.now(),Instant.now());when(store.detail(scope,id)).thenReturn(new FeedbackStore.Detail(feedback,"answer","질문",SchemaContracts.JSON.createObjectNode(),SchemaContracts.JSON.createArrayNode(),List.of(),null));when(store.resolve(eq(scope),eq(id),eq(1),anyString(),any(),isNull(),anyMap())).thenReturn(feedback);
        var service=new CoreBeansConfiguration().feedbackService(store,new ContentSanitizer(),text->List.of(),configs,revisions,knowledge,readiness);
        assertThat(service.resolve(scope,id,SchemaContracts.JSON.valueToTree(Map.of("version",1,"cause","REJECT","action",Map.of("note","기존 검토"))),Map.of())).isEqualTo(feedback);
        assertThat(service.resolve(scope,id,SchemaContracts.JSON.valueToTree(Map.of("version",1,"cause","DOCUMENT","action",Map.of("note","문서 보완","locations",List.of()))),Map.of())).isEqualTo(feedback);
        verifyNoInteractions(configs,revisions,readiness);when(revisions.snapshot()).thenReturn(new RuntimeConfigRepository.Snapshot(null,0,null,null,0,false,0,false,null));
        for(var action:List.of(Map.of(),Map.of("locations",List.of(),"correctAnswer",Map.of("sentences",List.of()),"expectedFacts",List.of("100"))))assertThatThrownBy(()->service.resolve(scope,id,SchemaContracts.JSON.valueToTree(Map.of("version",1,"cause","ANSWER","action",action)),Map.of())).isInstanceOfSatisfying(FeedbackFailure.class,failure->assertThat(failure.status()).isEqualTo(400));
        when(store.detail(scope,id)).thenThrow(FeedbackFailure.missing());assertThatThrownBy(()->service.resolve(scope,id,SchemaContracts.JSON.createObjectNode(),Map.of())).isInstanceOfSatisfying(FeedbackFailure.class,failure->assertThat(failure.status()).isEqualTo(404));verifyNoInteractions(configs,readiness);
    }
    @Test void reviewHoldsStartingStoredInferenceUntilCommitWhenActiveRevisionChangesDuringValidation(){
        var scope=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("actor"),"actor",Set.of("READ"),"pdg",Instant.MIN,Instant.MAX,"request");
        var configs=mock(RuntimeConfigRegistry.class);var revisions=mock(RuntimeConfigRepository.class);var handle=mock(RuntimeConfigRegistry.Handle.class);var bundle=mock(RuntimeConfigRegistry.Bundle.class);var a=mock(InferenceClient.class);var b=mock(InferenceClient.class);var knowledge=mock(FeedbackKnowledge.class);
        var store=mock(FeedbackStore.class);var id=UUID.randomUUID();var now=Instant.now();var feedback=new FeedbackStore.Feedback(id,1,"OPEN","DOWN","지적",now,now);var location=new DocumentLocation("bucket","a.md","a".repeat(64),"절",1,1);var space=new EmbeddingSpace("space","b".repeat(64),"pre-v1","markdown-mask-v1",2);
        var unit=new EvidenceUnit("DOCUMENT","doc",SchemaContracts.JSON.valueToTree(location),"설정","설비 T3 코드는 100입니다.",List.of("READ"),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of(location));
        when(revisions.snapshot()).thenReturn(new RuntimeConfigRepository.Snapshot("a",1,null,null,0,true,0,false,null));when(configs.acquireRevision("a")).thenReturn(handle);when(handle.bundle()).thenReturn(bundle);when(bundle.embeddingSpace()).thenReturn(Optional.of(space));when(bundle.inference()).thenReturn(Optional.of(a));
        when(store.detail(scope,id)).thenReturn(new FeedbackStore.Detail(feedback,"answer","설비 T3 코드",SchemaContracts.JSON.createObjectNode(),SchemaContracts.JSON.createArrayNode(),List.of(),null));
        when(store.documents(scope,List.of(location))).thenAnswer(call->{when(revisions.snapshot()).thenReturn(new RuntimeConfigRepository.Snapshot("b",2,null,null,0,true,0,false,null));return new FeedbackStore.Documents(UUID.randomUUID(),"model",2,"c".repeat(64),List.of(unit),space);});when(a.embed(anyList(),any(com.nori.ai.gateway.core.job.InferenceCallContext.class))).thenReturn(List.of(new float[]{1,0}));when(store.resolve(eq(scope),eq(id),eq(1),eq("RETRIEVAL"),any(),any(),anyMap())).thenReturn(feedback);
        var gate=mock(ReadinessGate.class);when(gate.startupReady()).thenReturn(true);ObjectProvider<ReadinessGate> provider=mock(ObjectProvider.class);when(provider.getObject()).thenReturn(gate);
        SearchLanguage language=text->List.of();var service=new CoreBeansConfiguration().feedbackService(store,new ContentSanitizer(),language,configs,revisions,knowledge,provider);
        var request=SchemaContracts.JSON.valueToTree(Map.of("version",1,"cause","RETRIEVAL","action",Map.of("terms",Map.of("T3","설비 코드"),"locations",List.of(location),"expectedFacts",List.of("100"),"correctAnswer",Map.of("sentences",List.of(Map.of("text","설비 T3 코드는 100입니다.","citations",List.of(1)))))));
        assertThat(service.resolve(scope,id,request,Map.of())).isEqualTo(feedback);verify(configs,times(1)).acquireRevision("a");verify(configs,never()).acquireRevision("b");verify(a,times(1)).embed(anyList(),any(com.nori.ai.gateway.core.job.InferenceCallContext.class));verifyNoInteractions(b);verify(handle).close();verify(knowledge).refresh(scope);
    }
}
