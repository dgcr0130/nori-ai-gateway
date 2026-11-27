package com.nori.ai.gateway.eval.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.nori.ai.gateway.eval.EvalException;
import com.nori.ai.gateway.eval.io.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 실측 요청·독립 run·파일 내용·서버 실행 구간을 함께 검사하여 요약만 바꾼 증거를 거절합니다. */
public final class ServingEvidenceBinding {
    private ServingEvidenceBinding() {}

    public static Map<String, String> verify(JsonNode run) {
        try {
            var input = run.path("serving");
            if (!input.isObject()) throw stale();
            String measurement = input.path("measurementId").asText();
            String runId = run.path("runId").asText();
            if (!measurement.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || !runId.equals(input.path("runId").asText())) throw stale();
            java.util.UUID.fromString(runId);
            Path expected = Path.of(input.path("evidenceDirectory").asText()).toAbsolutePath().normalize().resolve(measurement).resolve(runId);
            Path raw = Path.of(input.path("rawDirectory").asText()).toAbsolutePath().normalize();
            if (!raw.equals(expected) || !Files.isDirectory(raw)) throw stale();
            Path manifestFile = contained(raw, "manifest.json");
            JsonNode manifest = Json.read(manifestFile);
            only(manifest,"measurementType","metadataKind","requestCount","configuredConcurrency","measurementId","runId","inputFingerprint","inputFiles","expectedServer","expectedEmbeddingServer","callIds","clientCalls","serverEvidenceFile","serverEvidenceSha256");
            if (!measurement.equals(manifest.path("measurementId").asText()) || !runId.equals(manifest.path("runId").asText())
                    || !run.path("inputFingerprint").equals(manifest.path("inputFingerprint"))
                    || !input.path("inputFiles").equals(manifest.path("inputFiles"))) throw stale();
            JsonNode configuration = Json.read(Path.of(input.path("configFile").asText()));
            String type=configuration.path("measurementType").asText();
            int requestCount=configuration.path("requestCount").asInt();
            if(!Set.of("MODEL_CONTRACT","REMOTE_CONCURRENCY").contains(type) || requestCount<1 || !type.equals(manifest.path("measurementType").asText()) || requestCount!=manifest.path("requestCount").asInt()) throw stale();
            if(!configuration.path("metadataKind").equals(manifest.path("metadataKind")))throw stale();
            var expectedServer = configuration.path("expectedServer");
            if (!expectedServer.isObject() || expectedServer.isEmpty() || !expectedServer.equals(manifest.path("expectedServer"))) throw stale();
            var canonicalReference = configuration.path("canonicalSource");
            Path canonicalFile = Path.of(input.path("configFile").asText()).toAbsolutePath().getParent().resolve(canonicalReference.path("file").asText()).normalize();
            byte[] canonicalBytes = Json.bytes(canonicalFile);
            if (!Json.sha(canonicalBytes).equals(canonicalReference.path("sha256").asText())) throw stale();
            var yamlOptions = new org.yaml.snakeyaml.LoaderOptions(); yamlOptions.setAllowDuplicateKeys(false); yamlOptions.setMaxAliasesForCollections(0);
            Object canonicalData = new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(yamlOptions))
                    .load(new String(canonicalBytes, java.nio.charset.StandardCharsets.UTF_8));
            var canonical = Json.MAPPER.valueToTree(canonicalData).path("ai").path("gateway");
            String profileId = configuration.path("generationProfile").asText();
            var profile = canonical.path("inference").path("profiles").path("generation").path(profileId);
            if (!expectedServer.path("model").equals(profile.path("serverModel"))
                    || !expectedServer.path("modelProfileRevision").equals(profile.path("revision"))
                    || !expectedServer.path("contextTokens").equals(profile.path("contextTokens"))
                    || !profileId.equals(canonical.path("inference").path("generation").path("modelProfile").asText())) throw stale();
            JsonNode expectedEndpoint = null;
            for (var endpoint : canonical.path("inference").path("generation").path("endpoints"))
                if (configuration.path("generationEndpoint").asText().equals(endpoint.path("id").asText())) {
                    if (expectedEndpoint != null) throw stale(); expectedEndpoint = endpoint;
                }
            if (expectedEndpoint == null) throw stale();
            for (var entries = input.path("inputFiles").fields(); entries.hasNext();) {
                var entry = entries.next();
                if (!entry.getValue().asText().equals(Json.sha(Json.bytes(Path.of(entry.getKey()))))) throw stale();
            }
            int capacity=expectedEndpoint.path("maxConcurrentRequests").asInt();
            var group=canonical.path("inference").path("resourceGroups").path(expectedEndpoint.path("resourceGroup").asText());
            capacity=Math.min(capacity,group.path("maxConcurrentRequests").asInt());
            if(capacity<1 || manifest.path("configuredConcurrency").asInt()!=capacity)throw stale();
            String embeddingId=configuration.path("embeddingProfile").asText();
            var embeddingProfile=canonical.path("inference").path("profiles").path("embedding").path(embeddingId);
            var expectedEmbedding=configuration.path("expectedEmbeddingServer");
            if(!expectedEmbedding.equals(manifest.path("expectedEmbeddingServer")) || !embeddingId.equals(canonical.path("inference").path("embedding").path("modelProfile").asText())
                    || !expectedEmbedding.path("model").equals(embeddingProfile.path("serverModel")) || !expectedEmbedding.path("modelProfileRevision").equals(embeddingProfile.path("revision"))) throw stale();
            JsonNode embeddingEndpoint=null;
            for(var endpoint:canonical.path("inference").path("embedding").path("endpoints"))if(configuration.path("embeddingEndpoint").asText().equals(endpoint.path("id").asText())) { if(embeddingEndpoint!=null)throw stale();embeddingEndpoint=endpoint; }
            if(embeddingEndpoint==null)throw stale();
            Path serverFile=contained(raw,manifest.path("serverEvidenceFile").asText());String serverHash=Json.sha(Json.bytes(serverFile));
            if(!serverHash.equals(manifest.path("serverEvidenceSha256").asText()))throw stale();
            JsonNode server=Json.read(serverFile);
            only(server,"measurementId","runId","origin","server","embeddingServer","observedAt","calls");
            if(!measurement.equals(server.path("measurementId").asText()) || !runId.equals(server.path("runId").asText()))throw stale();
            identity(expectedServer,server.path("server")); identity(expectedEmbedding,server.path("embeddingServer"));
            Set<String> expectedCalls=new HashSet<>(),generationCalls=new HashSet<>(),completed=new HashSet<>();
            for(var call:manifest.path("callIds"))if(call.asText().isBlank()||!expectedCalls.add(call.asText()))throw stale();
            if(expectedCalls.size()!=requestCount+1 || manifest.path("clientCalls").size()!=requestCount+1)throw stale();
            int embeddings=0;
            for(var call:manifest.path("clientCalls")) {
                only(call,"callId","role","model","modelProfileRevision","endpoint","startedAt","finishedAt","responseValidated","transportSends","wireInputSha256","finishReason","promptTokens","countedPromptTokens","completionTokens","responseSha256","vectorCount","dimensions","vectorSha256");
                if(!completed.add(call.path("callId").asText()) || !call.path("responseValidated").asBoolean() || call.path("transportSends").asInt()!=1
                        || !call.path("wireInputSha256").asText().matches("[0-9a-f]{64}") || !Instant.parse(call.path("startedAt").asText()).isBefore(Instant.parse(call.path("finishedAt").asText())))throw stale();
                boolean generation="generation".equals(call.path("role").asText());
                var model=generation?expectedServer:expectedEmbedding;var endpoint=generation?expectedEndpoint:embeddingEndpoint;
                if(!model.path("model").equals(call.path("model")) || !model.path("modelProfileRevision").equals(call.path("modelProfileRevision")) || !endpoint.path("baseUrl").equals(call.path("endpoint")))throw stale();
                if(generation) {
                    generationCalls.add(call.path("callId").asText());
                    long counted=call.path("countedPromptTokens").asLong(-1),usage=call.path("promptTokens").asLong(-1),offset=profile.path("usage").path("promptTokensOffset").asLong();
                    var budget=profile.path("budgets").path("classify");long maximum=Math.addExact(budget.path("answerTokens").asLong(),budget.path("thinkingTokens").asLong());
                    if(!"stop".equals(call.path("finishReason").asText()) || counted<1 || counted>budget.path("inputTokens").asLong()
                            || Math.addExact(Math.addExact(counted,maximum),budget.path("reserveTokens").asLong())>profile.path("contextTokens").asLong()
                            || usage!=counted+offset || call.path("completionTokens").asInt()<1 || call.path("completionTokens").asLong()>maximum || !call.path("responseSha256").asText().matches("[0-9a-f]{64}"))throw stale();
                } else {
                    if(!"embedding".equals(call.path("role").asText()) || ++embeddings!=1 || call.path("vectorCount").asInt()!=1 || call.path("dimensions").asInt()!=embeddingProfile.path("dimensions").asInt() || !call.path("vectorSha256").asText().matches("[0-9a-f]{64}"))throw stale();
                }
            }
            if(!completed.equals(expectedCalls) || generationCalls.size()!=requestCount || embeddings!=1)throw stale();
            if(type.equals("MODEL_CONTRACT")) {
                if(!"OLLAMA_API".equals(configuration.path("metadataKind").asText()) || !"MODEL_METADATA".equals(server.path("origin").asText()) || server.has("calls"))throw stale();
                Instant.parse(server.path("observedAt").asText());
            } else {
                if(!"SERVER_ACTIVITY".equals(server.path("origin").asText()))throw stale();
                var identity=server.path("server");
                if(!identity.path("gpuMemoryBytes").canConvertToLong()||identity.path("gpuMemoryBytes").asLong()<0||!identity.path("memoryAvailableBytes").canConvertToLong()||identity.path("memoryAvailableBytes").asLong()<0)throw stale();
                Set<String> seen=new HashSet<>();var changes=new java.util.TreeMap<Instant,Integer>();var slots=new java.util.HashMap<String,java.util.List<Instant[]>>();
                for(var call:server.path("calls")) {
                    only(call,"callId","runnerId","slotId","startedAt","finishedAt");
                    String id=call.path("callId").asText(),runner=call.path("runnerId").asText(),slot=call.path("slotId").asText();
                    if(!seen.add(id)||runner.isBlank()||slot.isBlank())throw stale();
                    Instant start=Instant.parse(call.path("startedAt").asText()),end=Instant.parse(call.path("finishedAt").asText());if(!start.isBefore(end))throw stale();
                    var previous=slots.computeIfAbsent(runner+"\0"+slot,key->new java.util.ArrayList<>());
                    for(var interval:previous)if(start.isBefore(interval[1])&&interval[0].isBefore(end))throw stale();previous.add(new Instant[]{start,end});
                    changes.merge(start,1,Integer::sum);changes.merge(end,-1,Integer::sum);
                }
                int active=0,maximum=0;for(int delta:changes.values()){active+=delta;maximum=Math.max(maximum,active);if(active<0||active>capacity)throw stale();}
                if(!seen.equals(generationCalls)||active!=0||maximum<Math.min(requestCount,capacity))throw stale();
            }
            return Map.of("rawRunId", runId, "rawResultsSha256", serverHash,
                    "sourceFile", manifestFile.toString(), "sourceFileSha256", Json.sha(Json.bytes(manifestFile)));
        } catch (EvalException failure) { throw stale(); }
        catch (Exception failure) { throw stale(); }
    }

    private static void identity(JsonNode expected,JsonNode actual) {
        only(expected,"servingIdentity","version","model","modelSha256","contextTokens","modelProfileRevision");
        only(actual,"servingIdentity","version","model","modelSha256","contextTokens","modelProfileRevision","gpuMemoryBytes","memoryAvailableBytes");
        if(expected.path("version").asText().isBlank() || expected.path("model").asText().isBlank() || !expected.path("modelSha256").asText().matches("[0-9a-f]{64}") || expected.path("contextTokens").asInt()<1)throw stale();
        for(var fields=expected.fields();fields.hasNext();) {var field=fields.next();if(!field.getValue().equals(actual.path(field.getKey())))throw stale();}
    }
    private static void only(JsonNode value,String... fields) { if(!value.isObject())throw stale();var allowed=Set.of(fields);value.fieldNames().forEachRemaining(name->{if(!allowed.contains(name))throw stale();}); }

    private static Path contained(Path root, String relative) throws java.io.IOException {
        Path value = Path.of(relative);
        if (relative.isBlank() || value.isAbsolute()) throw stale();
        Path result = root.resolve(value).normalize();
        if (!result.startsWith(root) || !Files.isRegularFile(result) || !result.toRealPath().startsWith(root.toRealPath())) throw stale();
        return result;
    }
    private static EvalException stale() { return new EvalException(4, "STALE_TEST_EVIDENCE"); }
}
