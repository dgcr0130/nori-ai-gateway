package com.nori.ai.gateway.core.llm;

import java.time.Duration;
import java.util.List;

/** 모델 태그·주소·차원만으로 서로 다른 임베딩 공간을 같은 것으로 재사용하지 않습니다. */
public record EmbeddingProfile(String id, String revision, String serverModel, String embeddingSpaceId,
        int dimensions, String preprocessingVersion, int maxBatchSize, int maxInputBytes,
        Duration requestTimeout) {
    public EmbeddingProfile {
        id = ModelProfile.text(id);
        revision = ModelProfile.digest(revision);
        serverModel = ModelProfile.text(serverModel);
        embeddingSpaceId = ModelProfile.text(embeddingSpaceId);
        preprocessingVersion = ModelProfile.text(preprocessingVersion);
        ModelProfile.positive(requestTimeout);
        if (dimensions < 1 || maxBatchSize < 1 || maxInputBytes < 1) throw invalid();
    }

    /** 전송 전 입력 수와 UTF-8 바이트 예산을 검사하며 불완전한 Unicode를 대체 문자로 바꾸지 않습니다. */
    public void validateInputs(List<String> inputs) {
        if (inputs == null || inputs.isEmpty() || inputs.size() > maxBatchSize) throw invalid();
        for (String input : inputs) {
            if (input == null) throw invalid();
            try {
                var encoder = java.nio.charset.StandardCharsets.UTF_8.newEncoder();
                if (encoder.encode(java.nio.CharBuffer.wrap(input)).remaining() > maxInputBytes) throw invalid();
            } catch (java.nio.charset.CharacterCodingException malformed) {
                throw new IllegalArgumentException("임베딩 입력 문자가 잘못되었습니다", malformed);
            }
        }
    }

    /** 결과 개수·차원·유한 값 검사는 서버가 바뀌어도 같은 프로필 계약을 따릅니다. */
    public void validateVectors(int inputCount, List<float[]> vectors) {
        if (inputCount < 1 || inputCount > maxBatchSize || vectors == null || vectors.size() != inputCount) throw invalid();
        for (float[] vector : vectors) {
            if (vector == null || vector.length != dimensions) throw invalid();
            for (float value : vector) if (!Float.isFinite(value)) throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("임베딩 프로필 계약이 잘못되었습니다");
    }
}
