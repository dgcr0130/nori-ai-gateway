package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.workflow.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 새 추론 없이 현재 권한 생산 원문과 실제 편집 문서를 같은 작성 소비자에 전달합니다. */
class Stage5MixedPermissionConsumerTest {
    private final Path root=Path.of(System.getProperty("aigw.rootDir","../../..")).toAbsolutePath().normalize();
    private static final String EDIT_KEY="00.rag/user/model-details-and-flow-editing.md";
    private static final String PERMISSION_KEY="00.rag/user/permission-code-reference.md";
    private static final String QUESTION="현재 내가 가진 권한과 모델 편집 방법을 알려줘";
    private static final String BAD="현재 본인은 MODEL_READ 권한을 보유합니다.";
    @Test void separateEditingRequirementKeepsItsCheckedOriginalSentence() throws Exception { compare(false); }
    @Test void generalPermissionDocumentCannotCreateAHeldPermission() throws Exception { compare(true); }

    private void compare(boolean poisoned) throws Exception {
        var scope=Stage5DocumentIntegrationTest.scope(Set.of("EQP_READ","AI_DOC_READ"));
        var needs=List.of(new Classification.Need("myPermissions",null,"현재 내가 가진 권한"),new Classification.Need("modelEditHowto",null,"모델 편집 방법"));
        var job=new JobContext(scope.requestId(),"conversation",scope,"fixture",new CancellationToken(),InferenceMode.ENABLED,
                Map.of("taskType","KNOWLEDGE_QUERY","targets",List.of(),"needs",needs),new JobRequestInput("m",1,QUESTION,Map.of()));
        var plan=new Stage5QueryContractTest().plan(QUESTION,SchemaContracts.JSON.writeValueAsString(Map.of("needs",needs)),scope.perm());
        var tree=SchemaContracts.JSON.valueToTree(new org.yaml.snakeyaml.Yaml().load(Files.readString(root.resolve("config/ai-gateway.yaml"))));
        var config=SchemaContracts.JSON.convertValue(tree.path("ai").path("gateway").path("systems").path("TC"),GatewaySystemsProperties.SystemConfig.class);
        var systems=new GatewaySystemsProperties(Map.of("TC",config));
        var registry=new CapabilityRegistry(SystemTools.manifests(systems),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        var producer=SchemaContracts.JSON.readTree(Files.readString(root.resolve("modules/ai-gateway-core/src/test/resources/fixtures/requirement-coverage/stage5-own-permissions.json")));
        var items=new ArrayList<Map<String,Object>>();
        for(var item:producer.path("items"))items.add(Map.of("ref",item.path("ref").asString(),"text",item.path("text").asString(),"values",item.path("values")));
        var step=plan.steps().getFirst().toolStep();
        var result=ToolResults.result(registry.find(scope,step.capabilityId()).orElseThrow(),scope,ResultStatus.PARTIAL,items,Instant.parse("2026-11-26T05:00:00Z"),List.of("sessionValidityAtObservation"),Set.of(),List.of(),null);
        var outcome=new WorkflowOutcome(List.of(new WorkflowOutcome.Stage(step.stepId(),result,true,items.size())),List.of(),List.of(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty());
        try(var documents=new Stage5DocumentFixture(root,scope)) {
            var hits=new ArrayList<DocumentSearch.Hit>();
            for(var doc:documents.bundle.documents()) {
                if(!Set.of(EDIT_KEY,PERMISSION_KEY).contains(doc.objectKey()))continue;
                var parent=doc.parents().stream().filter(p->doc.objectKey().equals(EDIT_KEY)?p.location().section().equals("Check Out으로 EDIT 작업본 열기"):p.bodyMasked().contains("MODEL_READ")).findFirst().orElseThrow();
                var child=parent.children().getFirst();
                hits.add(new DocumentSearch.Hit(parent,child,Set.of("AI_DOC_READ")));
            }
            DocumentSearch search=(s,q,t,settings)->new DocumentSearch.Round(List.of(),hits,List.of(),List.of());
            var grounding=new WorkflowGrounding(search,documents.index,SearchSettings.defaults(),new EvidenceSelection(text->1,3072),
                    new GroundingInputs(systems,registry,new ContentSanitizer()),Clock.systemUTC(),new ExpiryCheckpoint());
            var prepared=grounding.prepare(job,plan,outcome,new ToolCallBudget());
            var units=prepared.selected().units();
            int edit=0,permissions=0;
            for(int i=0;i<units.size();i++) {
                String key=units.get(i).location().path("objectKey").asString();
                if(key.equals(EDIT_KEY))edit=i+1;if(key.equals(PERMISSION_KEY))permissions=i+1;
            }
            assertThat(edit).isPositive();assertThat(permissions).isPositive();
            String sentence=units.get(edit-1).body().split("\n")[0];
            assertThat(sentence).startsWith("폐기되지 않은 branch의 상세 탭에서 「Check Out」을 누른다.");
            var raw=SchemaContracts.JSON.createObjectNode();var rows=raw.putArray("sentences");
            rows.addObject().put("text",sentence).putArray("factIds").add("e"+edit);
            if(poisoned)rows.addObject().put("text",BAD).putArray("factIds").add("e"+permissions);
            String content=raw.toString();
            var checked=new FactCheck(text->List.of()).check(content,units,List.of());
            assertThat(checked.sentences()).hasSize(poisoned?2:1);
            var client=new InferenceClient() {
                public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError();}
                public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken cancellation,StructuredOutput output){return new Completed(content,"stop",100,40,Duration.ZERO,100);}
                public List<float[]> embed(List<String> inputs){throw new AssertionError("새 임베딩 호출 없음");}
            };
            var policy=TokenBudgetPolicy.current();
            var composer=new ComposerService(client,new PromptReducer(messages->100,policy),policy,text->1,new ExpiryCheckpoint(),LlmCallObserver.NONE,a->{},"일반 도움말",text->List.of());
            var input=new ComposerService.Input(List.of(),List.of(),"",List.of(),QUESTION,EvidenceCoverageEvaluator.digests(prepared.outcome().coverage()),Optional.of(prepared.selected().json()),Optional.empty(),List.of());
            var composed=composer.compose(job,input);var answer=composed.answer().orElseThrow();
            var coverage=new EvidenceCoverageEvaluator().answered(prepared.outcome().coverage(),answer,units);
            String output=System.getenv("AIGW_STAGE5_OUTPUT");
            if(output!=null) {
                Files.createDirectories(Path.of(output));Files.writeString(Path.of(output,poisoned?"mixed-poisoned.json":"mixed-normal.json"),
                        SchemaContracts.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("question",QUESTION,"needs",needs,"plan",plan,"selected",prepared.selected(),"syntheticRaw",raw,"checkedBefore",checked,"answer",answer,"coverage",coverage))+"\n",StandardOpenOption.CREATE_NEW);
            }
            assertThat(answer.text()).contains(sentence).contains("본인 실효 권한: EQP_READ, MODEL_WRITE").doesNotContain(BAD);
            int number=edit;assertThat(answer.sentences()).anySatisfy(s->{assertThat(s.text()).isEqualTo(sentence);assertThat(s.citations()).containsExactly(number);});
            assertThat(coverage.stream().filter(c->c.requirement()!=null&&c.requirement().intent().equals("modelEditHowto"))).allSatisfy(c->{
                assertThat(c.requirement().sentenceIndexes()).isNotEmpty();assertThat(c.requirement().completion()).isEqualTo(EvidenceCoverage.Completion.UNVERIFIED);
            });
        }
    }
}
