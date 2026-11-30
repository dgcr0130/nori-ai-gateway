package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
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
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.MessageRepository;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 분류 이후 실제 계획·수집·Composer·종결·스냅샷을 연결하며 조회와 모델 응답만 고정합니다. */
class RequirementCompletionClosureTest {
    @Test void koreanSourceLabelCompletesThroughComposerTerminalAndSnapshotWithTheSameBudgetMetadata() throws Exception {
        String question="CLN_001 설비 포트 알려줘",sentence="CLN_001 설비 포트(eqpPort): 6100",tool="fixture.registration";
        var now=Instant.parse("2026-11-26T00:00:00Z");var expiry=new ExpiryCheckpoint();var sanitizer=new ContentSanitizer();
        var scope=new VerifiedSystemScope(OwnerSystem.TC,"svc",new ActorRef("actor"),"actor",Set.of("READ"),"pdg",now.minusSeconds(1),now.plusSeconds(60),"job");
        var need=new Classification.Need("registration","CLN_001",question);
        var classification=new Classification(TaskType.LIVE_QUERY,List.of(),List.of(),Map.of(),question,question,Optional.empty(),List.of(need));
        var job=new JobContext("job","conversation",scope,"delegation",new CancellationToken(),InferenceMode.ENABLED,classification.jobClassification(),new JobRequestInput("m",1,question,Map.of()));
        var manifest=ConfiguredTool.create(OwnerSystem.TC,tool,"등록 정보 조회",ToolKind.BUSINESS,SchemaContracts.parse("{\"type\":\"object\",\"properties\":{\"eqp\":{\"type\":\"string\"}},\"required\":[\"eqp\"]}"),SchemaContracts.parse("{\"type\":\"object\"}"),List.of("READ"),10000);
        var registry=new CapabilityRegistry(List.of(manifest),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        var intent=new ClassificationIntent("registration","등록 정보",List.of(tool),true,ClassificationIntent.PeriodRequirement.NONE,TaskType.LIVE_QUERY,false,false,null);
        var builder=new WorkflowPlanBuilder(registry,List.of(intent));
        var values=SchemaContracts.JSON.createObjectNode().put("eqpPort",6100).putNull("unrelatedNullable").put("otherState","UNKNOWN");
        var rows=List.<Map<String,Object>>of(Map.of("ref","CLN_001","text","[등록 정보]\n조회 조건 > 설비(eqp): CLN_001\n설비 포트(eqpPort): 6100","values",values));
        var result=ToolResults.result(manifest,scope,ResultStatus.SUCCESS,rows,now,List.of("unrelatedNullable"),Set.of(),List.of(),null);
        var outcome=new WorkflowOutcome(List.of(new WorkflowOutcome.Stage("call-1",result,true,1)),List.of(),List.of(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty());
        var captured=new ArrayList<String>();var fits=new ArrayList<String>();
        InferenceClient inference=new InferenceClient() {
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError();}
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken token,StructuredOutput schema){
                captured.add(messages.getLast().content());String content=SchemaContracts.JSON.writeValueAsString(Map.of("sentences",List.of(Map.of("text",sentence,"factIds",List.of("e1")))));
                return new Completed(content,"stop",100,content.length(),Duration.ZERO,100);
            }
            public List<float[]> embed(List<String> text){throw new AssertionError("임베딩 조회 금지");}
        };
        try(var language=new MemoryDocumentKeywordIndex()) {
            var policy=TokenBudgetPolicy.current();var composer=new ComposerService(inference,new PromptReducer(messages->100,policy),policy,String::length,expiry,LlmCallObserver.NONE,a->{},"일반 도움말",language);
            var config=new GatewaySystemsProperties.SystemConfig("fixture","digest","jwks",null,null,List.of(),List.of(),List.of(),List.of(),List.of(),"REVIEW",Map.of());
            var inputs=new GroundingInputs(new GatewaySystemsProperties(Map.of("TC",config)),registry,sanitizer);
            var budget=new WorkflowGrounding.TransmissionBudget() {
                public boolean fits(JobContext j,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history){return composer.fitsGrounded(j,units,history);}
                public boolean fits(JobContext j,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history,List<ComposerService.CoverageDigest> coverage){
                    String data=GroundedFacts.data(j.requestInput().maskedQuestion(),units,history,coverage);boolean ok=composer.fitsGrounded(j,units,history,coverage);if(ok&&!coverage.isEmpty())fits.add(data);return ok;
                }
            };
            var grounding=new WorkflowGrounding((s,q,t,p)->{throw new AssertionError("문서 조회 금지");},language,SearchSettings.defaults(),new EvidenceSelection(String::length,policy.evidenceTokens()),inputs,Clock.fixed(now,ZoneOffset.UTC),expiry,budget);
            var executor=mock(com.nori.ai.gateway.core.workflow.WorkflowExecutor.class);when(executor.run(any(),any(),any(),any())).thenReturn(outcome);
            var adapter=new WorkflowExecutionAdapter(registry,builder,executor,mock(WorkflowResourceResolverFactory.class),new TimeWindowResolver(),mock(MessageRepository.class),expiry,sanitizer,new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
            var terminal=adapter.execute(job);var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());
            assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.SUCCESS);assertThat(terminal.jobStatus()).isEqualTo(JobStatus.SUCCEEDED);
            assertThat(payload.path("coverage").get(0).path("requirement").path("completion").asString()).isEqualTo("ANSWERED");
            assertThat(payload.path("answer").path("text").asString()).isEqualTo(sentence+"[1]");
            assertThat(captured).hasSize(1);assertThat(fits).contains(captured.getFirst());
            assertThat(captured.getFirst()).contains("unrelatedNullable","missingFields","coverage","call-1");
            var commit=terminal.commitData().orElseThrow();assertThat(commit.assistantMessage().orElseThrow().contentMasked()).isEqualTo(sentence+"[1]");
            assertThat(commit.snapshot().orElseThrow().evidence().get(0).path("number").asInt()).isOne();
            assertThat(commit.snapshot().orElseThrow().evidence().get(0).path("bodyMasked").asString()).contains("설비 포트(eqpPort): 6100");
        }
    }
}
