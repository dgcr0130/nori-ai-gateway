package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DocumentGuidanceProjectionTest {
    EvidenceUnit doc(String body,boolean guide){return new EvidenceUnit("DOCUMENT","p",SchemaContracts.JSON.createObjectNode().put("objectKey","guide.md").put("revision","a".repeat(64)),"안내",body,List.of("READ"),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of()).withValues(SchemaContracts.JSON.createObjectNode().put("documentGuideExcerpt",guide));}
    @Test void omittedEndingAndForeignMutationUseOnlySelectedOriginalParagraphs() {
        var units=List.of(doc("시작한다.\n중지할 때까지 반복한다.\n전체 종료 후 현재 상태와 오류를 확인한다.",true),doc("Check Out으로 EDIT 작업본을 연다.",false));
        String raw=FactCheckTest.rows(FactCheckTest.row("시작한다.","e1"),FactCheckTest.row("이操作는 EDIT 작업본을 엽니다.","e2"));
        var checked=new FactCheck(text->List.of()).evaluate(raw,units,List.of(),reason->{});
        var result=DocumentGuidanceProjection.project(raw,units,checked,Set.of("READ")).orElseThrow();
        assertThat(result.sentences()).extracting(GroundedAnswer.Sentence::text).containsExactly("문서 원문: “시작한다.”","문서 원문: “중지할 때까지 반복한다.”","문서 원문: “전체 종료 후 현재 상태와 오류를 확인한다.”","문서 원문: “Check Out으로 EDIT 작업본을 연다.”");
        assertThat(result.sentences()).allSatisfy(s->assertThat(s.text()).doesNotContain("操作"));
        assertThat(result.sentences().getLast().citations()).containsExactly(2);
    }
    @Test void noServerGuideOptInOrNoPermissionDoesNotEnableProjectionAndSourceForeignLiteralSurvives() {
        String raw=FactCheckTest.rows(FactCheckTest.row("操作 키를 선택한다.","e2"));
        var units=List.of(doc("종료 후 확인한다.",true),doc("操作 키를 선택한다.",false));
        var checked=new FactCheck(text->List.of()).evaluate(raw,units,List.of(),reason->{});
        assertThat(DocumentGuidanceProjection.project(raw,units,checked,Set.of())).isEmpty();
        assertThat(DocumentGuidanceProjection.project(raw+" trailing",units,checked,Set.of("READ"))).isEmpty();
        assertThat(DocumentGuidanceProjection.project(raw,List.of(doc("종료 후 확인한다.",false),units.get(1)),checked,Set.of("READ"))).isEmpty();
        assertThat(DocumentGuidanceProjection.project(raw,units,checked,Set.of("READ")).orElseThrow().sentences()).contains(new GroundedAnswer.Sentence("操作 키를 선택한다.",List.of(2)));
    }
}
