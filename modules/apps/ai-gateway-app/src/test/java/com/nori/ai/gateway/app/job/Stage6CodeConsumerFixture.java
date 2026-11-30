package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.observability.AuditRecorder;
import com.nori.ai.gateway.core.budget.*;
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
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.MessageRepository;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 실제 Direct Git HTTP 시험이 확보한 ToolResult를 사용하며 작성 모델만 합성 double입니다. */
final class Stage6CodeConsumerFixture {
    static void verifyPersisted(ToolResultEnvelope raw,GatewaySystemsProperties systems,VerifiedSystemScope scope) throws Exception {
        String question="hello 사용 위치";var sanitizer=new ContentSanitizer();var expiry=new ExpiryCheckpoint();
        var registry=new CapabilityRegistry(SystemTools.manifests(systems),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        var job=new JobContext("job","conversation",scope,"delegation",new CancellationToken(),InferenceMode.ENABLED,Map.of("taskType","LIVE_QUERY","targets",List.of()),new JobRequestInput("m",1,question,Map.of()));
        var declaration=new WorkflowDefinition.Step("read","git.searchCode",null,List.of(),false,List.of());
        var step=new PlanStep("read","git.searchCode",List.of(),List.of(),SchemaContracts.JSON.createObjectNode().put("q","hello"));
        var definition=new WorkflowDefinition(OwnerSystem.TC,TaskType.LIVE_QUERY,List.of(declaration),WorkflowDefinition.AnswerSource.TOOL_RESULTS,null);
        var plan=new WorkflowExecutionPlan(definition,new PlanEnvelope("job","conversation",question,List.of(),TaskType.LIVE_QUERY,List.of(step)),List.of(new WorkflowExecutionPlan.ExecutionStep(declaration,step)));
        var builder=mock(WorkflowPlanBuilder.class);when(builder.definition(any())).thenReturn(definition);when(builder.build(any(),any(),any(),any())).thenReturn(plan);
        var outcome=new WorkflowOutcome(List.of(new WorkflowOutcome.Stage("read",raw,true,1)),List.of(),raw.evidence(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(raw.toolExecutionId()),Optional.empty());
        var captured=new ArrayList<String>();var policy=TokenBudgetPolicy.current();
        InferenceClient inference=new InferenceClient() {
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError();}
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken token,StructuredOutput schema){
                captured.add(messages.getLast().content());String content="{\"sentences\":[{\"text\":\"hello\",\"factIds\":[\"e1\"]}]}";
                return new Completed(content,"stop",100,content.length(),Duration.ZERO,100);
            }
            public List<float[]> embed(List<String> values){throw new AssertionError();}
        };
        try(var language=new MemoryDocumentKeywordIndex()) {
            var composer=new ComposerService(inference,new PromptReducer(m->100,policy),policy,String::length,expiry,LlmCallObserver.NONE,a->{},"안내",language);
            var inputs=new GroundingInputs(systems,registry,sanitizer,Map.of("nori-tc-gateway","22"));
            var grounding=new WorkflowGrounding((s,q,t,p)->{throw new AssertionError();},language,SearchSettings.defaults(),new EvidenceSelection(String::length,policy.evidenceTokens()),inputs,Clock.systemUTC(),expiry,(j,u,h)->composer.fitsGrounded(j,u,h));
            var executor=mock(com.nori.ai.gateway.core.workflow.WorkflowExecutor.class);when(executor.run(any(),any(),any(),any())).thenReturn(outcome);
            var adapter=new WorkflowExecutionAdapter(registry,builder,executor,mock(WorkflowResourceResolverFactory.class),new TimeWindowResolver(),mock(MessageRepository.class),expiry,sanitizer,new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
            var terminal=adapter.execute(job);var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());
            assertThat(captured).hasSize(1);assertThat(captured.getFirst()).contains("resolvedCommit","startLine","endLine","remainingContext","CURRENT_APPROVED_REF","CALLERS_CONFIG_RUNTIME_UNVERIFIED");
            String answer=payload.path("answer").path("text").asString();assertThat(answer).contains("hello");
            assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.SUCCESS);
            var commit=terminal.commitData().orElseThrow();assertThat(commit.assistantMessage().orElseThrow().contentMasked()).isEqualTo(answer);
            assertThat(commit.snapshot().orElseThrow().answer().path("text").asString()).isEqualTo(answer);
            assertThat(commit.snapshot().orElseThrow().evidence().get(0).path("bodyMasked").asString()).contains("resolvedCommit","remainingContext","hello");
            var codeBody=SchemaContracts.parse(commit.snapshot().orElseThrow().evidence().get(0).path("bodyMasked").asString());
            assertThat(codeBody.path("startLine").asInt()).isEqualTo(3);assertThat(codeBody.path("endLine").asInt()).isEqualTo(3);
            assertThat(codeBody.path("codeRefKind").asString()).isEqualTo("CURRENT_APPROVED_REF");assertThat(codeBody.path("deployedSourceCommit").asString()).isEqualTo("UNKNOWN");
            assertThat(codeBody.path("missingEvidence").valueStream().map(value->value.asString()).toList()).contains("deployed source commit","effectiveConfig","all callers","runtime cause");
            System.out.println("STAGE6_SYNTHETIC_CODE_FINAL="+SchemaContracts.JSON.writeValueAsString(Map.of("answer",payload.path("answer"),"evidence",commit.snapshot().orElseThrow().evidence(),"composerData",SchemaContracts.parse(captured.getFirst()))));
        }
    }
}
