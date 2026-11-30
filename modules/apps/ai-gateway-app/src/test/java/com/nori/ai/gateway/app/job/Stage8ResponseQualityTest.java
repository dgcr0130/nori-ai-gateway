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

import com.nori.ai.gateway.core.authz.*;
import com.nori.ai.gateway.core.blocks.*;
import com.nori.ai.gateway.core.cache.ToolResultCache;
import com.nori.ai.gateway.core.dispatch.*;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.seam.*;
import org.junit.jupiter.api.io.TempDir;

/** 제품은 읽기 전용입니다. 실제 추론·계획·인가·dispatch·grounding·작성·저장용 객체를 통제 원천으로 평가합니다. */
@EnabledIfEnvironmentVariable(named="AIGW_STAGE4_LIVE_OUT",matches=".+")
class Stage8ResponseQualityTest {
    static final Instant AT=Instant.parse("2026-11-26T06:00:00Z");
    final Path root=Path.of(System.getProperty("aigw.rootDir","../../..")).toAbsolutePath().normalize();
    final Path out=Path.of(System.getenv("AIGW_STAGE4_LIVE_OUT"));
    @TempDir Path directory;
    String current;int calls;
    final List<Object> responses=new ArrayList<>();
    void save(String name,Object value){try{Files.createDirectories(out);Files.writeString(out.resolve(name),SchemaContracts.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value)+"\n");}catch(Exception e){throw new AssertionError(e);}}
    @Test void currentModelQualityMatrix() throws Exception {
        if(Files.exists(out))try(var files=Files.list(out)){assertThat(files.findAny()).as("기존 모델 증거 덮어쓰기 금지").isEmpty();}
        save("temporary-directory.json",Map.of("path",directory.toString(),"owner","JUnit @TempDir Stage8ResponseQualityTest"));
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

            ChatTransport recording=new ChatTransport(){
                public Response send(CallType type,List<ChatMessage> messages,int max){throw new AssertionError("구조화 출력 필요");}
                public Response send(CallType type,List<ChatMessage> messages,int max,Duration timeout,StructuredOutput schema){
                    int n=++calls;long start=System.nanoTime();
                    save(String.format("call-%03d-request.json",n),Map.of("caseId",current,"callType",type,"model",settings.generationModel(),"maxTokens",max,"temperature",settings.temperature(),"messages",messages,"schema",schema,"promptTokensLocal",counter.count(messages)));
                    try{Response response;boolean reused=false;
                        String exactReplay=System.getenv("AIGW_STAGE8_EXACT_REPLAY");
                        String reuse=System.getenv("AIGW_STAGE8_REUSE_CLASSIFY");
                        String reusable=Objects.toString(System.getenv("AIGW_STAGE8_REUSE_CASES"),"Q03,Q04,Q01");
                        if(exactReplay!=null){
                            var entry=SchemaContracts.JSON.readTree(Files.readString(Path.of(exactReplay))).path(current+":"+type.name());
                            Path source=Path.of(entry.path("requestPath").asString());var previous=SchemaContracts.JSON.readTree(Files.readString(source));
                            assertThat(AnswerSnapshot.sha(Files.readString(source))).isEqualTo(entry.path("requestSha256").asString());
                            assertThat(AnswerSnapshot.sha(Files.readString(Path.of(entry.path("responsePath").asString())))).isEqualTo(entry.path("responseSha256").asString());
                            var present=SchemaContracts.JSON.readTree(Files.readString(out.resolve(String.format("call-%03d-request.json",n))));
                            boolean equal=present.equals(previous);
                            save(String.format("call-%03d-replay-check.json",n),Map.of("requestPath",source.toString(),"requestSha256",AnswerSnapshot.sha(Files.readString(source)),"exactInputMatch",equal));
                            if(type==CallType.CLASSIFY)assertThat(equal).as("분류 전체 요청 일치").isTrue();
                            if(equal){var responsePath=Path.of(entry.path("responsePath").asString());response=SchemaContracts.JSON.treeToValue(SchemaContracts.JSON.readTree(Files.readString(responsePath)).path("response"),Response.class);reused=true;
                                save(String.format("call-%03d-reuse.json",n),Map.of("requestPath",source.toString(),"requestSha256",AnswerSnapshot.sha(Files.readString(source)),"responsePath",responsePath.toString(),"responseSha256",AnswerSnapshot.sha(Files.readString(responsePath)),"exactInputMatch",true));
                            }else response=delegate.send(type,messages,max,timeout,schema);
                        }else if(type==CallType.CLASSIFY&&reuse!=null&&List.of(reusable.split(",")).contains(current)){
                            Path source=null;try(var files=Files.list(Path.of(reuse))){for(var file:files.filter(p->p.getFileName().toString().matches("call-[0-9]+-request.json")).toList())if(SchemaContracts.JSON.readTree(Files.readString(file)).path("caseId").asString().equals(current)){source=file;break;}}
                            assertThat(source).isNotNull();var previous=SchemaContracts.JSON.readTree(Files.readString(source));var present=SchemaContracts.JSON.readTree(Files.readString(out.resolve(String.format("call-%03d-request.json",n))));assertThat(present).isEqualTo(previous);
                            var responsePath=source.resolveSibling(source.getFileName().toString().replace("-request","-response"));response=SchemaContracts.JSON.treeToValue(SchemaContracts.JSON.readTree(Files.readString(responsePath)).path("response"),Response.class);reused=true;
                            save(String.format("call-%03d-reuse.json",n),Map.of("requestPath",source.toString(),"requestSha256",AnswerSnapshot.sha(Files.readString(source)),"responsePath",responsePath.toString(),"responseSha256",AnswerSnapshot.sha(Files.readString(responsePath)),"exactInputMatch",true));
                        }else response=delegate.send(type,messages,max,timeout,schema);
                        var r=Map.of("caseId",current,"call",n,"response",response,"reused",reused,"wallMillis",(System.nanoTime()-start)/1000000);responses.add(r);save(String.format("call-%03d-response.json",n),r);return response;}
                    catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}
                    catch(RuntimeException e){save(String.format("call-%03d-error.json",n),Map.of("caseId",current,"type",e.getClass().getName(),"message",Objects.toString(e.getMessage(),"")));throw e;}
                }
            };
            var inference=new SpringAiOpenAiInferenceClient(recording,context.getBean(org.springframework.ai.openai.OpenAiEmbeddingModel.class),new PreCallBudgetAssert(counter,policy,tokenizer::countText),new TruncationDetector(),new GenerationSemaphore(1),context.getBean(InferenceEndpointConfig.class));
            Stage8EmbeddingCache actualEmbedding=null;
            if("true".equals(System.getenv("AIGW_STAGE8_REAL_EMBEDDING"))){
                assertThat(System.getenv("AIGW_STAGE4_ONLY")).isEqualTo("Q04,Q06,Q07");
                actualEmbedding=new Stage8EmbeddingCache(inference,out.resolve("embedding-cache"),Path.of(System.getenv("AIGW_STAGE8_INPUT_IDENTITY")));
                assertThat(settings.embeddingModel()).isEqualTo(actualEmbedding.model);
                actualEmbedding.embed(Stage8DocumentFixture.embeddingInputs(root));
            }
            var expiry=new ExpiryCheckpoint();var sanitizer=new ContentSanitizer();
            var diagnostics=new ArrayList<Object>();
            LlmCallAudit audit=a->{diagnostics.add(a);save("llm-audit.json",diagnostics);};
            var composer=new ComposerService(inference,new PromptReducer(counter,policy),policy,tokenizer::countText,expiry,LlmCallObserver.NONE,audit,"일반 도움말",language);
            save("runtime.json",Map.of("model",settings.generationModel(),"baseUrl",settings.baseUrl(),"tokenizerSha256",settings.tokenCounting().sha256(),"policy",policy,"intents",intents,"root",root.toString(),"clock",AT,"timezone","Asia/Seoul"));
            var cases=SchemaContracts.JSON.readTree(Files.readString(Path.of(System.getenv("AIGW_STAGE4_CASES"))));
            var results=new ArrayList<Object>();var byId=new HashMap<String,Map<String,Object>>();
            if(System.getenv("AIGW_STAGE8_HISTORY_SOURCE")!=null)for(String id:List.of("A03","A05"))byId.put(id,SchemaContracts.JSON.readValue(Files.readString(Path.of(System.getenv("AIGW_STAGE8_HISTORY_SOURCE")).resolve("case-"+id+".json")),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            for(var item:cases.path("cases")){
                current=item.path("id").asString();String only=System.getenv("AIGW_STAGE4_ONLY");if(only!=null&&!List.of(only.split(",")).contains(current))continue;
                String question=item.path("question").asString(),condition=item.path("condition").asString();
                var row=new LinkedHashMap<String,Object>();row.put("id",current);row.put("question",question);row.put("condition",condition);
                try{
                    var permissionSet=new LinkedHashSet<String>(Set.of("AI_DOC_READ","REVIEW"));SystemTools.manifests(systems).forEach(m->permissionSet.addAll(m.requiredPermission()));
                    var scope=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("7"),"7",permissionSet,"pdg",AT.minusSeconds(1),AT.plusSeconds(180),"job-"+current);
                    var request=new JobRequestInput("m-"+current,item.path("predecessor").isNull()||!item.has("predecessor")?1:2,question,Map.of("context",Map.of("timezone","Asia/Seoul","referenceTime",AT.toString())));
                    var cancellation=new CancellationToken();
                    var history=new ArrayList<ClassificationService.HistoryPair>();String predecessor=item.path("predecessor").asString("");
                    if(!predecessor.isEmpty()){
                        var previous=byId.get(predecessor);if(previous==null)throw new AssertionError("선행 대화가 없습니다: "+predecessor);
                        var previousNode=SchemaContracts.JSON.valueToTree(previous);history.add(new ClassificationService.HistoryPair(previousNode.path("question").asString(),previousNode.path("payload").path("answer").path("text").asString("")));
                    }
                    row.put("history",history);row.put("scope",scope);
                    ClassificationService.ContextSource historySource=predecessor.isEmpty()?r->new ClassificationService.Context(registry.view(scope),history,system.glossary(),history.size(),List.of(),intents):Stage8HistoryFixture.source(root,systems,registry,scope,predecessor,SchemaContracts.JSON.valueToTree(byId.get(predecessor)));
                    row.put("currentHistoryContext",historySource.load(new ClassificationService.Request(scope,"conversation",scope.requestId(),cancellation,request)));
                    var classifier=new ClassificationService(inference,policy,tokenizer::countText,counter,expiry,LlmCallObserver.NONE,audit,Files.readString(root.resolve("modules/apps/ai-gateway-app/src/main/resources/prompts/classify-v4.txt")),historySource);
                    var classification=classifier.classify(new ClassificationService.Request(scope,"conversation",scope.requestId(),cancellation,request));row.put("classification",classification);
                    TerminalSpec terminal=null;
                    if(classification instanceof ClassificationService.Classified classified){
                        var job=new JobContext(scope.requestId(),"conversation",scope,"fixture",cancellation,InferenceMode.ENABLED,classified.classification().jobClassification(),request);
                        boolean incident=classified.classification().needs().stream().anyMatch(n->n.intent().equals("incident"));
                        if(incident){
                            var owner=new Stage8IncidentFixture(directory);var intent=intents.stream().filter(i->i.id().equals("incident")).findFirst().orElseThrow();
                            try(var f=owner.new Fixture(false,false,intent,true)){
                                f.outageB=condition.equals("partial-incident");f.unknownLineage=condition.equals("unknown-lineage");
                                var incidentJob=new JobContext(f.job.jobId(),"conversation",f.scope,"d".repeat(22),f.cancellation,InferenceMode.ENABLED,classified.classification().jobClassification(),request);
                                var incidentBuilder=new WorkflowPlanBuilder(f.registry,intents);
                                var inputs=new GroundingInputs(f.systems,f.registry,sanitizer,Map.of(f.repoA,"22",f.repoB,"23"));
                                var grounding=grounding(composer,language,inputs,(sc,q,t,p)->new DocumentSearch.Round(List.of(),List.of(),List.of(),List.of()),tokenizer::countText,policy,expiry);
                                terminal=adapter(f.registry,incidentBuilder,f.executor,f.resolver,composer,grounding,expiry,row).execute(incidentJob);
                                row.put("httpQueries",f.network);row.put("dispatches",f.invocations);row.put("sourceFixture","Stage7 파생; 사건시각 어제 구간; 두 Java if/throw·HTTP 합성 원천");
                            }
                        }else try(var documents=actualEmbedding==null?new Stage8DocumentFixture(root,scope):Stage8DocumentFixture.actual(root,scope,actualEmbedding)){
                            if(actualEmbedding!=null){actualEmbedding.phase="query:"+current;row.put("embeddingRegime",Map.of("model",actualEmbedding.model,"digest",actualEmbedding.digest,"dimension",actualEmbedding.dimension,"identitySha256",actualEmbedding.identitySha));if(current.equals("Q04"))save("document-bundle.json",documents.bundle);}
                            var mappings=new HashMap<String,SourcePermissionMap.Entry>();for(var m:SystemTools.manifests(systems))mappings.put(m.sourceAllowlistRef(),new SourcePermissionMap.Entry(Set.copyOf(m.requiredPermission()),false,m.authenticatedSelfRead()));
                            var auth=new SourceAuthorizationStep(new SourcePermissionMap(mappings),(src,sc)->condition.equals("revoked"));var clock=Clock.fixed(AT,ZoneOffset.UTC);
                            var resolver=new WorkflowResourceResolver(){
                                public Lookup lookup(ResourceRef ref,VerifiedSystemScope sc){return Set.of("ETC_001","CLN_001","PHOTO_001").contains(ref.ref())?new Found(new ResourceState(sc.boundSystem(),ref.type(),true)):new Absent();}
                                public SourceBinding source(CapabilityManifest m,VerifiedSystemScope sc){return new SourceBinding(sc.boundSystem(),m.sourceAllowlistRef(),true);}
                                public CurrentAuthorization authorize(CapabilityManifest m,PlanStep s,VerifiedSystemScope sc){return new CurrentAuthorization(sc.boundSystem(),m.sourceAllowlistRef(),sc.actorRef(),sc.pdg(),!condition.equals("revoked"),sc.perm(),Set.of(m.requiredActorScope()));}
                                public ZoneId timezone(VerifiedSystemScope sc){return ZoneId.of("Asia/Seoul");}
                                public DelegatedCall delegatedCall(){return new DelegatedCall("7","d".repeat(22));}
                                public void beforeRead(){expiry.assertLive(cancellation);}public CancellationToken cancellation(){return cancellation;}
                            };
                            var tools=new ArrayList<ToolExecutor>();for(var kind:ToolKind.values())tools.add(new ToolExecutor(){public ToolKind toolKind(){return kind;}public ToolResultEnvelope execute(PlanStep step,CapabilityManifest m,VerifiedSystemScope sc,ExecutionContext c){return source(m,sc,condition,row);}});
                            var validator=new PlanValidator(registry,new PlanInjectionSeam.NoOp(),clock,12,12);
                            var resultVersions=new ContractVersionPolicy();new CapabilityRegistry(SystemTools.manifests(systems),Set.of(ImplementationPhase.PHASE_1),resultVersions);
                            var dispatcher=new ToolDispatcher(registry,validator,new ToolResultContractValidator(resultVersions),new DispatchInjectionSeam.NoOp(),tools,clock);
                            var cache=mock(ToolResultCache.class);when(cache.find(any(),any(),any(),any(),any())).thenReturn(Optional.empty());
                            var invocations=new ArrayList<ToolDispatcher.InvocationRecord>();
                            var recorder=new com.nori.ai.gateway.core.workflow.WorkflowExecutor.ExecutionRecorder(){public void record(JobContext j,ToolDispatcher.InvocationRecord i){invocations.add(i);}public void blocked(JobContext j,String c,ResultStatus s,Optional<ExecutionContext.DispatchTrace> t){}};
                            var executor=new com.nori.ai.gateway.core.workflow.WorkflowExecutor(registry,validator,dispatcher,auth,expiry,clock,cache,new BlockBuilder(new UiSchemaValidator()),recorder,new LogSummarizer(),new GeneralQueryHelpBuilder());
                            var searches=new ArrayList<Object>();
                            DocumentSearch search=new DocumentSearch(){
                                public Round search(VerifiedSystemScope sc,String q,List<String> t,SearchSettings p){return capture(documents.search.search(sc,q,t,p));}
                                public Round search(VerifiedSystemScope sc,String q,String question,List<String> t,SearchSettings p){return capture(documents.search.search(sc,q,question,t,p));}
                                public Round search(VerifiedSystemScope sc,String q,String question,List<String> t,SearchSettings p,Set<String> keys){return capture(documents.search.search(sc,q,question,t,p,keys));}
                                private Round capture(Round r){searches.add(r);row.put("documentSearchRounds",searches);return r;}
                            };
                            var grounding=grounding(composer,language,new GroundingInputs(systems,registry,sanitizer,Map.of(),(sc,initial)->initial,historySource),search,tokenizer::countText,policy,expiry);
                            terminal=adapter(registry,builder,executor,resolver,composer,grounding,expiry,row).execute(job);row.put("dispatches",invocations);
                        }
                    }else if(classification instanceof ClassificationService.Rejected rejected){
                        terminal=TerminalSpec.outcome(JobStatus.FAILED,ResultStatus.FAILED,rejected.code(),Map.of("clarification",new Clarification(rejected.code(),rejected.fields())));
                    }
                    if(terminal!=null){row.put("terminal",terminal);row.put("payload",terminal.resultPayload());terminal.commitData().ifPresent(commit->{row.put("snapshot",commit.snapshot());row.put("assistant",commit.assistantMessage());});}
                }catch(Exception|AssertionError failure){row.put("harnessOrProductException",Map.of("type",failure.getClass().getName(),"message",Objects.toString(failure.getMessage(),""),"stack",Arrays.stream(failure.getStackTrace()).limit(12).map(Object::toString).toList()));}
                results.add(row);byId.put(current,row);save("case-"+current+".json",row);save("results.json",results);
            }
            save("calls.json",responses);assertThat(results).isNotEmpty();
        }
    }
    WorkflowGrounding grounding(ComposerService composer,SearchLanguage language,GroundingInputs inputs,DocumentSearch search,AnswerTokenCounting count,TokenBudgetPolicy policy,ExpiryCheckpoint expiry){
        var budget=new WorkflowGrounding.TransmissionBudget(){public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h){return composer.fitsGrounded(j,u,h);}public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h,List<ComposerService.CoverageDigest> c){return composer.fitsGrounded(j,u,h,c);}};
        return new WorkflowGrounding(search,language,SearchSettings.defaults(),new EvidenceSelection(count,policy.evidenceTokens()),inputs,Clock.fixed(AT,ZoneOffset.UTC),expiry,budget);
    }
    WorkflowExecutionAdapter adapter(CapabilityRegistry registry,WorkflowPlanBuilder builder,com.nori.ai.gateway.core.workflow.WorkflowExecutor actual,WorkflowResourceResolver resolver,ComposerService composer,WorkflowGrounding grounding,ExpiryCheckpoint expiry,Map<String,Object> row){
        var factory=mock(WorkflowResourceResolverFactory.class);when(factory.forJob(any(),any())).thenReturn(resolver);
        var messages=mock(MessageRepository.class);when(messages.updateResolvedTimeWindow(any(),anyString(),anyString(),any())).thenReturn(true);
        var observed=mock(com.nori.ai.gateway.core.workflow.WorkflowExecutor.class);when(observed.run(any(),any(),any(),any())).thenAnswer(call->{row.put("plan",call.getArgument(1));var outcome=actual.run(call.getArgument(0),call.getArgument(1),call.getArgument(2),call.getArgument(3));row.put("provider",outcome);return outcome;});
        return new WorkflowExecutionAdapter(registry,builder,observed,factory,new TimeWindowResolver(),messages,expiry,new ContentSanitizer(),new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
    }
    ToolResultEnvelope source(CapabilityManifest manifest,VerifiedSystemScope scope,String condition,Map<String,Object> row){
        try{
            String tool=manifest.capabilityId();var items=new ArrayList<Map<String,Object>>();ResultStatus status=ResultStatus.SUCCESS;var missing=new ArrayList<String>();Instant observed=AT;
            // 위임 업무 도구의 세션 확인은 Backend 경계이므로 실제 Backend 거부 envelope를 주입한다.
            if(condition.equals("revoked")&&tool.equals("tc.auth.myPermissions"))return ToolResults.result(manifest,scope,ResultStatus.DENIED,List.of(),AT,List.of(),Set.of(),List.of(),null);
            String producer=switch(tool){case "tc.auth.myPermissions"->"own-permissions";case "tc.model.flows"->"model-flow";case "tc.demo.scenarios"->condition.equals("catalog-only")?"catalog-only":"demo-run";default->null;};
            if(producer!=null){var data=SchemaContracts.JSON.readTree(Files.readString(Path.of(System.getenv("AIGW_STAGE5_PRODUCERS")).resolve(producer+".json")));status=ResultStatus.valueOf(data.path("status").asString());for(var fact:data.path("items"))items.add(Map.of("ref",fact.path("ref").asString(),"text",fact.path("text").asString(),"values",fact.path("values")));for(var f:data.path("missingFields"))missing.add(f.asString());if(tool.equals("tc.auth.myPermissions"))observed=Instant.parse("2026-11-26T05:00:00Z");row.put("producer",producer);}
            else if(tool.equals("tc.eqp.readRegistration")){for(var fact:SchemaContracts.JSON.readTree(Files.readString(root.resolve("modules/ai-gateway-core/src/test/resources/fixtures/requirement-coverage/saved-registration.json"))))items.add(Map.of("ref",fact.path("location").path("ref").asString(),"text",fact.path("body").asString(),"values",fact.path("values")));observed=Instant.parse("2026-11-25T23:09:39.251169627Z");}
            else if(tool.equals("tc.eqp.getOperationalSnapshot")){var data=SchemaContracts.JSON.readTree(Files.readString(root.resolve("modules/apps/ai-gateway-app/src/test/resources/fixtures/business-grounding/snapshot.json")));for(var fact:data.path("items"))items.add(Map.of("ref",fact.path("ref").asString(),"text",fact.path("text").asString(),"values",fact.path("values")));status=ResultStatus.PARTIAL;missing.add("lotStatus");observed=Instant.parse("2026-11-24T01:37:32Z");}
            else if(tool.equals("tc.eqp.getConnectionState")){items.add(Map.of("ref","CLN_001","text","[설비 관측 연결 상태]\n설비 ID(eqpId): CLN_001\n제어 상태(controlState): OFFLINE\n설비 상태(eqpState): DOWN\n연결 상태(connectionState): OFFLINE\n연결 의도(desiredState): ENDED\n연결 관측 확인(observationStatus): 관측됨","values",Map.of("eqpId","CLN_001","runtimeState",Map.of("controlState","OFFLINE","eqpState","DOWN","connectionState","OFFLINE","desiredState","ENDED"),"observationStatus","관측됨")));observed=Instant.parse("2026-11-24T01:37:32Z");}
            else if(tool.equals("git.searchCode")){var data=SchemaContracts.JSON.readTree(Files.readString(root.resolve("modules/apps/ai-gateway-app/src/test/resources/fixtures/code-grounding/equipment-context-registry.json")));for(var fact:data.path("items"))items.add(SchemaContracts.JSON.convertValue(fact,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));}
            else{status=ResultStatus.UNSUPPORTED;missing.add("fixtureNotProvided");}
            var result=ToolResults.result(manifest,scope,status,items,observed,missing,Set.of(),List.of(),null);return result;
        }catch(Exception failure){throw new IllegalStateException("통제 원천 입력 실패",failure);}
    }
}
