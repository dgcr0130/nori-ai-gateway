package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.observability.AuditRecorder;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.evidence.EvidenceAssembler;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.time.TimeWindowResolver;
import com.nori.ai.gateway.core.workflow.*;
import com.nori.ai.gateway.integration.inference.*;
import com.nori.ai.gateway.integration.tokenizer.*;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.MessageRepository;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 저장 원천과 실추론을 연결합니다. DB/HTTP Job E2E가 아니며 명시 opt-in 때만 네트워크를 사용합니다. */
@EnabledIfEnvironmentVariable(named="AIGW_STAGE4_LIVE_OUT",matches=".+")
class Stage4ActualResponseTest {
    private static final Instant AT=Instant.parse("2026-11-25T23:09:39.251169627Z");
    private final Path root=Path.of(System.getProperty("aigw.rootDir", "../../.." )).toAbsolutePath().normalize();
    private final Path out=Path.of(System.getenv("AIGW_STAGE4_LIVE_OUT"));
    private String current;
    private int calls;
    private final List<Object> responses=new ArrayList<>();
    private static boolean replaying(CallType type) {
        String types=System.getenv("AIGW_STAGE4_REPLAY_TYPES");
        return types==null||types.isBlank()||List.of(types.split(",")).contains(type.name());
    }
    private void save(String name,Object value) {
        try {Files.createDirectories(out);Files.writeString(out.resolve(name),SchemaContracts.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value)+"\n");}
        catch(Exception e){throw new AssertionError(e);}
    }
    @Test void fixedCasesUseCurrentClassificationCompositionAndTerminalConsumers() throws Exception {
        if(Files.exists(out))try(var entries=Files.list(out)){assertThat(entries.findAny()).as("기존 실모델 증거는 덮어쓰지 않습니다").isEmpty();}
        var env=new StandardEnvironment();
        for(var source:new YamlPropertySourceLoader().load("live",new FileSystemResource(root.resolve("config/ai-gateway.yaml"))))env.getPropertySources().addLast(source);
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("local-path",Map.of("ai.gateway.llm.tokenCounting.tokenizerFile",root.resolve(env.getRequiredProperty("ai.gateway.llm.tokenCounting.tokenizerFile")).toString(),"ai.gateway.inference.mode","enabled")));
        var settings=LlmSettings.load(env);var policy=settings.policy();
        var tree=SchemaContracts.JSON.valueToTree(new org.yaml.snakeyaml.Yaml().load(Files.readString(root.resolve("config/ai-gateway.yaml"))));
        var tc=tree.path("ai").path("gateway").path("systems").path("TC");
        var system=SchemaContracts.JSON.convertValue(tc,GatewaySystemsProperties.SystemConfig.class);
        var systems=new GatewaySystemsProperties(Map.of("TC",system));
        var registry=new CapabilityRegistry(SystemTools.manifests(systems),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        var intents=system.intents();var builder=new WorkflowPlanBuilder(registry,intents);
        try(var tokenizer=new HfTokenizerCounter(settings);var language=new MemoryDocumentKeywordIndex();var context=new AnnotationConfigApplicationContext()) {
            var renderer=new ConfiguredChatTemplateRenderer(settings.tokenCounting().template());var counter=new PromptTokenCounter(renderer,tokenizer);
            context.setEnvironment(env);context.registerBean(InferenceEndpointConfig.class,()->new InferenceEndpointConfig(settings));
            context.registerBean(TokenBudgetPolicy.class,()->policy);context.registerBean(ConfiguredChatTemplateRenderer.class,()->renderer);
            context.register(InferenceModelConfiguration.class);context.refresh();
            var delegate=context.getBean(ChatTransport.class);
            ChatTransport recording=new ChatTransport() {
                public Response send(CallType type,List<ChatMessage> messages,int max){throw new AssertionError();}
                public Response send(CallType type,List<ChatMessage> messages,int max,Duration timeout,StructuredOutput schema) {
                    int n=++calls;long start=System.nanoTime();
                    var request=Map.of("caseId",current,"callType",type,"model",settings.generationModel(),"maxTokens",max,"temperature",settings.temperature(),"messages",messages,"schema",schema,"promptTokensLocal",counter.count(messages));
                    save(String.format("call-%03d-request.json",n),request);
                    try {
                        Response response;
                        String replay=System.getenv("AIGW_STAGE4_REPLAY");
                        if(!replaying(type))replay=null;
                        if(replay==null||replay.isBlank())response=delegate.send(type,messages,max,timeout,schema);
                        else {
                            // 동일한 송신 입력의 저장 응답만 재생합니다. 예산·잘림·검증은 실제 Client에 남습니다.
                            var matches=new ArrayList<Path>();
                            try(var files=Files.list(Path.of(replay))) {
                                for(var path:files.filter(p->p.getFileName().toString().matches("call-[0-9]+-request.json")).toList()) {
                                    var saved=SchemaContracts.JSON.readTree(Files.readString(path));
                                    if(saved.path("caseId").asString().equals(current)&&saved.path("callType").asString().equals(type.name()))matches.add(path);
                                }
                            }
                            assertThat(matches).hasSize(1);var path=matches.getFirst();
                            var previous=SchemaContracts.JSON.readTree(Files.readString(path));var currentRequest=SchemaContracts.JSON.valueToTree(request);
                            boolean exact=previous.equals(currentRequest);
                            if(!"true".equals(System.getenv("AIGW_STAGE4_RAW_CURRENT")))assertThat(previous).isEqualTo(currentRequest);
                            else {
                                // 새 도구/지시가 추가된 소스의 회귀는 원문 응답을 그대로 주입합니다. 동일 송신 재생으로 부르지 않습니다.
                                for(String key:List.of("caseId","callType","model","maxTokens","temperature"))assertThat(currentRequest.get(key)).isEqualTo(previous.get(key));
                                if(type==CallType.CLASSIFY) {
                                    var oldSchema=SchemaContracts.JSON.readTree(previous.path("schema").path("schema").asString());
                                    var newSchema=SchemaContracts.JSON.readTree(currentRequest.path("schema").path("schema").asString());
                                    var oldIntent=oldSchema.path("properties").path("needs").path("items").path("properties").path("intent");
                                    var newIntent=newSchema.path("properties").path("needs").path("items").path("properties").path("intent");
                                    var oldIds=new ArrayList<String>();oldIntent.path("enum").forEach(id->oldIds.add(id.asString()));
                                    var newIds=new ArrayList<String>();newIntent.path("enum").forEach(id->newIds.add(id.asString()));assertThat(newIds).containsAll(oldIds);
                                    ((tools.jackson.databind.node.ObjectNode)oldIntent).remove("enum");((tools.jackson.databind.node.ObjectNode)newIntent).remove("enum");assertThat(newSchema).isEqualTo(oldSchema);
                                }else assertThat(currentRequest.get("schema")).isEqualTo(previous.get("schema"));
                                var beforeData=SchemaContracts.JSON.readTree(previous.path("messages").get(1).path("content").asString());
                                var afterData=SchemaContracts.JSON.readTree(currentRequest.path("messages").get(1).path("content").asString());
                                if(type==CallType.CLASSIFY){((tools.jackson.databind.node.ObjectNode)beforeData).remove("intents");((tools.jackson.databind.node.ObjectNode)afterData).remove("intents");}
                                else if(!beforeData.path("coverage").equals(afterData.path("coverage"))) {
                                    // 공통 대상 수식어의 가짜 요구 삭제만 별도 대조하고 원천/질문 동일성은 유지합니다.
                                    var beforeCoverage=new ArrayList<JsonNode>();beforeData.path("coverage").forEach(beforeCoverage::add);
                                    var afterCoverage=new ArrayList<JsonNode>();afterData.path("coverage").forEach(afterCoverage::add);
                                    assertThat(beforeCoverage).containsAll(afterCoverage);
                                    for(var removed:beforeCoverage.stream().filter(v->!afterCoverage.contains(v)).toList()) {
                                        assertThat(removed.path("sources").isEmpty()).isTrue();
                                        assertThat(removed.path("missingItems").toString()).isEqualTo("[\"REQUEST_NOT_MAPPED\"]");
                                    }
                                    save(String.format("call-%03d-coverage-delta.json",n),Map.of("before",beforeCoverage,"after",afterCoverage));
                                    ((tools.jackson.databind.node.ObjectNode)beforeData).remove("coverage");((tools.jackson.databind.node.ObjectNode)afterData).remove("coverage");
                                }
                                assertThat(afterData).as("지시·의도 이외 질문/원천 facts/요구/문맥은 동일").isEqualTo(beforeData);
                            }
                            var responsePath=path.resolveSibling(path.getFileName().toString().replace("-request","-response"));
                            response=SchemaContracts.JSON.treeToValue(SchemaContracts.JSON.readTree(Files.readString(responsePath)).path("response"),Response.class);
                            assertThat(response.finishReason()).isEqualTo("stop");
                            assertThat(new TruncationDetector().check(previous.path("promptTokensLocal").asInt(),response.promptTokens())).isNotEqualTo(TruncationDetector.Result.TRUNCATED);
                            save(String.format("call-%03d-reuse.json",n),Map.of("requestPath",path.toString(),"requestSha256",AnswerSnapshot.sha(Files.readString(path)),"responsePath",responsePath.toString(),"responseSha256",AnswerSnapshot.sha(Files.readString(responsePath)),"exactRequestMatch",exact,"rawResponseReplayOnCurrentSource",!exact));
                        }
                        var record=Map.of("caseId",current,"call",n,"response",response,"wallMillis",(System.nanoTime()-start)/1000000);
                        responses.add(record);save(String.format("call-%03d-response.json",n),record);return response;
                    }catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
                    catch(RuntimeException failure){save(String.format("call-%03d-error.json",n),Map.of("caseId",current,"type",failure.getClass().getName(),"message",Objects.toString(failure.getMessage(),"")));throw failure;}
                }
            };
            var liveInference=new SpringAiOpenAiInferenceClient(recording,context.getBean(org.springframework.ai.openai.OpenAiEmbeddingModel.class),new PreCallBudgetAssert(counter,policy,tokenizer::countText),new TruncationDetector(),new GenerationSemaphore(1),context.getBean(InferenceEndpointConfig.class));
            // 지시가 달라진 원문 소비자 회귀에서는 과거 provider usage를 현재 요청의 실측값으로 해석하지 않습니다.
            // 원래 입력의 잘림 판정은 위에서 재확인하며 현재 입력 예산은 여기서 별도로 확인합니다. 운영 Client는 그대로입니다.
            InferenceClient inference=System.getenv("AIGW_STAGE4_REPLAY")!=null&&"true".equals(System.getenv("AIGW_STAGE4_RAW_CURRENT"))?new InferenceClient(){
                public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError("structured output required");}
                public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken cancellation,StructuredOutput output){
                    if(!replaying(type))return liveInference.chat(type,messages,max,cancellation,output);
                    int count=counter.count(messages);assertThat(policy.violations(type,count,max)).isEmpty();
                    var response=recording.send(type,messages,max,Duration.ofSeconds(30),output);
                    return new Completed(response.content(),response.finishReason(),response.promptTokens(),response.completionTokens(),Duration.ZERO,count);
                }
                public List<float[]> embed(List<String> inputs){return liveInference.embed(inputs);}
            }:liveInference;
            var expiry=new ExpiryCheckpoint();var sanitizer=new ContentSanitizer();
            var composer=new ComposerService(inference,new PromptReducer(counter,policy),policy,tokenizer::countText,expiry,LlmCallObserver.NONE,a->{},"일반 도움말",language);
            save("runtime.json",Map.of("model",settings.generationModel(),"baseUrl",settings.baseUrl(),"tokenizerSha256",settings.tokenCounting().sha256(),"policy",policy,"intents",intents,"root",root.toString()));
            var cases=SchemaContracts.JSON.readTree(Files.readString(Path.of(System.getenv("AIGW_STAGE4_CASES"))));
            var results=new ArrayList<Object>();
            for(var item:cases.get("cases")) {
                current=item.path("id").asString();String question=item.path("question").asString(),condition=item.path("condition").asString();
                String only=System.getenv("AIGW_STAGE4_ONLY");if(only!=null&&!List.of(only.split(",")).contains(current))continue;
                var permissionSet=new LinkedHashSet<>(Set.of("EQP_READ","MODEL_READ","KNOWLEDGE_READ","REVIEW"));
                if(System.getenv("AIGW_STAGE5_PRODUCERS")!=null)permissionSet.addAll(Set.of("AI_DOC_READ","LIVE_MAP_DEMO_RUN_READ"));
                String actor=System.getenv("AIGW_STAGE5_PRODUCERS")==null?"actor":"7";
                var scope=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef(actor),actor,permissionSet,"pdg",AT.minusSeconds(1),AT.plusSeconds(60),"job-"+current);
                var request=new JobRequestInput("m",1,question,Map.of());var cancellation=new CancellationToken();
                var classifier=new ClassificationService(inference,policy,tokenizer::countText,counter,expiry,LlmCallObserver.NONE,a->{},Files.readString(root.resolve("modules/apps/ai-gateway-app/src/main/resources/prompts/classify-v4.txt")),r->new ClassificationService.Context(registry.view(scope),List.of(),system.glossary(),0,List.of(),intents));
                var classification=classifier.classify(new ClassificationService.Request(scope,"conversation",scope.requestId(),cancellation,request));
                assertThat(classification).isNotInstanceOf(ClassificationService.Unavailable.class).isNotInstanceOf(ClassificationService.BudgetExceeded.class);
                var row=new LinkedHashMap<String,Object>();row.put("id",current);row.put("question",question);row.put("condition",condition);row.put("classification",classification);
                if(classification instanceof ClassificationService.Classified classified) {
                    var job=new JobContext(scope.requestId(),"conversation",scope,"fixture",cancellation,InferenceMode.ENABLED,classified.classification().jobClassification(),request);
                    if(classified.classification().taskType()==TaskType.UNSUPPORTED_REQUEST) {
                        var adapter=new WorkflowExecutionAdapter(registry,builder,mock(com.nori.ai.gateway.core.workflow.WorkflowExecutor.class),mock(WorkflowResourceResolverFactory.class),new TimeWindowResolver(),mock(MessageRepository.class),expiry,sanitizer,new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.empty());
                        var terminal=adapter.execute(job);row.put("terminal",terminal);row.put("payload",terminal.resultPayload());results.add(row);save("case-"+current+".json",row);save("results.json",results);continue;
                    }
                    var plan=builder.build(builder.definition(job),registry.view(scope),job);row.put("plan",plan);
                    var stages=new ArrayList<WorkflowOutcome.Stage>();
                    for(var step:plan.steps()) {
                        String tool=step.toolStep().capabilityId();var manifest=registry.find(scope,tool).orElseThrow();
                        var items=new ArrayList<Map<String,Object>>();ResultStatus status=ResultStatus.SUCCESS;var missing=new ArrayList<String>();
                        String producerName=switch(tool){case "tc.auth.myPermissions"->condition.equals("empty-permissions")?"empty-permissions":"own-permissions";case "tc.model.flows"->"model-flow";case "tc.demo.scenarios"->condition.equals("catalog-only")?"catalog-only":"demo-run";default->null;};
                        if(producerName!=null&&System.getenv("AIGW_STAGE5_PRODUCERS")!=null) {
                            var producer=SchemaContracts.JSON.readTree(Files.readString(Path.of(System.getenv("AIGW_STAGE5_PRODUCERS")).resolve(producerName+".json")));
                            status=ResultStatus.valueOf(producer.path("status").asString());
                            for(var fact:producer.path("items"))items.add(Map.of("ref",fact.path("ref").asString(),"text",fact.path("text").asString(),"values",fact.path("values")));
                            for(var field:producer.path("missingFields"))missing.add(field.asString());
                            row.put("tcProducer",Map.of("name",producerName,"sha256",AnswerSnapshot.sha(Files.readString(Path.of(System.getenv("AIGW_STAGE5_PRODUCERS")).resolve(producerName+".json")))));
                        }
                        else if(tool.equals("tc.eqp.readRegistration")) {
                            var saved=SchemaContracts.JSON.readTree(Files.readString(root.resolve("modules/ai-gateway-core/src/test/resources/fixtures/requirement-coverage/saved-registration.json")));
                            for(var fact:saved)items.add(Map.of("ref",fact.path("location").path("ref").asString(),"text",fact.path("body").asString(),"values",fact.path("values")));
                        }else if(tool.equals("tc.eqp.getOperationalSnapshot")||tool.equals("tc.eqp.getConnectionState")) {
                            if(condition.equals("provider-absent"))status=ResultStatus.UNSUPPORTED;
                            else if(condition.equals("denied"))status=ResultStatus.DENIED;
                            else if(condition.equals("failed"))status=ResultStatus.SOURCE_UNAVAILABLE;
                            else items.add(Map.of("ref","ETC_001","text","[연결 상태]\n설비(eqpId): ETC_001\n연결 상태(connectionState): OFFLINE","values",Map.of("eqpId","ETC_001","connectionState","OFFLINE")));
                        }
                        var result=ToolResults.result(manifest,scope,status,items,AT,missing,Set.of(),List.of(),null);
                        if(condition.equals("truncated")&&!tool.equals("tc.eqp.readRegistration")) {
                            var m=result.metadata();var node=SchemaContracts.JSON.valueToTree(result);((tools.jackson.databind.node.ObjectNode)node).set("metadata",SchemaContracts.JSON.valueToTree(new ToolResultMetadata(m.sourceRef(),m.sourceFreshnessPolicy(),true,List.of())));result=SchemaContracts.JSON.treeToValue(node,ToolResultEnvelope.class);
                        }
                        stages.add(new WorkflowOutcome.Stage(step.toolStep().stepId(),result,Set.of(ResultStatus.SUCCESS,ResultStatus.EMPTY,ResultStatus.PARTIAL,ResultStatus.STALE,ResultStatus.CONFLICT).contains(status),items.size()));
                    }
                    var outcome=new WorkflowOutcome(stages,List.of(),List.of(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty());
                    var inputs=new GroundingInputs(systems,registry,sanitizer);
                    Stage5DocumentFixture documents=System.getenv("AIGW_STAGE5_PRODUCERS")==null?null:new Stage5DocumentFixture(root,scope);
                    DocumentSearch search=documents==null?(s,q,t,p)->documentRound(condition):documents.search;
                    var budget=new WorkflowGrounding.TransmissionBudget(){public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h){return composer.fitsGrounded(j,u,h);}public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h,List<ComposerService.CoverageDigest> c){return composer.fitsGrounded(j,u,h,c);}};
                    var grounding=new WorkflowGrounding(search,language,SearchSettings.defaults(),new EvidenceSelection(tokenizer::countText,policy.evidenceTokens()),inputs,Clock.fixed(AT,ZoneOffset.UTC),expiry,budget);
                    var executor=mock(com.nori.ai.gateway.core.workflow.WorkflowExecutor.class);when(executor.run(any(),any(),any(),any())).thenReturn(outcome);
                    var adapter=new WorkflowExecutionAdapter(registry,builder,executor,mock(WorkflowResourceResolverFactory.class),new TimeWindowResolver(),mock(MessageRepository.class),expiry,sanitizer,new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
                    row.put("provider",outcome);var terminal=adapter.execute(job);row.put("terminal",terminal);row.put("payload",terminal.resultPayload());
                    terminal.commitData().ifPresent(commit->{row.put("snapshot",commit.snapshot());row.put("assistant",commit.assistantMessage());});
                    if(documents!=null)documents.close();
                }
                results.add(row);save("case-"+current+".json",row);save("results.json",results);
            }
            save("calls.json",responses);assertThat(results).isNotEmpty();
        }
    }
    private DocumentSearch.Round documentRound(String condition) {
        if(!condition.equals("document")&&!condition.equals("literal-document"))return new DocumentSearch.Round(List.of(),List.of(),List.of(),List.of());
        String body="모델 편집 방법: Check Out으로 EDIT 작업본을 만들고 변경 내용을 저장한 뒤 Check In으로 버전을 확정합니다."+(condition.equals("literal-document")?" 원문 표기 [6] [1]을 보존합니다.":"");
        var location=new DocumentLocation("nori-tc","00.rag/user/stage4-fixture.md","a".repeat(64),"모델 편집 방법",1,3);
        var child=new DocumentCorpus.Child(UUID.nameUUIDFromBytes(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)),1,location,"모델 편집 방법",body,List.of(),new float[]{1});
        var parent=new DocumentCorpus.Parent(UUID.nameUUIDFromBytes((body+"parent").getBytes(java.nio.charset.StandardCharsets.UTF_8)),location,"모델 편집 방법",body,AnswerSnapshot.sha(body),List.of(child));
        var hit=new DocumentSearch.Hit(parent,child,Set.of("KNOWLEDGE_READ"));return new DocumentSearch.Round(List.of(hit),List.of(hit),List.of(),List.of());
    }
}
