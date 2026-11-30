package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.observability.AuditRecorder;
import com.nori.ai.gateway.core.authz.*;
import com.nori.ai.gateway.core.blocks.*;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.cache.ToolResultCache;
import com.nori.ai.gateway.core.dispatch.*;
import com.nori.ai.gateway.core.evidence.EvidenceAssembler;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.seam.*;
import com.nori.ai.gateway.core.time.TimeWindowResolver;
import com.nori.ai.gateway.core.workflow.*;
import com.nori.ai.gateway.integration.gitlab.*;
import com.nori.ai.gateway.integration.loki.*;
import com.nori.ai.gateway.integration.source.*;
import com.nori.ai.gateway.integration.tempo.TempoTraceConnector;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.MessageRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Stage7 원천 재사용; 사건 시각만 고정 어제 구간 안으로 옮깁니다. */
class Stage8IncidentFixture {
    final Path directory;
    Stage8IncidentFixture(Path directory){this.directory=directory;}
    static final Instant NOW=Instant.parse("2026-11-26T06:00:00Z"),EVENT=NOW.minusSeconds(60000);
    static final String A="1".repeat(32),B="2".repeat(32),UNRELATED="3".repeat(32);
    static final String CODE_A="class RequiredInput { void accept(String value) { if (value == null) throw new IllegalArgumentException(\"INPUT_REQUIRED\"); } }\n";
    static final String CODE_B="class EmptyWork { void accept(String work) { if (work.isEmpty()) throw new IllegalStateException(\"WORK_EMPTY\"); } }\n";
    final class Fixture implements AutoCloseable {
        final List<String> network=new ArrayList<>();final List<ToolDispatcher.InvocationRecord> invocations=new ArrayList<>();
        final HttpServer server;final Clock clock=Clock.fixed(NOW,ZoneOffset.UTC);final ExpiryCheckpoint expiry=new ExpiryCheckpoint();
        List<Map<String,Object>> override;boolean outageB,revokeCode,revoked,unknownLineage,multipleVersions,foreignNamespace,followupExtra;int padding;CancellationToken.Reason stopAfterInitial;
        final Set<String> permissions;
        final VerifiedSystemScope scope;
        final CancellationToken cancellation=new CancellationToken();final ToolCallBudget calls=new ToolCallBudget();
        final GatewaySystemsProperties systems;final CapabilityRegistry registry;final WorkflowPlanBuilder builder;
        final WorkflowExecutionPlan plan;final JobContext job;final WorkflowResourceResolver resolver;
        final com.nori.ai.gateway.core.workflow.WorkflowExecutor executor;
        final String repoA,repoB;
        TerminalSpec terminal(MemoryDocumentKeywordIndex language,String model) throws Exception {
            var policy=TokenBudgetPolicy.current();var captured=new ArrayList<String>();
            // 토큰 계수도 고정 double이며 실제 tokenizer 품질/모델 성능 검증이 아닙니다.
            AnswerTokenCounting count=text->Math.max(1,text.codePointCount(0,text.length())/8);
            InferenceClient inference=new InferenceClient(){public ChatOutcome chat(CallType t,List<ChatMessage> m,int max){throw new AssertionError();}public ChatOutcome chat(CallType t,List<ChatMessage> m,int max,CancellationToken c,StructuredOutput s){captured.add(m.getLast().content());if(model.equals("CALL_FAILED"))return new CallFailed(FailureReason.TRANSPORT,"FixtureFailure",Duration.ZERO,100);if(model.equals("BUDGET_EXCEEDED"))return new BudgetExceeded(100);String body=model;if(model.equals("DOCUMENT_ONLY")){String id="";for(var fact:SchemaContracts.parse(m.getLast().content()).path("facts"))if(fact.path("sourceType").asString().equals("DOCUMENT"))id=fact.path("id").asString();assertThat(id).isNotEmpty();body=SchemaContracts.JSON.writeValueAsString(Map.of("sentences",List.of(Map.of("text","오류 조치 절차를 설명합니다.","factIds",List.of(id)))));}return new Completed(body,"stop",100,100,Duration.ZERO,100);}public List<float[]> embed(List<String> t){throw new AssertionError("실제 모델 호출 금지");}};
            var composer=new ComposerService(inference,new PromptReducer(m->100,policy),policy,count,expiry,LlmCallObserver.NONE,a->{},"안내",language);
            var inputs=new GroundingInputs(systems,registry,new ContentSanitizer(),Map.of(repoA,"22",repoB,"23"));
            var transmission=new WorkflowGrounding.TransmissionBudget(){public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h){return composer.fitsGrounded(j,u,h);}public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h,List<ComposerService.CoverageDigest> c){return composer.fitsGrounded(j,u,h,c);}};
            DocumentSearch search=(s,q,t,p)->{if(!scope.perm().contains("AI_DOC_READ"))throw new AssertionError("문서 조회 불필요");var location=new DocumentLocation("fixture","procedure.md","a".repeat(64),"오류 조치 절차",1,1);String body="오류 조치 절차를 설명합니다.";var child=new DocumentCorpus.Child(UUID.randomUUID(),1,location,"오류 조치 절차",body,List.of(),new float[]{1});var parent=new DocumentCorpus.Parent(UUID.randomUUID(),location,"오류 조치 절차",body,AnswerSnapshot.sha(body),List.of(child));return new DocumentSearch.Round(List.of(),List.of(new DocumentSearch.Hit(parent,child,Set.of("AI_DOC_READ"))),List.of(),List.of());};
            var grounding=new WorkflowGrounding(search,language,SearchSettings.defaults(),new EvidenceSelection(count,policy.evidenceTokens()),inputs,clock,expiry,transmission);
            var factory=mock(WorkflowResourceResolverFactory.class);when(factory.forJob(any(),any())).thenReturn(resolver);var messages=mock(MessageRepository.class);when(messages.updateResolvedTimeWindow(any(),anyString(),anyString(),any())).thenReturn(true);
            var adapter=new WorkflowExecutionAdapter(registry,builder,executor,factory,new TimeWindowResolver(),messages,expiry,new ContentSanitizer(),new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
            return adapter.execute(job);
        }
        Fixture() throws Exception {this(false,false);}
        Fixture(boolean withDocument) throws Exception {this(withDocument,false);}
        Fixture(boolean withDocument,boolean staticControl) throws Exception {
            this(withDocument,staticControl,null,false);
        }
        Fixture(boolean withDocument,boolean staticControl,ClassificationIntent productionIntent,boolean verifiedLineage) throws Exception {
            repoA=verifiedLineage?"nori-repo-a":"repo-a";repoB=verifiedLineage?"nori-repo-b":"repo-b";
            permissions=withDocument?Set.of("AI_LOG_READ","AI_TRACE_READ","AI_CODE_READ","AI_DOC_READ"):Set.of("AI_LOG_READ","AI_TRACE_READ","AI_CODE_READ");
            scope=new VerifiedSystemScope(OwnerSystem.TC,"service",new ActorRef("actor"),"actor",permissions,"a".repeat(64),NOW.minusSeconds(1),NOW.plusSeconds(180),"job");
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{
                String uri=exchange.getRequestURI().toString();network.add(uri);String path=exchange.getRequestURI().getPath();var q=query(exchange.getRequestURI());Object body;
                if(path.equals("/api/traces/"+B)&&outageB){try{exchange.sendResponseHeaders(503,-1);}finally{exchange.close();}return;}
                if(path.equals("/api/traces/"+B)&&revokeCode)revoked=true;
                if(path.contains("query_range")) {
                    var streams=new ArrayList<Object>();for(var row:logs()) {
                        String ns=(String)row.get("namespace"),app=(String)row.get("app"),text=(String)row.get("text");String search=q.getOrDefault("query",""); if(q.containsKey("start")&&(new java.math.BigInteger(SourceHttpClient.nanos(EVENT)).compareTo(new java.math.BigInteger(q.get("start")))<0||new java.math.BigInteger(SourceHttpClient.nanos(EVENT)).compareTo(new java.math.BigInteger(q.get("end")))>0))continue;
                        if(!search.contains("app=\""+app+"\"")||!search.contains("namespace=\""+ns+"\""))continue;
                        if(search.contains("|=")&&!search.contains(text.contains(A)?A:B)&&!search.contains(text.contains(A)?"INPUT_REQUIRED":"WORK_EMPTY"))continue;
                        streams.add(Map.of("stream",Map.of("app",app,"namespace",ns),"values",List.of(List.of(SourceHttpClient.nanos(EVENT),text))));
                        if(followupExtra&&search.contains("|=")&&app.equals("svc-a"))streams.add(Map.of("stream",Map.of("app",app,"namespace",ns),"values",List.of(List.of(SourceHttpClient.nanos(EVENT.plusNanos(1)),"ERROR traceId="+A+" newly-observed"))));
                    }
                    body=Map.of("status","success","data",Map.of("resultType","streams","result",streams));
                } else if(path.equals("/api/search"))body=Map.of("traces",List.of(Map.of("traceID",UNRELATED)));
                else if(path.startsWith("/api/traces/")) {
                    String id=path.substring(path.lastIndexOf('/')+1),service=id.equals(B)?"svc-b":"svc-a",ns=id.equals(B)?"ns-b":"ns-a",version=id.equals(B)?"102":"101";
                    var batches=new ArrayList<Object>();batches.add(batch(id,service,foreignNamespace&&id.equals(A)?"foreign":ns,version));if(multipleVersions&&id.equals(A))batches.add(batch(id,service,ns,"103"));body=Map.of("batches",batches);
                } else if(path.contains("/pipelines/"))body=List.of(Map.of("id",1,"name","package","status",unknownLineage?"failed":"success"));
                else if(path.endsWith("/trace"))body="sibling "+(path.contains("/11/")?repoA+" @ "+"a".repeat(40):repoB+" @ "+"b".repeat(40))+"\n";
                else if(path.contains("/commits/"))body=Map.of("id",path.contains("/22/")?"a".repeat(40):"b".repeat(40));
                else if(path.contains("/repository/files/"))body=Map.of("file_path",path.contains("/22/")?"src/RequiredInput.java":"src/EmptyWork.java","encoding","base64","commit_id",path.contains("/22/")?"a".repeat(40):"b".repeat(40),"content",Base64.getEncoder().encodeToString((("// 통제용 줄 채움\n").repeat(padding)+(path.contains("/22/")?CODE_A:CODE_B)).getBytes(StandardCharsets.UTF_8)));
                else if(path.contains("/search"))body=path.contains("/22/")&&q.getOrDefault("search","").matches(".*(?:INPUT_REQUIRED|RequiredInput|IllegalArgumentException).*")?List.of(Map.of("path","src/RequiredInput.java","data",CODE_A,"startline",padding+1)):path.contains("/23/")&&q.getOrDefault("search","").matches(".*(?:WORK_EMPTY|EmptyWork|IllegalStateException).*")?List.of(Map.of("path","src/EmptyWork.java","data",CODE_B,"startline",padding+1)):List.of();
                else body=List.of();
                byte[] bytes=(body instanceof String text?text:SchemaContracts.JSON.writeValueAsString(body)).getBytes(StandardCharsets.UTF_8);
                try{exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}
            });server.start();
            var config=new GatewaySystemsProperties.SystemConfig("fixture","digest","jwks",null,null,List.of(),List.of(),List.of(new GatewaySystemsProperties.App("svc-a","ns-a",List.of("AI_LOG_READ")),new GatewaySystemsProperties.App("svc-b","ns-b",List.of("AI_LOG_READ"))),List.of(new GatewaySystemsProperties.Repository("22","main","src",List.of("AI_CODE_READ")),new GatewaySystemsProperties.Repository("23","main","src",List.of("AI_CODE_READ"))),List.of(new GatewaySystemsProperties.Trace("svc-a","ns-a",List.of("AI_TRACE_READ")),new GatewaySystemsProperties.Trace("svc-b","ns-b",List.of("AI_TRACE_READ"))),"REVIEW",Map.of());
            systems=new GatewaySystemsProperties(Map.of("TC",config));var versions=new ContractVersionPolicy();registry=new CapabilityRegistry(SystemTools.manifests(systems),Set.of(ImplementationPhase.PHASE_1),versions);
            var mappings=new HashMap<String,SourcePermissionMap.Entry>();for(var m:SystemTools.manifests(systems))mappings.put(m.sourceAllowlistRef(),new SourcePermissionMap.Entry(Set.copyOf(m.requiredPermission()),false));
            var authorization=new SourceAuthorizationStep(new SourcePermissionMap(mappings),(source,s)->revoked&&source.endsWith("git.searchCode"));var access=new SourceReadAccess(authorization,clock);
            URI base=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            var logs=new LokiLogConnector(new SourceHttpClient(base,"loki",SourceObservability.noop()),access,ignored->Optional.of(new com.nori.ai.gateway.core.port.SourceRetentionReader.VerifiedOldest(NOW.minusSeconds(86400),NOW)),new LokiProperties(),clock);
            var tempo=new TempoTraceConnector(new SourceHttpClient(base,"tempo",SourceObservability.noop()),access);
            var repos=List.of(new GitLabSourcePolicy.Repository(22,repoA,Set.of("main"),Set.of("src"),"fixture"),new GitLabSourcePolicy.Repository(23,repoB,Set.of("main"),Set.of("src"),"fixture"));
            var lineage=List.of(new GitLabSourcePolicy.LineageEntry("svc-a",11,"package",repoA,22,"SIBLING_CLONE_LOG","fixture"),new GitLabSourcePolicy.LineageEntry("svc-b",12,"package",repoB,23,"SIBLING_CLONE_LOG","fixture"));
            var policy=new GitLabSourcePolicy(repos,lineage);Path token=directory.resolve("fixture-read-token");Files.writeString(token,"fixture");var http=new SourceHttpClient(base,"gitlab",SourceObservability.noop());
            var git=new GitLabCodeConnector(http,access,policy,new GitLabReadTokenFile(token));var reader=new GitLabPipelineLineageReader(http,access,policy,new GitLabReadTokenFile(token));
            var beans=new StaticListableBeanFactory(Map.of("logs",logs,"tempo",tempo,"git",git,"lineage",reader,"scopes",new DirectSourceToolExecutor.GitExecutionScopes(repos,lineage)));
            var tools=new ArrayList<ToolExecutor>();for(var kind:List.of(ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT))tools.add(new DirectSourceToolExecutor(kind,beans.getBeanProvider(LokiLogConnector.class),beans.getBeanProvider(TempoTraceConnector.class),beans.getBeanProvider(GitLabCodeConnector.class),beans.getBeanProvider(DirectSourceToolExecutor.GitExecutionScopes.class),clock,new LokiProperties(),new DeploymentEvidenceResolver(beans.getBeanProvider(GitLabPipelineLineageReader.class)),Optional.empty(),systems));
            resolver=new WorkflowResourceResolver(){public Lookup lookup(ResourceRef ref,VerifiedSystemScope s){throw new AssertionError("설비 조회 불필요");}public SourceBinding source(CapabilityManifest m,VerifiedSystemScope s){return new SourceBinding(s.boundSystem(),m.sourceAllowlistRef(),true);}public ZoneId timezone(VerifiedSystemScope s){return ZoneOffset.UTC;}public DelegatedCall delegatedCall(){return new DelegatedCall("actor","d".repeat(22));}public void beforeRead(){if(stopAfterInitial!=null&&invocations.size()>=2){if(stopAfterInitial==CancellationToken.Reason.TIMEOUT){cancellation.deadline(NOW,clock);cancellation.remaining(Duration.ofSeconds(30));}else cancellation.signal(stopAfterInitial);}expiry.assertLive(cancellation);}public CancellationToken cancellation(){return cancellation;}};
            var validator=new PlanValidator(registry,new PlanInjectionSeam.NoOp(),clock,12,12);var dispatcher=new ToolDispatcher(registry,validator,new ToolResultContractValidator(versions),new DispatchInjectionSeam.NoOp(),tools,clock);
            var cache=mock(ToolResultCache.class);when(cache.find(any(),any(),any(),any(),any())).thenReturn(Optional.empty());
            var recorder=new com.nori.ai.gateway.core.workflow.WorkflowExecutor.ExecutionRecorder(){public void record(JobContext j,ToolDispatcher.InvocationRecord i){invocations.add(i);}public void blocked(JobContext j,String c,ResultStatus s,Optional<ExecutionContext.DispatchTrace> t){}};
            executor=new com.nori.ai.gateway.core.workflow.WorkflowExecutor(registry,validator,dispatcher,authorization,expiry,clock,cache,new BlockBuilder(new UiSchemaValidator()),recorder,new LogSummarizer(),new GeneralQueryHelpBuilder());
            String question="어제 오류를 모두 확인하고 코드 조건과 조치 방법을 보고해 주세요.";
            String incidentIntent=staticControl?"staticIncident":"incident";
            var needs=new ArrayList<Classification.Need>();needs.add(new Classification.Need(incidentIntent,null,question));if(withDocument){String guide="오류 조치 절차를 설명해 주세요.";needs.add(new Classification.Need("errorHowto",null,guide));question+=" "+guide;}
            var task=productionIntent==null?TaskType.LIVE_QUERY:productionIntent.taskType();
            var classified=new Classification(task,List.of(),List.of(),Map.of("from",NOW.minusSeconds(3600).toString(),"to",NOW.toString()),question,question,Optional.empty(),needs);
            job=new JobContext("job","conversation",scope,"d".repeat(22),cancellation,InferenceMode.ENABLED,classified.jobClassification(),new JobRequestInput("m",1,question,Map.of("context",Map.of("timezone","UTC","referenceTime",NOW.toString()))));
            var intents=new ArrayList<ClassificationIntent>();intents.add(productionIntent==null?new ClassificationIntent(incidentIntent,"오류 조사",List.of("logs.search","trace.search"),false,ClassificationIntent.PeriodRequirement.REQUIRED,task,false,false,null):productionIntent);if(withDocument)intents.add(new ClassificationIntent("errorHowto","오류 조치 절차",List.of(),false,ClassificationIntent.PeriodRequirement.NONE,TaskType.KNOWLEDGE_QUERY,true,false,null,List.of("procedure.md"),"오류 조치 절차",false));
            builder=new WorkflowPlanBuilder(registry,intents);
            var definition=builder.definition(job);plan=builder.build(definition,registry.view(scope),job,Map.of("from",NOW.minusSeconds(3600).toString(),"to",NOW.toString()));
        }
        List<Map<String,Object>> logs(){return override!=null?override:List.of(Map.of("app","svc-a","namespace","ns-a","occurredAt",EVENT.toString(),"text","ERROR code=INPUT_REQUIRED exception=IllegalArgumentException logger=com.fixture.RequiredInput traceId="+A+" eqpId=EQP_A at com.fixture.RequiredInput.accept(RequiredInput.java:1)"),Map.of("app","svc-b","namespace","ns-b","occurredAt",EVENT.toString(),"text","ERROR code=WORK_EMPTY exception=IllegalStateException logger=com.fixture.EmptyWork traceId="+B+" workId=WORK_B at com.fixture.EmptyWork.accept(EmptyWork.java:1)"));}
        @Override public void close(){server.stop(0);}
    }
    static Map<String,Object> attr(String k,String v){return Map.of("key",k,"value",Map.of("stringValue",v));}
    static Map<String,Object> batch(String id,String service,String ns,String version){return Map.of("resource",Map.of("attributes",List.of(attr("service.name",service),attr("k8s.namespace.name",ns),attr("service.version",version))),"scopeSpans",List.of(Map.of("spans",List.of(Map.of("spanId",id.substring(0,16),"name","accept","startTimeUnixNano",SourceHttpClient.nanos(EVENT),"endTimeUnixNano",SourceHttpClient.nanos(EVENT.plusSeconds(1)))))));}
    static Map<String,String> query(URI uri){var result=new HashMap<String,String>();if(uri.getRawQuery()!=null)for(String entry:uri.getRawQuery().split("&")){var p=entry.split("=",2);result.put(URLDecoder.decode(p[0],StandardCharsets.UTF_8),URLDecoder.decode(p[1],StandardCharsets.UTF_8));}return result;}
}
