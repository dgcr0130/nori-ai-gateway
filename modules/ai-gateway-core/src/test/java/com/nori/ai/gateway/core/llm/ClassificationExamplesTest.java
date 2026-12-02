package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ClassificationExamplesTest {
    static ClassificationExamples.Example example(String question) {
        return new ClassificationExamples.Example(question, List.of(new ClassificationExamples.Need("registration", "PHOTO_002")));
    }
    static final InferenceCallContext CALL = InferenceCallContext.operation("SYSTEM", InferenceCallContext.OwnerKind.INDEX, new CancellationToken(), InferenceCallContext.Purpose.INDEX_EMBEDDING);

    /** 가린 문장마다 정한 벡터를 돌려주고 호출마다 보낸 문장을 기록합니다. */
    static class Embeddings implements InferenceClient {
        final Map<String, float[]> vectors;
        final List<List<String>> calls = new ArrayList<>();
        final List<InferenceCallContext> contexts = new ArrayList<>();
        Embeddings(Map<String, float[]> vectors) { this.vectors = vectors; }
        @Override public ChatOutcome chat(CallType type, List<ChatMessage> messages, int maxTokens) { throw new AssertionError("선례 검색은 생성 호출을 하지 않습니다"); }
        @Override public List<float[]> embed(List<String> inputs, InferenceCallContext context) { contexts.add(context); return embed(inputs); }
        @Override public List<float[]> embed(List<String> inputs) {
            calls.add(List.copyOf(inputs));
            return inputs.stream().map(input -> Objects.requireNonNull(vectors.get(input), input)).toList();
        }
    }

    @Test void identifiersAreMaskedAndOtherAsciiWordsLowercased() {
        assertThat(ClassificationExamples.mask("PHOTO_002 설비 IP 알려줘")).isEqualTo("# 설비 ip 알려줘");
        assertThat(ClassificationExamples.mask("EqpBindingService 어디서 호출돼?")).isEqualTo("# 어디서 호출돼?");
        assertThat(ClassificationExamples.mask("tc.comm-log.retention-hours 설정 키는  어디서 읽어?")).isEqualTo("# 설정 키는 어디서 읽어?");
        assertThat(ClassificationExamples.mask("--readRegistration.. DLQ 상태")).isEqualTo("# dlq 상태");
        assertThat(ClassificationExamples.mask("v1.2 GIT.SEARCHCODE abc.")).isEqualTo("# # abc.");
    }

    @Test void nearestRanksByCosineOfMaskedSentencesAndBreaksTiesByDeclarationOrder() {
        var examples = List.of(example("PHOTO_002 설비 IP 알려줘"), example("ETCH_003 연결 상태 어때?"),
            example("모델 새로 만들려면 어떻게 해?"), example("CLN_001 설비 IP 알려줘"), example("EqpBindingService 어디서 호출돼?"));
        // 길이가 1 이 아닌 벡터도 길이를 맞춘 뒤 비교합니다: (3,4) 는 (0.6,0.8) 입니다.
        var client = new Embeddings(Map.of("# 설비 ip 알려줘", new float[]{3, 4}, "# 연결 상태 어때?", new float[]{1, 0},
            "모델 새로 만들려면 어떻게 해?", new float[]{0, 2}, "# 어디서 호출돼?", new float[]{0, 1}));
        var bank = new ClassificationExamples(2);
        var issued = new ArrayList<InferenceCallContext>();
        bank.prepare(client, examples, () -> {
            var context = InferenceCallContext.operation("SYSTEM", InferenceCallContext.OwnerKind.INDEX, new CancellationToken(), InferenceCallContext.Purpose.INDEX_EMBEDDING);
            issued.add(context);
            return context;
        });
        // 가린 문장이 같은 두 선례는 한 번만 임베딩하고 묶음 크기를 넘기지 않습니다.
        assertThat(client.calls).containsExactly(List.of("# 설비 ip 알려줘", "# 연결 상태 어때?"), List.of("모델 새로 만들려면 어떻게 해?", "# 어디서 호출돼?"));
        // 작업 단위 호출 문맥은 실행권 장부에 호출 하나로 기록되므로 묶음마다 새 문맥을 씁니다.
        assertThat(client.contexts).containsExactlyElementsOf(issued);
        assertThat(issued).extracting(InferenceCallContext::ownerKey).hasSize(2).doesNotHaveDuplicates();
        assertThat(bank.nearest(client, examples, "WET_009 설비 IP 알려줘", 5, CALL)).containsExactly(
            examples.get(0), examples.get(3), examples.get(2), examples.get(4), examples.get(1));
        assertThat(bank.nearest(client, examples, "handleTrackIn 어디서 호출돼?", 2, CALL)).containsExactly(examples.get(2), examples.get(4));
        // 미리 계산한 선례는 다시 임베딩하지 않고 질문만 한 건씩 임베딩합니다.
        assertThat(client.calls.subList(2, client.calls.size())).containsExactly(List.of("# 설비 ip 알려줘"), List.of("# 어디서 호출돼?"));
        // 분류 중 임베딩은 그 분류 작업의 문맥을 씁니다.
        assertThat(client.contexts.subList(2, client.contexts.size())).containsOnly(CALL);
        // 보일 선례가 없으면 질문도 임베딩하지 않습니다.
        assertThat(bank.nearest(client, List.of(), "질문", 4, CALL)).isEmpty();
        assertThat(client.calls).hasSize(4);
        assertThatThrownBy(() -> bank.nearest(client, examples, "질문", -1, CALL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassificationExamples(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void malformedEmbeddingsFailAsEmbeddingFailures() {
        var examples = List.of(example("PHOTO_002 설비 IP 알려줘"));
        var cases = Map.<String, InferenceClient>of(
            "개수", new Embeddings(Map.of()) { @Override public List<float[]> embed(List<String> inputs) { return List.of(); } },
            "비유한", new Embeddings(Map.of("# 설비 ip 알려줘", new float[]{Float.NaN, 1})),
            "영벡터", new Embeddings(Map.of("# 설비 ip 알려줘", new float[]{0, 0})),
            "빈벡터", new Embeddings(Map.of("# 설비 ip 알려줘", new float[0])),
            "차원", new Embeddings(Map.of("# 설비 ip 알려줘", new float[]{1, 0}, "# 상태", new float[]{1, 0, 0})));
        cases.forEach((name, client) -> assertThatThrownBy(() -> new ClassificationExamples(4).nearest(client, examples, "ETCH_001 상태", 4, CALL))
            .as(name).isInstanceOf(InferenceClient.EmbeddingFailed.class));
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
