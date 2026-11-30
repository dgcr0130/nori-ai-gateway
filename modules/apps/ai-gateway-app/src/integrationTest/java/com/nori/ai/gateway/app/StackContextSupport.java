package com.nori.ai.gateway.app;

import com.nori.ai.gateway.integration.testing.DockerRequiredExtension;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import com.nori.ai.gateway.persistence.testing.PgTestDatabase;
import java.nio.file.Path;
import java.util.Map;
import java.util.HashMap;
import java.util.List;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Base64;
import com.nori.ai.gateway.integration.fixtures.testing.StubAssertionSigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;

@ExtendWith(DockerRequiredExtension.class)
public abstract class StackContextSupport {
    // 공용 fixture는 운영 기본 OTLP endpoint로 보내지 않습니다. 전용 인프로세스 수신 시험만 loopback endpoint와 함께 켭니다.
    private static final Map<String,Object> OTLP_TEST_DEFAULTS = Map.of("ai.gateway.otlp.metrics.enabled", false,
        "ai.gateway.otlp.traces.enabled", false, "ai.gateway.otlp.logs.enabled", false);
    protected PgTestDatabase database;
    protected ConfigurableApplicationContext context;
    @org.junit.jupiter.api.io.TempDir protected Path securityDirectory;
    protected StubAssertionSigner signer;
    protected String serviceToken;

