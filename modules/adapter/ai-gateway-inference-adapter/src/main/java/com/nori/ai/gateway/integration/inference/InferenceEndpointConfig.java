package com.nori.ai.gateway.integration.inference;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;

/** API 접두 경로를 포함한 주소를 그대로 사용하며 자격 원문은 출력하지 않습니다. */
@ConditionalOnProperty(name = "ai.gateway.inference.mode", havingValue = "enabled")
public final class InferenceEndpointConfig {
    public static final String BASE_URL_PROPERTY = "ai.gateway.llm.baseUrl";
    private final URI baseUrl;
    private final LlmSettings settings;
    private final String apiKey;
    private final Tls tls;
    public record Tls(javax.net.ssl.SSLSocketFactory socketFactory,javax.net.ssl.X509TrustManager trustManager) {}
    @Autowired public InferenceEndpointConfig(Environment environment) { this(LlmSettings.load(environment),profileEndpoint(environment)); }
    public InferenceEndpointConfig(LlmSettings settings) { this(settings,null); }
    public static InferenceEndpointConfig fromSettings(LlmSettings settings,ModelProfileSettings.Endpoint reference) { return new InferenceEndpointConfig(settings,reference); }
    private static ModelProfileSettings.Endpoint profileEndpoint(Environment environment) {var selected=ModelProfileSettings.selected(environment);return selected==null?null:selected.endpoint();}
    private InferenceEndpointConfig(LlmSettings settings,ModelProfileSettings.Endpoint reference) {
        this.settings = settings;
        try {
            URI uri = new URI(settings.baseUrl());
            if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getRawPath().isEmpty() || uri.getRawPath().endsWith("/") || uri.getRawPath().contains("..")) throw invalid();
            baseUrl = uri;
            apiKey = settings.apiKeyFile() == null ? null : Files.readString(Path.of(settings.apiKeyFile())).strip();
            if (apiKey != null && (apiKey.isEmpty() || apiKey.codePoints().anyMatch(c -> c <= 32 || c == 127))) throw invalid();
            tls=trust(reference,uri);
        } catch (Exception failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.credentialFailure(System.getLogger(InferenceEndpointConfig.class.getName()),"INFERENCE_ENDPOINT_CONFIG_FAILED",failure); throw invalid(); }
    }
    private static Tls trust(ModelProfileSettings.Endpoint reference,URI uri) throws Exception {
        if(reference==null)return null;
        if(reference.trustStoreFile()==null) {if(reference.trustStorePasswordFile()!=null)throw invalid();return null;}
        if(!"https".equals(uri.getScheme()))throw invalid();
        char[] password=reference.trustStorePasswordFile()==null?null:password(Path.of(reference.trustStorePasswordFile()));
        try {
            var store=java.security.KeyStore.getInstance(Path.of(reference.trustStoreFile()).toFile(),password);
            var factory=javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());factory.init(store);
            var managers=java.util.Arrays.stream(factory.getTrustManagers()).filter(javax.net.ssl.X509TrustManager.class::isInstance).map(javax.net.ssl.X509TrustManager.class::cast).toList();
            if(managers.size()!=1||managers.getFirst().getAcceptedIssuers().length==0)throw invalid();
            var context=javax.net.ssl.SSLContext.getInstance("TLS");context.init(null,new javax.net.ssl.TrustManager[]{managers.getFirst()},null);
            return new Tls(context.getSocketFactory(),managers.getFirst());
        } finally {if(password!=null)java.util.Arrays.fill(password,'\0');}
    }
    private static char[] password(Path file) throws java.io.IOException {
        // Secret 텍스트의 마지막 줄끝 한 개만 허용하며 실제 비밀번호 앞뒤 공백은 보존합니다.
        String value=Files.readString(file);int end=value.length();
        if(value.endsWith("\r\n"))end-=2;else if(value.endsWith("\n"))end--;
        return value.substring(0,end).toCharArray();
    }
    private static IllegalStateException invalid() { return new IllegalStateException("추론 endpoint 설정이 잘못되었습니다"); }
    public URI baseUrl() { return baseUrl; }
    public String sdkBaseUrl() { return baseUrl.toString(); }
    public URI readinessUri() { return URI.create(baseUrl + "/models"); }
    public LlmSettings settings() { return settings; }
    String apiKey() { return apiKey; }
    Tls tls() { return tls; }
    @Override public String toString() { return "InferenceEndpointConfig[보호됨]"; }
}
