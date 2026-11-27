package com.nori.ai.gateway.eval;

import static org.assertj.core.api.Assertions.*;

import com.nori.ai.gateway.eval.io.Json;
import com.nori.ai.gateway.eval.report.EvidenceRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 이 대역은 Gradle·CLI 증거 결속만 검사하며 실제 LLM의 병렬 실행 근거가 아닙니다. */
class ServingEvidenceBindingFunctionalTest {
    @TempDir Path directory;

    @Test void explicitLiveInputIsIsolatedFreshAndBoundToRequiredClassesAndRecursiveContents() throws Exception {
        var fixture = fixture(false);
        fixture.env.remove("AI_GATEWAY_SERVING_CONFIG_FILE"); fixture.env.remove("AI_GATEWAY_SERVING_EVIDENCE_DIR");
        fixture.run(false, ":sub:test");
        Path basic = directory.resolve("sub/build/aigw-otr/test/run-binding.json");
        byte[] baseBinding = Files.readAllBytes(basic);
        assertThat(fixture.run(true, ":sub:servingIntegrationTest", "-Paigw.servingMeasurementId=missing").getOutput()).contains("SERVING_CONFIG_REQUIRED");
        inputs(fixture);
        fixture.write("acceptance/required-serving-integration-tests.txt", ":sub probe.LiveTest\n:sub probe.MissingTest\n");
        fixture.run(false, ":sub:servingIntegrationTest", "-Paigw.servingMeasurementId=first");
        assertThat(verify(fixture, true, "first").getOutput()).contains("REQUIRED_CLASS_NOT_EXECUTED");
        fixture.write("acceptance/required-serving-integration-tests.txt", ":sub probe.LiveTest\n");
        fixture.run(false, ":sub:servingIntegrationTest", "-Paigw.servingMeasurementId=second");
        verify(fixture, false, "second");
        String run = liveBinding().path("runId").asText();
        assertThat(fixture.run(false, ":sub:servingIntegrationTest", "-Paigw.servingMeasurementId=second", "--build-cache")
                .task(":sub:servingIntegrationTest").getOutcome()).isEqualTo(TaskOutcome.SUCCESS);
        assertThat(liveBinding().path("runId").asText()).isNotEqualTo(run);
        verify(fixture, false, "second");
        assertThat(Files.readAllBytes(basic)).isEqualTo(baseBinding);
        fixture.run(false, ":sub:test");
        assertThat(Files.readAllBytes(basic)).isEqualTo(baseBinding);
        fixture.write("inputs/nested.txt", "changed-under-the-same-path");
        assertThat(verify(fixture, true, "second").getOutput()).contains("STALE_TEST_EVIDENCE");
    }

