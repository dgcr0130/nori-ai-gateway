package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.job.InferenceCallContext;
import com.nori.ai.gateway.core.port.InferenceClient;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 분류가 확정된 질문 선례 중 현재 질문과 뜻이 가장 가까운 선례를 고릅니다.
 * 설비·코드 식별자는 가린 문장을 임베딩해 코사인으로 비교하므로 식별자가 달라도 같은 뜻의 선례를 찾습니다.
 * 점수가 같으면 묶음에 먼저 나온 선례를 고릅니다.
 * 선례 벡터는 가린 문장 단위로 한 번만 계산해 보관하므로 같은 임베딩 모델을 쓰는 분류 서비스들이 이 객체를 함께 씁니다.
 */
public final class ClassificationExamples {
    /** 선례 질문 하나와 그 정답 need 목록입니다. 대상이 없는 need 는 subject 를 null 로 둡니다. */
    public record Example(String question, List<Need> needs) {
        public Example {
            if (question == null || question.isBlank() || question.codePointCount(0, question.length()) > 1000) throw invalid();
            needs = needs == null ? List.of() : List.copyOf(needs);
            if (needs.isEmpty() || needs.size() > 4) throw invalid();
        }
    }
    /**
     * 선례 need 하나입니다. act 는 그 요구의 동작(ClassificationIntent.ACTS)이며 모델이 선례의 동작 판단을 따르도록 함께 보입니다.
     * 의도의 동작이 하나뿐이면 act 를 생략할 수 있고, 동작이 여럿인 의도(unsupported)는 소유 시스템 설정 검사가 act 를 요구합니다.
     */
    public record Need(String intent, String subject, String act) {
        public Need {
            if (intent == null || !intent.matches("[A-Za-z0-9_.-]{1,128}")) throw invalid();
            if (subject != null && (subject.isBlank() || subject.codePointCount(0, subject.length()) > 256)) throw invalid();
            if (act != null && !ClassificationIntent.ACTS.contains(act)) throw invalid();
        }
        public Need(String intent, String subject) { this(intent, subject, null); }
    }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern CAMEL = Pattern.compile("[a-z][A-Z]");
    private static final Pattern SPACES = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final int batchSize;
    private final Map<String, double[]> vectors = new ConcurrentHashMap<>();

    /** @param batchSize 한 번의 임베딩 호출에 보낼 최대 문장 수(임베딩 모델 프로필의 묶음 상한)입니다. */
    public ClassificationExamples(int batchSize) {
        if (batchSize < 1) throw new IllegalArgumentException("선례 임베딩 묶음 크기가 잘못되었습니다");
        this.batchSize = batchSize;
    }

    /**
     * 선례 벡터 중 아직 없는 것을 미리 임베딩해 둡니다. 실패는 {@link InferenceClient.EmbeddingFailed} 입니다.
     * 작업 단위 호출 문맥은 실행권 장부에 호출 하나로 기록되므로 임베딩 호출마다 contexts 에서 새 문맥을 받습니다.
     */
    public void prepare(InferenceClient inference, List<Example> examples, Supplier<InferenceCallContext> contexts) {
        vectors(inference, examples, contexts);
    }

    /**
     * 현재 질문과 가장 가까운 선례를 최대 limit 개 고릅니다. 선례가 없으면 임베딩하지 않고 빈 목록입니다.
     * 아직 없는 선례 벡터와 현재 질문을 임베딩하며 실패는 {@link InferenceClient.EmbeddingFailed} 입니다.
     * context 는 분류 작업의 호출 문맥이며 그 작업의 임베딩 호출들이 함께 씁니다.
     */
    public List<Example> nearest(InferenceClient inference, List<Example> examples, String question, int limit, InferenceCallContext context) {
        if (limit < 0) throw new IllegalArgumentException("선례 수가 잘못되었습니다");
        if (examples.isEmpty()) return List.of();
        var candidates = vectors(inference, examples, () -> context);
        var query = unit(inference, List.of(mask(question)), context).getFirst();
        var scores = new double[examples.size()];
        var order = new ArrayList<Integer>();
        for (int i = 0; i < examples.size(); i++) {
            var vector = candidates.get(i);
            if (vector.length != query.length) throw new InferenceClient.EmbeddingFailed(InferenceClient.FailureReason.EMPTY_RESPONSE, null);
            double score = 0;
            for (int d = 0; d < vector.length; d++) score += query[d] * vector[d];
            scores[i] = score;
            order.add(i);
        }
        order.sort(Comparator.<Integer>comparingDouble(i -> -scores[i]).thenComparingInt(i -> i));
        return order.stream().limit(limit).map(examples::get).toList();
    }

    /** 선례 순서대로 단위 벡터를 돌려줍니다. 가린 문장이 같은 선례는 한 번만 임베딩합니다. */
    private List<double[]> vectors(InferenceClient inference, List<Example> examples, Supplier<InferenceCallContext> contexts) {
        var texts = examples.stream().map(example -> mask(example.question())).toList();
        var missing = texts.stream().distinct().filter(text -> !vectors.containsKey(text)).toList();
        for (int start = 0; start < missing.size(); start += batchSize) {
            var batch = missing.subList(start, Math.min(missing.size(), start + batchSize));
            var values = unit(inference, batch, contexts.get());
            for (int i = 0; i < batch.size(); i++) vectors.put(batch.get(i), values.get(i));
        }
        return texts.stream().map(vectors::get).toList();
    }

    /** 문장들을 임베딩해 길이 1 로 맞춘 벡터를 입력 순서대로 돌려줍니다. 수·차원·값이 잘못된 응답은 실패입니다. */
    private static List<double[]> unit(InferenceClient inference, List<String> texts, InferenceCallContext context) {
        var values = inference.embed(texts, context);
        if (values == null || values.size() != texts.size()) throw invalidEmbedding();
        var result = new ArrayList<double[]>();
        for (float[] value : values) {
            if (value == null || value.length == 0 || value.length != values.getFirst().length) throw invalidEmbedding();
            var vector = new double[value.length];
            double norm = 0;
            for (int i = 0; i < value.length; i++) {
                if (!Float.isFinite(value[i])) throw invalidEmbedding();
                vector[i] = value[i];
                norm += vector[i] * vector[i];
            }
            norm = Math.sqrt(norm);
            if (norm == 0) throw invalidEmbedding();
            for (int i = 0; i < vector.length; i++) vector[i] /= norm;
            result.add(vector);
        }
        return result;
    }

    /** 식별자(숫자·밑줄·점·camelCase 를 가진 토큰)는 # 로 가리고 나머지 영문은 소문자로 맞춰 표현 형식만 남깁니다. */
    static String mask(String text) {
        var matcher = TOKEN.matcher(text);
        var masked = new StringBuilder();
        while (matcher.find()) matcher.appendReplacement(masked, java.util.regex.Matcher.quoteReplacement(identifier(matcher.group()) ? " # " : matcher.group().toLowerCase(Locale.ROOT)));
        matcher.appendTail(masked);
        return SPACES.matcher(masked).replaceAll(" ").strip();
    }

    private static boolean identifier(String token) {
        String inner = token.replaceAll("^\\.+|\\.+$", "");
        return token.chars().anyMatch(Character::isDigit) || token.indexOf('_') >= 0 || inner.indexOf('.') >= 0 || CAMEL.matcher(token).find();
    }

    private static InferenceClient.EmbeddingFailed invalidEmbedding() { return new InferenceClient.EmbeddingFailed(InferenceClient.FailureReason.EMPTY_RESPONSE, null); }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("분류 선례 선언이 잘못되었습니다"); }
}
