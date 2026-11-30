package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.core.dispatch.ExecutionContext;
import com.nori.ai.gateway.core.llm.FactCheck;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.port.SystemQueryPort;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.registry.WorkflowDefinition;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.workflow.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** TC의 eqp→연결 모델 RPC 의미를 원래 ref·values를 보존한 채 G 근거에 연결합니다. */
class ModelQueryBindingTest {
    private final BusinessGroundingContractTest fixtures=new BusinessGroundingContractTest();
    private final FactCheck check=new FactCheck(text->List.of());
    private BusinessGroundingContractTest.Fixture fixture(List<String> targets,Map<String,Object> args) {
        return fixtures.fixture("model",ResultStatus.SUCCESS,true,targets,args,25);
    }
    private List<JsonNode> rows(){var rows=new ArrayList<JsonNode>();fixtures.load("model").path("items").forEach(row->rows.add(row.deepCopy()));return rows;}
    private WorkflowGrounding.SourceUnits collect(BusinessGroundingContractTest.Fixture f,PlanStep request,List<JsonNode> rows,boolean observed,ResultStatus status) {
        var old=f.outcome().stages().getFirst();
        var result=ToolResults.result(f.registry().find(f.job().scope(),old.result().capabilityId()).orElseThrow(),f.job().scope(),status,rows,BusinessGroundingContractTest.NOW,List.of(),List.of(),List.of(),null);
        var stage=new WorkflowOutcome.Stage(old.stepId(),result,observed,rows.size(),request,null);
        return f.inputs().collect(f.job(),f.plan(),new WorkflowOutcome(List.of(stage),List.of(),result.evidence(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty()));
    }
    private boolean answers(List<EvidenceUnit> units,String target) {
        return answers(units,target,com.nori.ai.gateway.core.scope.OwnerSystem.TC);
    }
    private boolean answers(List<EvidenceUnit> units,String target,com.nori.ai.gateway.core.scope.OwnerSystem expectedOwner) {
        if(units.isEmpty())return false;
        var first=units.stream().filter(u->u.location().path("ref").asString().equals("77")).findFirst().orElse(units.getFirst());
        String output=SchemaContracts.JSON.writeValueAsString(Map.of("sentences",List.of(Map.of("text",target+" 모델은 DEMO_MAKER_MODEL_T02_admin입니다.","factIds",List.of("e"+(units.indexOf(first)+1))))));
        return !(expectedOwner==null?check.check(output,units,List.of(target)):check.check(output,units,List.of(target),expectedOwner)).sentences().isEmpty();
    }
    @Test void actualBusinessExecutorCallsOnceAndOriginalTcRefsAndValuesRemainUnchanged() {
        var f=fixture(List.of("CLN_001"),Map.of("eqp","CLN_001"));var step=f.plan().toolPlan().plan().getFirst();var rows=rows();
        // 현재 TC처럼 values의 선택 키가 없어도 ref 계약에 있는 정보만 검증합니다.
        for(var row:rows){var values=(tools.jackson.databind.node.ObjectNode)row.path("values");values.remove("modelVersionKey");values.remove("modelKey");if(values.path("row").isObject()){var detail=(tools.jackson.databind.node.ObjectNode)values.path("row");for(String key:List.of("modelVersionKey","modelParamKey","secsMsgKey","socketMsgKey","mesMsgKey"))detail.remove(key);}}
        var count=new AtomicInteger();SystemQueryPort port=request->{count.incrementAndGet();assertThat(request.arguments()).isEqualTo(step.arguments());assertThat(request.targets()).isEqualTo(step.resources());assertThat(request.scope()).isEqualTo(f.job().scope());return new SystemQueryPort.Response(ResultStatus.SUCCESS,BusinessGroundingContractTest.NOW,SchemaContracts.JSON.createObjectNode().set("items",SchemaContracts.JSON.valueToTree(rows)),List.of(),List.of(),List.of(),List.of(),null);};
        var resolver=mock(WorkflowResourceResolver.class);var delegated=mock(com.nori.ai.gateway.core.authz.DelegatedCall.class);when(delegated.dlg()).thenReturn("d".repeat(22));when(resolver.delegatedCall()).thenReturn(delegated);when(resolver.timezone(any())).thenReturn(ZoneOffset.UTC);when(resolver.cancellation()).thenReturn(f.job().cancellation());
        var result=new BusinessToolExecutor(port,Clock.systemUTC()).execute(step,f.registry().find(f.job().scope(),step.capabilityId()).orElseThrow(),f.job().scope(),new ExecutionContext(resolver,trace->{}));
        var stage=new WorkflowOutcome.Stage("business",result,true,rows.size(),step,null);var outcome=new WorkflowOutcome(List.of(stage),List.of(),result.evidence(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty());
        var collected=f.inputs().collect(f.job(),f.plan(),outcome);assertThat(collected.invalidSteps()).isEmpty();assertThat(collected.units()).hasSize(25);
        for(var row:rows){var unit=collected.units().stream().filter(u->u.location().path("ref").equals(row.path("ref"))).findFirst().orElseThrow();assertThat(unit.values()).isEqualTo(row.path("values"));assertThat(unit.values().has("eqpId")).isFalse();}
        assertThat(answers(collected.units(),"CLN_001")).isTrue();assertThat(answers(collected.units(),"PHOTO_001")).isFalse();assertThat(count).hasValue(1);
        assertThat(answers(collected.units(),"CLN_001",null)).as("기존 pure-core 호출은 model provenance를 새로 신뢰하지 않음").isFalse();
        assertThat(answers(collected.units(),"CLN_001",com.nori.ai.gateway.core.scope.OwnerSystem.WM)).as("다른 현재 작성 소유자").isFalse();
    }
    @Test void absentAmbiguousMismatchedOrUnobservedRequestsNeverBind() {
        for(var args:List.of(Map.<String,Object>of(),Map.<String,Object>of("eqp","PHOTO_001"))){var f=fixture(List.of("CLN_001"),args);assertThat(answers(collect(f,f.plan().toolPlan().plan().getFirst(),rows(),true,ResultStatus.SUCCESS).units(),"CLN_001")).isFalse();}
        for(var targets:List.of(List.<String>of(),List.of("CLN_001","PHOTO_001"))){var f=fixture(targets,Map.of("eqp","CLN_001"));assertThat(answers(collect(f,f.plan().toolPlan().plan().getFirst(),rows(),true,ResultStatus.SUCCESS).units(),"CLN_001")).isFalse();}
        var f=fixture(List.of("CLN_001"),Map.of("eqp","CLN_001"));var step=f.plan().toolPlan().plan().getFirst();
        assertThat(answers(collect(f,null,rows(),true,ResultStatus.SUCCESS).units(),"CLN_001")).isFalse();
        assertThat(answers(collect(f,step,rows(),false,ResultStatus.SUCCESS).units(),"CLN_001")).isFalse();
        assertThat(answers(collect(f,step,rows(),true,ResultStatus.FAILED).units(),"CLN_001")).isFalse();
        var other=new PlanStep(step.stepId(),step.capabilityId(),List.of(),List.of(new ResourceRef("EQP","PHOTO_001")),SchemaContracts.parse("{\"eqp\":\"PHOTO_001\"}"));
        assertThat(answers(collect(f,other,rows(),true,ResultStatus.SUCCESS).units(),"CLN_001")).isFalse();
    }
    @Test void malformedOrMixedModelRefsAndAnArbitraryBindingLabelNeverProveTheTarget() {
        var f=fixture(List.of("CLN_001"),Map.of("eqp","CLN_001"));var step=f.plan().toolPlan().plan().getFirst();
        for(int variant=0;variant<5;variant++){
            var rows=rows();switch(variant){case 0->rows.removeFirst();case 1->((tools.jackson.databind.node.ObjectNode)rows.get(1)).put("ref","88:model-parameter:349");case 2->((tools.jackson.databind.node.ObjectNode)rows.get(0).path("values")).put("modelVersionKey",88);case 3->((tools.jackson.databind.node.ObjectNode)rows.get(1).path("values").path("row")).put("modelVersionKey",88);case 4->rows.add(rows.getFirst().deepCopy());}
            assertThat(answers(collect(f,step,rows,true,ResultStatus.SUCCESS).units(),"CLN_001")).as("variant "+variant).isFalse();
        }
        var plain=collect(f,null,rows(),true,ResultStatus.SUCCESS).units();var forged=new ArrayList<EvidenceUnit>();
        for(var unit:plain){var location=(tools.jackson.databind.node.ObjectNode)unit.location().deepCopy();location.put("boundSubject","CLN_001").put("boundSubjectKind","EQP");forged.add(new EvidenceUnit(unit.sourceType(),unit.parentKey(),location,unit.header(),unit.body(),unit.permissions(),unit.status(),unit.observedAt(),unit.missingFields(),unit.retentionMeta(),unit.warnings(),unit.childLocations(),unit.values(),unit.stepId()));}
        assertThat(answers(forged,"CLN_001")).isFalse();
    }
    @Test void differentSystemsToolsAndActorsCannotReuseTheModelBinding() {
        var f=fixture(List.of("CLN_001"),Map.of("eqp","CLN_001"));var step=f.plan().toolPlan().plan().getFirst();
        var result=ToolResults.result(f.registry().find(f.job().scope(),step.capabilityId()).orElseThrow(),f.job().scope(),ResultStatus.SUCCESS,rows(),BusinessGroundingContractTest.NOW,List.of(),List.of(),List.of(),null);
        for(boolean changeOwner:List.of(true,false)){
            var json=SchemaContracts.JSON.valueToTree(result);if(changeOwner)((tools.jackson.databind.node.ObjectNode)json).put("ownerSystem","WM");
            else ((tools.jackson.databind.node.ObjectNode)json.path("evidence").get(0)).set("actorAccessScope",SchemaContracts.JSON.valueToTree(new com.nori.ai.gateway.core.scope.ActorRef("other")));
            var foreign=SchemaContracts.JSON.treeToValue(json,ToolResultEnvelope.class);var stage=new WorkflowOutcome.Stage("business",foreign,true,25,step,null);
            var units=f.inputs().collect(f.job(),f.plan(),new WorkflowOutcome(List.of(stage),List.of(),foreign.evidence(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty())).units();
            assertThat(answers(units,"CLN_001")).isFalse();
        }
        var dlq=fixtures.dlq(ResultStatus.SUCCESS,true,Map.of("eqp","CLN_001"));assertThat(answers(collect(dlq,dlq.plan().toolPlan().plan().getFirst(),rows(),true,ResultStatus.SUCCESS).units(),"CLN_001")).isFalse();
    }
    @Test void twoEquipmentRpcsAndSerializedCacheValuesKeepEachOriginalTarget() {
        var f=fixture(List.of("CLN_001"),Map.of("eqp","CLN_001"));var first=f.plan().toolPlan().plan().getFirst();
        var second=new PlanStep("second",first.capabilityId(),List.of(),List.of(new ResourceRef("EQP","PHOTO_001")),SchemaContracts.parse("{\"eqp\":\"PHOTO_001\"}"));
        var secondDefinition=new WorkflowDefinition.Step("second",first.capabilityId(),null,List.of(),false,List.of());
        var definition=new WorkflowDefinition(f.plan().definition().ownerSystem(),f.plan().definition().taskType(),List.of(f.plan().definition().steps().getFirst(),secondDefinition),f.plan().definition().answerSource(),null);
        var plan=new WorkflowExecutionPlan(definition,new PlanEnvelope(f.job().jobId(),f.job().conversationId(),BusinessGroundingContractTest.MODEL_QUESTION,List.of(),f.plan().toolPlan().taskType(),List.of(first,second)),List.of(f.plan().steps().getFirst(),new WorkflowExecutionPlan.ExecutionStep(secondDefinition,second)));
        var stages=new ArrayList<WorkflowOutcome.Stage>();
        for(var request:List.of(first,second)){
            var rows=rows();String target=request.arguments().path("eqp").asString();for(var row:rows)((tools.jackson.databind.node.ObjectNode)row).put("text",row.path("text").asString().replace("CLN_001",target));
            var result=ToolResults.result(f.registry().find(f.job().scope(),request.capabilityId()).orElseThrow(),f.job().scope(),ResultStatus.SUCCESS,rows,BusinessGroundingContractTest.NOW,List.of(),List.of(),List.of(),null);
            // 실제 cache와 같은 envelope JSON round trip이며 request는 현재 scope/인가/입력 cache key가 보존합니다.
            var cached=SchemaContracts.JSON.treeToValue(SchemaContracts.JSON.valueToTree(result),ToolResultEnvelope.class);
            assertThat(cached.observedAt()).isEqualTo(result.observedAt());assertThat(cached.evidence()).isEqualTo(result.evidence());
            var stage=new WorkflowOutcome.Stage(request.stepId(),cached,true,25,request,null);
            assertThat(com.nori.ai.gateway.core.llm.ModelQueryBinding.derive(f.job(),request,stage,rows,request.capabilityId(),f.job().scope().boundSystem())).as("cache 복원 요청 %s / owner=%s capability=%s status=%s observed=%s resources=%s args=%s evidence=%s scopeActor=%s",request.stepId(),cached.ownerSystem(),cached.capabilityId(),cached.status(),cached.observedAt(),request.resources(),request.arguments(),cached.evidence(),f.job().scope().actorRef()).isPresent();
            stages.add(stage);
        }
        var units=f.inputs().collect(f.job(),plan,new WorkflowOutcome(stages,List.of(),List.of(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty())).units();assertThat(units).hasSize(50);
        for(var request:List.of(first,second)){var owned=units.stream().filter(u->u.stepId().equals(request.stepId())).toList();String target=request.arguments().path("eqp").asString();assertThat(answers(owned,target)).as("현재 대상 "+target+" / "+owned.getFirst().location()).isTrue();assertThat(answers(owned,target.equals("CLN_001")?"PHOTO_001":"CLN_001")).isFalse();}
    }
    @Test void copiedProvenanceCannotOverrideAnExplicitContradictoryEquipmentValue() {
        var f=fixture(List.of("CLN_001"),Map.of("eqp","CLN_001"));
        var units=collect(f,f.plan().toolPlan().plan().getFirst(),rows(),true,ResultStatus.SUCCESS).units();
        assertThat(answers(units,"CLN_001")).isTrue();
        var root=units.stream().filter(u->u.location().path("ref").asString().equals("77")).findFirst().orElseThrow();
        var contradictory=(tools.jackson.databind.node.ObjectNode)root.values().deepCopy();contradictory.put("eqpId","PHOTO_001");
        assertThat(answers(List.of(root.withValues(contradictory)),"CLN_001")).isFalse();
    }
}
