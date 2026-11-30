package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class VerifiedRegistrationFieldsTest {
    private List<EvidenceUnit> units() throws Exception {
        try(var in=getClass().getResourceAsStream("/fixtures/requirement-coverage/saved-registration.json")) {
            List<EvidenceUnit> values=SchemaContracts.JSON.readValue(in,new tools.jackson.core.type.TypeReference<List<EvidenceUnit>>(){});
            return values.stream().map(u->u.withStepId("call-1")).toList();
        }
    }
    @Test void appliedAndExplicitVersionComparisonKeepOriginalSparseNumbers() throws Exception {
        var units=units();var applied=VerifiedRegistrationFields.project("ETC_001의 적용 파라미터 버전과 그 버전의 PORTCOUNT 값을 알려 주세요","ETC_001",units).orElseThrow();
        assertThat(applied.complete()).isTrue();assertThat(applied.sentences()).hasSize(2);
        var port=applied.sentences().stream().filter(s->s.text().contains("PORTCOUNT")).findFirst().orElseThrow();
        assertThat(port.citations()).containsExactly(1,8);assertThat(port.text()).contains("26.07.11.0000","파라미터 값(paramValue): 1").doesNotContain("26.07.11.0001");
        var both=VerifiedRegistrationFields.project("ETC_001에서 PORTCOUNT의 26.07.11.0000 버전 값과 26.07.11.0001 버전 값을 구분해서 알려 주세요","ETC_001",units).orElseThrow();
        assertThat(both.complete()).isTrue();assertThat(both.sentences()).extracting(GroundedAnswer.Sentence::citations).containsExactly(List.of(8),List.of(6));
        assertThat(VerifiedRegistrationFields.covers("ETC_001 PORTCOUNT 알려줘","ETC_001",units,List.of(new GroundedAnswer.Sentence("현재 적용된 PORTCOUNT는 3입니다",List.of(6))))).isFalse();
    }
    @Test void naturalSingleAndCompoundFieldsAreTypedWithoutInventingUnits() throws Exception {
        var units=units();
        for(String q:List.of("ETC_001 설비 포트 알려줘","ETC_001에 설정해 둔 통신 포트 번호가 몇 번인가요?")) {
            var p=VerifiedRegistrationFields.project(q,"ETC_001",units).orElseThrow();assertThat(p.complete()).isTrue();
            assertThat(p.sentences()).containsExactly(new GroundedAnswer.Sentence("ETC_001 설비 포트(eqpPort): 6100",List.of(1)));
        }
        var p=VerifiedRegistrationFields.project("ETC_001 설비 포트 및 하트비트 간격을 알려 주세요","ETC_001",units).orElseThrow();
        assertThat(p.complete()).isTrue();assertThat(p.sentences()).hasSize(2);assertThat(p.sentences().toString()).doesNotContain("30초");
    }
    @Test void basicVariantsProjectTheSameSeventeenFieldsAndNoOtherVersion() throws Exception {
        var a=VerifiedRegistrationFields.project("ETC_001 설비의 정보를 알려줘","ETC_001",units()).orElseThrow();
        var b=VerifiedRegistrationFields.project("ETC_001 설비에 등록된 정보를 알려 주세요","ETC_001",units()).orElseThrow();
        assertThat(a.complete()).isTrue();assertThat(b).isEqualTo(a);assertThat(a.sentences()).hasSize(17);
        assertThat(a.sentences().toString()).doesNotContain("26.07.11.0001","30초","7일");
        assertThat(a.sentences().stream().flatMap(s->s.citations().stream()).distinct()).containsExactlyInAnyOrder(1,2,3,4,5,8,9,13);
    }
    @Test void equivalentReadGrammarIsSharedByBasicAndIndividualFieldsWithoutDroppingOtherActions() throws Exception {
        var units=units();var expected=VerifiedRegistrationFields.project("ETC_001 설비의 정보를 알려줘","ETC_001",units).orElseThrow();
        for(String request:List.of("ETC_001 설비 정보를 정리해 주세요","ETC_001 등록 정보를 보여 주세요","ETC_001 등록 정보를 조회해 주십시오"))
            assertThat(VerifiedRegistrationFields.project(request,"ETC_001",units)).contains(expected);
        assertThat(VerifiedRegistrationFields.project("ETC_001 설비 포트를 보여 주세요","ETC_001",units).orElseThrow().sentences()).hasSize(1);
        for(String request:List.of("ETC_001 등록 정보를 변경해 주세요","ETC_001 등록 정보의 원인을 분석해 주세요","ETC_001 등록 정보와 배포 결과를 정리해 주세요","ETC_001 등록 정보 및 연결 상태를 보여 주세요","ETC_0010 등록 정보를 보여 주세요"))
            assertThat(VerifiedRegistrationFields.project(request,"ETC_001",units)).isEmpty();
    }
    @Test void sourceOwnerSurvivesProjectionAndCannotBecomeEquipmentOrPortState() throws Exception {
        var units=units();var p=VerifiedRegistrationFields.project("ETC_001 설비의 정보를 알려줘","ETC_001",units).orElseThrow();
        var state=p.sentences().stream().filter(s->s.text().contains("상태(status)")).findFirst().orElseThrow();
        assertThat(state.text()).isEqualTo("ETC_001 [등록 모델] 상태(status): DEPRECATED");assertThat(state.citations()).containsExactly(3);
        assertThat(p.sentences().stream().filter(s->s.text().contains("portState")).findFirst().orElseThrow().text()).contains("[설비 포트]","DOWN");
        assertThat(VerifiedRegistrationFields.ownershipMatches(state.text(),state.citations(),units)).isTrue();
        for(String request:List.of("ETC_001 설비 상태 알려줘","ETC_001 설비 운영 상태 알려줘","ETC_001 운영 상태를 정리해 주세요"))
            assertThat(VerifiedRegistrationFields.project(request,"ETC_001",units)).isEmpty();
        assertThat(VerifiedRegistrationFields.project("ETC_001 모델 상태 알려줘","ETC_001",units).orElseThrow().sentences()).containsExactly(state);
        var port=VerifiedRegistrationFields.project("ETC_001 포트 상태 알려줘","ETC_001",units).orElseThrow();
        assertThat(port.complete()).isTrue();assertThat(port.sentences()).extracting(GroundedAnswer.Sentence::citations).containsExactly(List.of(13));
        for(String text:List.of("ETC_001 상태(status): DEPRECATED","ETC_001 [설비 포트] 상태(status): DEPRECATED","ETC_001 [설비 등록 정보] 상태(status): DEPRECATED")) {
            assertThat(VerifiedRegistrationFields.ownershipMatches(text,List.of(3),units)).isFalse();
            var wrong=p.sentences().stream().map(s->s==state?new GroundedAnswer.Sentence(text,List.of(3)):s).toList();
            assertThat(VerifiedRegistrationFields.covers("ETC_001 설비의 정보를 알려줘","ETC_001",units,wrong)).isFalse();
        }
        var altered=new ArrayList<>(units);var model=SchemaContracts.JSON.valueToTree(units.get(2));
        ((tools.jackson.databind.node.ObjectNode)model).put("body",units.get(2).body().replace("[등록 모델]","[설비 포트]"));
        altered.set(2,SchemaContracts.JSON.treeToValue(model,EvidenceUnit.class));
        assertThat(VerifiedRegistrationFields.project("ETC_001 설비의 정보를 알려줘","ETC_001",altered).orElseThrow().complete()).isFalse();
    }
    @Test void repeatedStateKeysRemainAmbiguousAndRenamedEntityUsesItsOwnSourceOwner() throws Exception {
        var units=new ArrayList<>(units());
        for(int number:List.of(0,12)) {
            var node=SchemaContracts.JSON.valueToTree(units.get(number));
            ((tools.jackson.databind.node.ObjectNode)node.get("values")).put("status",number==0?"RUNNING":"DOWN");
            ((tools.jackson.databind.node.ObjectNode)node).put("body",units.get(number).body()+"\n상태(status): "+(number==0?"RUNNING":"DOWN"));
            units.set(number,SchemaContracts.JSON.treeToValue(node,EvidenceUnit.class));
        }
        assertThat(VerifiedRegistrationFields.project("ETC_001 status 알려줘","ETC_001",units).orElseThrow().complete()).isFalse();
        var renamed=SchemaContracts.JSON.<List<EvidenceUnit>>readValue(SchemaContracts.JSON.writeValueAsString(units()).replace("ETC_001","DEV_732"),new tools.jackson.core.type.TypeReference<List<EvidenceUnit>>(){});
        var p=VerifiedRegistrationFields.project("DEV_732 등록 정보를 정리해 주세요","DEV_732",renamed).orElseThrow();
        assertThat(p.complete()).isTrue();assertThat(p.sentences().stream().filter(s->s.text().contains("status")).findFirst().orElseThrow().text()).isEqualTo("DEV_732 [등록 모델] 상태(status): DEPRECATED");
    }
    @Test void exactFieldBodyAndTypedValueMustAgreeAndUnknownNeverCompletes() throws Exception {
        for(String value:List.of("6200","null","\"UNKNOWN\"")) {
            var units=new ArrayList<>(units());var root=units.getFirst();var values=root.values().deepCopy();((tools.jackson.databind.node.ObjectNode)values).set("eqpPort",SchemaContracts.parse(value));units.set(0,root.withValues(values));
            assertThat(VerifiedRegistrationFields.project("ETC_001 설비 포트 알려줘","ETC_001",units).orElseThrow().complete()).isFalse();
        }
    }
    @Test void parentTargetStepObservationAndParameterAmbiguityAreNotBorrowed() throws Exception {
        var original=units();
        assertThat(VerifiedRegistrationFields.project("ETC_001 설비 포트 알려줘","ETC_0010",original)).isEmpty();
        var noRoot=new ArrayList<>(original);noRoot.removeFirst();assertThat(VerifiedRegistrationFields.project("ETC_001 PORTCOUNT 알려줘","ETC_001",noRoot)).isEmpty();
        var otherStep=new ArrayList<>(original);otherStep.set(7,original.get(7).withStepId("other"));
        assertThat(VerifiedRegistrationFields.project("ETC_001 PORTCOUNT 알려줘","ETC_001",otherStep).orElseThrow().complete()).isFalse();
        var duplicate=new ArrayList<>(original);duplicate.add(original.get(7));assertThat(VerifiedRegistrationFields.project("ETC_001 PORTCOUNT 알려줘","ETC_001",duplicate).orElseThrow().complete()).isFalse();
        var mismatch=new ArrayList<>(original);var field=original.get(7);var location=field.location().deepCopy();((tools.jackson.databind.node.ObjectNode)location).put("observedAt","2026-11-25T23:09:40Z");
        mismatch.set(7,new EvidenceUnit(field.sourceType(),field.parentKey(),location,field.header(),field.body(),field.permissions(),field.status(),field.observedAt(),field.missingFields(),field.retentionMeta(),field.warnings(),field.childLocations(),field.values(),field.stepId()));
        assertThat(VerifiedRegistrationFields.project("ETC_001 PORTCOUNT 알려줘","ETC_001",mismatch).orElseThrow().complete()).isFalse();
    }
    @Test void unsupportedRequestsAndRealLiteralDataAreNotReinterpreted() throws Exception {
        assertThat(VerifiedRegistrationFields.project("ETC_001 포트를 변경해 주세요","ETC_001",units())).isEmpty();
        assertThat(VerifiedRegistrationFields.project("ETC_001 원인을 분석해 주세요","ETC_001",units())).isEmpty();
        var source=new ArrayList<>(units());var first=source.getFirst();var values=first.values().deepCopy();((tools.jackson.databind.node.ObjectNode)values).put("eqpPort","[6] [1]");
        source.set(0,new EvidenceUnit(first.sourceType(),first.parentKey(),first.location(),first.header(),first.body().replace("설비 포트(eqpPort): 6100","설비 포트(eqpPort): [6] [1]"),first.permissions(),first.status(),first.observedAt(),first.missingFields(),first.retentionMeta(),first.warnings(),first.childLocations(),values,first.stepId()));
        var p=VerifiedRegistrationFields.project("ETC_001 설비 포트 알려줘","ETC_001",source).orElseThrow();assertThat(p.sentences().getFirst().text()).endsWith("[6] [1]");assertThat(p.sentences().getFirst().citations()).containsExactly(1);
    }
    @Test void splitVersionRequirementUsesOnlyTheUniqueCurrentScopedParameterName() throws Exception {
        var units=units();String request="26.07.11.0001 버전 값";
        assertThat(VerifiedRegistrationFields.project(request,"ETC_001",units)).isEmpty();
        var p=VerifiedRegistrationFields.project(request,"ETC_001",units,"ETC_001 PORTCOUNT의 26.07.11.0000 버전 값과 "+request).orElseThrow();
        assertThat(p.complete()).isTrue();assertThat(p.sentences()).extracting(GroundedAnswer.Sentence::citations).containsExactly(List.of(6));
        assertThat(VerifiedRegistrationFields.project(request,"ETC_001",units,"PORTCOUNT 및 PROCESS_TYPE")).isEmpty();
        assertThat(VerifiedRegistrationFields.project(request,"ETC_0010",units,"PORTCOUNT")).isEmpty();
        var ambiguous=new ArrayList<>(units);ambiguous.add(units.getFirst());
        assertThat(VerifiedRegistrationFields.project("ETC_001 PORTCOUNT 알려줘","ETC_001",ambiguous).orElseThrow().complete()).isFalse();
        assertThat(VerifiedRegistrationFields.project("ETC_001 적용 PORTCOUNT 26.07.11.0001 값 알려줘","ETC_001",units).orElseThrow().complete()).isFalse();
    }
}
