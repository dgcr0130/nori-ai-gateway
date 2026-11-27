package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.integration.inference.LlmSettings;
import com.nori.ai.gateway.core.budget.CallType;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.PropertiesPropertySource;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.assertj.core.api.Assertions.*;

class LlmInitialSettingsTest {
    private StandardEnvironment environment() {
        Path root=Path.of(System.getProperty("aigw.rootDir","../../.."));var yaml=new YamlPropertiesFactoryBean();yaml.setResources(new FileSystemResource(root.resolve("config/ai-gateway.yaml")));
        var environment=new StandardEnvironment();environment.getPropertySources().addFirst(new PropertiesPropertySource("fixture",yaml.getObject()));return environment;
    }

    @Test void relaxedLegacyKeysAndUnknownProfileFieldsCannotBeSilentlyIgnored() {
        assertThatThrownBy(()->new CapacityProfile(Integer.MAX_VALUE,1,1,java.time.Duration.ofSeconds(60),java.time.Duration.ofSeconds(180))).isInstanceOf(ArithmeticException.class);
        assertThat(new CapacityProfile(5,1,0,java.time.Duration.ofSeconds(60),java.time.Duration.ofSeconds(Long.MAX_VALUE)).isWholePositiveSeconds()).isFalse();
        for(String key:java.util.List.of("ai.gateway.llm.baseUrl","ai.gateway.llm.base-url","ai.gateway.inference.generation.endpoints[0].apiKey")) {
            var env=environment();env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("invalid",java.util.Map.of(key,"literal-forbidden")));
            assertThatThrownBy(()->LlmSettings.load(env)).isInstanceOf(RuntimeException.class).hasNoCause().hasMessageNotContaining("literal-forbidden");
        }
    }

    @Test void selectedProfileIsWiredThroughTheActualModuleAndCoreConsumersWithoutStartingReadinessCalls() {
        var environment=environment();var core=new CoreBeansConfiguration();
        try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.setEnvironment(environment);
            context.registerBean("lifecycleProcessor",org.springframework.context.support.DefaultLifecycleProcessor.class,()->new org.springframework.context.support.DefaultLifecycleProcessor(){@Override public void onRefresh(){}});
            context.registerBean(java.time.Clock.class,java.time.Clock::systemUTC);
            context.registerBean(io.micrometer.core.instrument.MeterRegistry.class,io.micrometer.core.instrument.simple.SimpleMeterRegistry::new);
            context.registerBean(com.nori.ai.gateway.core.budget.TokenBudgetPolicy.class,()->core.tokenBudgetPolicy(context.getBean(LlmSettings.class)));
            context.registerBean(com.nori.ai.gateway.core.job.GenerationSemaphore.class,()->core.generationSemaphore(new CapacityProfile(5,null,null,java.time.Duration.ofSeconds(60),java.time.Duration.ofSeconds(180),20),context.getBean(LlmSettings.class)));
            context.registerBean(com.nori.ai.gateway.core.budget.TruncationDetector.class,()->core.truncationDetector(environment));
            context.registerBean(com.nori.ai.gateway.core.budget.PreCallBudgetAssert.class,()->core.preCallBudgetAssert(context.getBean(com.nori.ai.gateway.core.budget.PromptTokenCounting.class),context.getBean(com.nori.ai.gateway.core.budget.TokenBudgetPolicy.class),java.util.Optional.of(context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class))));
            context.register(com.nori.ai.gateway.integration.InferenceAdapterModuleConfiguration.class);context.refresh();
            assertThat(context.getBean(com.nori.ai.gateway.core.port.InferenceClient.class)).isInstanceOf(com.nori.ai.gateway.integration.inference.SpringAiOpenAiInferenceClient.class);
            assertThat(context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class).countText("hello")).isOne();
            assertThat(context.getBean(com.nori.ai.gateway.core.budget.TruncationDetector.class).check(5,5)).isEqualTo(com.nori.ai.gateway.core.budget.TruncationDetector.Result.OK);
            assertThat(context.getBean(com.nori.ai.gateway.core.budget.TokenBudgetPolicy.class).contextTokens()).isEqualTo(8192);
        }
    }
    @Test void yamlInitialValuesAndTokenizerBytesMatchTheConfiguredContract() throws Exception {
        Path root=Path.of(System.getProperty("aigw.rootDir", "../../.."));
        var yaml=new YamlPropertiesFactoryBean();yaml.setResources(new FileSystemResource(root.resolve("config/ai-gateway.yaml")));
        var env=new StandardEnvironment();env.getPropertySources().addFirst(new PropertiesPropertySource("fixture",yaml.getObject()));
        var settings=LlmSettings.load(env);
        assertThat(settings.baseUrl()).isEqualTo("http://192.168.0.77:11434/v1");
        assertThat(settings.generationModel()).isEqualTo("qwen3-vl:30b-a3b-instruct-q4_K_M");assertThat(settings.embeddingModel()).isEqualTo("bge-m3:latest");
        assertThat(settings.temperature()).isZero();assertThat(settings.contextTokens()).isEqualTo(8192);
        assertThat(settings.requestTimeout()).isEqualTo(java.time.Duration.ofSeconds(60));assertThat(settings.apiKeyFile()).isNull();
        assertThat(settings.evidenceTokens()).isEqualTo(3072);assertThat(settings.generationConcurrency()).isOne();
        assertThat(settings.policy().budget(CallType.CLASSIFY)).isEqualTo(new com.nori.ai.gateway.core.budget.TokenBudgetPolicy.CallBudget(5120,768,1280,1024));
        assertThat(settings.policy().budget(CallType.COMPOSER)).isEqualTo(new com.nori.ai.gateway.core.budget.TokenBudgetPolicy.CallBudget(4608,1536,1536,512));
        assertThat(settings.tokenCounting().template()).isEqualTo(new com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer.Template(
            "<|im_start|>system\n", "<|im_start|>user\n", "<|im_start|>assistant\n", "<|im_end|>\n",
            "\n\n", true, "<|im_start|>assistant\n", "", ""));
        assertThat(settings.tokenCounting().mode()).isEqualTo("hf");
        Path file=Path.of(settings.tokenCounting().tokenizerFile());if(!file.isAbsolute())file=root.resolve(file);
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))).isEqualTo(settings.tokenCounting().sha256());
    }
}
