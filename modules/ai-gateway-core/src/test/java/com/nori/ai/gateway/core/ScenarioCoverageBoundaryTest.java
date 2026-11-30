package com.nori.ai.gateway.core;

import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.plan.ResourceRef;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ScenarioCoverageBoundaryTest {
    final EvidenceCoverageEvaluator evaluator=new EvidenceCoverageEvaluator();
    final ClassificationIntent intent=new ClassificationIntent("modelFlow","특정 설비에 연결된 모델 Message Flow의 Identity·Trigger·Action·Collect 등록 정의 조회",List.of("tc.model.flows"),true,ClassificationIntent.PeriodRequirement.NONE,TaskType.LIVE_QUERY,false,false,null);
    @Test void sharedDeclaredSubjectQualifierIsNotAnIndependentRequestButNewWorkStaysUnmapped() {
        String prefix="ETC_001에 연결된 모델 Message Flow의 ",body="Identity, Trigger, Action, Collect를 설명해줘";
        var need=new Classification.Need("modelFlow","ETC_001",body);
        var step=new PlanStep("call-1","tc.model.flows",List.of(),List.of(new ResourceRef("EQP","ETC_001")),SchemaContracts.parse("{\"eqp\":\"ETC_001\"}"));
        var result=evaluator.plan(prefix+body,List.of(need),List.of(intent),List.of(step));
        assertThat(result).hasSize(4).allSatisfy(r->assertThat(r.requirement().reasons()).doesNotContain("REQUEST_NOT_MAPPED"));
        var extra=evaluator.plan(prefix+body+" 그리고 배포 결과 알려줘",List.of(need),List.of(intent),List.of(step));
        assertThat(extra.getLast().requirement().request()).contains("배포 결과");assertThat(extra.getLast().requirement().reasons()).contains("REQUEST_NOT_MAPPED");
        var foreign=evaluator.plan("OTHER에 연결된 모델 Message Flow의 "+body,List.of(need),List.of(intent),List.of(step));
        assertThat(foreign.getLast().requirement().reasons()).contains("REQUEST_NOT_MAPPED");
        var changedMeaning=evaluator.plan("ETC_001 배포 결과의 "+body,List.of(need),List.of(intent),List.of(step));
        assertThat(changedMeaning.getLast().requirement().reasons()).contains("REQUEST_NOT_MAPPED");
    }
    @Test void checkedSentenceWithoutLiteralTargetUsesOnlyTheSameServerBoundSourceAndStep() {
        var loc=SchemaContracts.JSON.createObjectNode().put("toolId","tc.model.flows").put("ref","ETC_001:model:19:flow:31").put("boundSubject","ETC_001").put("boundSubjectKind","EQP").put("observedAt","2026-11-26T05:00:00Z");
        var unit=new EvidenceUnit("SYSTEM",null,loc,"","Trigger: E1",List.of("MODEL_READ"),"PARTIAL","2026-11-26T05:00:00Z",List.of("transactionId"),SchemaContracts.JSON.createObjectNode(),List.of(),List.of()).withValues(SchemaContracts.parse("{\"eqpId\":\"ETC_001\"}")).withStepId("call-1");
        var requirement=new EvidenceCoverage.Requirement("r1","Trigger","modelFlow","ETC_001",List.of("call-1"),false,List.of(1),List.of(),EvidenceCoverage.Completion.UNANSWERED,List.of("PARTIAL","MISSING_FIELD:transactionId"));
        var selected=List.of(new EvidenceCoverage(EvidenceNeed.S,EvidenceCoverage.Status.COLLECTED,false,List.of(),List.of(),List.of(),requirement));
        var answer=new GroundedAnswer("ANSWER","Trigger: E1",List.of(),List.of(new GroundedAnswer.Sentence("Trigger: E1",List.of(1))));
        var completed=evaluator.answered(selected,answer,List.of(unit)).getFirst().requirement();
        assertThat(completed.sentenceIndexes()).containsExactly(1);assertThat(completed.completion()).isEqualTo(EvidenceCoverage.Completion.UNVERIFIED);
        assertThat(completed.reasons()).contains("PARTIAL","MISSING_FIELD:transactionId","SEMANTIC_UNVERIFIED").doesNotContain("ANSWER_MISSING");
        assertThat(evaluator.answered(selected,answer,List.of(unit.withStepId("other-step"))).getFirst().requirement().sentenceIndexes()).isEmpty();
        var other=loc.deepCopy();((tools.jackson.databind.node.ObjectNode)other).put("boundSubject","OTHER").put("ref","OTHER:model:19:flow:31");
        var wrong=new EvidenceUnit("SYSTEM",null,other,"",unit.body(),unit.permissions(),unit.status(),unit.observedAt(),unit.missingFields(),unit.retentionMeta(),unit.warnings(),unit.childLocations()).withValues(SchemaContracts.parse("{\"eqpId\":\"OTHER\"}")).withStepId("call-1");
        assertThat(evaluator.answered(selected,answer,List.of(wrong)).getFirst().requirement().sentenceIndexes()).isEmpty();
    }
}
