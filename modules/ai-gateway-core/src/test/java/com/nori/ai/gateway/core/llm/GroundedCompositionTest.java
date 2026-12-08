package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import static com.nori.ai.gateway.core.llm.LlmTestSupport.*;
import static org.assertj.core.api.Assertions.*;

class GroundedCompositionTest {
    @Test void closureGroundedDocumentConditionSurvivesEvenWhenAnotherSourceHasCollectionGaps() {
        String text="오류가 없으면 다음 단계를 진행합니다.";
        var doc=new EvidenceUnit("DOCUMENT","p",SchemaContracts.JSON.createObjectNode(),"모델 배포 절차",text,List.of("READ"),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
        var units=List.of(doc,unit("CLN_001 OFFLINE","asset.snapshot","PARTIAL").withStepId("call-1"));
        var coverage=List.of(new ComposerService.CoverageDigest("r1: 모델 배포 절차","COLLECTED",List.of("documents-1"),List.of()),new ComposerService.CoverageDigest("r2: 오류 모두","COLLECTED",List.of("call-1"),List.of("UNVERIFIED_RANGES")));
        var result=service(rows(row(text,"e1")),CODEPOINTS).compose(job("모델 배포 절차와 오류 모두"),new ComposerService.Input(List.of(),List.of(),"",List.of(),"모델 배포 절차와 오류 모두",coverage,Optional.of(EvidenceSelection.json(units)),Optional.empty()));
        assertThat(result.answer().orElseThrow().sentences()).containsExactly(new GroundedAnswer.Sentence(text,List.of(1)));
        assertThat(result.answer().orElseThrow().text()).contains(text);
    }
    @Test void closureFitsAndComposeShareTheExactCoverageMetadataBoundaryAndAcceptOldSelectedJson() {
        var units=List.of(unit("CLN_001 OFFLINE","asset.snapshot","SUCCESS").withStepId("call-1"));var history=Optional.of(new ClassificationService.HistoryPair("앞선 질문","앞선 답변"));
        var policy=TokenBudgetPolicy.current();
        var base=List.of(new ComposerService.CoverageDigest("r1: 상태","COLLECTED",List.of("call-1"),List.of("")));
        int padding=policy.evidenceTokens()-GroundedFacts.data("CLN_001 상태",units,history,base).length();assertThat(padding).isPositive();
        var coverage=List.of(new ComposerService.CoverageDigest("r1: 상태","COLLECTED",List.of("call-1"),List.of("x".repeat(padding))));
        var service=service(rows(row("CLN_001 OFFLINE","e1")),CODEPOINTS);var job=job("CLN_001 상태");
        assertThat(service.fitsGrounded(job,units,history,coverage)).isTrue();
        var result=service.compose(job,new ComposerService.Input(List.of(),List.of(),"",List.of(),"CLN_001 상태",coverage,Optional.of(EvidenceSelection.json(units)),history));
        assertThat(result.calls()).isOne();assertThat(sent.getFirst().getLast().content()).isEqualTo(GroundedFacts.data("CLN_001 상태",units,history,coverage));
        var over=List.of(new ComposerService.CoverageDigest("r1: 상태","COLLECTED",List.of("call-1"),List.of("x".repeat(padding+1))));
        assertThat(service.fitsGrounded(job,units,history,over)).isFalse();
        assertThat(service.compose(job,new ComposerService.Input(List.of(),List.of(),"",List.of(),"CLN_001 상태",over,Optional.of(EvidenceSelection.json(units)),history)).outcome()).isEqualTo(ComposerOutcome.INPUT_BUDGET_EXCEEDED);
        assertThat(sent).hasSize(1);
        String old="{\"evidence\":[{\"id\":\"e1\",\"number\":1,\"sourceType\":\"SYSTEM\",\"parentKey\":null,\"location\":{\"ref\":\"CLN_001\",\"toolId\":\"asset.snapshot\"},\"header\":\"\",\"body\":\"CLN_001 OFFLINE\",\"permissions\":[\"READ\"],\"status\":\"SUCCESS\",\"observedAt\":null,\"missingFields\":[],\"retentionMeta\":{},\"warnings\":[],\"childLocations\":[],\"values\":null}]}";
        old=com.nori.ai.gateway.core.evidence.EvidenceJson.write(SchemaContracts.JSON.readTree(old));
        var legacy=service(rows(row("CLN_001 OFFLINE","e1")),CODEPOINTS).compose(job,new ComposerService.Input(List.of(),List.of(),"",List.of(),"CLN_001 상태",List.of(),Optional.of(old),Optional.empty()));
        assertThat(legacy.calls()).isOne();assertThat(legacy.answer().orElseThrow().sentences()).hasSize(1);
    }
    @Test void selectedCoverageAndRetentionReachModelAndEveryModelSentenceIsKeptAsWritten() {
        var unit=unit("CLN_001 OFFLINE 전체 오류 없음","asset.snapshot","PARTIAL").withStepId("call-1");
        var coverage=List.of(new ComposerService.CoverageDigest("r1: CLN_001 상태","COLLECTED",List.of("call-1"),List.of("UNVERIFIED_RANGES")));
        var input=new ComposerService.Input(List.of(),List.of(),"",List.of(),"CLN_001 상태",coverage,Optional.of(EvidenceSelection.json(List.of(unit))),Optional.empty());
        var result=service(rows(row("CLN_001 OFFLINE","e1"),row("전체 오류 없음","e1")),CODEPOINTS).compose(job("CLN_001 상태"),input);
        assertThat(result.answer().orElseThrow().text()).isEqualTo("CLN_001 OFFLINE[1] 전체 오류 없음[1]");
        assertThat(result.answer().orElseThrow().kind()).isEqualTo("ANSWER");
        var data=SchemaContracts.JSON.readTree(sent.getFirst().getLast().content());
        assertThat(data.path("coverage").get(0).path("missingItems").toString()).contains("UNVERIFIED_RANGES");
        assertThat(data.path("facts").get(0).propertyNames()).contains("warnings","retentionMeta","missingFields","stepId");
    }
    @Test void sentencesTheServerCannotMatchToFactsAreStillReturnedAsWritten() {
        var units=List.of(unit("CLN_001 OFFLINE","asset.snapshot","SUCCESS"),unit("CLN_001 DOWN","asset.snapshot","SUCCESS"));
        var result=compose(rows(row("CLN_001 999999","e1"),row("CLN_001 DOWN","e2")),units);
        assertThat(result.answer().orElseThrow().sentences()).containsExactly(new GroundedAnswer.Sentence("CLN_001 999999",List.of(1)),new GroundedAnswer.Sentence("CLN_001 DOWN",List.of(2)));
        assertThat(result.answer().orElseThrow().citations()).extracting(GroundedAnswer.Citation::number).containsExactly(1,2);
        assertThat(result.answer().orElseThrow().text()).isEqualTo("CLN_001 999999[1] CLN_001 DOWN[2]");
    }
    final List<StructuredOutput> constraints=new ArrayList<>();
    final List<List<ChatMessage>> sent=new ArrayList<>();
    final List<LlmDiagnostic> diagnostics=new ArrayList<>();
    final List<LlmCallAudit.Attempt> audits=new ArrayList<>();
    static final String TABLE="[설비 등록 정보]\n조회 조건 > 설비(eqp): CLN_001\n설비(eqpId): CLN_001\n통신 모드(commMode): PASSIVE\n포트(eqpPort): 6100\n생성 일시(createdAt): 2026-04-28T05:02:28.248019Z";
    JobContext job(String question){return new JobContext("job-1","conversation",SCOPE,"delegation",new CancellationToken(),InferenceMode.ENABLED,Map.of("taskType","LIVE_QUERY"),new JobRequestInput("m",1,question,Map.of()));}
    ComposerService service(String response,AnswerTokenCounting tokens) {
        var client=new InferenceClient(){
            public ChatOutcome chat(CallType t,List<ChatMessage> m,int max){throw new AssertionError("구조화 호출이 필요합니다");}
            public ChatOutcome chat(CallType t,List<ChatMessage> m,int max,CancellationToken c,StructuredOutput schema){sent.add(List.copyOf(m));constraints.add(schema);return reply(response);}
            public List<float[]> embed(List<String> text){throw new AssertionError();}
        };
        var policy=TokenBudgetPolicy.current();
        var observer=new LlmCallObserver(){public Scope open(String j,CallType t,List<ChatMessage> m){return ()->{};}public void diagnostic(String j,CallType t,LlmDiagnostic reason){diagnostics.add(reason);}};
        return new ComposerService(client,new PromptReducer(m->100,policy),policy,tokens,new ExpiryCheckpoint(),observer,audits::add,"일반 도움말");
    }
    static EvidenceUnit unit(String body,String tool,String status) {
        return new EvidenceUnit("SYSTEM",null,SchemaContracts.JSON.createObjectNode().put("toolId",tool).put("ref","CLN_001").put("observedAt","2026-11-24T01:37:32.987Z"),"",body,List.of("READ"),status,"2026-11-24T01:37:32.987Z",List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
    }
    static EvidenceUnit git(JsonNode location,String body) {
        return new EvidenceUnit("GIT",null,location,"",body,List.of("AI_CODE_READ"),"SUCCESS","2026-11-24T01:37:32Z",
            List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
    }
    static ComposerService.Input input(String question,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history) {
        return new ComposerService.Input(List.of(),List.of(),"",List.of(),question,List.of(),Optional.of(EvidenceSelection.json(units)),history);
    }
    ComposerService.Result compose(String response,List<EvidenceUnit> units){return service(response,CODEPOINTS).compose(job("CLN_001 정보를 알려 주세요."),input("CLN_001 정보를 알려 주세요.",units,Optional.empty()));}
    static String rows(Map<String,Object>... values){return SchemaContracts.JSON.writeValueAsString(Map.of("sentences",List.of(values)));}
    static Map<String,Object> row(String text,String... ids){return Map.of("text",text,"factIds",List.of(ids));}

    @Test void conversationalSentencesUseSpacesAndSortedUniqueCitationMarkers() {
        var units=List.of(unit("CLN_001 OFFLINE","asset.snapshot","SUCCESS"),unit("CLN_001 DOWN","asset.snapshot","SUCCESS"));
        var result=compose(rows(row("CLN_001의 상태는 OFFLINE이며 DOWN입니다.","e2","e1","e2"),row("연결 상태를 확인했습니다.","e1")),units);
        var answer=result.answer().orElseThrow();assertThat(result.calls()).isOne();assertThat(result.outcome()).isEqualTo(ComposerOutcome.COMPOSED);
        assertThat(answer.kind()).isEqualTo("ANSWER");
        assertThat(answer.text()).isEqualTo("CLN_001의 상태는 OFFLINE이며 DOWN입니다.[1][2] 연결 상태를 확인했습니다.[1]");
        assertThat(answer.sentences()).extracting(GroundedAnswer.Sentence::citations).containsExactly(List.of(1,2),List.of(1));
        assertThat(answer.citations()).extracting(GroundedAnswer.Citation::number).containsExactly(1,2);
        assertThat(answer.citations()).extracting(GroundedAnswer.Citation::evidenceId).containsExactly("e1","e2");
        assertThat(answer.citations().getFirst().location()).isEqualTo(units.getFirst().location());
    }
    @Test void citationTitlesComeFromEachSourcesOwnHeadingHeaderOrLocation() {
        var registration=unit(TABLE,"asset.registration","SUCCESS");
        var result=compose(rows(row("CLN_001의 포트는 6100입니다.","e1"),row("CLN_001 상태는 OFFLINE입니다.","e2")),List.of(registration,unit("CLN_001 OFFLINE","asset.snapshot","SUCCESS")));
        // 업무 시스템 본문은 첫 줄 [제목]을 이름으로 쓰고, 제목 줄이 없으면 첫 줄을 그대로 씁니다.
        assertThat(result.answer().orElseThrow().citations()).extracting(GroundedAnswer.Citation::title).containsExactly("설비 등록 정보","CLN_001 OFFLINE");
        var empty=SchemaContracts.JSON.createObjectNode();
        var document=new EvidenceUnit("DOCUMENT","parent",empty,"운영 안내 > 설비 등록","본문",List.of("READ"),"SUCCESS",null,List.of(),empty,List.of(),List.of());
        var git=new EvidenceUnit("GIT",null,SchemaContracts.JSON.createObjectNode().put("sourceRepo","nori-tc-gateway").put("path","gateway/A.java").put("ref","main"),"","{}",List.of("AI_CODE_READ"),"SUCCESS",null,List.of(),empty,List.of(),List.of());
        var log=new EvidenceUnit("LOG",null,SchemaContracts.JSON.createObjectNode().put("app","tc-gateway").put("namespace","tc").put("occurredAt","2026-11-24T01:37:32Z"),"","오류",List.of("AI_LOG_READ"),"SUCCESS",null,List.of(),empty,List.of(),List.of());
        var trace=new EvidenceUnit("TRACE",null,SchemaContracts.JSON.createObjectNode().put("service","tc-business").put("traceId","t"),"","{}",List.of("AI_TRACE_READ"),"SUCCESS",null,List.of(),empty,List.of(),List.of());
        assertThat(List.of(document,git,log,trace)).extracting(GroundedAnswerAssembly::title).containsExactly("운영 안내 > 설비 등록","gateway/A.java","tc-gateway","tc-business");
        assertThat(GroundedAnswerAssembly.title(unit("[조회 결과 요약]\n도구(toolId): asset.empty","asset.empty","SUCCESS"))).isEqualTo("조회 결과 요약");
    }
    @Test void actualWireUsesWholeFactsKstWithoutValuesAndOptionalMatchedHistory() {
        var units=List.of(unit(TABLE,"asset.registration","SUCCESS").withValues(SchemaContracts.parse("{\"privateValueOnly\":987654}")));
        var history=Optional.of(new ClassificationService.HistoryPair("앞선 질문","앞선 답변"));
        service(rows(),CODEPOINTS).compose(job("마스킹된 질문"),input("마스킹된 질문",units,history));
        var data=SchemaContracts.JSON.readTree(sent.getFirst().getLast().content());
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("question","facts","history");assertThat(data.path("question").asString()).isEqualTo("마스킹된 질문");
        assertThat(data.path("history")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of(history.orElseThrow())));
        var fact=data.path("facts").get(0);assertThat(fact.propertyNames()).containsExactlyInAnyOrder("id","sourceType","status","observedAt","missingFields","retentionMeta","warnings","text");
        assertThat(fact.path("id").asString()).isEqualTo("e1");assertThat(fact.path("sourceType").asString()).isEqualTo("SYSTEM");assertThat(fact.path("status").asString()).isEqualTo("SUCCESS");
        assertThat(fact.path("observedAt").asString()).isEqualTo("2026-11-24 10:37:32 (KST)");assertThat(fact.path("missingFields")).isEmpty();
        assertThat(fact.path("text").asString()).isEqualTo(TABLE.replace("2026-04-28T05:02:28.248019Z","2026-04-28 14:02:28 (KST)"));
        assertThat(data.toString()).doesNotContain("privateValueOnly","987654","[C1@L");
        sent.clear();compose(rows(),units);assertThat(SchemaContracts.JSON.readTree(sent.getFirst().getLast().content()).has("history")).isFalse();
    }
    @Test void documentFactsIncludeTheirHeaderAndMissingFields() {
        var doc=new EvidenceUnit("DOCUMENT","parent",SchemaContracts.JSON.createObjectNode(),"운영 안내","CLN_001 문서",List.of("READ"),"PARTIAL",null,List.of("section"),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
        compose(rows(),List.of(doc));var fact=SchemaContracts.JSON.readTree(sent.getFirst().getLast().content()).path("facts").get(0);
        assertThat(fact.path("header").asString()).isEqualTo("운영 안내");assertThat(fact.path("missingFields")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of("section")));
    }
    @Test void codeFactsCarryRepositoryAndFilePathSoSnippetOwnersAreKnown() {
        String path="gateway/adapter/tc-gateway-db-adapter/src/main/java/com/nori/tc/gateway/adapters/db/GatewayEquipmentService.java";
        String snippet=" * <p>- EquipmentContextProfileProvider: 설비 프로파일 조회</p>\n * \"설비\"\n";
        var location=SchemaContracts.JSON.createObjectNode().put("sourceRepo","nori-tc-gateway").put("path",path).put("ref","main");
        var metadata=SchemaContracts.JSON.createObjectNode().put("codeRefKind","CURRENT_APPROVED_REF").put("deployedSourceCommit","UNKNOWN")
            .put("startLine",17).put("endLine",18).put("truncated",true);
        metadata.putArray("remainingContext").add("all callers");
        var code=git(location,metadata.deepCopy().put("text",snippet).toString());
        compose(rows(),List.of(code));var fact=SchemaContracts.JSON.readTree(sent.getFirst().getLast().content()).path("facts").get(0);
        assertThat(fact.propertyNames()).containsExactlyInAnyOrder("id","sourceType","status","observedAt","missingFields","retentionMeta","warnings","sourceRepo","path","ref","text","codeMeta");
        assertThat(fact.path("sourceRepo").asString()).isEqualTo("nori-tc-gateway");
        assertThat(fact.path("path").asString()).isEqualTo(path);
        assertThat(fact.path("ref").asString()).isEqualTo("main");
        assertThat(fact.path("text").asString()).isEqualTo(snippet);
        assertThat(fact.path("codeMeta")).isEqualTo(metadata);
    }
    @Test void codeFactHasAnEmptyMetadataObjectWhenOnlyTextIsAvailable() {
        var location=SchemaContracts.JSON.createObjectNode().put("sourceRepo","nori-tc-gateway").put("path","gateway/A.java").put("ref","main");
        var code=git(location,"{\"text\":\"\"}");
        var fact=SchemaContracts.JSON.readTree(GroundedFacts.data("코드",List.of(code),Optional.empty())).path("facts").get(0);
        assertThat(fact.path("text")).isEqualTo(SchemaContracts.JSON.valueToTree(""));
        assertThat(fact.path("codeMeta")).isEqualTo(SchemaContracts.JSON.createObjectNode());
    }
    @Test void codeFactRequiresANonEmptyStringRef() {
        var missing=SchemaContracts.JSON.createObjectNode().put("sourceRepo","nori-tc-gateway").put("path","gateway/A.java");
        for(var location:List.of(missing,missing.deepCopy().put("ref",""),missing.deepCopy().put("ref",1))) {
            var code=git(location,"{\"text\":\"코드\"}");
            assertThatIllegalStateException().isThrownBy(()->GroundedFacts.data("코드",List.of(code),Optional.empty()))
                .withMessageContaining("ref");
        }
    }
    @Test void codeFactRequiresAJsonObjectWithStringText() {
        var location=SchemaContracts.JSON.createObjectNode().put("sourceRepo","nori-tc-gateway").put("path","gateway/A.java").put("ref","main");
        for(String body:List.of("[]","{","{}","{\"text\":0}")) {
            var code=git(location,body);
            assertThatIllegalStateException().isThrownBy(()->GroundedFacts.data("코드",List.of(code),Optional.empty()))
                .withMessageContaining("body");
        }
    }
    @Test void structuredOutputBoundsAndFactIdsEnumAreBoundToThisRequest() {
        compose(rows(),List.of(unit("CLN_001 OFFLINE","asset.snapshot","SUCCESS"),unit("CLN_001 DOWN","asset.snapshot","SUCCESS")));
        var output=constraints.getFirst();var array=SchemaContracts.JSON.readTree(output.schema()).path("properties").path("sentences");var item=array.path("items");
        assertThat(array.path("minItems").asInt()).isOne();assertThat(array.path("maxItems").asInt()).isEqualTo(20);assertThat(item.path("properties").path("text").path("minLength").asInt()).isOne();
        assertThat(item.path("properties").path("text").path("maxLength").asInt()).isEqualTo(1000);
        var ids=item.path("properties").path("factIds");assertThat(ids.path("minItems").asInt()).isOne();assertThat(ids.path("maxItems").asInt()).isEqualTo(6);
        assertThat(ids.path("items").path("enum")).isEqualTo(SchemaContracts.JSON.valueToTree(List.of("e1","e2")));
        assertThat(output.accepts(rows(row("확인했습니다.","e1")))).isTrue();
        for(String invalid:List.of(rows(),rows(row("확인했습니다.","labels")),rows(row("확인했습니다.")),rows(row("줄\n바꿈","e1")),rows(row("가".repeat(1001),"e1")),rows(Collections.nCopies(21,row("확인했습니다.","e1")).toArray(Map[]::new))))assertThat(output.accepts(invalid)).as(invalid).isFalse();
        var noFacts=GroundedFacts.output(0);
        assertThat(noFacts.accepts(rows(row("확인할 자료가 없습니다.")))).isTrue();assertThat(noFacts.accepts(rows(row("확인할 자료가 없습니다.","e1")))).isFalse();assertThat(noFacts.accepts(rows())).isFalse();
    }
    static EvidenceUnit summary(Map<String,Object> arguments,boolean incomplete,String status) {
        var missing=incomplete?List.of("completeness"):List.<String>of();
        var values=SchemaContracts.JSON.valueToTree(Map.of("toolId","asset.empty","arguments",arguments,"status",status,"count",0,"missingFields",missing));
        return new EvidenceUnit("SYSTEM",null,SchemaContracts.JSON.createObjectNode().put("toolId","asset.empty").put("ref","asset.empty:result-summary"),"","[조회 결과 요약]\nCLN_001 count: 0",List.of("READ"),status,"2026-11-24T05:33:12Z",missing,SchemaContracts.JSON.createObjectNode(),List.of(),List.of(),values);
    }
    @Test void zeroResultSummaryIsSentToTheModelAndOnlyTheModelAnswerIsReturned() {
        var result=compose(rows(row("CLN_001 사용자 목록 조회 결과는 0건입니다.","e1"),row("CLN_001의 설비 상태는 DOWN입니다.","e2")),List.of(summary(Map.of("eqp","CLN_001"),true,"PARTIAL"),unit("CLN_001 DOWN","asset.snapshot","SUCCESS")));
        assertThat(result.calls()).isOne();assertThat(result.outcome()).isEqualTo(ComposerOutcome.COMPOSED);
        assertThat(result.answer().orElseThrow().kind()).isEqualTo("ANSWER");
        assertThat(result.answer().orElseThrow().text()).isEqualTo("CLN_001 사용자 목록 조회 결과는 0건입니다.[1] CLN_001의 설비 상태는 DOWN입니다.[2]");
        assertThat(SchemaContracts.JSON.readTree(sent.getFirst().getLast().content()).path("facts")).hasSize(2);
    }
    @Test void unsupportedValuesStayAsWrittenAndOnlyEmptyOrMalformedOutputFailsWithoutRetry() {
        var units=List.of(unit("CLN_001 OFFLINE","asset.snapshot","SUCCESS"));
        var valid=row("CLN_001의 상태는 OFFLINE입니다.","e1");
        var answer=compose(rows(valid,row("CLN_001 999","e1")),units).answer().orElseThrow();
        assertThat(answer.kind()).isEqualTo("ANSWER");assertThat(answer.text()).isEqualTo("CLN_001의 상태는 OFFLINE입니다.[1] CLN_001 999[1]");
        assertThat(compose(rows(row("확인했습니다.","labels","e9")),units).answer().orElseThrow().sentences()).containsExactly(new GroundedAnswer.Sentence("확인했습니다.",List.of()));
        for(String raw:List.of(rows(),"not-json")) {
            var result=compose(raw,units);assertThat(result.calls()).isOne();assertThat(result.outcome()).isEqualTo(ComposerOutcome.LLM_UNAVAILABLE);
            assertThat(result.answer()).isEmpty();assertThat(result.narrative()).isEmpty();
        }
        assertThat(diagnostics).contains(LlmDiagnostic.SENTENCE_JSON);
    }
    @Test void malformedEnvelopeFailsWithoutASubstitutedAnswer() {
        for(String raw:List.of("{\"sentences\":[],\"sentences\":[{\"text\":\"확인했습니다.\",\"factIds\":[\"e1\"]}]}",
            "{\"sentences\":[{\"text\":\"확인했습니다.\",\"text\":\"확인했습니다.\",\"factIds\":[\"e1\"]}]}","{\"sentences\":{}}","null",
            "{\"sentences\":[{\"text\":\" \",\"factIds\":[\"e1\"]}]}")) {
            var result=compose(raw,List.of(unit("CLN_001","asset.snapshot","SUCCESS")));
            assertThat(result.calls()).as(raw).isOne();assertThat(result.outcome()).as(raw).isEqualTo(ComposerOutcome.LLM_UNAVAILABLE);assertThat(result.answer()).as(raw).isEmpty();
        }
    }
    @Test void shortParaphraseOfALongWholeFactIsAllowedWithoutOriginalSpanSelection() {
        var result=compose(rows(row("CLN_001의 설비 상태는 DOWN입니다.","e1")),List.of(unit("CLN_001 DOWN "+"가".repeat(1001),"asset.snapshot","SUCCESS")));
        assertThat(result.calls()).isOne();assertThat(result.answer().orElseThrow().kind()).isEqualTo("ANSWER");
    }
    @Test void everyGroundedSentenceIsReturnedAndPlainHelpKeepsUnstructuredContract() {
        String question="영어 출력 문구는 무엇인가요?";
        for(String text:List.of("저장 성공 안내가 나타납니다.","출력 문구는 READY입니다.")) {
            var result=service(rows(row(text,"e1")),CODEPOINTS).compose(job(question),input(question,List.of(unit("CLN_001 READY","asset.snapshot","SUCCESS")),Optional.empty()));
            assertThat(result.answer().orElseThrow().kind()).isEqualTo("ANSWER");assertThat(result.answer().orElseThrow().text()).isEqualTo(text+"[1]");assertThat(result.calls()).isOne();
        }
        sent.clear();constraints.clear();var result=service("사용 가능한 기능을 안내합니다.",CODEPOINTS).compose(job("도움말"),new ComposerService.Input(List.of(),List.of(),"",List.of(),"도움말"));
        assertThat(result.narrative()).contains("사용 가능한 기능을 안내합니다.");assertThat(constraints).containsExactly((StructuredOutput)null);
        var legacy=new ScriptedClient(reply(rows(row("확인했습니다.","e1"))));var policy=TokenBudgetPolicy.current();
        var manual=new ComposerService(legacy,new PromptReducer(m->100,policy),policy,CODEPOINTS,new ExpiryCheckpoint(),LlmCallObserver.NONE,a->{},"작성");
        assertThat(manual.compose(job("질문"),input("질문",List.of(unit("CLN_001","asset.snapshot","SUCCESS")),Optional.empty())).answer().orElseThrow().kind()).isEqualTo("ANSWER");assertThat(legacy.sent).hasSize(1);
    }
    @Test void schemaAndEvidenceOverflowsStopBeforeInferenceWithoutDroppingConstraints() {
        var result=service("비밀표지",text->text.contains("\"factIds\"")&&text.contains("\"properties\"")?4000:10).compose(job("질문"),input("질문",List.of(unit("CLN_001","asset.snapshot","SUCCESS")),Optional.empty()));
        assertThat(result.outcome()).isEqualTo(ComposerOutcome.INPUT_BUDGET_EXCEEDED);assertThat(result.calls()).isZero();assertThat(sent).isEmpty();
        assertThat(diagnostics).contains(LlmDiagnostic.OUTPUT_CONSTRAINT_BUDGET);
        result=service("비밀표지",text->4000).compose(job("질문"),input("질문",List.of(unit("CLN_001","asset.snapshot","SUCCESS")),Optional.empty()));assertThat(result.outcome()).isEqualTo(ComposerOutcome.INPUT_BUDGET_EXCEEDED);assertThat(sent).isEmpty();assertThat(audits.toString()).doesNotContain("비밀표지");
    }
}
