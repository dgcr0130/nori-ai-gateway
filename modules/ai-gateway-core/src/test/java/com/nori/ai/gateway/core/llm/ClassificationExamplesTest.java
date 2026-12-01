package com.nori.ai.gateway.core.llm;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 기대값은 측정에 쓴 Python 기준 구현(식별자 가림 + 글자 2·3-gram TF-IDF 코사인, 점수 같으면 먼저 나온 선례)으로 계산했습니다. */
class ClassificationExamplesTest {
    static ClassificationExamples.Example example(String question) {
        return new ClassificationExamples.Example(question, List.of(new ClassificationExamples.Need("registration", "PHOTO_002")));
    }

    @Test void identifiersAreMaskedAndOtherAsciiWordsLowercased() {
        assertThat(ClassificationExamples.mask("PHOTO_002 설비 IP 알려줘")).isEqualTo("# 설비 ip 알려줘");
        assertThat(ClassificationExamples.mask("EqpBindingService 어디서 호출돼?")).isEqualTo("# 어디서 호출돼?");
        assertThat(ClassificationExamples.mask("tc.comm-log.retention-hours 설정 키는  어디서 읽어?")).isEqualTo("# 설정 키는 어디서 읽어?");
        assertThat(ClassificationExamples.mask("--readRegistration.. DLQ 상태")).isEqualTo("# dlq 상태");
        assertThat(ClassificationExamples.mask("v1.2 GIT.SEARCHCODE abc.")).isEqualTo("# # abc.");
    }

    @Test void nearestRanksSameExpressionFirstAndBreaksTiesByDeclarationOrder() {
        var bank = new ClassificationExamples(List.of(example("PHOTO_002 설비 IP 알려줘"), example("ETCH_003 연결 상태 어때?"),
            example("모델 새로 만들려면 어떻게 해?"), example("CLN_001 설비 IP 알려줘"), example("EqpBindingService 어디서 호출돼?")));
        var expected = Map.of(
            "WET_009 설비 IP 알려줘", List.of(0, 3, 4, 1, 2),
            "DIFF_12 연결 상태 어때", List.of(1, 4, 0, 3, 2),
            "모델 만들려면 어떻게 하나요", List.of(2, 4, 1, 0, 3),
            "handleTrackIn 어디서 호출돼?", List.of(4, 1, 0, 3, 2));
        var questions = List.of("PHOTO_002 설비 IP 알려줘", "ETCH_003 연결 상태 어때?", "모델 새로 만들려면 어떻게 해?", "CLN_001 설비 IP 알려줘", "EqpBindingService 어디서 호출돼?");
        expected.forEach((question, order) -> assertThat(bank.nearest(question, 5).stream().map(ClassificationExamples.Example::question).toList())
            .as(question).isEqualTo(order.stream().map(questions::get).toList()));
        assertThat(bank.nearest("WET_009 설비 IP 알려줘", 2)).hasSize(2);
        assertThat(new ClassificationExamples(List.of()).nearest("질문", 4)).isEmpty();
    }

    @Test void declarationsRejectBlankQuestionsAndNeedCountsOutsideOneToFour() {
        var need = new ClassificationExamples.Need("help", null);
        assertThatThrownBy(() -> new ClassificationExamples.Example(" ", List.of(need))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassificationExamples.Example("질문", List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassificationExamples.Example("질문", Collections.nCopies(5, need))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassificationExamples.Need("bad id", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassificationExamples.Need("help", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassificationExamples.Need("unsupported", null, "delete")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ClassificationExamples.Need("unsupported", null, "outOfScope").act()).isEqualTo("outOfScope");
    }
}
