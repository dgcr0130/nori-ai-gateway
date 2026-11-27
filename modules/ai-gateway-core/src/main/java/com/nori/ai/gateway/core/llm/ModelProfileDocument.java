package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.CallType;
import com.nori.ai.gateway.core.budget.TokenBudgetPolicy;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** 배포 준비와 실제 서빙 검사가 같은 프로필 필드·예산 규칙을 사용하도록 파일 I/O와 분리합니다. */
public final class ModelProfileDocument {
    private ModelProfileDocument() {}

    public static ModelProfile generation(String id, Map<String, Object> value) {
        fields(value, "revision", "serverModel", "transport", "responseFormat", "contextTokens", "evidenceTokens", "budgets", "temperature", "requestTimeout", "tokenizer", "chatTemplate", "usage");
        var budgets = object(value.get("budgets")); fields(budgets, "classify", "compose");
        var classify = budget(object(budgets.get("classify"))); var compose = budget(object(budgets.get("compose")));
        var policy = new TokenBudgetPolicy(integer(value.get("contextTokens"), 1), integer(value.get("evidenceTokens"), 1),
                Map.of(CallType.CLASSIFY, classify, CallType.PLAN, classify, CallType.COMPOSER, compose));
        var usage = object(value.get("usage")); fields(usage, "promptTokensOffset", "verificationCases");
        Object offset = usage.get("promptTokensOffset");
        if (!(offset instanceof Integer || offset instanceof Long)) throw invalid();
        if (!(value.get("temperature") instanceof Number temperature)) throw invalid();
        return new ModelProfile(id, text(value.get("revision")), text(value.get("serverModel")),
                ModelProfile.Transport.valueOf(text(value.get("transport"))), ModelProfile.ResponseFormat.valueOf(text(value.get("responseFormat"))),
                policy, temperature.doubleValue(), duration(value.get("requestTimeout")), asset(object(value.get("tokenizer"))),
                asset(object(value.get("chatTemplate"))), new ModelProfile.UsageContract(Math.toIntExact(((Number) offset).longValue()), asset(object(usage.get("verificationCases")))));
    }

    public static EmbeddingProfile embedding(String id, Map<String, Object> value) {
        fields(value, "revision", "serverModel", "embeddingSpaceId", "dimensions", "preprocessingVersion", "maxBatchSize", "maxInputBytes", "requestTimeout");
        return new EmbeddingProfile(id, text(value.get("revision")), text(value.get("serverModel")), text(value.get("embeddingSpaceId")),
                integer(value.get("dimensions"), 1), text(value.get("preprocessingVersion")), integer(value.get("maxBatchSize"), 1),
                integer(value.get("maxInputBytes"), 1), duration(value.get("requestTimeout")));
    }

    private static TokenBudgetPolicy.CallBudget budget(Map<String, Object> value) {
        fields(value, "inputTokens", "answerTokens", "thinkingTokens", "reserveTokens");
        return new TokenBudgetPolicy.CallBudget(integer(value.get("inputTokens"), 1), integer(value.get("answerTokens"), 1),
                integer(value.get("thinkingTokens"), 0), integer(value.get("reserveTokens"), 1));
    }
    private static ModelProfile.Asset asset(Map<String, Object> value) {
        fields(value, "file", "sha256"); return new ModelProfile.Asset(text(value.get("file")), text(value.get("sha256")));
    }
    private static Duration duration(Object value) {
        String text = text(value);
        return text.matches("[0-9]+s") ? Duration.ofSeconds(Long.parseLong(text.substring(0, text.length() - 1))) : Duration.parse(text);
    }
    private static int integer(Object value, int minimum) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < minimum) throw invalid();
        return Math.toIntExact(((Number) value).longValue());
    }
    private static String text(Object value) { if (!(value instanceof String text)) throw invalid(); return ModelProfile.text(text); }
    @SuppressWarnings("unchecked") private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(key -> !(key instanceof String))) throw invalid();
        return (Map<String, Object>) map;
    }
    private static void fields(Map<String, Object> value, String... names) { if (!Set.of(names).containsAll(value.keySet())) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("모델 프로필 문서 형식이 잘못되었습니다"); }
}
