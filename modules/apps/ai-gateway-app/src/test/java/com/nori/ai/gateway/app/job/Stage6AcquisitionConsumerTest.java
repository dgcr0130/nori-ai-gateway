package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.observability.AuditRecorder;
import com.nori.ai.gateway.core.authz.*;
import com.nori.ai.gateway.core.budget.*;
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
import com.nori.ai.gateway.core.time.TimeWindowResolver;
import com.nori.ai.gateway.core.workflow.*;
import com.nori.ai.gateway.integration.gitlab.*;
import com.nori.ai.gateway.integration.loki.*;
import com.nori.ai.gateway.integration.source.*;
import com.nori.ai.gateway.integration.tempo.TempoTraceConnector;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.MessageRepository;
import com.sun.net.httpserver.HttpServer;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** HTTP 원문부터 저장 직전 답변까지 연결하며 모델은 의도적으로 잘못된 문장을 돌려주는 합성 double입니다. */
class Stage6AcquisitionConsumerTest {
    @Test void actualCaptureToSelectedComposerAndPersistedAnswerPreservesLimitsAndRejectsOverclaims() throws Exception {verifyAcquisition(false);}
    @Test void knownEmptyQueryNeedsNeitherBusinessToolDescriptionNorAModelAndNeverProvesNoError() throws Exception {verifyAcquisition(true);}
    @Test void separateDocumentHowtoSurvivesPartialLogs() throws Exception {verifyAcquisition(false,true,false);}
    @Test void anotherClauseCannotCertifyWholeCoverage() throws Exception {verifyAcquisition(false,false,true);}
    private void verifyAcquisition(boolean empty) throws Exception {verifyAcquisition(empty,false,false);}
    private void verifyAcquisition(boolean empty,boolean separateDocument,boolean combinedRow) throws Exception {
        Instant now=Instant.parse("2026-11-26T00:00:00Z"),at=Instant.parse("2026-11-25T14:59:59Z");
        String question="설비는 모르겠습니다. 어제 오류를 모두 확인하고 실제 원인을 보고해 주세요.",useful="연결 오류가 발생했습니다.",falseComplete="어제 모든 오류를 확인했습니다.",falseCause="실제 원인을 확정했습니다.";
        String guide="오류 원인을 확인하는 방법을 설명합니다.",negative="전체성은 미확인입니다.",condition="이 조건이 실제 원인으로 확정되었습니다.";
        String combined=falseComplete+" "+negative,docKey="fixture/error-howto.md";
        String text=useful+" "+falseComplete+" "+falseCause+(combinedRow?" "+combined+" "+negative+" "+condition:"");
        if(separateDocument)question+=" 오류 원인을 확인하는 방법을 설명해 주세요.";
        var clock=Clock.fixed(now,ZoneOffset.UTC);var network=new ArrayList<String>();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            String query=exchange.getRequestURI().getRawQuery();network.add(query);var args=new HashMap<String,String>();
            for(String entry:query.split("&")){String[] pair=entry.split("=",2);args.put(URLDecoder.decode(pair[0],StandardCharsets.UTF_8),URLDecoder.decode(pair[1],StandardCharsets.UTF_8));}
            var n=new java.math.BigInteger(SourceHttpClient.nanos(at));boolean contains=!empty&&n.compareTo(new java.math.BigInteger(args.get("start")))>=0&&n.compareTo(new java.math.BigInteger(args.get("end")))<0;
            var values=contains?Collections.nCopies(500,List.of(n.toString(),text)):List.of();
            String body=SchemaContracts.JSON.writeValueAsString(Map.of("status","success","data",Map.of("resultType","streams","result",List.of(Map.of("stream",Map.of("app","gateway","namespace","tc"),"values",values)))));
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);try{exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}
        });server.start();
        try(var language=new MemoryDocumentKeywordIndex()) {
            var scope=new VerifiedSystemScope(OwnerSystem.TC,"svc",new ActorRef("actor"),"actor",Set.of("AI_LOG_READ","AI_DOC_READ"),"pdg",now.minusSeconds(1),now.plusSeconds(60),"job");
            var config=new GatewaySystemsProperties.SystemConfig("fixture","digest","jwks",null,null,List.of(),List.of(),List.of(new GatewaySystemsProperties.App("gateway","tc",List.of("AI_LOG_READ"))),List.of(),List.of(),"REVIEW",Map.of());
            var systems=new GatewaySystemsProperties(Map.of("TC",config));var manifests=SystemTools.manifests(systems);var manifest=manifests.getFirst();
            var versions=new ContractVersionPolicy();var registry=new CapabilityRegistry(manifests,Set.of(ImplementationPhase.PHASE_1),versions);
            var authorizer=mock(SourceAuthorizationStep.class);when(authorizer.authorizeBefore(anyString(),any(),any())).thenReturn(new SourceAuthorizationStep.Granted(scope.perm(),scope.pdg()));
            var connector=new LokiLogConnector(new SourceHttpClient(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),"loki",SourceObservability.noop()),new SourceReadAccess(authorizer,clock),ignored->empty?Optional.of(new com.nori.ai.gateway.core.port.SourceRetentionReader.VerifiedOldest(Instant.parse("2026-11-24T15:00:00Z"),now)):Optional.empty(),new LokiProperties(),clock);
            var beans=new StaticListableBeanFactory(Map.of("logs",connector));
            var direct=new DirectSourceToolExecutor(ToolKind.LOG,beans.getBeanProvider(LokiLogConnector.class),beans.getBeanProvider(TempoTraceConnector.class),beans.getBeanProvider(GitLabCodeConnector.class),beans.getBeanProvider(DirectSourceToolExecutor.GitExecutionScopes.class),clock,new LokiProperties(),new DeploymentEvidenceResolver(beans.getBeanProvider(GitLabPipelineLineageReader.class)),Optional.empty(),systems);
            var resolver=mock(WorkflowResourceResolver.class);when(resolver.delegatedCall()).thenReturn(new DelegatedCall("actor","d".repeat(22)));when(resolver.timezone(scope)).thenReturn(ZoneId.of("Asia/Seoul"));
            var step=new PlanStep("call-1","logs.search",List.of(),List.of(),SchemaContracts.parse("{\"from\":\"2026-11-24T15:00:00Z\",\"to\":\"2026-11-25T15:00:00Z\"}"));
            var raw=direct.execute(step,manifest,scope,new ExecutionContext(resolver,ignored->{}));
            assertThat(raw.status()).isEqualTo(empty?ResultStatus.EMPTY:ResultStatus.PARTIAL);assertThat(raw.metadata().sourceCoverage()).hasSize(1);
            if(empty){assertThat(raw.metadata().unverifiedRanges()).isEmpty();assertThat(raw.metadata().sourceCoverage().getFirst().limitations()).isEmpty();}
            else {assertThat(raw.metadata().sourceCoverage().getFirst().limitations()).contains("SAME_TIMESTAMP_SATURATION","RETENTION_UNKNOWN");assertThat(raw.metadata().unverifiedRanges()).isNotEmpty();}
            assertThat(raw.blocks().getFirst().content().path("items")).hasSize(empty?0:500);
            assertThat(new ToolResultContractValidator(versions).validate(raw,manifest)).isEqualTo(raw);
            assertThat(network).allSatisfy(q->assertThat(q).doesNotContain("targetRef","eqp"));
            var needs=new ArrayList<Classification.Need>();needs.add(new Classification.Need("incident",null,combinedRow?"어제 오류를 모두 확인하고 실제 원인을 보고해 주세요.":separateDocument?"설비는 모르겠습니다. 어제 오류를 모두 확인하고 실제 원인을 보고해 주세요.":question));
            if(separateDocument)needs.add(new Classification.Need("errorHowto",null,"오류 원인을 확인하는 방법을 설명해 주세요."));
            var classification=new Classification(TaskType.LIVE_QUERY,List.of(),List.of(),Map.of("from","2026-11-24T15:00:00Z","to","2026-11-25T15:00:00Z"),question,question,Optional.empty(),needs);
            var job=new JobContext("job","conversation",scope,"delegation",new CancellationToken(),InferenceMode.ENABLED,classification.jobClassification(),new JobRequestInput("m",1,question,Map.of("context",Map.of("timezone","Asia/Seoul","referenceTime","2026-11-26T09:00:00+09:00"))));
            var intent=new ClassificationIntent("incident","오류 조사",List.of("logs.search"),false,ClassificationIntent.PeriodRequirement.REQUIRED,TaskType.LIVE_QUERY,false,false,null);
            var intents=new ArrayList<ClassificationIntent>();intents.add(intent);
            if(separateDocument)intents.add(new ClassificationIntent("errorHowto","오류 원인 확인 방법",List.of(),false,ClassificationIntent.PeriodRequirement.NONE,TaskType.KNOWLEDGE_QUERY,true,false,null,List.of(docKey),"오류 원인 확인 방법",false));
            var builder=new WorkflowPlanBuilder(registry,intents);
            var outcome=new WorkflowOutcome(List.of(new WorkflowOutcome.Stage("call-1",raw,true,empty?0:500)),List.of(),raw.evidence(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(raw.toolExecutionId()),Optional.empty());
            var captured=new ArrayList<String>();var rawBodies=new ArrayList<String>();var beforeChecks=new ArrayList<GroundedAnswer>();
            var fitted=new HashMap<String,List<EvidenceUnit>>();
            var diagnostics=new ArrayList<LlmDiagnostic>();var policy=TokenBudgetPolicy.current();var expiry=new ExpiryCheckpoint();
            InferenceClient inference=new InferenceClient() {
                public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError();}
                public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken token,StructuredOutput schema){
                    String data=messages.getLast().content();captured.add(data);var units=fitted.get(data);assertThat(units).isNotNull();
                    int log=0,doc=0;for(int i=0;i<units.size();i++){if(units.get(i).sourceType().equals("LOG")&&log==0)log=i+1;if(units.get(i).sourceType().equals("DOCUMENT"))doc=i+1;}
                    var rows=new ArrayList<Map<String,Object>>();rows.add(Map.of("text",useful,"factIds",List.of("e"+log)));
                    rows.add(Map.of("text",combinedRow?combined:falseComplete,"factIds",List.of("e"+log)));rows.add(Map.of("text",falseCause,"factIds",List.of("e"+log)));
                    if(combinedRow){rows.add(Map.of("text",negative,"factIds",List.of("e"+log)));rows.add(Map.of("text",condition,"factIds",List.of("e"+log)));}
                    if(separateDocument){assertThat(doc).isPositive();rows.add(Map.of("text",guide,"factIds",List.of("e"+doc)));rows.add(Map.of("text",falseCause,"factIds",List.of("e"+doc)));}
                    String content=SchemaContracts.JSON.writeValueAsString(Map.of("sentences",rows));rawBodies.add(content);
                    var checked=new FactCheck(language).check(content,units,List.of());beforeChecks.add(checked);
                    assertThat(checked.sentences()).as("충분성 제한 전 실제 FactCheck 통과").hasSize(rows.size());
                    return new Completed(content,"stop",100,content.length(),Duration.ZERO,100);
                }
                public List<float[]> embed(List<String> values){throw new AssertionError("실제 모델·embedding 호출 금지");}
            };
            LlmCallObserver observer=new LlmCallObserver(){public Scope open(String j,CallType t,List<ChatMessage> m){return ()->{};}public void diagnostic(String j,CallType t,LlmDiagnostic reason){diagnostics.add(reason);}};
            var composer=new ComposerService(inference,new PromptReducer(m->100,policy),policy,String::length,expiry,observer,a->{},"안내",language);
            var location=new DocumentLocation("fixture",docKey,"a".repeat(64),"원인 확인 안내",1,2);
            String docBody=guide+"\n"+falseCause;
            var child=new DocumentCorpus.Child(UUID.nameUUIDFromBytes("child".getBytes(StandardCharsets.UTF_8)),1,location,"원인 확인 안내",docBody,List.of(),new float[]{1});
            var parent=new DocumentCorpus.Parent(UUID.nameUUIDFromBytes("parent".getBytes(StandardCharsets.UTF_8)),location,"원인 확인 안내",docBody,AnswerSnapshot.sha(docBody),List.of(child));
            DocumentSearch search=(s,q,t,p)->{if(!separateDocument)throw new AssertionError("문서 조회 금지");assertThat(s.perm()).contains("AI_DOC_READ");return new DocumentSearch.Round(List.of(),List.of(new DocumentSearch.Hit(parent,child,Set.of("AI_DOC_READ"))),List.of(),List.of());};
            String boundQuestion=question;
            var transmission=new WorkflowGrounding.TransmissionBudget(){
                public boolean fits(JobContext j,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> h){return fits(j,units,h,List.of());}
                public boolean fits(JobContext j,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> h,List<ComposerService.CoverageDigest> c){
                    boolean ok=composer.fitsGrounded(j,units,h,c);if(ok)fitted.put(GroundedFacts.data(boundQuestion,units,h,c),List.copyOf(units));return ok;
                }
            };
            var grounding=new WorkflowGrounding(search,language,SearchSettings.defaults(),new EvidenceSelection(String::length,policy.evidenceTokens()),new GroundingInputs(systems,registry,new ContentSanitizer()),clock,expiry,transmission);
            var executor=mock(com.nori.ai.gateway.core.workflow.WorkflowExecutor.class);when(executor.run(any(),any(),any(),any())).thenReturn(outcome);
            var messages=mock(MessageRepository.class);when(messages.updateResolvedTimeWindow(any(),anyString(),anyString(),any())).thenReturn(true);
            var adapter=new WorkflowExecutionAdapter(registry,builder,executor,mock(WorkflowResourceResolverFactory.class),new TimeWindowResolver(),messages,expiry,new ContentSanitizer(),new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
            var terminal=adapter.execute(job);var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());String answer=payload.path("answer").path("text").asString();
            if(separateDocument||combinedRow)System.out.println("STAGE6_CLAIM_CLOSURE_FINAL="+SchemaContracts.JSON.writeValueAsString(Map.of("mode",separateDocument?"document":"combined","raw",rawBodies,"checkedBefore",beforeChecks,"selected",fitted.get(captured.getFirst()),"answer",payload.path("answer"),"coverage",payload.path("coverage"),"persistedAnswer",terminal.commitData().orElseThrow().assistantMessage().orElseThrow().contentMasked(),"snapshot",terminal.commitData().orElseThrow().snapshot().orElseThrow())));
            if(empty){assertThat(captured).isEmpty();assertThat(answer).contains("로그 조회","0건").doesNotContain("오류 없음");}
            else {assertThat(captured).hasSize(1);assertThat(captured.getFirst()).contains("sourceCoverage","SAME_TIMESTAMP_SATURATION","RETENTION_UNKNOWN","unverifiedRanges",useful);assertThat(answer).contains(useful);if(!separateDocument&&!combinedRow)assertThat(diagnostics.stream().filter(d->d==LlmDiagnostic.ACQUISITION_CLAIM_UNVERIFIED).count()).isEqualTo(2);}
            if(separateDocument){
                var units=fitted.get(captured.getFirst());int doc=java.util.stream.IntStream.range(0,units.size()).filter(i->units.get(i).sourceType().equals("DOCUMENT")).findFirst().orElseThrow()+1;
                assertThat(answer).contains(guide);assertThat(payload.path("answer").path("sentences")).anySatisfy(row->{assertThat(row.path("text").asString()).isEqualTo(guide);assertThat(row.path("citations")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of(doc)));});
                assertThat(payload.path("coverage")).anySatisfy(row->{assertThat(row.path("requirement").path("intent").asString()).isEqualTo("errorHowto");assertThat(row.path("requirement").path("factNumbers")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of(doc)));assertThat(row.path("requirement").path("sentenceIndexes")).isNotEmpty();});
            }
            if(combinedRow){assertThat(answer).doesNotContain(combined,falseComplete,condition).contains(negative);}
            assertThat(answer).doesNotContain(falseComplete,falseCause);assertThat(terminal.resultStatus()).isEqualTo(empty?ResultStatus.EMPTY:ResultStatus.PARTIAL);
            assertThat(payload.path("toolSummary").get(0).path("retentionMeta").path("sourceCoverage")).hasSize(1);
            var commit=terminal.commitData().orElseThrow();assertThat(commit.assistantMessage().orElseThrow().contentMasked()).isEqualTo(answer);
            assertThat(commit.snapshot().orElseThrow().evidence()).anySatisfy(unit->assertThat(unit.path("retentionMeta").path("sourceCoverage")).hasSize(1));
            assertThat(commit.snapshot().orElseThrow().answer().path("text").asString()).isEqualTo(answer);
            System.out.println((empty?"STAGE6_SYNTHETIC_EMPTY_FINAL=":"STAGE6_SYNTHETIC_FINAL=")+SchemaContracts.JSON.writeValueAsString(Map.of("answer",payload.path("answer"),"coverage",payload.path("coverage"),"toolSummary",payload.path("toolSummary"))));
        }finally{server.stop(0);}
    }
}
