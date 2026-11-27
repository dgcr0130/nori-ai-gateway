package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.TokenBudgetPolicy;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/** 모델 교체 때 예산·계수·응답 계약의 일부만 바뀌지 않도록 하나의 불변 입력으로 묶습니다. */
public record ModelProfile(String id, String revision, String serverModel, Transport transport,
        ResponseFormat responseFormat, TokenBudgetPolicy tokenBudget, double temperature,
        Duration requestTimeout, Asset tokenizer, Asset chatTemplate, UsageContract usage) {
    public enum Transport { OPENAI_CHAT_COMPLETIONS }
    public enum ResponseFormat { JSON_SCHEMA }

    /** 경로는 외부 읽기 전용 자료의 참조이며 core는 파일이나 네트워크를 열지 않습니다. */
    public record Asset(String file, String sha256) {
        public Asset {
            file = text(file);
            sha256 = digest(sha256);
            if (file.contains("://") || file.indexOf('\0') >= 0) throw invalid();
        }
    }

    /** 허용 오차 대신 검증 자료에 결속한 정확한 계수 차이만 표현합니다. 자료 실검증은 준비 단계의 책임입니다. */
    public record UsageContract(int promptTokensOffset, Asset verificationCases) {
        public UsageContract { Objects.requireNonNull(verificationCases, "사용량 검증 자료가 필요합니다"); }

        public boolean matches(int countedPromptTokens, int reportedPromptTokens) {
            if (countedPromptTokens < 1 || reportedPromptTokens < 0) throw invalid();
            long expected = (long) countedPromptTokens + promptTokensOffset;
            return expected >= 0 && expected <= Integer.MAX_VALUE && expected == reportedPromptTokens;
        }
    }

    public ModelProfile {
        id = text(id);
        revision = digest(revision);
        serverModel = text(serverModel);
        Objects.requireNonNull(transport, "생성 전송 계약이 필요합니다");
        Objects.requireNonNull(responseFormat, "구조화 응답 계약이 필요합니다");
        Objects.requireNonNull(tokenBudget, "토큰 예산이 필요합니다");
        Objects.requireNonNull(tokenizer, "토큰 계수 자료가 필요합니다");
        Objects.requireNonNull(chatTemplate, "대화 템플릿 자료가 필요합니다");
        Objects.requireNonNull(usage, "사용량 계약이 필요합니다");
        positive(requestTimeout);
        if (!Double.isFinite(temperature) || temperature < 0 || temperature > 2
                || Math.abs((long) usage.promptTokensOffset()) >= tokenBudget.contextTokens()) throw invalid();
        for (var type : com.nori.ai.gateway.core.budget.CallType.values()) {
            var budget = tokenBudget.budget(type);
            if ((long) budget.inputLimit() + budget.answerLimit() + budget.thinkingLimit()
                    + budget.reserveTokens() > tokenBudget.contextTokens()) throw invalid();
        }
    }

    public int contextTokens() { return tokenBudget.contextTokens(); }

    static String text(String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return value;
    }

    static String digest(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{64}")) throw invalid();
        return value.toLowerCase(Locale.ROOT);
    }

    static void positive(Duration value) {
        if (value == null || value.isNegative() || value.isZero()) throw invalid();
        try { value.toNanos(); }
        catch (ArithmeticException overflow) { throw invalid(); }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("모델 프로필 계약이 잘못되었습니다");
    }
}
