package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 실제 TC handler 산출물을 읽어 대상·버전·카탈로그 경계를 소비자에서도 대조합니다. */
class VerifiedScenarioFieldsTest {
    private List<EvidenceUnit> units(String name,String tool) throws Exception {
        try(var input=getClass().getResourceAsStream("/fixtures/requirement-coverage/"+name)) {
            var source=SchemaContracts.JSON.readTree(input);var units=new ArrayList<EvidenceUnit>();
            for(var row:source.path("items")) {
                var location=SchemaContracts.JSON.createObjectNode().put("toolId",tool).put("ref",row.path("ref").asString()).put("boundSubject","ETC_001").put("boundSubjectKind","EQP").put("observedAt","2026-11-26T05:00:00Z");
                units.add(new EvidenceUnit("SYSTEM",null,location,"",row.path("text").asString(),List.of("MODEL_READ"),source.path("status").asString(),"2026-11-26T05:00:00Z",List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of()).withValues(row.path("values")).withStepId("call-1"));
            }
            return units;
        }
    }
    @Test void flowPreservesIdentityTriggerActionCollectAndLinkedVersionWithoutInventingExecution() throws Exception {
        var units=units("stage5-model-flow.json","tc.model.flows");
        var p=VerifiedScenarioFields.project("ETC_001","modelFlow",units).orElseThrow();
        String body=p.sentences().toString();
        assertThat(body).contains("modelVersionKey): 19","flowId): 31","Identity","Trigger","Action","Collect","UNKNOWN","실제 실행·배포 순서 관측은 아님");
        assertThat(new FactCheck(new FactCheckTest().language).check(SchemaContracts.JSON.writeValueAsString(Map.of("sentences",p.sentences().stream().map(s->Map.of("text",s.text(),"factIds",s.citations().stream().map(n->"e"+n).toList())).toList())),units,List.of("ETC_001")).sentences()).containsExactlyElementsOf(p.sentences());
        assertThat(VerifiedScenarioFields.project("OTHER","modelFlow",units)).isEmpty();
    }
    @Test void catalogOnlyAndLinkedRunStayDifferentAndUnknownRunRevisionIsPreserved() throws Exception {
        var catalog=VerifiedScenarioFields.project("ETC_001","demoScenario",units("stage5-catalog-only.json","tc.demo.scenarios")).orElseThrow();
        assertThat(catalog.sentences().toString()).contains("연결 기록 없음","카탈로그 존재는 연결·실행 증거가 아님").doesNotContain("scenarioId): seed");
        var run=VerifiedScenarioFields.project("ETC_001","demoScenario",units("stage5-demo-run.json","tc.demo.scenarios")).orElseThrow();
        assertThat(run.sentences().toString()).contains("runId): run-1","scenarioId): seed","EQUIPMENT_ONLY","scenarioVersion): UNKNOWN","scenarioSteps): UNKNOWN");
    }
}
