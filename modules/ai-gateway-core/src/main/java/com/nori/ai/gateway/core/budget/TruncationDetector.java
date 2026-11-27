package com.nori.ai.gateway.core.budget;

/**
 * 서버 잘림 2차 방어입니다. 기존 호출은 완전 일치, 선택 프로필은 검증 자료의 고정 offset을 정확히 적용합니다.
 * 상대 오차 허용이나 임의 차이 무시로 template·계수 불일치를 숨기지 않습니다.
 */
public final class TruncationDetector {
    private final int promptTokensOffset;
    public TruncationDetector() { this.promptTokensOffset = 0; }
    private TruncationDetector(com.nori.ai.gateway.core.llm.ModelProfile.UsageContract usage) { this.promptTokensOffset = usage.promptTokensOffset(); }
    public static TruncationDetector fromUsage(com.nori.ai.gateway.core.llm.ModelProfile.UsageContract usage) { return new TruncationDetector(usage); }
    public enum Result { OK, TRUNCATED }

    public Result check(int count, int usagePromptTokens) {
        if (count < 1 || usagePromptTokens < 0) throw new IllegalArgumentException("토큰 수가 올바르지 않습니다");
        return (long) usagePromptTokens != (long) count + promptTokensOffset ? Result.TRUNCATED : Result.OK;
    }
}
