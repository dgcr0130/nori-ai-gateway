package com.nori.ai.gateway.core;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.workflow.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 서버 관측의 좁은 진단 경로가 일반 사실 작성의 충분성이나 모델 호출을 대신하지 못하게 합니다. */
class BoundedObservationTest {
    private final com.nori.ai.gateway.core.scope.VerifiedSystemScope scope=DomainFixtures.scope();
    private final JobContext job=new JobContext("request","conversation",scope,"d".repeat(22),new CancellationToken(),InferenceMode.ENABLED,Map.of(),new JobRequestInput("message",1,"전체 오류의 실제 원인을 확정해 주세요",Map.of()));
    private final WorkflowGrounding grounding=new WorkflowGrounding((s,q,t,p)->{throw new AssertionError("문서 조회 금지");},text->List.of(),SearchSettings.defaults(),new EvidenceSelection(String::length,10000),
        new WorkflowGrounding.Inputs(){public WorkflowGrounding.SourceUnits collect(JobContext j,WorkflowExecutionPlan p,WorkflowOutcome o){throw new AssertionError();}public Map<String,String> glossary(JobContext j){return Map.of();}},DomainFixtures.CLOCK,new ExpiryCheckpoint());
    private EvidenceUnit summary(){
        var location=SchemaContracts.JSON.createObjectNode().put("toolId","logs.search").put("ref","logs.search:result-summary").put("observedAt",DomainFixtures.NOW.toString());
        var values=SchemaContracts.JSON.createObjectNode().put("toolId","logs.search").put("status","EMPTY").put("count",0);values.putObject("arguments").put("from",DomainFixtures.NOW.minusSeconds(60).toString()).put("to",DomainFixtures.NOW.toString());
        return new EvidenceUnit("SYSTEM","zero",location,"로그 조회","조회된 범위에서 0건",List.of("AI_LOG_READ"),"EMPTY",DomainFixtures.NOW.toString(),List.of("completeness"),SchemaContracts.JSON.createObjectNode(),List.of(),List.of(),values,"step");
    }
    private WorkflowGrounding.Prepared prepared(List<EvidenceUnit> units,boolean observed,ResultStatus status,List<Integer> numbers){
        var result=new ToolResultEnvelope("tool","logs.search","1.0","a".repeat(64),scope.boundSystem(),status,null,List.of(),DomainFixtures.NOW,null,List.of(),List.of(),null,null,null,null,List.of(),List.of(),List.of(),List.of(),List.of());
        var requirement=new EvidenceCoverage.Requirement("r","전체 오류 원인","incident",null,List.of("step"),false,numbers,List.of(),EvidenceCoverage.Completion.UNANSWERED,List.of());
        var coverage=new EvidenceCoverage(EvidenceNeed.H,EvidenceCoverage.Status.NO_DATA,false,List.of(),List.of(),List.of(),requirement);
        var outcome=new WorkflowOutcome(List.of(new WorkflowOutcome.Stage("step",result,observed,0)),List.of(),List.of(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty(),List.of(coverage));
        return new WorkflowGrounding.Prepared(outcome,new EvidenceSelection.Selected(units,EvidenceSelection.json(units),false),false,Optional.empty(),List.of(),List.of());
    }
    @Test void aCurrentZeroObservationReportsOnlyTheBoundedCountWithoutCallingTheModel(){
        var prepared=prepared(List.of(summary()),true,ResultStatus.EMPTY,List.of(1));
        assertThat(prepared.sufficient()).isFalse();assertThat(grounding.onlyBoundedObservations(job,prepared)).isTrue();
        var inference=new InferenceClient(){public ChatOutcome chat(CallType t,List<ChatMessage> m,int n){throw new AssertionError("모델 호출 금지");}public List<float[]> embed(List<String> t){throw new AssertionError("모델 호출 금지");}};
        var policy=TokenBudgetPolicy.current();var service=new ComposerService(inference,new PromptReducer(messages->100,policy),policy,String::length,new ExpiryCheckpoint(),LlmCallObserver.NONE,value->{},"안내",text->List.of());
        var input=new ComposerService.Input(List.of(),List.of(),"",List.of(),job.requestInput().maskedQuestion(),List.of(),Optional.of(prepared.selected().json()));
        var result=service.observations(job,input);assertThat(result.calls()).isZero();assertThat(result.answer().orElseThrow().text()).contains("0건","완전성은 확인되지 않았습니다").doesNotContain("오류 없음","원인을 확정");
    }
    @Test void emptyUnobservedRejectedUnboundAndUnrelatedDocumentSelectionsNeverOpenTheDiagnosticPath(){
        assertThat(grounding.onlyBoundedObservations(job,prepared(List.of(),true,ResultStatus.EMPTY,List.of()))).isFalse();
        assertThat(grounding.onlyBoundedObservations(job,prepared(List.of(summary()),false,ResultStatus.EMPTY,List.of(1)))).isFalse();
        assertThat(grounding.onlyBoundedObservations(job,prepared(List.of(summary()),true,ResultStatus.DENIED,List.of(1)))).isFalse();
        assertThat(grounding.onlyBoundedObservations(job,prepared(List.of(summary()),true,ResultStatus.SOURCE_UNAVAILABLE,List.of(1)))).isFalse();
        assertThat(grounding.onlyBoundedObservations(job,prepared(List.of(summary()),true,ResultStatus.EMPTY,List.of()))).isFalse();
        var document=new EvidenceUnit("DOCUMENT","unrelated",SchemaContracts.JSON.createObjectNode(),"무관","무관한 본문",List.of("AI_DOC_READ"),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
        assertThat(grounding.onlyBoundedObservations(job,prepared(List.of(summary(),document),true,ResultStatus.EMPTY,List.of(1,2)))).isFalse();
    }
    @Test void supportingRawDataMustShareTheObservedRequirementAndNeverBecomesGeneratedText(){
        var trace=new EvidenceUnit("TRACE","trace",SchemaContracts.JSON.createObjectNode().put("service","svc"),"추적","RAW_SUPPORT_MUST_NOT_RENDER",List.of("AI_TRACE_READ"),"SUCCESS",DomainFixtures.NOW.toString(),List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of(),null,"trace-step");
        var units=List.of(summary(),trace);var base=prepared(units,true,ResultStatus.EMPTY,List.of(1));
        var result=new ToolResultEnvelope("trace","trace.search","1.0","a".repeat(64),scope.boundSystem(),ResultStatus.SUCCESS,null,List.of(),DomainFixtures.NOW,null,List.of(),List.of(),null,null,null,null,List.of(),List.of(),List.of(),List.of(),List.of());
        var stages=List.of(base.outcome().stages().getFirst(),new WorkflowOutcome.Stage("trace-step",result,true,1));
        var other=new EvidenceCoverage.Requirement("other","다른 조회","incident",null,List.of("trace-step"),false,List.of(2),List.of(),EvidenceCoverage.Completion.UNANSWERED,List.of());
        var unrelated=new EvidenceCoverage(EvidenceNeed.H,EvidenceCoverage.Status.COLLECTED,false,List.of(),List.of(),List.of(),other);
        var outcome=new WorkflowOutcome(stages,List.of(),List.of(),base.outcome().sourceDeps(),List.of(),List.of(),Optional.empty(),List.of(base.outcome().coverage().getFirst(),unrelated));
        assertThat(grounding.onlyBoundedObservations(job,new WorkflowGrounding.Prepared(outcome,base.selected(),false))).isFalse();
        var common=new EvidenceCoverage.Requirement("r","같은 조회","incident",null,List.of("step","trace-step"),false,List.of(1,2),List.of(),EvidenceCoverage.Completion.UNANSWERED,List.of());
        var coverage=new EvidenceCoverage(EvidenceNeed.H,EvidenceCoverage.Status.NO_DATA,false,List.of(),List.of(),List.of(),common);
        outcome=outcome.withCoverage(List.of(coverage));assertThat(grounding.onlyBoundedObservations(job,new WorkflowGrounding.Prepared(outcome,base.selected(),false))).isTrue();
        var inference=new InferenceClient(){public ChatOutcome chat(CallType t,List<ChatMessage> m,int n){throw new AssertionError("모델 호출 금지");}public List<float[]> embed(List<String> t){throw new AssertionError("모델 호출 금지");}};
        var policy=TokenBudgetPolicy.current();var service=new ComposerService(inference,new PromptReducer(messages->100,policy),policy,String::length,new ExpiryCheckpoint(),LlmCallObserver.NONE,value->{},"안내",text->List.of());
        var input=new ComposerService.Input(List.of(),List.of(),"",List.of(),job.requestInput().maskedQuestion(),List.of(),Optional.of(base.selected().json()));
        var answer=service.observations(job,input);assertThat(answer.calls()).isZero();assertThat(answer.answer().orElseThrow().text()).contains("0건").doesNotContain("RAW_SUPPORT_MUST_NOT_RENDER");
    }
}
