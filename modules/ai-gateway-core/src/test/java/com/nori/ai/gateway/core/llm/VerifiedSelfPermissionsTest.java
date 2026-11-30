package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** TC 실제 handler가 만든 가상 사용자 결과를 소비하며 원천 코드·API 의미의 결속을 확인합니다. */
class VerifiedSelfPermissionsTest {
    private List<EvidenceUnit> units() throws Exception {
        try(var input=getClass().getResourceAsStream("/fixtures/requirement-coverage/stage5-own-permissions.json")) {
            var source=SchemaContracts.JSON.readTree(input);var units=new ArrayList<EvidenceUnit>();
            for(var item:source.path("items")) {
                var location=SchemaContracts.JSON.createObjectNode().put("toolId","tc.auth.myPermissions").put("ref",item.path("ref").asString()).put("accessScope","AUTHENTICATED_SELF").put("actorSubject","7").put("observedAt","2026-11-26T05:00:00Z");
                units.add(new EvidenceUnit("SYSTEM",null,location,"",item.path("text").asString(),List.of(),"PARTIAL","2026-11-26T05:00:00Z",List.of("sessionValidityAtObservation"),SchemaContracts.JSON.createObjectNode(),List.of(),List.of()).withValues(item.get("values")).withStepId("call-1"));
            }
            return units;
        }
    }
    @Test void actualCodesAndEachApisMeaningRemainSeparateAndScopeIsExplicit() throws Exception {
        var projection=VerifiedSelfPermissions.project("7",units()).orElseThrow();
        assertThat(projection.codes()).containsExactlyInAnyOrder("EQP_READ","MODEL_WRITE");
        assertThat(projection.sentences()).anySatisfy(sentence->{assertThat(sentence.text()).contains("EQP_READ: 설비 조회","GET").doesNotContain("수정","DELETE");assertThat(sentence.citations()).containsExactly(2);});
        assertThat(projection.sentences()).anySatisfy(sentence->assertThat(sentence.text()).contains("MODEL_WRITE: 모델 등록·수정·삭제","POST,PUT,DELETE"));
        assertThat(projection.sentences()).anySatisfy(sentence->assertThat(sentence.text()).contains("실제 자원·상태·추가 조건의 충족을 보장하지 않음"));
        assertThat(VerifiedSelfPermissions.covers("myPermissions",units(),projection.sentences())).isTrue();
    }
    @Test void foreignActorAndRevokedCodesCannotBeRecreatedFromOldDefinitions() throws Exception {
        var units=units();assertThat(VerifiedSelfPermissions.project("8",units)).isEmpty();
        var values=units.getFirst().values().deepCopy();((tools.jackson.databind.node.ObjectNode)values).putArray("permissionCodes");
        units.set(0,units.getFirst().withValues(values));
        var projection=VerifiedSelfPermissions.project("7",units).orElseThrow();
        assertThat(projection.codes()).isEmpty();assertThat(projection.sentences()).noneSatisfy(sentence->assertThat(sentence.text()).contains("MODEL_WRITE"));
    }
    @Test void knownCodesWithoutTheirApiDefinitionsRemainIncomplete() throws Exception {
        var summary=units().subList(0,1);var projection=VerifiedSelfPermissions.project("7",summary).orElseThrow();
        assertThat(projection.codes()).contains("EQP_READ","MODEL_WRITE");
        assertThat(VerifiedSelfPermissions.covers("myPermissions",summary,projection.sentences())).isFalse();
    }
}
