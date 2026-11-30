package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import com.nori.ai.gateway.core.workflow.EvidenceCoverage;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class AcquisitionClaimGuardTest {
    EvidenceUnit unit(String type,String status) {
        return new EvidenceUnit(type,"안내",SchemaContracts.parse("{}"),"","{}",List.of("READ"),status,"2026-11-26T00:00:00Z",List.of(),SchemaContracts.parse("{}"),List.of(),List.of());
    }
    boolean rejects(String text,List<EvidenceUnit> units) {return AcquisitionClaimGuard.reject(new GroundedAnswer.Sentence(text,List.of(1)),units,List.of());}
    @Test void incompleteOtherAppCannotBeHiddenByCitingOnlyTheCompleteApp() {
        var units=List.of(unit("LOG","SUCCESS"),unit("LOG","PARTIAL"));
        for(String claim:List.of("어제 모든 오류를 확인했습니다.","전체 로그 점검을 완료했습니다.","오류를 모두 조사했습니다.","누락 없이 수집했습니다.","All errors checked.","어제 오류가 없습니다.","에러는 0건입니다."))assertThat(rejects(claim,units)).as(claim).isTrue();
        assertThat(rejects("연결 오류가 발생했습니다.",units)).isFalse();
        assertThat(rejects("전체 오류 없음",List.of(unit("SYSTEM","PARTIAL")))).isTrue();
    }
    @Test void successfulCollectionAndVerifiedDeployedCodeDoNotProveRuntimeCause() {
        for(String type:List.of("LOG","TRACE","GIT")) {
            assertThat(rejects("실제 원인을 확정했습니다.",List.of(unit(type,"SUCCESS")))).isTrue();
            assertThat(rejects("가설을 점검한 뒤 실제 원인을 확정했습니다.",List.of(unit(type,"SUCCESS")))).isTrue();
            assertThat(rejects("운영 원인은 미확인입니다.",List.of(unit(type,"PARTIAL")))).isFalse();
            assertThat(rejects("코드상 예외가 발생하는 조건이며 원인 가설입니다.",List.of(unit(type,"PARTIAL")))).isFalse();
        }
    }
    @Test void selectionLossBlocksCollectionClaimButUnrelatedDocumentProcedureSurvives() {
        var selected=List.of(unit("LOG","SUCCESS"));
        assertThat(AcquisitionClaimGuard.reject(new GroundedAnswer.Sentence("로그를 모두 확인했습니다.",List.of(1)),selected,List.of(new ComposerService.CoverageDigest("incident","COLLECTED",List.of(),List.of("TRUNCATED_ITEMS"))))).isTrue();
        assertThat(rejects("전체 설비 설정을 확인하는 절차입니다.",List.of(unit("DOCUMENT","SUCCESS"),unit("LOG","PARTIAL")))).isFalse();
    }
    private ComposerService.CoverageDigest documentBinding(String key,List<Integer> facts) {
        var requirement=new EvidenceCoverage.Requirement("r2","오류 원인 확인 방법","errorHowto",null,List.of(),true,facts,List.of(),EvidenceCoverage.Completion.UNVERIFIED,List.of(),List.of(key));
        return new ComposerService.CoverageDigest("r2: 오류 원인 확인 방법","COLLECTED",List.of("documents-1"),List.of(),requirement);
    }
    private List<EvidenceUnit> documentAndLog() {
        String body="오류 원인을 확인하는 방법을 설명합니다.\n실제 원인을 확정했습니다.\n어제 모든 오류를 확인했습니다. 전체성은 미확인입니다.";
        var doc=new EvidenceUnit("DOCUMENT","parent",SchemaContracts.JSON.createObjectNode().put("objectKey","howto.md"),"안내",body,List.of("READ"),"SUCCESS",null,List.of(),SchemaContracts.parse("{}"),List.of(),List.of());
        return List.of(doc,unit("LOG","PARTIAL"));
    }
    @Test void onlyExactAccessibleSeparateDocumentProcedureIsExemptAndOperationalConclusionsStillFail() {
        var units=documentAndLog();var binding=List.of(documentBinding("howto.md",List.of(1)));
        var guide=new GroundedAnswer.Sentence("오류 원인을 확인하는 방법을 설명합니다.",List.of(1));
        assertThat(AcquisitionClaimGuard.reject(guide,units,binding,Set.of("READ"))).isFalse();
        assertThat(AcquisitionClaimGuard.reject(guide,units,binding,Set.of())).isTrue();
        assertThat(AcquisitionClaimGuard.reject(guide,units,List.of(documentBinding("other.md",List.of(1))),Set.of("READ"))).isTrue();
        assertThat(AcquisitionClaimGuard.reject(guide,units,List.of(documentBinding("howto.md",List.of(1,2))),Set.of("READ"))).isTrue();
        assertThat(AcquisitionClaimGuard.reject(guide,units,List.of(),Set.of("READ"))).isTrue();
        assertThat(AcquisitionClaimGuard.reject(new GroundedAnswer.Sentence(guide.text(),List.of(1,2)),units,binding,Set.of("READ"))).isTrue();
        for(String text:List.of("실제 원인을 확정했습니다.","어제 모든 오류를 확인했습니다. 전체성은 미확인입니다."))
            assertThat(AcquisitionClaimGuard.reject(new GroundedAnswer.Sentence(text,List.of(1)),units,binding,Set.of("READ"))).as(text).isTrue();
    }
    @Test void qualifiersBelongToTheirOwnStatementAndCannotCancelAnAssertedConclusion() {
        var units=List.of(unit("LOG","PARTIAL"));
        for(String text:List.of("어제 모든 오류를 확인했습니다. 전체성은 미확인입니다.","어제 모든 오류를 확인했습니다, 전체성은 미확인입니다.","실제 원인을 확정했습니다. 원인은 미확인입니다.","이 조건이 실제 원인으로 확정되었습니다."))
            assertThat(rejects(text,units)).as(text).isTrue();
        assertThat(rejects("전체성은 미확인입니다.",units)).isFalse();
        assertThat(rejects("코드상 조건이며 원인 가설입니다.",units)).isFalse();
    }
    @Test void serverRequirementBindingDoesNotChangeTheExistingModelWireOrItsBudgetInput() {
        var bound=documentBinding("howto.md",List.of(1));
        var legacy=new ComposerService.CoverageDigest(bound.need(),bound.status(),bound.sources(),bound.missingItems());
        assertThat(GroundedFacts.data("질문",documentAndLog(),Optional.empty(),List.of(bound)))
            .isEqualTo(GroundedFacts.data("질문",documentAndLog(),Optional.empty(),List.of(legacy)));
    }
}
