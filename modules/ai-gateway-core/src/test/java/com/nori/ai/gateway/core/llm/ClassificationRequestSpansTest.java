package com.nori.ai.gateway.core.llm;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 질문·출력은 판정 세트에서 모델이 request 를 원문과 다르게 써서 거부됐던 실제 사례입니다. */
class ClassificationRequestSpansTest {
    static List<String> align(String question, String... requests) {
        return ClassificationRequestSpans.align(question, Arrays.asList(requests)).orElseThrow();
    }

    @Test void verbatimRequestsAndMissingOnesStayAsTheyAre() {
        assertThat(align("CLN_001 등록 정보와 연결 상태", "CLN_001 등록 정보", "연결 상태")).containsExactly("CLN_001 등록 정보", "연결 상태");
        assertThat(align("질문", null, "질문")).containsExactly(null, "질문");
    }

    @Test void aSharedSubjectOwnedByAnotherNeedIsLeftOutOfTheAlignedSpan() {
        assertThat(align("RIVET_2 config / connection / dlq 다 봐줘", "RIVET_2 config", "RIVET_2 connection", "RIVET_2 dlq"))
            .containsExactly("RIVET_2 config", "connection", "dlq");
        assertThat(align("REFLOW_33 소속 라인이랑 Business App 확인해 주세요", "REFLOW_33 소속 라인", "REFLOW_33 소속 Business App"))
            .containsExactly("REFLOW_33 소속 라인", "Business App");
        assertThat(align("INS_301 모델 정의와 처리 흐름 둘 다 조회", "INS_301 모델 정의", "INS_301 처리 흐름")).containsExactly("INS_301 모델 정의", "처리 흐름");
    }

    @Test void tokensInOrderSpanFromTheFirstToTheLastToken() {
        assertThat(align("CVD_003 T3, T5, T6 값 알려줘", "CVD_003 T3, T6 값 알려줘")).containsExactly("CVD_003 T3, T5, T6 값 알려줘");
        String question = "연결 끊긴 설비 다시 붙일 때 Restart 를 눌러야 해요 Reconnect 를 눌러야 해요? 둘이 뭐가 다른지 설명 부탁드려요";
        assertThat(align(question, "Restart 를 눌러야 해요 Reconnect 를 눌러야 해요?", "둘 이 뭐가 다른지 설명 부탁드려요"))
            .containsExactly("Restart 를 눌러야 해요 Reconnect 를 눌러야 해요?", "둘이 뭐가 다른지 설명 부탁드려요");
    }

    @Test void changedMissingOrReorderedTokensAndSpansOwnedByOtherNeedsCannotBeAligned() {
        String changed = "삼층 웹 장비 3F_WET_02 지금 상태 어떤가요";
        assertThat(ClassificationRequestSpans.alignable("삼층 웻 장비 3F_WET_02 지금 상태 어떤가요", changed)).isFalse();
        assertThat(ClassificationRequestSpans.align("삼층 웻 장비 3F_WET_02 지금 상태 어떤가요", List.of(changed))).isEmpty();
        assertThat(ClassificationRequestSpans.alignable("상태 다음 연결", "연결 상태")).isFalse();
        assertThat(ClassificationRequestSpans.align("CLN_001 상태", List.of("CLN_001 상태", "CLN_001  상태"))).as("모든 토큰이 다른 need 구간").isEmpty();
        assertThat(ClassificationRequestSpans.align("앞 가운데 뒤", List.of("가운데", "앞 뒤"))).as("다른 need 구간을 가로지름").isEmpty();
    }
}
