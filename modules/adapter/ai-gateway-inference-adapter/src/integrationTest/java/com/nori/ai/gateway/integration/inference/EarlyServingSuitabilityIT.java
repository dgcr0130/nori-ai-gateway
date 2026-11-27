package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.budget.CallType;
import com.nori.ai.gateway.core.budget.ChatMessage;
import com.nori.ai.gateway.core.llm.ModelProfile;
import com.nori.ai.gateway.core.llm.ModelProfileDocument;
import com.nori.ai.gateway.core.llm.StructuredOutput;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer;
import com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpRequestBody;
import com.openai.core.http.HttpResponse;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** 유형별 실제 모델 계약과 별도 원격 동시성 적합성 경로입니다. 원문 답변은 파일·출력에 남기지 않습니다. */
@Tag("llm-golden")
class EarlyServingSuitabilityIT {
    @Test void productionTransportResultsBindToTheDeclaredMeasurementType() throws Exception {
        try { measure(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("서빙 적합성 확인이 중단됐습니다"); }
        catch (Exception failure) { throw new IllegalStateException("서빙 적합성 확인 실패: " + failure.getClass().getSimpleName()); }
    }

    private void measure() throws Exception {
        Path configFile = Path.of(required("aigw.servingConfigFile"));
        var mapper = SchemaContracts.JSON.rebuild().enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
        var config = mapper.readTree(Files.readAllBytes(configFile));
        fields(config,"schemaVersion","measurementType","metadataKind","requestCount","canonicalSource","generationProfile","generationEndpoint","embeddingProfile","embeddingEndpoint","expectedServer","expectedEmbeddingServer","evidenceWaitLimit","assets");
        String type=config.path("measurementType").asText();
        require(config.path("schemaVersion").asInt()==1 && Set.of("MODEL_CONTRACT","REMOTE_CONCURRENCY").contains(type));
        int count=config.path("requestCount").asInt(); require(count>0);
        var source=config.path("canonicalSource"); fields(source,"file","sha256");
        Path canonicalFile=configFile.toAbsolutePath().getParent().resolve(source.path("file").asText()).normalize();
        require(sha(Files.readAllBytes(canonicalFile)).equals(source.path("sha256").asText()));
        var factory=new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        factory.setResources(new org.springframework.core.io.FileSystemResource(canonicalFile));
        var environment=new org.springframework.core.env.StandardEnvironment();
        environment.getPropertySources().addFirst(new org.springframework.core.env.PropertiesPropertySource("canonical",factory.getObject()));
        var selected=ModelProfileSettings.selected(environment); require(selected!=null);
        ModelProfile profile=selected.generation(); var embedding=selected.embedding();
        var role=org.springframework.boot.context.properties.bind.Binder.get(environment).bind("ai.gateway.inference.embedding",org.springframework.boot.context.properties.bind.Bindable.of(ModelProfileSettings.Role.class)).get();
        require(profile.id().equals(config.path("generationProfile").asText()) && embedding.id().equals(config.path("embeddingProfile").asText())
                && selected.endpoint().id().equals(config.path("generationEndpoint").asText()) && role.endpoints().getFirst().id().equals(config.path("embeddingEndpoint").asText()));
        var settings=ModelProfileSettings.settings(selected); var endpoint=InferenceEndpointConfig.fromSettings(settings,selected.endpoint());
        var requestedAssets=new java.util.HashSet<String>();
        for(var asset:config.path("assets")) { fields(asset,"file","sha256"); requestedAssets.add(configFile.toAbsolutePath().getParent().resolve(asset.path("file").asText()).normalize()+"\0"+asset.path("sha256").asText()); }
        require(requestedAssets.equals(Set.of(profile.tokenizer().file()+"\0"+profile.tokenizer().sha256(),profile.chatTemplate().file()+"\0"+profile.chatTemplate().sha256(),profile.usage().verificationCases().file()+"\0"+profile.usage().verificationCases().sha256())));
        var expected=config.path("expectedServer"); var expectedEmbedding=config.path("expectedEmbeddingServer");
        require(expected.path("model").asText().equals(profile.serverModel()) && expected.path("modelProfileRevision").asText().equals(profile.revision()) && expected.path("contextTokens").asInt()==profile.contextTokens());
        require(expectedEmbedding.path("model").asText().equals(embedding.serverModel()) && expectedEmbedding.path("modelProfileRevision").asText().equals(embedding.revision()));
        String measurement=required("aigw.servingMeasurementId"),run=required("aigw.servingRunId"); Path output=Path.of(required("aigw.servingEvidenceDir"));
        require(!Files.exists(output)); Files.createDirectories(output);
        var generationIds=java.util.stream.IntStream.range(0,count).mapToObj(index->UUID.randomUUID().toString()).toList();
        String embeddingId=UUID.randomUUID().toString(); var ids=new ArrayList<>(generationIds);ids.add(embeddingId);
        var schema=new StructuredOutput("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");
        var renderer=ConfiguredChatTemplateRenderer.fromProfile(profile); List<Map<String,Object>> results=new ArrayList<>();
        try(var counter=HfTokenizerCounter.fromProfile(profile); var executor=java.util.concurrent.Executors.newFixedThreadPool(Math.min(count,selected.concurrency()))) {
            var futures=new ArrayList<java.util.concurrent.Future<Map<String,Object>>>();
            for(String id:generationIds) {
                var messages=List.of(new ChatMessage(ChatMessage.Role.SYSTEM,"주어진 JSON 스키마로만 응답합니다."),new ChatMessage(ChatMessage.Role.USER,"ok 값이 true인 JSON을 반환해 주세요."));
                int tokens=counter.countText(renderer.render(messages)),maximum=profile.tokenBudget().budget(CallType.CLASSIFY).requestMaxTokens();
                require(profile.tokenBudget().violations(CallType.CLASSIFY,tokens,maximum).isEmpty());
                futures.add(executor.submit(()->{
                    try(var observation=new MeasuredTransport(id,measurement,run)) {
                        var client=InferenceModelConfiguration.openAiClient(endpoint,observation::attach);
                        var model=new InferenceModelConfiguration().openAiChatModel(client,endpoint,profile.tokenBudget());
                        Instant begin=Instant.now();var response=new SpringAiChatTransport(model,renderer).send(CallType.CLASSIFY,messages,maximum,profile.requestTimeout(),schema);Instant end=Instant.now();
                        write(output.resolve("generation-observation-"+id+".json"),Map.of("callId",id,"countedPromptTokens",tokens,"promptTokens",response==null||response.promptTokens()==null?-1:response.promptTokens(),"completionTokens",response==null||response.completionTokens()==null?-1:response.completionTokens(),"finishReason",response==null||response.finishReason()==null?"MISSING":response.finishReason(),"startedAt",begin.toString(),"finishedAt",end.toString()));
                        require(response!=null && "stop".equals(response.finishReason()) && response.promptTokens()!=null && profile.usage().matches(tokens,response.promptTokens())
                                && response.completionTokens()!=null && response.completionTokens()>0 && response.completionTokens()<=maximum && schema.accepts(response.content()) && SchemaContracts.parse(response.content()).path("ok").asBoolean());
                        var value=call(id,"generation",profile.serverModel(),profile.revision(),endpoint.sdkBaseUrl(),begin,end,observation);
                        value.put("finishReason",response.finishReason());value.put("promptTokens",response.promptTokens());value.put("countedPromptTokens",tokens);value.put("completionTokens",response.completionTokens());
                        value.put("responseSha256",sha(response.content().getBytes(StandardCharsets.UTF_8)));return value;
                    }
                }));
            }
            for(var future:futures) results.add(future.get(profile.requestTimeout().toNanos(),TimeUnit.NANOSECONDS));
        }
        // 모델 계약의 임베딩은 생성과 순차 확인하여 공유 C=1을 침범하지 않습니다.
        try(var observation=new MeasuredTransport(embeddingId,measurement,run)) {
            var embeddingEndpoint=InferenceEndpointConfig.fromSettings(ModelProfileSettings.embeddingSettings(selected,settings),selected.embeddingEndpoint());
            var client=InferenceModelConfiguration.openAiClient(embeddingEndpoint,observation::attach);var model=new InferenceModelConfiguration().openAiEmbeddingModel(client,embeddingEndpoint);
            var inputs=List.of("서빙 계약 확인");embedding.validateInputs(inputs); Instant begin=Instant.now();var vectors=model.embed(inputs);Instant end=Instant.now();embedding.validateVectors(inputs.size(),vectors);
            var value=call(embeddingId,"embedding",embedding.serverModel(),embedding.revision(),selected.embeddingEndpoint().baseUrl(),begin,end,observation);
            value.put("vectorCount",vectors.size());value.put("dimensions",embedding.dimensions());value.put("vectorSha256",sha(mapper.writeValueAsBytes(vectors)));results.add(value);
        }
        var manifest=new LinkedHashMap<String,Object>();manifest.put("measurementType",type);manifest.put("metadataKind",config.path("metadataKind").asText());manifest.put("requestCount",count);manifest.put("configuredConcurrency",selected.concurrency());
        manifest.put("measurementId",measurement);manifest.put("runId",run);manifest.put("inputFingerprint",required("aigw.servingInputFingerprint"));
        var binding=mapper.readTree(Files.readAllBytes(Path.of(required("aigw.servingBindingFile"))));
        require(run.equals(binding.path("runId").asText()) && required("aigw.servingInputFingerprint").equals(binding.path("inputFingerprint").asText()));
        manifest.put("inputFiles",binding.path("serving").path("inputFiles"));manifest.put("expectedServer",expected);manifest.put("expectedEmbeddingServer",expectedEmbedding);
        manifest.put("callIds",ids);manifest.put("clientCalls",results);
        Path server;
        if(type.equals("MODEL_CONTRACT")) {
            server=output.resolve("model-observation.json");
            require("OLLAMA_API".equals(config.path("metadataKind").asText()));
            var observations=metadata(endpoint,InferenceEndpointConfig.fromSettings(ModelProfileSettings.embeddingSettings(selected,settings),selected.embeddingEndpoint()),expected,expectedEmbedding);
            write(server,Map.of("measurementId",measurement,"runId",run,"origin","MODEL_METADATA","server",observations.get("generation"),"embeddingServer",observations.get("embedding"),"observedAt",Instant.now().toString()));
        } else {
            server=output.resolve("server-activity.json");Duration wait=Duration.parse(config.path("evidenceWaitLimit").asText());require(!wait.isNegative()&&!wait.isZero());long until=Math.addExact(System.nanoTime(),wait.toNanos());
            while(!Files.isRegularFile(server)&&System.nanoTime()<until)Thread.sleep(25);require(Files.isRegularFile(server));
        }
        manifest.put("serverEvidenceFile",server.getFileName().toString());manifest.put("serverEvidenceSha256",sha(Files.readAllBytes(server)));write(output.resolve("manifest.json"),manifest);
    }
    private static LinkedHashMap<String,Object> call(String id,String role,String model,String revision,String endpoint,Instant begin,Instant end,MeasuredTransport observation) {
        var value=new LinkedHashMap<String,Object>();value.put("callId",id);value.put("role",role);value.put("model",model);value.put("modelProfileRevision",revision);value.put("endpoint",endpoint);
        value.put("startedAt",begin.toString());value.put("finishedAt",end.toString());value.put("responseValidated",true);value.put("transportSends",observation.sends);value.put("wireInputSha256",observation.digest());return value;
    }
    private static Map<String,Object> metadata(InferenceEndpointConfig generation,InferenceEndpointConfig embeddingEndpoint,tools.jackson.databind.JsonNode expected,tools.jackson.databind.JsonNode embedding) throws Exception {
        var http=java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build();
        try(http) {
            var result=new LinkedHashMap<String,Object>();
            var versions=new java.util.HashMap<String,tools.jackson.databind.JsonNode>();var residents=new java.util.HashMap<String,tools.jackson.databind.JsonNode>();
            for(var item:Map.of("generation",expected,"embedding",embedding).entrySet()) {
                var value=item.getValue();var endpoint=item.getKey().equals("generation")?generation:embeddingEndpoint;
                var root=java.net.URI.create(value.path("servingIdentity").asText());
                require(root.getHost().equals(endpoint.baseUrl().getHost()) && root.getPort()==endpoint.baseUrl().getPort() && root.getScheme().equals(endpoint.baseUrl().getScheme()) && root.getUserInfo()==null && root.getQuery()==null && root.getFragment()==null);
                if(!versions.containsKey(root.toString())){versions.put(root.toString(),readMetadata(http,root+"/api/version"));residents.put(root.toString(),readMetadata(http,root+"/api/ps"));}
                var version=versions.get(root.toString());var resident=residents.get(root.toString());require(version.path("version").equals(value.path("version")));tools.jackson.databind.JsonNode found=null;
                for(var model:resident.path("models"))if(model.path("name").asText().equals(value.path("model").asText())) {require(found==null);found=model;}
                require(found!=null && found.path("digest").equals(value.path("modelSha256")) && found.path("context_length").asInt()==value.path("contextTokens").asInt());result.put(item.getKey(),value);
            }
            return result;
        }
    }
    private static tools.jackson.databind.JsonNode readMetadata(java.net.http.HttpClient client,String uri) throws Exception {
        var response=client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(uri)).timeout(Duration.ofSeconds(10)).GET().build(),java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        try(var body=response.body()){require(response.statusCode()==200);byte[] bytes=body.readNBytes(1024*1024+1);require(bytes.length<=1024*1024);return SchemaContracts.JSON.readTree(bytes);}
    }

