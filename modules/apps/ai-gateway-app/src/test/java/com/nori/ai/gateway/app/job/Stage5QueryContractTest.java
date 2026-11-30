package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.workflow.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class Stage5QueryContractTest {
    private final Path root=Path.of(System.getProperty("aigw.rootDir","../../..")).toAbsolutePath().normalize();
    private GatewaySystemsProperties.SystemConfig system() throws Exception {
        var tree=SchemaContracts.JSON.valueToTree(new org.yaml.snakeyaml.Yaml().load(Files.readString(root.resolve("config/ai-gateway.yaml"))));
        return SchemaContracts.JSON.convertValue(tree.path("ai").path("gateway").path("systems").path("TC"),GatewaySystemsProperties.SystemConfig.class);
    }
    private ClassificationService.Result classify(String question,String wire,Set<String> permissions) throws Exception {
        var config=system();var registry=new CapabilityRegistry(SystemTools.manifests(new GatewaySystemsProperties(Map.of("TC",config))),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        var scope=Stage5DocumentIntegrationTest.scope(permissions);var client=mock(InferenceClient.class);
        when(client.chatScoped(any(),any(),anyInt(),any(),any())).thenReturn(new InferenceClient.Completed(wire,"stop",100,40,Duration.ofMillis(1),100));
        var classifier=new ClassificationService(client,TokenBudgetPolicy.current(),text->1,messages->100,new ExpiryCheckpoint(),LlmCallObserver.NONE,attempt->{},"분류",r->new ClassificationService.Context(registry.view(scope),List.of(),config.glossary(),0,List.of(),config.intents()));
        return classifier.classify(new ClassificationService.Request(scope,"conversation",scope.requestId(),new CancellationToken(),new JobRequestInput("m",1,question,Map.of())));
    }
    WorkflowExecutionPlan plan(String question,String wire,Set<String> permissions) throws Exception {
        var classified=(ClassificationService.Classified)classify(question,wire,permissions);var config=system();
        var registry=new CapabilityRegistry(SystemTools.manifests(new GatewaySystemsProperties(Map.of("TC",config))),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        var scope=Stage5DocumentIntegrationTest.scope(permissions);var job=new JobContext(scope.requestId(),"conversation",scope,"fixture",new CancellationToken(),InferenceMode.ENABLED,classified.classification().jobClassification(),new JobRequestInput("m",1,question,Map.of()));
        var builder=new WorkflowPlanBuilder(registry,config.intents());return builder.build(builder.definition(job),registry.view(scope),job);
    }
    @Test void ownPermissionsHasNoClientUserSelectionAndDoesNotRequireAnAiPermissionSubset() throws Exception {
        var plan=plan("현재 내 권한", "{\"needs\":[{\"intent\":\"myPermissions\",\"subject\":null,\"request\":\"현재 내 권한\"}]}",Set.of());
        assertThat(plan.toolPlan().plan()).singleElement().satisfies(step->{assertThat(step.capabilityId()).isEqualTo("tc.auth.myPermissions");assertThat(step.arguments().isEmpty()).isTrue();assertThat(step.resources()).isEmpty();});
        assertThat(plan.documents().required()).isTrue();
        assertThat(classify("EQP_001의 권한", "{\"needs\":[{\"intent\":\"myPermissions\",\"subject\":\"EQP_001\",\"request\":\"EQP_001의 권한\"}]}",Set.of())).isInstanceOf(ClassificationService.Rejected.class);
    }
    @Test void equipmentFlowAndDemoUseDifferentRegisteredReadTools() throws Exception {
        for(var row:Map.of("modelFlow","tc.model.flows","demoScenario","tc.demo.scenarios").entrySet()) {
            var plan=plan("ETC_001 시나리오", "{\"needs\":[{\"intent\":\""+row.getKey()+"\",\"subject\":\"ETC_001\",\"request\":\"ETC_001 시나리오\"}]}",Set.of("EQP_READ","MODEL_READ","LIVE_MAP_DEMO_RUN_READ"));
            assertThat(plan.toolPlan().plan()).singleElement().satisfies(step->{assertThat(step.capabilityId()).isEqualTo(row.getValue());assertThat(step.arguments().propertyNames()).containsExactly("eqp");assertThat(step.arguments().path("eqp").asString()).isEqualTo("ETC_001");});
        }
    }
    @Test void ambiguousScenarioUsesExistingNarrowClarificationEvenWhenEquipmentIsKnown() throws Exception {
        var result=classify("ETC_001 시나리오", "{\"needs\":[{\"intent\":\"scenarioClarification\",\"subject\":\"ETC_001\",\"request\":\"ETC_001 시나리오\"}]}",Set.of());
        assertThat(result).isInstanceOf(ClassificationService.Rejected.class);
        assertThat(((ClassificationService.Rejected)result).fields()).containsExactly("scenarioKind");
    }
    @Test void howtoKeepsCreationEditingAndDeploymentWithoutEquipmentAndNeverSchedulesWrites() throws Exception {
        String question="모델 생성, edit, 배포 방법을 알려줘";
        var plan=plan(question,"{\"needs\":[{\"intent\":\"modelCreateHowto\",\"subject\":null,\"request\":\"모델 생성\"},{\"intent\":\"modelEditHowto\",\"subject\":null,\"request\":\"edit\"},{\"intent\":\"modelDeployHowto\",\"subject\":null,\"request\":\"배포 방법을 알려줘\"}]}",Set.of("AI_DOC_READ"));
        assertThat(plan.toolPlan().plan()).isEmpty();assertThat(plan.documents().required()).isTrue();assertThat(plan.requirements()).hasSize(3);
        assertThat(plan.requirements().stream().map(EvidenceCoverage::requirement).map(EvidenceCoverage.Requirement::request)).containsExactly("모델 생성","edit","배포 방법을 알려줘");
        assertThat(plan.documents().searchQuery()).contains("대상 설비 조회","대상별 진행 현황");
        assertThat(plan.requirements().getLast().requirement().documentKeys()).containsExactly("00.rag/user/deployment-workflow.md");
    }
    @Test void unsupportedExecutionHasNoReadOrWriteToolOrDocumentSideEffect() throws Exception {
        var result=(ClassificationService.Classified)classify("데모 시작해줘", "{\"needs\":[{\"intent\":\"unsupported\",\"subject\":null,\"request\":\"데모 시작해줘\"}]}",Set.of("LIVE_MAP_DEMO_RUN_READ"));
        assertThat(result.classification().taskType()).isEqualTo(TaskType.UNSUPPORTED_REQUEST);
        assertThat(result.classification().toolCalls()).isEmpty();
    }
}
