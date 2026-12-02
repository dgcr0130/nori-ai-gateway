package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.ErrorCode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.nori.ai.gateway.core.llm.LlmTestSupport.*;
import static com.nori.ai.gateway.core.llm.IntentTestFixtures.*;
import static org.assertj.core.api.Assertions.*;

class ClassificationStructuredOutputTest {
    static String act(String intent){return INTENTS.stream().filter(i->i.id().equals(intent)).map(i->i.acts().getFirst()).findFirst().orElse("lookup");}
    static Map<String,Object> requestedNeed(String intent,String subject){return requestedNeed(intent,subject,act(intent));}
    static Map<String,Object> requestedNeed(String intent,String subject,String act){var need=new LinkedHashMap<String,Object>();need.put("request","CLN_001 조회");need.put("act",act);need.putAll(need(intent,subject));return need;}
    static String requestedWire(String intent,String subject){return SchemaContracts.JSON.writeValueAsString(Map.of("needs",List.of(requestedNeed(intent,subject))));}
    final List<StructuredOutput> constraints=new ArrayList<>();
    final List<LlmDiagnostic> diagnostics=new ArrayList<>();
    final LlmCallObserver observer=new LlmCallObserver(){public Scope open(String job,CallType type,List<ChatMessage> messages){return ()->{};}public void diagnostic(String job,CallType type,LlmDiagnostic reason){diagnostics.add(reason);}};
    ClassificationService.Result classify(String output,RegistryView view){
        var client=new InferenceClient(){
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError("제약 진입점이어야 합니다");}
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken token,StructuredOutput constraint){constraints.add(constraint);return reply(output);}
            public List<float[]> embed(List<String> text){throw new AssertionError();}
        };
        var service=new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,m->100,new ExpiryCheckpoint(),observer,a->{},"분류",r->context(view,List.of(),2));
        return service.classify(ClassificationServiceTest.request("CLN_001 조회"));
    }
    @Test void schemaHasOnlyNeedsAndClosedIntentSubjectEnumsWithOneThroughFourItems(){
        classify(wire("status","CLN_001"),registry().view(SCOPE));var output=constraints.getFirst();var root=SchemaContracts.parse(output.wire());
        assertThat(root.path("properties").propertyNames()).containsExactly("needs");assertThat(root.path("additionalProperties").asBoolean()).isFalse();
        assertThat(root.path("required")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of("needs")));
        var needs=root.path("properties").path("needs");assertThat(needs.path("minItems").asInt()).isOne();assertThat(needs.path("maxItems").asInt()).isEqualTo(4);
        // 대상 허용 집합이 같은 의도는 한 분기로 묶이며(여기서는 모두 설비 후보) 모델은 원문 구간 → 동작 → 의도 → 대상 순서로 생성합니다.
        var item=needs.path("items");assertThat(item.has("anyOf")).isFalse();
        assertThat(item.path("properties").propertyNames()).containsExactly("request","act","intent","subject");
        assertThat(item.path("required")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of("act","intent","request","subject")));
        assertThat(item.path("additionalProperties").asBoolean()).isFalse();
        assertThat(item.path("properties").path("act").path("enum")).isEqualTo(SchemaContracts.JSON.valueToTree(ClassificationIntent.ACTS));
        assertThat(item.path("properties").path("intent").path("enum")).isEqualTo(SchemaContracts.JSON.valueToTree(INTENTS.stream().map(ClassificationIntent::id).toList()));
        var subjects=new ArrayList<Object>(List.of("CLN_001"));subjects.add(null);
        assertThat(item.path("properties").path("subject").path("enum")).isEqualTo(SchemaContracts.JSON.valueToTree(subjects));
        assertThat(output.accepts(requestedWire("status","CLN_001"))).isTrue();assertThat(output.accepts(requestedWire("status",null))).isTrue();
        assertThat(output.accepts(wire("status","CLN_001"))).isFalse();
        assertThat(output.accepts(SchemaContracts.JSON.writeValueAsString(Map.of("needs",List.of(requestedNeed("status","CLN_001","explain")))))).as("동작은 의도 선택을 제한하지 않습니다").isTrue();
        assertThat(output.accepts(SchemaContracts.JSON.writeValueAsString(Map.of("needs",List.of(requestedNeed("status","CLN_001","delete")))))).as("정해진 동작 이름만").isFalse();
        assertThat(output.accepts(requestedWire("unsupported","CLN_001"))).as("서버 decode 가 받는 대상은 스키마도 받습니다").isTrue();
        assertThat(output.accepts(wire("unknown",null))).isFalse();assertThat(output.accepts(wire("status","OTHER_001"))).isFalse();
        for(int count:List.of(0,1,4,5))assertThat(output.accepts(SchemaContracts.JSON.writeValueAsString(Map.of("needs",Collections.nCopies(count,requestedNeed("status","CLN_001")))))).as("needs=%s",count).isEqualTo(count>=1&&count<=4);
        for(String field:List.of("taskType","toolCalls","targets","timeWindow","searchQuery","retryQuery")){var extra=ClassificationServiceTest.wire();extra.put(field,"forbidden");assertThat(output.accepts(extra.toString())).as(field).isFalse();}
    }
    @Test void actIsAnyDeclaredNameAndRequestIsComparedAndStoredWithoutSurroundingWhitespace(){
        var view=registry().view(SCOPE);
        String explained=SchemaContracts.JSON.writeValueAsString(Map.of("needs",List.of(Map.of("request","  CLN_001 조회 \n","act","explain","intent","status","subject","CLN_001"))));
        var classified=(ClassificationService.Classified)classify(explained,view);
        assertThat(classified.classification().needs()).containsExactly(new Classification.Need("status","CLN_001","CLN_001 조회"));
        for(var invalid:List.of(Map.of("request","  ","act","lookup","intent","status","subject","CLN_001"),Map.of("request","CLN_001 조회","act","delete","intent","status","subject","CLN_001"),
                Map.of("request","CLN_002 조회","act","lookup","intent","status","subject","CLN_001")))
            assertThat(classify(SchemaContracts.JSON.writeValueAsString(Map.of("needs",List.of(invalid))),view)).as(invalid.toString()).isEqualTo(new ClassificationService.Rejected(ErrorCode.CONTRACT_INVALID,1,List.of()));
    }
    @Test void intentsCarryActsAndOnlyExamplesOfVisibleIntentsAreSentNearestFirst(){
        var messages=new ArrayList<List<ChatMessage>>();var embedded=new ArrayList<String>();
        var client=new InferenceClient(){
            public ChatOutcome chat(CallType type,List<ChatMessage> sent,int max){throw new AssertionError("제약 진입점이어야 합니다");}
            public ChatOutcome chat(CallType type,List<ChatMessage> sent,int max,CancellationToken token,StructuredOutput constraint){messages.add(List.copyOf(sent));return reply(requestedWire("status","CLN_001"));}
            public List<float[]> embed(List<String> text){embedded.addAll(text);return text.stream().map(value->value.equals("# 조회")?new float[]{1,0}:new float[]{0,1}).toList();}
        };
        var need=new ClassificationExamples.Need("status","PHOTO_001");
        var examples=List.of(new ClassificationExamples.Example("PHOTO_001 조회",List.of(need)),
            new ClassificationExamples.Example("EqpBindingService 조회",List.of(new ClassificationExamples.Need("code","EqpBindingService"))),
            new ClassificationExamples.Example("모델 만드는 방법",List.of(new ClassificationExamples.Need("document",null))),
            new ClassificationExamples.Example("ETCH_009 조회",List.of(need)),new ClassificationExamples.Example("도움말",List.of(new ClassificationExamples.Need("help",null))),
            new ClassificationExamples.Example("DLQ 보여줘",List.of(new ClassificationExamples.Need("dlq",null))));
        var service=new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,m->100,new ExpiryCheckpoint(),observer,a->{},"분류",
            r->new ClassificationService.Context(registry().view(SCOPE),List.of(),Map.of(),2,List.of(),INTENTS,examples));
        assertThat(service.classify(ClassificationServiceTest.request("CLN_001 조회"))).isInstanceOf(ClassificationService.Classified.class);
        // 선례와 질문은 식별자를 가린 문장으로 임베딩하고, 가린 문장이 같은 선례는 한 번만 임베딩합니다. 질문은 마지막입니다.
        assertThat(embedded).last().isEqualTo("# 조회");assertThat(embedded.stream().filter("# 조회"::equals).count()).isEqualTo(2);
        assertThat(String.join(" ",embedded)).doesNotContain("PHOTO_001").doesNotContain("ETCH_009").doesNotContain("CLN_001").doesNotContain("EqpBindingService");
        var user=SchemaContracts.parse(messages.getFirst().getLast().content());
        assertThat(user.propertyNames()).last().isEqualTo("examples");
        assertThat(user.path("intents").get(0).propertyNames()).containsExactly("id","description","acts");
        for(var intent:user.path("intents"))assertThat(intent.path("acts")).isEqualTo(SchemaContracts.JSON.valueToTree(INTENTS.stream().filter(i->i.id().equals(intent.path("id").asString())).findFirst().orElseThrow().acts()));
        // 선언에 없는 code 의도의 선례는 보이지 않고, 식별자만 다른 같은 표현이 먼저 옵니다.
        var sent=user.path("examples");assertThat(sent.size()).isEqualTo(ClassificationService.EXAMPLES);
        assertThat(sent.get(0).path("question").asString()).isEqualTo("PHOTO_001 조회");assertThat(sent.get(1).path("question").asString()).isEqualTo("ETCH_009 조회");
        assertThat(sent.toString()).doesNotContain("EqpBindingService");
        // 선례 need 는 모델 출력과 같은 순서로 동작을 함께 보입니다. 생략된 동작은 의도의 유일한 동작입니다.
        // 대상은 그 선례 질문에 적힌 식별자일 때만 보이고, 다른 곳(이력·선택 설비)에서 정한 대상과 null 은 키를 뺍니다.
        assertThat(sent.get(0).path("needs")).isEqualTo(SchemaContracts.parse("[{\"act\":\"lookup\",\"intent\":\"status\",\"subject\":\"PHOTO_001\"}]"));
        assertThat(sent.get(1).path("needs")).isEqualTo(SchemaContracts.parse("[{\"act\":\"lookup\",\"intent\":\"status\"}]"));
        for(var example:sent)for(var value:example.path("needs"))assertThat(value.propertyNames()).containsExactlyElementsOf(
            value.has("subject")?List.of("act","intent","subject"):List.of("act","intent"));
        assertThat(sent.findValues("subject")).allSatisfy(subject->assertThat(subject.isString()).isTrue());
    }
    @Test void exampleActOfAMultiActIntentIsSentAsDeclaredAndAMissingOneFailsExplicitly(){
        var messages=new ArrayList<List<ChatMessage>>();
        var client=new InferenceClient(){
            public ChatOutcome chat(CallType type,List<ChatMessage> sent,int max){throw new AssertionError("제약 진입점이어야 합니다");}
            public ChatOutcome chat(CallType type,List<ChatMessage> sent,int max,CancellationToken token,StructuredOutput constraint){messages.add(List.copyOf(sent));return reply(requestedWire("status","CLN_001"));}
            public List<float[]> embed(List<String> text){return text.stream().map(value->new float[]{1}).toList();}
        };
        var declared=List.of(new ClassificationExamples.Example("날씨 어때",List.of(new ClassificationExamples.Need("unsupported",null,"outOfScope"))));
        var service=new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,m->100,new ExpiryCheckpoint(),observer,a->{},"분류",
            r->new ClassificationService.Context(registry().view(SCOPE),List.of(),Map.of(),2,List.of(),INTENTS,declared));
        service.classify(ClassificationServiceTest.request("CLN_001 조회"));
        var sent=SchemaContracts.parse(messages.getFirst().getLast().content()).path("examples");
        assertThat(sent.get(0).path("needs")).isEqualTo(SchemaContracts.parse("[{\"act\":\"outOfScope\",\"intent\":\"unsupported\"}]"));
        var missing=List.of(new ClassificationExamples.Example("날씨 어때",List.of(new ClassificationExamples.Need("unsupported",null))));
        var failing=new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,m->100,new ExpiryCheckpoint(),observer,a->{},"분류",
            r->new ClassificationService.Context(registry().view(SCOPE),List.of(),Map.of(),2,List.of(),INTENTS,missing));
        assertThatThrownBy(()->failing.classify(ClassificationServiceTest.request("CLN_001 조회"))).isInstanceOf(IllegalStateException.class);
    }
    @Test void visibilityUsesAnyAuthorizedToolAndToollessIntentsAreAlwaysVisible(){
        var all=registry().view(SCOPE);var trace=all.capabilities().stream().filter(t->t.toolId().equals("trace.search")).toList();
        for(var view:List.of(new RegistryView(SCOPE.boundSystem(),List.of()),new RegistryView(SCOPE.boundSystem(),trace))){
            classify(wire("document",null),view);var output=constraints.getLast();
            for(String intent:List.of("document","help","unsupported"))assertThat(output.accepts(requestedWire(intent,null))).isTrue();
            assertThat(output.accepts(requestedWire("incident",null))).isEqualTo(!view.capabilities().isEmpty());
            for(String intent:List.of("registration","status","model","dlq","communication"))assertThat(output.accepts(wire(intent,null))).isFalse();
            assertThat(classify(wire("status","CLN_001"),view)).isEqualTo(new ClassificationService.Rejected(ErrorCode.CONTRACT_INVALID,1,List.of()));
        }
    }
    @Test void schemaCannotReplaceSemanticValidationAndJsonAnswerShapeDiagnosticsStayDistinct(){
        var empty=new RegistryView(SCOPE.boundSystem(),List.of());
        for(String text:List.of("not-json secret-sentinel","{}","<think>secret-sentinel</think>"))assertThat(classify(text,empty)).isInstanceOf(ClassificationService.Rejected.class);
        assertThat(diagnostics).contains(LlmDiagnostic.CLASSIFY_JSON,LlmDiagnostic.CLASSIFY_SHAPE,LlmDiagnostic.CLASSIFY_ANSWER_CHECK);assertThat(diagnostics.toString()).doesNotContain("secret-sentinel","질문");
    }
    @Test void oversizedConstraintIsNotSentAndLeavesTextFreeAudit(){
        var client=new ScriptedClient();var records=new ArrayList<LlmCallAudit.Attempt>();
        var service=new ClassificationService(client,TokenBudgetPolicy.current(),text->6000,m->100,new ExpiryCheckpoint(),observer,records::add,"분류",r->context(new RegistryView(SCOPE.boundSystem(),List.of()),List.of(),0));
        assertThat(service.classify(ClassificationServiceTest.request("질문"))).isEqualTo(new ClassificationService.BudgetExceeded(0));assertThat(client.sent).isEmpty();
        assertThat(records).singleElement().satisfies(row->{assertThat(row.sent()).isFalse();assertThat(row.inputTokens()).isEqualTo(100);});assertThat(diagnostics).contains(LlmDiagnostic.OUTPUT_CONSTRAINT_BUDGET);assertThat(records.toString()).doesNotContain("질문","schema");
    }
}
