package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.budget.CallType;
import com.nori.ai.gateway.core.budget.TokenBudgetPolicy;
import com.nori.ai.gateway.core.llm.EmbeddingProfile;
import com.nori.ai.gateway.core.llm.ModelProfile;
import com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** Spring 설정과 순수 불변 프로필의 경계입니다. 값의 정본은 동일한 ai.gateway.inference입니다. */
public final class ModelProfileSettings {
    public record Generation(String revision, String serverModel, ModelProfile.Transport transport,
            ModelProfile.ResponseFormat responseFormat, Integer contextTokens, Integer evidenceTokens,
            LlmSettings.Budgets budgets, Double temperature, Duration requestTimeout,
            ModelProfile.Asset tokenizer, ModelProfile.Asset chatTemplate, ModelProfile.UsageContract usage) {
        ModelProfile profile(String id) {
            return new ModelProfile(id, revision, serverModel, transport, responseFormat,
                    new TokenBudgetPolicy(contextTokens, evidenceTokens, Map.of(CallType.CLASSIFY, budgets.classify().value(),
                            CallType.PLAN, budgets.classify().value(), CallType.COMPOSER, budgets.compose().value())),
                    temperature, requestTimeout, resolved(tokenizer), resolved(chatTemplate), new ModelProfile.UsageContract(usage.promptTokensOffset(),resolved(usage.verificationCases())));
        }
    }
    public record Embedding(String revision, String serverModel, String embeddingSpaceId, Integer dimensions,
            String preprocessingVersion, Integer maxBatchSize, Integer maxInputBytes, Duration requestTimeout) {
        EmbeddingProfile profile(String id) { return new EmbeddingProfile(id, revision, serverModel, embeddingSpaceId,
                dimensions, preprocessingVersion, maxBatchSize, maxInputBytes, requestTimeout); }
    }
    public record Endpoint(String id, String baseUrl, String resourceGroup, Integer maxConcurrentRequests,
            String apiKeyFile, String trustStoreFile, String trustStorePasswordFile) {}
    public record Role(String modelProfile, List<Endpoint> endpoints) {}
    public record Group(Integer maxConcurrentRequests, String physicalResourceId) {}
    public record Profiles(Map<String,Generation> generation,Map<String,Embedding> embedding) {}
    public record Document(String mode,Map<String,Group> resourceGroups,Profiles profiles,Role generation,Role embedding) {}
    public record Selected(ModelProfile generation, EmbeddingProfile embedding, Endpoint endpoint, Endpoint embeddingEndpoint, int concurrency) {}
    private ModelProfileSettings() {}

    public static Selected selected(Environment environment) {
        // Binder의 미등록 필드 진단에는 입력 값이 들어가므로 자격 오입력도 예외 cause로 노출하지 않습니다.
        try{return select(environment);}catch(RuntimeException failure){throw invalid();}
    }
    private static Selected select(Environment environment) {
        Binder binder = Binder.get(environment);
        Role role = binder.bind("ai.gateway.inference.generation", Bindable.of(Role.class)).orElse(null);
        if (role == null) return null;
        if (binder.bind("ai.gateway.llm",Bindable.mapOf(String.class,Object.class)).isBound()) throw invalid();
        binder.bind("ai.gateway.inference",Bindable.of(Document.class),new org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler(org.springframework.boot.context.properties.bind.BindHandler.DEFAULT)).orElseThrow(ModelProfileSettings::invalid);
        Role embeddingRole = binder.bind("ai.gateway.inference.embedding", Bindable.of(Role.class)).orElseThrow(ModelProfileSettings::invalid);
        if (role.endpoints() == null || role.endpoints().isEmpty() || embeddingRole.endpoints() == null || embeddingRole.endpoints().isEmpty()) throw invalid();
        Endpoint endpoint = role.endpoints().getFirst(), embeddingEndpoint = embeddingRole.endpoints().getFirst();
        Group group = binder.bind("ai.gateway.inference.resource-groups." + endpoint.resourceGroup(), Bindable.of(Group.class)).orElseThrow(ModelProfileSettings::invalid);
        Group embeddingGroup=binder.bind("ai.gateway.inference.resource-groups."+embeddingEndpoint.resourceGroup(),Bindable.of(Group.class)).orElseThrow(ModelProfileSettings::invalid);
        if (group.maxConcurrentRequests() == null || group.maxConcurrentRequests() < 1 || embeddingGroup.maxConcurrentRequests()==null || embeddingGroup.maxConcurrentRequests()<1
                || endpoint.maxConcurrentRequests() == null || endpoint.maxConcurrentRequests() < 1 || embeddingEndpoint.maxConcurrentRequests() == null
                || embeddingEndpoint.maxConcurrentRequests() < 1) throw invalid();
        ModelProfile generation = binder.bind("ai.gateway.inference.profiles.generation." + role.modelProfile(), Bindable.of(Generation.class))
                .orElseThrow(ModelProfileSettings::invalid).profile(role.modelProfile());
        EmbeddingProfile embedding = binder.bind("ai.gateway.inference.profiles.embedding." + embeddingRole.modelProfile(), Bindable.of(Embedding.class))
                .orElseThrow(ModelProfileSettings::invalid).profile(embeddingRole.modelProfile());
        return new Selected(generation, embedding, endpoint, embeddingEndpoint, Math.min(endpoint.maxConcurrentRequests(), group.maxConcurrentRequests()));
    }

