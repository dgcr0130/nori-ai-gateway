package com.nori.ai.gateway.integration.inference;

import static org.assertj.core.api.Assertions.*;

import com.nori.ai.gateway.core.budget.ChatMessage;
import com.nori.ai.gateway.core.budget.TokenBudgetPolicy;
import com.nori.ai.gateway.core.llm.EmbeddingProfile;
import com.nori.ai.gateway.core.llm.ModelProfile;
import com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer;
import com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModelProfileContractTest {
    @TempDir Path directory;
    private static final String REVISION = "a".repeat(64);

    @Test void externalTemplateAndTokenizerUseTheirActualBytesWithoutModelNameBranches() throws Exception {
        var template = template();
        Path root = Path.of(System.getProperty("aigw.rootDir"));
        var tokenizer = new ModelProfile.Asset(root.resolve("modules/adapter/ai-gateway-inference-adapter/src/main/resources/tokenizer/qwen3-4b-thinking-2507.tokenizer.json").toString(),
                HfTokenizerCounter.TOKENIZER_SHA256);
        var profile = profile("supported-model-a", tokenizer, template);
        var renderer = ConfiguredChatTemplateRenderer.fromProfile(profile);
        String rendered = renderer.render(List.of(new ChatMessage(ChatMessage.Role.USER, "응답")));
        assertThat(rendered).isEqualTo("<u>응답</m><a>");
        try (var counter = HfTokenizerCounter.fromProfile(profile)) {
            assertThat(counter.countText(rendered)).isPositive();
        }
        assertThat(ConfiguredChatTemplateRenderer.fromProfile(profile("supported-model-b", tokenizer, template))
                .render(List.of(new ChatMessage(ChatMessage.Role.USER, "응답")))).isEqualTo(rendered);
    }

    @Test void changedOrMissingExternalTemplateIsRejectedBeforeItCanReplaceAnActiveRenderer() throws Exception {
        var asset = template();
        var profile = profile("model", asset, asset);
        var existing = ConfiguredChatTemplateRenderer.fromProfile(profile);
        Files.writeString(Path.of(asset.file()), "{}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ConfiguredChatTemplateRenderer.fromProfile(profile)).isInstanceOf(IllegalArgumentException.class);
        assertThat(existing.render(List.of(new ChatMessage(ChatMessage.Role.USER, "응답")))).isEqualTo("<u>응답</m><a>");
        Files.delete(Path.of(asset.file()));
        assertThatThrownBy(() -> ConfiguredChatTemplateRenderer.fromProfile(profile)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void profileRejectsContextOverflowAndNonfiniteOrUnrepresentableSettings() throws Exception {
        var asset = template();
        var excessive = new TokenBudgetPolicy(Map.of(
                com.nori.ai.gateway.core.budget.CallType.CLASSIFY, new TokenBudgetPolicy.CallBudget(Integer.MAX_VALUE, 1, 0),
                com.nori.ai.gateway.core.budget.CallType.PLAN, new TokenBudgetPolicy.CallBudget(1, 1, 0),
                com.nori.ai.gateway.core.budget.CallType.COMPOSER, new TokenBudgetPolicy.CallBudget(1, 1, 0)));
        assertThatThrownBy(() -> new ModelProfile("chat", REVISION, "model", ModelProfile.Transport.OPENAI_CHAT_COMPLETIONS,
                ModelProfile.ResponseFormat.JSON_SCHEMA, excessive, 0, Duration.ofSeconds(60), asset, asset,
                new ModelProfile.UsageContract(0, asset))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ModelProfile("chat", REVISION, "model", ModelProfile.Transport.OPENAI_CHAT_COMPLETIONS,
                ModelProfile.ResponseFormat.JSON_SCHEMA, TokenBudgetPolicy.current(), Double.NaN,
                Duration.ofSeconds(60), asset, asset, new ModelProfile.UsageContract(0, asset)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EmbeddingProfile("embed", REVISION, "model", "space-v1", 3, "v1", 2, 6,
                Duration.ofSeconds(Long.MAX_VALUE))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void usageComparisonIsExactAndDoesNotWrapAtIntegerBoundaries() throws Exception {
        var asset = template();
        assertThat(new ModelProfile.UsageContract(0, asset).matches(100, 100)).isTrue();
        assertThat(new ModelProfile.UsageContract(0, asset).matches(100, 99)).isFalse();
        assertThat(new ModelProfile.UsageContract(2, asset).matches(100, 102)).isTrue();
        assertThat(new ModelProfile.UsageContract(2, asset).matches(Integer.MAX_VALUE, 1)).isFalse();
        assertThat(new ModelProfile.UsageContract(-2, asset).matches(1, 0)).isFalse();
    }

    @Test void embeddingChecksUtf8SizeBatchShapeDimensionsAndFiniteComponents() {
        var profile = new EmbeddingProfile("embed", REVISION, "model", "space-v1", 3, "v1", 2, 6, Duration.ofSeconds(60));
        profile.validateInputs(List.of("한글", "ok"));
        profile.validateVectors(2, List.of(new float[]{1, 2, 3}, new float[]{4, 5, 6}));
        assertThatThrownBy(() -> profile.validateInputs(List.of("한글자"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.validateInputs(List.of("\uD800"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.validateInputs(List.of("a", "b", "c"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.validateVectors(2, List.of(new float[]{1, 2, 3}))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.validateVectors(1, List.of(new float[]{1, 2}))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.validateVectors(1, List.of(new float[]{1, Float.NaN, 3}))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.validateVectors(1, List.of(new float[]{1, Float.POSITIVE_INFINITY, 3}))).isInstanceOf(IllegalArgumentException.class);
    }

    private ModelProfile profile(String model, ModelProfile.Asset tokenizer, ModelProfile.Asset template) {
        return new ModelProfile("chat", REVISION, model, ModelProfile.Transport.OPENAI_CHAT_COMPLETIONS,
                ModelProfile.ResponseFormat.JSON_SCHEMA, TokenBudgetPolicy.current(), 0, Duration.ofSeconds(60), tokenizer,
                template, new ModelProfile.UsageContract(0, template));
    }

    private ModelProfile.Asset template() throws Exception {
        Path file = directory.resolve("template.json");
        byte[] bytes = """
                {"systemPrefix":"<s>","userPrefix":"<u>","assistantPrefix":"<a>","messageSuffix":"</m>",
                 "sameRoleSeparator":"\\n\\n","mergeSameRole":true,"generationPrefix":"<a>",
                 "systemContentSuffix":"","contentSuffix":""}
                """.getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        return new ModelProfile.Asset(file.toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }
}