    private static LlmSettings.Budget budget(ModelProfile profile, CallType type) {
        var value = profile.tokenBudget().budget(type);
        return new LlmSettings.Budget(value.inputLimit(), value.answerLimit(), value.thinkingLimit(), value.reserveTokens());
    }
    @SuppressWarnings("unchecked") private static void resolveAssets(Map<String, Object> value, Path base) {
        if (value.get("file") instanceof String path && value.get("sha256") instanceof String) value.put("file", base.resolve(path).normalize().toString());
        else for (Object child : value.values()) if (child instanceof Map<?, ?> map) resolveAssets((Map<String, Object>) map, base);
    }
    private static void fields(tools.jackson.databind.JsonNode value, String... names) {
        require(value.isObject()); var allowed = Set.of(names);
        value.properties().forEach(entry -> require(allowed.contains(entry.getKey())));
    }
    private static String required(String key) { String value = System.getProperty(key); require(value != null && !value.isBlank()); return value; }
    private static void require(boolean valid) { if (!valid) throw new IllegalStateException("실제 서빙 적합성 입력·응답·서버 실행 근거가 충족되지 않았습니다"); }
    private static void write(Path file, Object value) throws Exception {
        Files.write(file, SchemaContracts.JSON.writeValueAsBytes(value), java.nio.file.StandardOpenOption.CREATE_NEW);
    }
    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }

    private static final class MeasuredTransport implements HttpClient, AutoCloseable {
        private final String id, measurement, run;
        private final MessageDigest digest;
        private HttpClient delegate;
        int sends;
        MeasuredTransport(String id, String measurement, String run) throws Exception { this.id = id; this.measurement = measurement; this.run = run; digest = MessageDigest.getInstance("SHA-256"); }
        HttpClient attach(HttpClient client) { delegate = client; return this; }
        @Override public HttpResponse execute(HttpRequest request, RequestOptions options) { return delegate.execute(measured(request), options); }
        @Override public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions options) { return delegate.executeAsync(measured(request), options); }
        private HttpRequest measured(HttpRequest request) {
            require(++sends == 1); HttpRequestBody body = request.body(); require(body != null);
            return request.toBuilder().putHeader("X-Aigw-Measurement-Id", measurement).putHeader("X-Aigw-Run-Id", run).putHeader("X-Aigw-Call-Id", id)
                    .body(new HttpRequestBody() {
                        @Override public void writeTo(OutputStream output) {
                            body.writeTo(new OutputStream() {
                                @Override public void write(int value) throws java.io.IOException { output.write(value); digest.update((byte) value); }
                                @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException { output.write(bytes, offset, length); digest.update(bytes, offset, length); }
                            });
                        }
                        @Override public String contentType() { return body.contentType(); }
                        @Override public long contentLength() { return body.contentLength(); }
                        @Override public boolean repeatable() { return false; }
                        @Override public void close() { body.close(); }
                    }).build();
        }
        String digest() { return HexFormat.of().formatHex(digest.digest()); }
        @Override public void close() { if (delegate != null) delegate.close(); }
    }
}