    /** 선언된 배열을 Object map의 숫자 키로 바꾸지 않고 부트 identity를 한 번 고정합니다. */
    @SuppressWarnings({"unchecked","rawtypes"})
    public static Map<String,Object> inferenceIdentity(Environment environment){
        var binder=new Binder(org.springframework.boot.context.properties.source.ConfigurationPropertySources.get(environment),org.springframework.boot.context.properties.bind.PlaceholdersResolver.NONE);var values=new java.util.LinkedHashMap<>(binder.bind("ai.gateway.inference",Bindable.mapOf(String.class,Object.class)).orElseThrow(ModelProfileSettings::invalid));
        for(String role:List.of("generation","embedding")){
            var settings=new java.util.LinkedHashMap<>((Map<String,Object>)values.get(role));
            var endpoints=binder.bind("ai.gateway.inference."+role+".endpoints",Bindable.listOf(Map.class)).orElseThrow(ModelProfileSettings::invalid);
            settings.put("endpoints",endpoints);values.put(role,settings);
        }
        return Map.copyOf(values);
    }
    public static Document document(Environment environment) {
        return Binder.get(environment).bind("ai.gateway.inference",Bindable.of(Document.class)).orElseThrow(ModelProfileSettings::invalid);
    }

    public static LlmSettings settings(Selected selected) {
        ModelProfile profile = selected.generation();
        // tokenizer/template/usage 검증 자료를 모두 hash 검사한 뒤 생산 빈을 만듭니다. 원문은 로그에 남기지 않습니다.
        bytes(profile.tokenizer());
        var cases = com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(bytes(profile.usage().verificationCases()));
        if (cases.path("schemaVersion").asInt() != 1 || !cases.path("cases").isArray() || cases.path("cases").isEmpty()) throw invalid();
        try (var counter = com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.fromProfile(profile)) {
            for (var value : cases.path("cases")) {
                if (!value.path("text").isString() || !value.path("tokens").isInt() || counter.countText(value.path("text").asText()) != value.path("tokens").asInt()) throw invalid();
                if (value.has("serverPromptTokens") && !profile.usage().matches(value.path("tokens").asInt(),value.path("serverPromptTokens").asInt())) throw invalid();
            }
            if (profile.usage().promptTokensOffset()!=0 && !cases.path("cases").valueStream().allMatch(value->value.has("serverPromptTokens"))) throw invalid();
        }
        var template = com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readValue(bytes(profile.chatTemplate()), ConfiguredChatTemplateRenderer.Template.class);
        return new LlmSettings(selected.endpoint().baseUrl(), profile.serverModel(), selected.embedding().serverModel(), profile.temperature(),
                profile.contextTokens(), profile.requestTimeout(), selected.endpoint().apiKeyFile(),
                new LlmSettings.TokenCounting("hf", profile.tokenizer().file(), profile.tokenizer().sha256(), template),
                new LlmSettings.Budgets(budget(profile, CallType.CLASSIFY), budget(profile, CallType.COMPOSER)), profile.tokenBudget().evidenceTokens(), selected.concurrency());
    }
    private static LlmSettings.Budget budget(ModelProfile profile, CallType type) {
        var value = profile.tokenBudget().budget(type); return new LlmSettings.Budget(value.inputLimit(), value.answerLimit(), value.thinkingLimit(), value.reserveTokens());
    }
    public static LlmSettings embeddingSettings(Selected selected,LlmSettings generation) {
        return new LlmSettings(selected.embeddingEndpoint().baseUrl(),generation.generationModel(),selected.embedding().serverModel(),generation.temperature(),generation.contextTokens(),
                selected.embedding().requestTimeout(),selected.embeddingEndpoint().apiKeyFile(),generation.tokenCounting(),generation.budgets(),generation.evidenceTokens(),generation.generationConcurrency());
    }
    private static byte[] bytes(ModelProfile.Asset asset) {
        try {
            byte[] bytes = Files.readAllBytes(Path.of(asset.file()));
            if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(asset.sha256())) throw invalid();
            return bytes;
        } catch (Exception failure) { throw invalid(); }
    }
    private static ModelProfile.Asset resolved(ModelProfile.Asset asset) {
        Path path=Path.of(asset.file());
        if(!path.isAbsolute()) path=Path.of(System.getProperty("aigw.rootDir",System.getProperty("user.dir"))).resolve(path);
        return new ModelProfile.Asset(path.toAbsolutePath().normalize().toString(),asset.sha256());
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("모델 프로필의 준비·참조 계약을 충족하지 못했습니다"); }
}