    @Test void changingServerIdentityAndResealingBothHashesStillFailsAgainstCanonicalModel() throws Exception {
        var fixture = fixture(false); inputs(fixture);
        fixture.run(false, ":sub:servingIntegrationTest", "-Paigw.servingMeasurementId=identity"); verify(fixture, false, "identity");
        Path raw = Path.of(liveBinding().path("serving").path("rawDirectory").asText());
        Path serverFile = raw.resolve("server-activity.json"), manifestFile = raw.resolve("manifest.json");
        var server = (com.fasterxml.jackson.databind.node.ObjectNode) Json.read(serverFile);
        ((com.fasterxml.jackson.databind.node.ObjectNode) server.path("server")).put("model", "other-model");
        Json.write(serverFile, server);
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) Json.read(manifestFile);
        manifest.put("serverEvidenceSha256", Json.sha(Json.bytes(serverFile))); Json.write(manifestFile, manifest);
        Path summaryFile = directory.resolve("sub/build/aigw-evidence/servingIntegrationTest/leaf-results.json");
        var summary = (com.fasterxml.jackson.databind.node.ObjectNode) Json.read(summaryFile).path("summary");
        summary.put("rawResultsSha256", Json.sha(Json.bytes(serverFile))); summary.put("sourceFileSha256", Json.sha(Json.bytes(manifestFile)));
        EvidenceRecord.seal(summary); Json.write(summaryFile, Map.of("summary", summary, "records", List.of()));
        assertThat(verify(fixture, true, "identity").getOutput()).contains("STALE_TEST_EVIDENCE");
    }

    @Test void partiallySkippedRequiredLiveClassIsDistinctFromMissingClassAndIsRejectedByCliFlag() throws Exception {
        var fixture = fixture(true); inputs(fixture);
        fixture.run(false, ":sub:servingIntegrationTest", "-Paigw.servingMeasurementId=partial");
        assertThat(verify(fixture, true, "partial").getOutput()).contains("TESTS_SKIPPED");
    }

    @Test void modelContractAtC1NeedsOneGenerationAndEmbeddingWithoutRemoteSlots() throws Exception {
        var fixture=fixture(false);inputs(fixture);setType(fixture,"MODEL_CONTRACT",1,1);
        fixture.run(false,":sub:servingIntegrationTest",":apps:ai-gateway-acceptance-cli:run","-Paigw.servingMeasurementId=model","--args=test-evidence verify --selector servingIntegrationTest --required acceptance/required-serving-integration-tests.txt --require-docker");verify(fixture,false,"model");
        Path raw=Path.of(liveBinding().path("serving").path("rawDirectory").asText());
        assertThat(Json.read(raw.resolve("server-activity.json")).has("calls")).isFalse();
        var manifest=(com.fasterxml.jackson.databind.node.ObjectNode)Json.read(raw.resolve("manifest.json"));manifest.put("measurementType","REMOTE_CONCURRENCY");Json.write(raw.resolve("manifest.json"),manifest);
        assertThat(verify(fixture,true,"model").getOutput()).contains("STALE_TEST_EVIDENCE");
        manifest.put("measurementType","MODEL_CONTRACT");((com.fasterxml.jackson.databind.node.ObjectNode)manifest.path("clientCalls").get(0)).put("completionTokens",3);Json.write(raw.resolve("manifest.json"),manifest);
        assertThatThrownBy(()->com.nori.ai.gateway.eval.report.ServingEvidenceBinding.verify(liveBinding())).isInstanceOf(EvalException.class).hasMessage("STALE_TEST_EVIDENCE");
    }

    @Test void remoteConcurrencyAllowsSlotReuseForMoreRequestsThanCapacity() throws Exception {
        var fixture=fixture(false);inputs(fixture);setType(fixture,"REMOTE_CONCURRENCY",7,5);
        fixture.run(false,":sub:servingIntegrationTest","-Paigw.servingMeasurementId=reuse");verify(fixture,false,"reuse");
        Path raw=Path.of(liveBinding().path("serving").path("rawDirectory").asText());Path server=raw.resolve("server-activity.json");
        var activity=(com.fasterxml.jackson.databind.node.ObjectNode)Json.read(server);
        for(int index=0;index<7;index++){var call=(com.fasterxml.jackson.databind.node.ObjectNode)activity.path("calls").get(index);call.put("slotId",Integer.toString(index));call.put("startedAt","2026-11-27T00:00:00Z");call.put("finishedAt","2026-11-27T00:00:01Z");}Json.write(server,activity);
        var manifest=(com.fasterxml.jackson.databind.node.ObjectNode)Json.read(raw.resolve("manifest.json"));manifest.put("serverEvidenceSha256",Json.sha(Json.bytes(server)));Json.write(raw.resolve("manifest.json"),manifest);
        assertThatThrownBy(()->com.nori.ai.gateway.eval.report.ServingEvidenceBinding.verify(liveBinding())).isInstanceOf(EvalException.class).hasMessage("STALE_TEST_EVIDENCE");
    }

    private void setType(TestKitSupport fixture,String type,int count,int capacity) throws Exception {
        Path source=directory.resolve("inputs/canonical.yaml");Files.writeString(source,Files.readString(source).replace("maxConcurrentRequests: 5","maxConcurrentRequests: "+capacity));
        var config=(com.fasterxml.jackson.databind.node.ObjectNode)Json.read(directory.resolve("inputs/serving.json"));config.put("measurementType",type);config.put("requestCount",count);
        ((com.fasterxml.jackson.databind.node.ObjectNode)config.path("canonicalSource")).put("sha256",Json.sha(Json.bytes(source)));Json.write(directory.resolve("inputs/serving.json"),config);
    }

    private org.gradle.testkit.runner.BuildResult verify(TestKitSupport fixture, boolean failure, String id) {
        return fixture.run(failure, ":apps:ai-gateway-acceptance-cli:run", "-Paigw.servingMeasurementId=" + id,
                "--args=test-evidence verify --selector servingIntegrationTest --required acceptance/required-serving-integration-tests.txt --require-docker");
    }
    private com.fasterxml.jackson.databind.JsonNode liveBinding() { return Json.read(directory.resolve("sub/build/aigw-otr/servingIntegrationTest/run-binding.json")); }

    private TestKitSupport fixture(boolean skipped) throws Exception {
        var fixture = new TestKitSupport(directory); fixture.passingTest();
        String eval = System.getProperty("aigw.evalClasspath").replace("\\", "\\\\").replace("\"", "\\\"");
        Files.writeString(directory.resolve("sub/build.gradle.kts"), """
                dependencies { testImplementation(files("%s".split(System.getProperty("path.separator")))) }
                tasks.register<Test>("servingIntegrationTest") {
                    dependsOn("testClasses")
                    testClassesDirs=sourceSets["test"].output.classesDirs
                    classpath=sourceSets["test"].runtimeClasspath
                    filter.includeTestsMatching("probe.LiveTest")
                }
                """.formatted(eval), java.nio.file.StandardOpenOption.APPEND);
        fixture.write("acceptance/required-serving-integration-tests.txt", ":sub probe.LiveTest\n");
        fixture.write("sub/src/test/java/probe/LiveTest.java", """
                package probe;
                import com.nori.ai.gateway.eval.io.Json;
                import java.nio.file.*; import java.util.*;
                import org.junit.jupiter.api.*;
                @Tag("llm-golden") class LiveTest {
                  @Test void syntheticBindingOnly() throws Exception {
                    String id=System.getProperty("aigw.servingMeasurementId"),run=System.getProperty("aigw.servingRunId");
                    Path raw=Path.of(System.getProperty("aigw.servingEvidenceDir"));Files.createDirectories(raw);
                    var config=Json.read(Path.of(System.getProperty("aigw.servingConfigFile")));
                    var identity=(com.fasterxml.jackson.databind.node.ObjectNode)config.path("expectedServer").deepCopy();
                    identity.put("gpuMemoryBytes",1L);identity.put("memoryAvailableBytes",1L);
                    var canonical=Json.MAPPER.valueToTree(new org.yaml.snakeyaml.Yaml().load(Files.readString(Path.of(System.getProperty("aigw.servingConfigFile")).getParent().resolve(config.path("canonicalSource").path("file").asText()))));int capacity=canonical.path("ai").path("gateway").path("inference").path("resourceGroups").path("gpu").path("maxConcurrentRequests").asInt();int n=config.path("requestCount").asInt();List<String> ids=new ArrayList<>();for(int i=0;i<n;i++)ids.add("call-"+i);ids.add("embed");
                    List<Object> serverCalls=new ArrayList<>(),clientCalls=new ArrayList<>();
                    for(int i=0;i<n;i++) {
                      serverCalls.add(Map.of("callId",ids.get(i),"runnerId","fixture","slotId",Integer.toString(i%%capacity),"startedAt",java.time.Instant.parse("2026-11-27T00:00:00Z").plusSeconds(i/capacity).toString(),"finishedAt",java.time.Instant.parse("2026-11-27T00:00:00Z").plusSeconds(i/capacity+1).toString()));
                      var call=new LinkedHashMap<String,Object>();call.put("callId",ids.get(i));call.put("model","fixture-model");call.put("modelProfileRevision","a".repeat(64));
                      call.put("role","generation");call.put("countedPromptTokens",1);call.put("responseSha256","d".repeat(64));call.put("endpoint","http://127.0.0.1:1/v1");call.put("responseValidated",true);call.put("transportSends",1);call.put("finishReason","stop");
                      call.put("wireInputSha256","b".repeat(64));call.put("promptTokens",1);call.put("completionTokens",1);
                      call.put("startedAt","2026-11-27T00:00:00Z");call.put("finishedAt","2026-11-27T00:00:01Z");clientCalls.add(call);
                    }
                    var embed=new LinkedHashMap<String,Object>();embed.put("callId","embed");embed.put("role","embedding");embed.put("model","fixture-embedding");embed.put("modelProfileRevision","e".repeat(64));embed.put("endpoint","http://127.0.0.1:1/v1");embed.put("responseValidated",true);embed.put("transportSends",1);embed.put("wireInputSha256","b".repeat(64));embed.put("vectorSha256","f".repeat(64));embed.put("vectorCount",1);embed.put("dimensions",3);embed.put("startedAt","2026-11-27T00:00:02Z");embed.put("finishedAt","2026-11-27T00:00:03Z");clientCalls.add(embed);
                    Path server=raw.resolve("server-activity.json");var evidence=new LinkedHashMap<String,Object>();evidence.put("origin",config.path("measurementType").asText().equals("MODEL_CONTRACT")?"MODEL_METADATA":"SERVER_ACTIVITY");evidence.put("measurementId",id);evidence.put("runId",run);evidence.put("server",identity);evidence.put("embeddingServer",config.path("expectedEmbeddingServer"));if(config.path("measurementType").asText().equals("REMOTE_CONCURRENCY"))evidence.put("calls",serverCalls);else evidence.put("observedAt","2026-11-27T00:00:03Z");Json.write(server,evidence);
                    var manifest=new LinkedHashMap<String,Object>();manifest.put("measurementId",id);manifest.put("runId",run);manifest.put("inputFingerprint",System.getProperty("aigw.servingInputFingerprint"));
                    manifest.put("inputFiles",Json.read(Path.of(System.getProperty("aigw.servingBindingFile"))).path("serving").path("inputFiles"));manifest.put("expectedServer",config.path("expectedServer"));
                    manifest.put("measurementType",config.path("measurementType"));manifest.put("metadataKind",config.path("metadataKind"));manifest.put("requestCount",n);manifest.put("configuredConcurrency",capacity);manifest.put("expectedEmbeddingServer",config.path("expectedEmbeddingServer"));manifest.put("callIds",ids);manifest.put("clientCalls",clientCalls);manifest.put("serverEvidenceFile","server-activity.json");manifest.put("serverEvidenceSha256",Json.sha(Json.bytes(server)));
                    Json.write(raw.resolve("manifest.json"),manifest);
                  }
                  %s
                }
                """.formatted(skipped ? "@Disabled @Test void skippedMember() {}" : ""));
        return fixture;
    }

    private void inputs(TestKitSupport fixture) throws Exception {
        fixture.write("inputs/nested.txt", "fixture");
        Json.write(directory.resolve("inputs/profile.json"), Map.of("nested", Map.of("file", "nested.txt", "sha256", Json.sha(Json.bytes(directory.resolve("inputs/nested.txt"))))));
        fixture.write("inputs/canonical.yaml", """
                ai:
                  gateway:
                    inference:
                      resourceGroups:
                        gpu: {maxConcurrentRequests: 5}
                      profiles:
                        generation:
                          chat: {serverModel: fixture-model, revision: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, contextTokens: 8192, budgets: {classify: {inputTokens: 100, answerTokens: 1, thinkingTokens: 1, reserveTokens: 1}}}
                        embedding:
                          embed: {serverModel: fixture-embedding, revision: eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee, dimensions: 3}
                      embedding:
                        modelProfile: embed
                        endpoints: [{id: emb, baseUrl: 'http://127.0.0.1:1/v1', resourceGroup: gpu, maxConcurrentRequests: 5}]
                      generation:
                        modelProfile: chat
                        endpoints: [{id: gen, baseUrl: 'http://127.0.0.1:1/v1', resourceGroup: gpu, maxConcurrentRequests: 5}]
                """);
        Json.write(directory.resolve("inputs/serving.json"), Map.ofEntries(Map.entry("measurementType","REMOTE_CONCURRENCY"),Map.entry("metadataKind","OLLAMA_API"),Map.entry("requestCount",5),Map.entry("embeddingProfile","embed"),Map.entry("embeddingEndpoint","emb"),Map.entry("expectedEmbeddingServer",Map.of("servingIdentity","controlled-fixture","version","fixture","model","fixture-embedding","modelSha256","f".repeat(64),"contextTokens",8192,"modelProfileRevision","e".repeat(64))),Map.entry("canonicalSource", Map.of("file", "canonical.yaml", "sha256", Json.sha(Json.bytes(directory.resolve("inputs/canonical.yaml"))))),
                Map.entry("generationProfile", "chat"), Map.entry("generationEndpoint", "gen"), Map.entry("assets", List.of(Map.of("file", "profile.json", "sha256", Json.sha(Json.bytes(directory.resolve("inputs/profile.json")))))),
                Map.entry("expectedServer", Map.of("servingIdentity", "controlled-fixture", "version", "fixture", "model", "fixture-model", "modelSha256", "c".repeat(64), "contextTokens", 8192, "modelProfileRevision", "a".repeat(64)))));
        fixture.env.put("AI_GATEWAY_SERVING_CONFIG_FILE", directory.resolve("inputs/serving.json").toString());
        fixture.env.put("AI_GATEWAY_SERVING_EVIDENCE_DIR", directory.resolve("results").toString());
    }
}
