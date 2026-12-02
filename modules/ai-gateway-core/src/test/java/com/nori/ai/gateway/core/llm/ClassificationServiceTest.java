package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.ErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import static com.nori.ai.gateway.core.llm.LlmTestSupport.*;
import static com.nori.ai.gateway.core.llm.IntentTestFixtures.*;
import static org.assertj.core.api.Assertions.*;

class ClassificationServiceTest {
    @Test void requestSpanIsBoundToTheCurrentQuestionAndLegacyResponseStillReads() {
        for(String span:List.of("모델 생성","다른 질문의 문구")) {
            var wire=(ObjectNode)SchemaContracts.parse(IntentTestFixtures.wire("document",null));
            ((ObjectNode)wire.path("needs").get(0)).put("request",span);
            var result=service(new ScriptedClient(reply(wire.toString()))).classify(request("모델 생성/edit/배포"));
            if(span.equals("모델 생성"))assertThat(result).isInstanceOfSatisfying(ClassificationService.Classified.class,
                value->assertThat(value.classification().needs().getFirst().request()).isEqualTo(span));
            else assertThat(result).isInstanceOf(ClassificationService.Rejected.class);
        }
        assertThat(service(new ScriptedClient(reply(IntentTestFixtures.wire("document",null)))).classify(request("모델 사용법"))).isInstanceOf(ClassificationService.Classified.class);
    }
    @Test void aRequestWhoseTokensAreInTheQuestionIsStoredAsTheQuestionSpanItOwns() {
        var needs=new ArrayList<Map<String,Object>>();
        for(var value:List.of(List.of("registration","CLN_001 등록 정보"),List.of("status","CLN_001 상태"))){var need=need(value.get(0),"CLN_001");need.put("request",value.get(1));needs.add(need);}
        var result=service(new ScriptedClient(reply(SchemaContracts.JSON.writeValueAsString(Map.of("needs",needs))))).classify(request("CLN_001 등록 정보와 상태 알려줘"));
        assertThat(result).isInstanceOfSatisfying(ClassificationService.Classified.class,value->assertThat(value.classification().needs())
            .containsExactly(new Classification.Need("registration","CLN_001","CLN_001 등록 정보"),new Classification.Need("status","CLN_001","상태")));
    }
    static RegistryView view(){return registry().view(SCOPE);}
    static ObjectNode wire(){return (ObjectNode)SchemaContracts.parse(IntentTestFixtures.wire("document",null));}
    static ClassificationService.Request request(String question){return request(question,Map.of("context",Map.of("timezone","UTC","referenceTime",NOW.toString())));}
    static ClassificationService.Request request(String question,Map<String,Object> fields){return new ClassificationService.Request(SCOPE,"conversation","job-1",new CancellationToken(),new JobRequestInput("message",1,question,fields));}
    static ClassificationService service(ScriptedClient client){return service(client,context(view(),List.of(),2),m->100,a->{});}
    static ClassificationService service(ScriptedClient client,ClassificationService.Context context,PromptTokenCounting counter,LlmCallAudit audit){return new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,counter,new ExpiryCheckpoint(),LlmCallObserver.NONE,audit,"분류 지시",r->context);}

    @Test void needsAreDecodedOnceAndTaskTypeIsDerivedForEveryDeclaredIntent(){
        for(var intent:INTENTS){
            var client=new ScriptedClient(reply(IntentTestFixtures.wire(intent.id(),intent.subjectRequired()?"CLN_001":null)));
            var result=service(client).classify(request("CLN_001 오늘 조회",Map.of("context",Map.of("timezone","Asia/Seoul","referenceTime","2026-11-24T19:27:24+09:00"))));
            assertThat(result).as(intent.id()).isInstanceOf(ClassificationService.Classified.class);
            var classified=((ClassificationService.Classified)result).classification();
            assertThat(classified.taskType()).isEqualTo(intent.taskType());assertThat(classified.jobClassification()).containsEntry("taskType",intent.taskType().name());
            assertThat(client.sent).singleElement().satisfies(sent->assertThat(sent.maxTokens()).isEqualTo(2048));
        }
    }
    @Test void configuredIntentIdAndDescriptionAreUsedWithoutAHardcodedTcIntentList(){
        var local=intent("owner-local","소유 시스템의 등록 설명",List.of("tc.eqp.readRegistration"),true,"NONE",TaskType.LIVE_QUERY,false);
        var context=new ClassificationService.Context(view(),List.of(),Map.of(),0,List.of(),List.of(local));
        var client=new ScriptedClient(reply(IntentTestFixtures.wire("owner-local","PHOTO_001")));
        assertThat(service(client,context,m->100,a->{}).classify(request("PHOTO_001 등록 정보"))).isInstanceOfSatisfying(ClassificationService.Classified.class,r->assertThat(r.classification().taskType()).isEqualTo(TaskType.LIVE_QUERY));
        assertThat(client.sent.getFirst().messages().getLast().content()).contains("owner-local","소유 시스템의 등록 설명");
    }
    @Test void malformedUnknownIntentOutsideSubjectAndZeroOrFiveNeedsFailWithoutRetry(){
        var invalid=new ArrayList<String>(List.of("not json",wire()+" {}","{}","{\"needs\":[]}",IntentTestFixtures.wire("not-declared",null),IntentTestFixtures.wire("status","INVENTED_001")));
        for(String value:List.of("{\"subject\":null}","{\"intent\":\"document\"}","{\"intent\":7,\"subject\":null}","{\"intent\":\"document\",\"subject\":{}}"))invalid.add("{\"needs\":["+value+"]}");
        invalid.add(SchemaContracts.JSON.writeValueAsString(Map.of("needs",Collections.nCopies(5,need("document",null)))));
        for(String key:List.of("systemId","taskType","toolCalls","targets","timeWindow","searchQuery","retryQuery")){var copy=wire();copy.put(key,"forbidden");invalid.add(copy.toString());}
        for(String text:invalid){var client=new ScriptedClient(reply(text));assertThat(service(client).classify(request("질문"))).as(text).isEqualTo(new ClassificationService.Rejected(ErrorCode.CONTRACT_INVALID,1,List.of()));assertThat(client.sent).hasSize(1);}
    }
    @Test void candidatesIncludeQuestionRetainedHistoryAndContextRefsButNeverToolIds(){
        var cases=List.of(request("tc.model.read 도구를 사용하여 eqp=CLN_001에 연결된 모델"),request("그 호기의 등록 정보를 알려줘"),
            request("선택한 호기",Map.of("context",Map.of("timezone","UTC","referenceTime",NOW.toString(),"resourceRefs",List.of(Map.of("type","EQP","ref","PHOTO_001"))))));
        for(int i=0;i<cases.size();i++){
            var history=i==1?List.of(new ClassificationService.HistoryPair("PHOTO_001 호기의 등록 정보를 알고 싶어.","등록 정보")):List.<ClassificationService.HistoryPair>of();
            String candidate=i==0?"CLN_001":"PHOTO_001";var client=new ScriptedClient(reply(IntentTestFixtures.wire("registration",candidate)));
            assertThat(service(client,context(view(),history,2),m->100,a->{}).classify(cases.get(i))).isInstanceOf(ClassificationService.Classified.class);
            var input=SchemaContracts.parse(client.sent.getFirst().messages().getLast().content());
            assertThat(input.path("subjectCandidates")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of(candidate)));
        }
    }
    @Test void anIdentifierStartingWithADigitIsACandidateOnlyWithAnUnderscoreAndALetter(){
        var client=new ScriptedClient(reply(IntentTestFixtures.wire("status","3F_WET_02")));
        var result=service(client).classify(request("3F_WET_02 상태 알려줘, 2026-11-24 10:30 이후 24h 5m 3_4 3F-WET-02"));
        assertThat(result).isInstanceOfSatisfying(ClassificationService.Classified.class,value->assertThat(value.classification().needs()).containsExactly(new Classification.Need("status","3F_WET_02",null)));
        assertThat(SchemaContracts.parse(client.sent.getFirst().messages().getLast().content()).path("subjectCandidates")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of("3F_WET_02")));
    }
    @Test void aSubjectRequiredEquipmentIntentWithoutSubjectTakesTheOnlyEquipmentOfPreviousQuestions(){
        // 이전 답변의 라인 코드(L2)는 후보이지만 이전 대화가 가리킨 설비가 아닙니다.
        var history=List.of(new ClassificationService.HistoryPair("NIT-23 등록 정보 보여줘","NIT-23 설비의 등록 정보입니다. 라인 L2, SECS, PASSIVE 로 등록되어 있습니다."));
        var result=service(new ScriptedClient(reply(IntentTestFixtures.wire("status",null))),context(view(),history,2),m->100,a->{}).classify(request("거기 지금 상태 어때?"));
        assertThat(result).isInstanceOfSatisfying(ClassificationService.Classified.class,value->{
            assertThat(value.classification().needs()).containsExactly(new Classification.Need("status","NIT-23",null));
            assertThat(value.classification().targets()).containsExactly(new com.nori.ai.gateway.core.plan.ResourceRef("EQP","NIT-23"));});
    }
    @Test void theSubjectStaysMissingUnlessExactlyOneEquipmentWasNamedInPreviousQuestionsAndNoneNow(){
        var one=List.of(new ClassificationService.HistoryPair("NIT-23 등록 정보 보여줘","등록 정보"));
        var selected=Map.<String,Object>of("context",Map.of("timezone","UTC","referenceTime",NOW.toString(),"resourceRefs",List.of(Map.of("type","EQP","ref","PHOTO_001"))));
        var cases=List.of(
            Map.entry(List.of(new ClassificationService.HistoryPair("OLD_001 상태","답"),new ClassificationService.HistoryPair("NEW_001 상태","답")),request("거기 상태 어때?")),
            Map.entry(one,request("CLN_001 말고 거기 상태 어때?")),
            Map.entry(one,request("거기 상태 어때?",selected)),
            Map.entry(List.of(new ClassificationService.HistoryPair("그 설비 상태 알려줘","NIT-23 은 RUN 상태입니다.")),request("거기 상태 어때?")));
        for(int i=0;i<cases.size();i++)
            assertThat(service(new ScriptedClient(reply(IntentTestFixtures.wire("status",null))),context(view(),cases.get(i).getKey(),2),m->100,a->{}).classify(cases.get(i).getValue()))
                .as("case "+i).isEqualTo(new ClassificationService.Rejected(ErrorCode.PLAN_INVALID,1,List.of("eqp")));
    }
    @Test void onlyEquipmentSubjectsAreTakenFromPreviousQuestions(){
        var history=List.of(new ClassificationService.HistoryPair("NIT-23 등록 정보 보여줘","등록 정보"));
        var scenario=new ClassificationIntent("scenarioClarification","시나리오 종류 확인",List.of(),true,ClassificationIntent.PeriodRequirement.NONE,TaskType.LIVE_QUERY,false,false,ClassificationIntent.SubjectKind.SCENARIO_KIND);
        var intents=new ArrayList<>(INTENTS);intents.add(scenario);
        var context=new ClassificationService.Context(view(),history,Map.of(),2,List.of(),intents);
        assertThat(service(new ScriptedClient(reply(IntentTestFixtures.wire("scenarioClarification",null))),context,m->100,a->{}).classify(request("그 설비 시나리오는?")))
            .isEqualTo(new ClassificationService.Rejected(ErrorCode.PLAN_INVALID,1,List.of("scenarioKind")));
        assertThat(service(new ScriptedClient(reply(IntentTestFixtures.wire("document",null))),context,m->100,a->{}).classify(request("거기 화면 사용법")))
            .isInstanceOfSatisfying(ClassificationService.Classified.class,value->{
                assertThat(value.classification().needs()).containsExactly(new Classification.Need("document",null,null));assertThat(value.classification().targets()).isEmpty();});
    }
    @Test void retainedPhotoSubjectFlowsFromLlmSelectionIntoServerRegistrationPlan(){
        var registry=registry();var context=context(registry.view(SCOPE),List.of(new ClassificationService.HistoryPair("PHOTO_001 호기의 등록 정보를 알고 싶어.","등록 정보")),2);
        var request=request("그 호기의 등록 정보를 알려줘");var client=new ScriptedClient(reply(IntentTestFixtures.wire("registration","PHOTO_001")));
        var result=service(client,context,m->100,a->{}).classify(request);assertThat(result).isInstanceOf(ClassificationService.Classified.class);
        var job=new JobContext("job-1","conversation",SCOPE,"d".repeat(22),request.cancellation(),InferenceMode.ENABLED,((ClassificationService.Classified)result).classification().jobClassification(),request.input());
        var builder=new com.nori.ai.gateway.core.workflow.WorkflowPlanBuilder(registry,INTENTS);var plan=builder.build(builder.definition(job),registry.view(SCOPE),job);
        assertThat(plan.toolPlan().plan()).singleElement().satisfies(step->{assertThat(step.capabilityId()).isEqualTo("tc.eqp.readRegistration");assertThat(step.arguments()).isEqualTo(SchemaContracts.JSON.valueToTree(Map.of("eqp","PHOTO_001")));});assertThat(client.sent).hasSize(1);
    }
    @Test void exactLiteralSubjectsUseOnlyHistoryActuallySent(){
        var history=List.of(new ClassificationService.HistoryPair("OLD_001 질문","답"),new ClassificationService.HistoryPair("NEW_001 질문","답"));var client=new ScriptedClient(reply(IntentTestFixtures.wire("status","OLD_001")));
        assertThat(service(client,context(view(),history,1),m->100,a->{}).classify(request("질문"))).isEqualTo(new ClassificationService.Rejected(ErrorCode.CONTRACT_INVALID,1,List.of()));
        assertThat(client.sent.getFirst().messages().getLast().content()).doesNotContain("OLD_001").contains("NEW_001");
    }
    @Test void searchQueriesAreBuiltByServerAndAppendSelectedSubjectOnlyWhenAbsent(){
        var history=List.of(new ClassificationService.HistoryPair("PHOTO_001 등록 정보","답"));
        for(String question:List.of("그 호기의 DLQ 문서","PHOTO_001 DLQ 문서")){
            var client=new ScriptedClient(reply(IntentTestFixtures.wire("document","PHOTO_001")));
            var result=(ClassificationService.Classified)service(client,context(view(),history,2),m->100,a->{}).classify(request(question));
            String expected=question.contains("PHOTO_001")?question:question+" PHOTO_001";
            assertThat(result.classification().searchQuery()).isEqualTo(expected);assertThat(result.classification().retryQuery()).isEqualTo(expected+" Dead Letter Queue");
        }
    }
    @Test void tokenOverflowDropsOldestPairsThenStopsBeforeSendingIfBaseIsTooLarge(){
        var context=context(view(),List.of(new ClassificationService.HistoryPair("OLD_001","답"),new ClassificationService.HistoryPair("NEW_001","답")),2);var client=new ScriptedClient(reply(wire().toString()));
        assertThat(service(client,context,m->m.toString().contains("OLD_001")?6000:100,a->{}).classify(request("질문"))).isInstanceOf(ClassificationService.Classified.class);
        assertThat(client.sent.getFirst().messages().toString()).contains("NEW_001").doesNotContain("OLD_001");var absent=new ScriptedClient();
        assertThat(service(absent,context,m->6000,a->{}).classify(request("질문"))).isEqualTo(new ClassificationService.BudgetExceeded(0));assertThat(absent.sent).isEmpty();
    }
    @Test void transportBudgetAndMalformedRepliesLeaveExactlyOneTextFreeAudit(){for(var reply:List.of(reply("secret malformed"),new InferenceClient.CallFailed(InferenceClient.FailureReason.TRANSPORT,"java.io.IOException",java.time.Duration.ofMillis(7),120),InferenceClient.ChatOutcome.budgetExceeded(6000))){var records=new ArrayList<LlmCallAudit.Attempt>();var client=new ScriptedClient(reply);service(client,context(view(),List.of(),2),m->100,records::add).classify(request("질문"));assertThat(records).hasSize(1);assertThat(records.toString()).doesNotContain("secret malformed","질문");}}
    @Test void cancellationBeforeAssemblyMakesNoCall(){var client=new ScriptedClient();var request=request("질문");request.cancellation().signal(CancellationToken.Reason.CANCELLED);assertThatThrownBy(()->service(client).classify(request)).isInstanceOf(IllegalStateException.class);assertThat(client.sent).isEmpty();}
    @Test void anEmbeddingFailureWhilePickingExamplesFailsClassificationWithoutSendingIt(){
        var chats=new ArrayList<List<ChatMessage>>();var embedded=new ArrayList<List<String>>();var audits=new ArrayList<LlmCallAudit.Attempt>();
        var client=new InferenceClient(){
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){chats.add(messages);throw new AssertionError("선례를 고르지 못하면 분류 요청을 보내지 않습니다");}
            public List<float[]> embed(List<String> inputs){embedded.add(List.copyOf(inputs));throw new EmbeddingFailed(FailureReason.TRANSPORT,"java.io.IOException");}
        };
        var examples=List.of(new ClassificationExamples.Example("PHOTO_001 상태",List.of(new ClassificationExamples.Need("status","PHOTO_001"))));
        var context=new ClassificationService.Context(view(),List.of(),Map.of(),2,List.of(),INTENTS,examples);
        var service=new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,m->100,new ExpiryCheckpoint(),LlmCallObserver.NONE,audits::add,"분류 지시",r->context,new ClassificationExamples(32));
        assertThat(service.classify(request("CLN_001 상태"))).isEqualTo(new ClassificationService.Unavailable(0));
        assertThat(embedded).containsExactly(List.of("# 상태"));assertThat(chats).isEmpty();assertThat(audits).isEmpty();
    }
    @Test void examplesTakeOnlyTheBudgetLeftAfterHistoryAndNeverFailTheClassification(){
        var chats=new ArrayList<List<ChatMessage>>();
        var client=new InferenceClient(){
            public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){chats.add(messages);return reply(wire().toString());}
            public List<float[]> embed(List<String> inputs){return inputs.stream().map(input->new float[]{1,0}).toList();}
        };
        var examples=List.of(new ClassificationExamples.Example("PHOTO_001 선례 하나",List.of(new ClassificationExamples.Need("document",null))),
            new ClassificationExamples.Example("PHOTO_002 선례 둘",List.of(new ClassificationExamples.Need("document",null))));
        // 분류 입력 한도는 5120 토큰입니다. 기본 1000 에 이력·선례·긴 질문이 들어갈 때마다 토큰을 더합니다.
        PromptTokenCounting counter=m->{var text=m.toString();int tokens=1000;
            if(text.contains("OLD_001"))tokens+=1500;if(text.contains("NEW_001"))tokens+=1000;
            if(text.contains("선례 하나"))tokens+=1000;if(text.contains("선례 둘"))tokens+=1000;if(text.contains("긴 질문"))tokens+=3500;return tokens;};
        var history=List.of(new ClassificationService.HistoryPair("OLD_001","답"),new ClassificationService.HistoryPair("NEW_001","답"));
        // 이력 두 쌍(3500)에 선례는 하나(4500)까지만 들어가므로 이력을 빼지 않고 선례 하나만 붙입니다.
        var withHistory=new ClassificationService.Context(view(),history,Map.of(),2,List.of(),INTENTS,examples);
        assertThat(new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,counter,new ExpiryCheckpoint(),LlmCallObserver.NONE,a->{},"분류 지시",r->withHistory,new ClassificationExamples(32))
            .classify(request("질문"))).isInstanceOf(ClassificationService.Classified.class);
        assertThat(chats.getLast().toString()).contains("OLD_001","NEW_001","선례 하나").doesNotContain("선례 둘");
        // 질문만으로 4500 이면 선례를 하나도 붙이지 않고 분류합니다.
        var noHistory=new ClassificationService.Context(view(),List.of(),Map.of(),2,List.of(),INTENTS,examples);
        assertThat(new ClassificationService(client,TokenBudgetPolicy.current(),CODEPOINTS,counter,new ExpiryCheckpoint(),LlmCallObserver.NONE,a->{},"분류 지시",r->noHistory,new ClassificationExamples(32))
            .classify(request("긴 질문"))).isInstanceOf(ClassificationService.Classified.class);
        assertThat(chats.getLast().toString()).contains("긴 질문").doesNotContain("선례 하나","선례 둘","\"examples\"");
    }
}