    protected void prepareSecurityCredentials() {
        try {
            if (signer == null) signer = StubAssertionSigner.ephemeral("test-eph-stack");
            if (serviceToken == null) { byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes); serviceToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(serviceToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            Files.writeString(securityDirectory.resolve("service-tokens.json"),digest);
            Files.writeString(securityDirectory.resolve("jwks.json"),new JWKSet(trustedPublicKeys()).toString());
        } catch (Exception failure) { throw new IllegalStateException("시험 인입 자격을 준비할 수 없습니다"); }
    }
    protected List<JWK> trustedPublicKeys() { return List.of(signer.publicJwk()); }
    protected Map<String,Object> securityProperties() {
        return Map.of("ai.gateway.systems[TC].service-token-sha256-file",securityDirectory.resolve("service-tokens.json").toString(),
            "ai.gateway.systems[TC].actor-jwks-file",securityDirectory.resolve("jwks.json").toString(),"ai.gateway.systems[TC].issuer","tc-ui-backend",
            "ai.gateway.systems[TC].review-permission","AI_REVIEW");
    }
    // 기존 IT는 Source 부재 또는 자체 로컬 대역을 검사합니다. 운영 선언 시험만 명시적으로 켭니다.
    protected boolean productionSourceClients() { return false; }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    public static class LocalSourceIsolation {
        @org.springframework.context.annotation.Bean
        com.nori.ai.gateway.app.job.recovery.ReadinessPrecondition executionSnapshotFixture(ConfigurableApplicationContext context) {
            return new com.nori.ai.gateway.app.job.recovery.ReadinessPrecondition(){
                public int order(){return -1;}
                public void run(){
                    var repository=context.getBean(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.class);var revision=repository.snapshot().revision();
                    if(!"test-runtime".equals(revision)||com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(repository.revisionDocument(revision)).has("capacity"))return;
                    var sizes=context.getBean(org.springframework.jdbc.core.simple.JdbcClient.class).sql("SELECT desired_jobs,desired_admission FROM gw.config_revision WHERE revision=:revision").param("revision",revision).query().singleRow();
                    long jobs=((Number)sizes.get("desired_jobs")).longValue(),queued=((Number)sizes.get("desired_admission")).longValue()-jobs;
                    // 실제 시스템/문서 선언을 복구 판정 뒤, 문서 초기화 전에 고정합니다. placeholder를 실행 설정으로 쓰지 않습니다.
                    com.nori.ai.gateway.app.job.RuntimeTestSnapshots.activate(context,jobs,queued);
                }
            };
        }
        @org.springframework.context.annotation.Bean
        static org.springframework.beans.factory.config.BeanFactoryPostProcessor isolateMonitoringClients(org.springframework.core.env.Environment environment) {
            return beans -> {
                // 기존 LLM_STUB/전송 회귀는 명시적 legacy 대역입니다. 전역 추론권은 P04의 profile+실제 PG 시험이 검증합니다.
                var definitions=(org.springframework.beans.factory.support.BeanDefinitionRegistry)beans;
                if(environment.containsProperty("ai.gateway.llm.baseUrl")&&!environment.containsProperty("ai.gateway.inference.generation.modelProfile")&&definitions.containsBeanDefinition("inferencePermitPort"))definitions.removeBeanDefinition("inferencePermitPort");
                if (environment.getProperty("aigw.test.production-source-clients", Boolean.class, false)) return;
                var registry = (org.springframework.beans.factory.support.BeanDefinitionRegistry) beans;
                for (String name : List.of("lokiSourceHttpClient", "lokiLogConnector", "lokiProbeFactory", "tempoSourceHttpClient", "tempoTraceConnector", "sourceReadAccess", "sourceObservability")) {
                    if (registry.containsBeanDefinition(name)) registry.removeBeanDefinition(name);
                }
            };
        }
    }
    protected String[] activeProfiles() { return new String[]{"verify"}; }
    protected WebApplicationType applicationType() { return WebApplicationType.NONE; }
    protected Map<String,Object> extraApplicationProperties() { return Map.of(); }
    protected long runtimeJobs() { return 1; }
    protected long runtimeQueued() { return 4; }

    protected void start(Class<?>... additionalSources) {
        database = new PgTestDatabase(System.getProperty("aigw.pgTestImage"), Path.of(System.getProperty("aigw.rootDir"))).start();
        database.bootstrap();
        database.migrate();
        try(var connection=database.connection(database.user())) {
            com.nori.ai.gateway.persistence.testing.RuntimeTestFixture.activate(connection,runtimeJobs(),runtimeQueued());
        }catch(java.sql.SQLException failure){throw new IllegalStateException("격리 runtime fixture 준비에 실패했습니다",failure);}
        startApplication(additionalSources);
    }

    protected void startApplication(Class<?>... additionalSources) {
        prepareSecurityCredentials();
        var properties = new HashMap<String,Object>(com.nori.ai.gateway.integration.testing.InferenceFixtures.properties());
        properties.putAll(securityProperties());
        properties.putAll(Map.of("ai.gateway.capacity.max-running-jobs",1,"ai.gateway.capacity.generation-concurrency",1,
            "ai.gateway.capacity.queued-depth",4,"ai.gateway.capacity.queue-wait-limit","60s","ai.gateway.capacity.job-lifetime-limit","180s",
            "ai.gateway.inference.mode","disabled"));
        properties.putAll(Map.of("spring.datasource.url",database.jdbcUrl(),"spring.datasource.username",database.user(),"spring.datasource.password",database.passwordFor(database.user())));
        properties.putAll(extraApplicationProperties());
        if(properties.containsKey("ai.gateway.inference.generation.modelProfile"))properties.keySet().removeIf(key->key.startsWith("ai.gateway.llm."));
        properties.put("aigw.test.production-source-clients", productionSourceClients());
        if (applicationType() == WebApplicationType.SERVLET) { properties.put("server.address","127.0.0.1"); properties.put("server.port",0); }
        var arguments = new java.util.ArrayList<>(List.of(
                // 셸의 DEBUG=release도 Boot의 SQL DEBUG를 켜므로 시험의 출력 조건을 명시합니다.
                "--debug=false", "--trace=false",
                "--spring.flyway.enabled=false",
                "--spring.config.import=optional:file:config/ai-gateway-db.properties",
                "--ai.gateway.recovery.restore-mode=" + properties.getOrDefault("ai.gateway.recovery.restore-mode",false),
                "--spring.kafka.bootstrap-servers=127.0.0.1:1",
                "--spring.kafka.listener.auto-startup=false",
                "--nori.storage.s3.enabled=true", "--nori.storage.s3.endpoint=http://127.0.0.1:1",
                "--nori.storage.s3.bucket=p04-smoke", "--nori.storage.s3.access-key=p04-dummy",
                "--nori.storage.s3.secret-key=p04-dummy", "--nori.storage.s3.region=us-east-1"));
        // application.yaml에 있는 OTLP 키는 기본 속성보다 우선하므로 명령행 인자로 넘깁니다.
        var otlp = new java.util.TreeMap<String,Object>(OTLP_TEST_DEFAULTS);
        properties.forEach((key, value) -> { if (key.startsWith("ai.gateway.otlp.")) otlp.put(key, value); });
        otlp.forEach((key, value) -> arguments.add("--" + key + "=" + value));
        context = new SpringApplicationBuilder(AiGatewayApplication.class)
            .sources(com.nori.ai.gateway.app.job.P09TestPorts.class, LocalSourceIsolation.class).sources(additionalSources)
            .properties(properties)
            .web(applicationType()).profiles(activeProfiles()).run(arguments.toArray(String[]::new));
        var runtime=context.getBean(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.class);
        if(context.getBean(com.nori.ai.gateway.app.job.recovery.ReadinessGate.class).ready()&&runtime.snapshot().revision()!=null&&!com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(runtime.revisionDocument(runtime.snapshot().revision())).has("capacity"))com.nori.ai.gateway.app.job.RuntimeTestSnapshots.activate(context,runtimeJobs(),runtimeQueued());
    }

    /** 접수 서비스를 직접 부르는 시험이 인입 filter와 같은 앱 OpenTelemetry Bean의 실제 SDK 서버 span 안에서 호출하게 한다. */
    protected <T> T inRequestSpan(java.util.function.Supplier<T> action) {
        var span = context.getBean(io.opentelemetry.api.OpenTelemetry.class).getTracer("com.nori.ai.gateway.test").spanBuilder("aigw.request")
            .setSpanKind(io.opentelemetry.api.trace.SpanKind.SERVER).setNoParent().startSpan();
        try (var current = span.makeCurrent()) { return action.get(); }
        finally { span.end(); }
    }

    @AfterEach protected void close() {
        try { closeApplication(); }
        finally { if (database != null) { database.close(); database=null; } }
    }
    /** 닫힌 context를 이전 시험 인스턴스의 필드에 계속 보유하지 않습니다. */
    protected void closeApplication() {
        if(context!=null){context.close();context=null;}
    }
}
