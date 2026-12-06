package com.nori.ai.gateway.core;

import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.plan.ResourceRef;
import com.nori.ai.gateway.core.registry.*;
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
}
