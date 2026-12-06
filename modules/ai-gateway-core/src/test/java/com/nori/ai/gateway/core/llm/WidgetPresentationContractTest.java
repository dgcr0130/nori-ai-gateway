package com.nori.ai.gateway.core.llm;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class WidgetPresentationContractTest {
    @Test void compositionDoesNotAssumeAnAuxiliaryEvidencePanel() throws Exception {
        try (var stream = getClass().getResourceAsStream("/prompts/compose-v2.txt")) {
            assertThat(stream).isNotNull();
            var prompt = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(prompt).doesNotContain("참고 자료로 함께 제공").contains("질문에 필요한");
        }
    }
}
