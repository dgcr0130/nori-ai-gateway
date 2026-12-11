package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.app.hooks.TestHookRegistry;
import com.nori.ai.gateway.app.inference.OllamaEndpointStub;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.*;

/**
 * 측정 하네스 자체 시험입니다. 운영 profile 설정에서 추론 서버 주소만 로컬 대역으로 바꾸고, 운영 측정과 같이 무장 없이 접수해 실제 HTTP 추론 전송·사용량 감사를 거칩니다.
 * 로컬 대역은 대화 차례마다 정한 고정 응답을 호출 종류(분류·작성)별 순서로 돌려줍니다. 실제 Job 경로·격리 PG·업무 HTTP 대역을 씁니다.
 * 녹화 → 재생 왕복, 녹화에 없는 조회, 이전 질문이 있는 대화, 녹화 문서 색인 검색, 로그·트레이스·Git 녹화 재생, 후보 설정 revision 전환을 확인합니다. 외부 서버 호출은 0입니다.
 */
class AnswerEvalHarnessIT extends AnswerEvalHarness {
    private static final String ZONE="Asia/Seoul",RECORDED="IMP_003 설비 지금 상태 알려줘",MISSED="IMP_004 설비 지금 상태 알려줘";
    private static final String FIRST="로그인 화면 아이디 저장은 이 브라우저에 아이디를 남긴다.",SECOND="저장한 아이디를 지우려면 아이디 저장을 끈다.";
    private final Map<String,List<List<TestHookRegistry.LlmReply>>> scripts=new HashMap<>();
    /** 진행 중인 대화 차례의 고정 응답입니다. 하네스는 차례를 하나씩 끝까지 실행하므로 차례마다 바꿔 끼웁니다. */
    private final List<TestHookRegistry.LlmReply> pending=new java.util.concurrent.CopyOnWriteArrayList<>();
    @TempDir Path work;

    @Override protected void inferenceEndpoints(Map<String,Object> properties) {
        properties.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");properties.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");properties.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
        for(String role:List.of("generation","embedding"))properties.put("ai.gateway.inference."+role+".endpoints[0].baseUrl",stub.baseUrl()+"/v1");
        stub.respond(request->{
            if(request.path().equals("/v1/embeddings")) {
                // 분류 선례 묶음과 질문·검색식은 여러 입력을 한 번에 보냅니다. 입력마다 같은 3차원 벡터를 돌려줍니다.
                var input=json.readTree(request.body()).path("input");int count=input.isArray()?input.size():1;
                var response=(tools.jackson.databind.node.ObjectNode)json.readTree(OllamaEndpointStub.embeddingResponse(3));var rows=response.withArray("data");var template=rows.get(0).deepCopy();rows.removeAll();
                for(int i=0;i<count;i++){var row=(tools.jackson.databind.node.ObjectNode)template.deepCopy();row.put("index",i);rows.add(row);}
                return new OllamaEndpointStub.Json(200,response.toString());
            }
            if(!request.path().equals("/v1/chat/completions"))return OllamaEndpointStub.healthy(request);
            // 응답 형식에 needs가 있으면 분류, sentences가 있으면 작성 호출이고 둘 다 없으면 추론 준비 확인입니다. 사용량은 실제 전송 메시지를 profile 계수기로 셉니다.
            var sent=json.readTree(request.body());String schema=sent.path("response_format").toString();
            var type=schema.contains("needs")?CallType.CLASSIFY:schema.contains("sentences")?CallType.COMPOSER:null;String answer;
            if(type==null)answer="응답";
            else{var reply=pending.stream().filter(value->value.callType()==type).findFirst();if(reply.isEmpty())return new OllamaEndpointStub.Json(500,"{\"error\":{\"message\":\"고정 응답이 없습니다\"}}");pending.remove(reply.get());answer=reply.get().content();}
            var messages=new ArrayList<ChatMessage>();for(var message:sent.path("messages"))messages.add(new ChatMessage(ChatMessage.Role.valueOf(message.path("role").asString().toUpperCase(Locale.ROOT)),message.path("content").asString()));
            int prompt=context.getBean(PromptTokenCounting.class).count(messages),completion=context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class).countText(answer);
            var body=json.createObjectNode().put("id","answer-eval").put("object","chat.completion").put("created",1).put("model","qwen3:4b");
            body.putArray("choices").addObject().put("index",0).put("finish_reason","stop").putObject("message").put("role","assistant").put("content",answer);
            body.putObject("usage").put("prompt_tokens",prompt).put("completion_tokens",completion).put("total_tokens",prompt+completion);
            return new OllamaEndpointStub.Json(200,body.toString());
        });
    }
    @Override protected JobAdmissionService.Accepted admit(EvalQuestion question,int turn,String actor,String key,String text,Map<String,Object> fields,String conversation) {
        return scripted(actor,key,text,fields,scripts.get(question.id()).get(turn),conversation);
    }
    private JobAdmissionService.Accepted scripted(String actor,String key,String text,Map<String,Object> fields,List<TestHookRegistry.LlmReply> replies,String conversation) {
        pending.clear();pending.addAll(replies);return admitUnarmed(actor,key,text,fields,conversation);
    }

    private static Map<String,Object> row(String id,String question,List<String> history,String intent,String subject) {
        var row=new LinkedHashMap<String,Object>();row.put("id",id);row.put("set","self-test");row.put("groupId",id);row.put("types",List.of());row.put("question",question);row.put("referenceTime",null);row.put("timezone",ZONE);
        row.put("context",Map.of("selectedResourceRefs",List.of(),"history",history.stream().map(value->Map.of("question",value)).toList()));
        var expected=new LinkedHashMap<String,Object>();expected.put("intent",intent);expected.put("subject",subject);row.put("expected",List.of(expected));
        row.put("expectedToolCalls",List.of());row.put("clarificationFields",List.of());row.put("note","하네스 자체 시험");return row;
    }
    private List<EvalQuestion> set(List<Map<String,Object>> rows)throws Exception {
        var file=work.resolve("set.jsonl");var lines=new StringBuilder();for(var row:rows)lines.append(json.writeValueAsString(row)).append('\n');
        Files.writeString(file,lines.toString(),StandardCharsets.UTF_8);return readSet(file);
    }
    /** 녹화 형식 파일로 한 번 쓰고 다시 읽은 문서 색인을 넣습니다. 임베딩 공간은 활성 revision의 공간입니다. */
    private void corpus()throws Exception {
        EmbeddingSpace space;String revision=context.getBean(RuntimeConfigRepository.class).snapshot().revision();
        try(var handle=context.getBean(RuntimeConfigRegistry.class).acquireRevision(revision)){space=handle.bundle().embeddingSpace().orElseThrow();}
        var location=new DocumentLocation("nori-tc","00.rag/user/login.md","a".repeat(64),"로그인 화면",3,5);String body=FIRST+"\n"+SECOND;
        var child=new DocumentCorpus.Child(UUID.randomUUID(),0,location,"운영 > 로그인 화면",body,List.of(),new float[]{.5f,.5f,.5f});
        var parent=new DocumentCorpus.Parent(UUID.randomUUID(),location,"운영 > 로그인 화면",body,AnswerSnapshot.sha(body),List.of(child));
        var document=new DocumentCorpus.Document(UUID.randomUUID(),location.bucket(),location.objectKey(),location.revision(),"운영",Set.of("AI_DOC_READ"),List.of(),List.of(parent));
        var directory=work.resolve("corpus");
        AnswerEvalRecording.writeCorpus(directory,new AnswerEvalRecording.Corpus(AnswerEvalRecording.FORMAT_VERSION,"TC",UUID.randomUUID(),"bge-m3",3,"c".repeat(64),space,0,List.of(document)));
        var read=AnswerEvalRecording.readCorpus(directory).orElseThrow();
        assertThat(read.embeddingSpace()).isEqualTo(space);assertThat(read.documents()).singleElement().satisfies(value->assertThat(value.parents().getFirst().children().getFirst().embedding()).containsExactly(.5f,.5f,.5f));
        seedCorpus(read);
    }
    private static JsonNode items(JsonNode payload){return payload.path("result").path("blocks").get(0).path("content").path("items");}

    @Test void recordedBusinessCallsReplayAndMissesHistoryAndDocumentCorpusAreReported()throws Exception {
        // 녹화: 표준 업무 대역의 실제 HTTP 응답으로 Job을 끝내고, 운영 녹화 절차와 같은 조인으로 실행 행과 계획 인자를 묶습니다.
        String reference=DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(OffsetDateTime.now(ZoneId.of(ZONE)).withNano(0));
        calls().responder=null;
        var source=scripted(DEFAULT_ACTOR,"answer-eval-record",RECORDED,Map.of("context",Map.of("timezone",ZONE,"referenceTime",reference)),List.of(classify(intentWire("status","IMP_003")),composeFacts("IMP_003 설비 관측 자료입니다.","e1")),null);
        // 첫 Job은 실행 묶음을 만들며 분류 선례를 임베딩하므로 공통 15초 대기 대신 측정과 같은 revision 수명 한도로 기다립니다.
        awaitTerminal(source.jobId());assertThat(state(source.jobId())).isEqualTo("SUCCEEDED");calls().responder=replay;
        var steps=context.getBean(AnswerEvalCapture.Store.class).job(source.jobId()).plans.getLast().toolPlan().plan();
        var recordedCalls=AnswerEvalRecording.calls(jdbc(),source.jobId(),steps);
        assertThat(recordedCalls).singleElement().satisfies(call->{assertThat(call.capabilityId()).isEqualTo("tc.eqp.getOperationalSnapshot");assertThat(call.arguments().path("eqp").asString()).isEqualTo("IMP_003");assertThat(items(call.payload())).hasSize(1);});
        var turn=new AnswerEvalRecording.Turn(RECORDED,reference,ZONE,List.of(),source.jobId(),recordedCalls);
        AnswerEvalRecording.writeQuestions(work.resolve("recording"),List.of(new AnswerEvalRecording.Question(1,"T-REC",List.of(turn)),new AnswerEvalRecording.Question(1,"T-MISS",List.of(new AnswerEvalRecording.Turn(MISSED,reference,ZONE,List.of(),source.jobId(),recordedCalls)))));
        var recordings=AnswerEvalRecording.readQuestions(work.resolve("recording"));
        assertThat(recordings.get("T-REC").turns().getFirst().calls()).singleElement().satisfies(call->assertThat(call.key()).isEqualTo(recordedCalls.getFirst().key()));
        corpus();

        scripts.put("T-REC",List.of(List.of(classify(intentWire("status","IMP_003")),composeFacts("IMP_003 설비 관측 자료입니다.","e1"))));
        scripts.put("T-MISS",List.of(List.of(classify(intentWire("status","IMP_004")),composeFacts("사용되지 않을 수 있는 답변입니다.","e1"))));
        scripts.put("T-DOC",List.of(List.of(classify(intentWire("document",null)),composeFacts(FIRST,"e1")),List.of(classify(intentWire("document",null)),composeFacts(SECOND,"e1"))));
        var questions=set(List.of(row("T-REC",RECORDED,List.of(),"status","IMP_003"),row("T-MISS",MISSED,List.of(),"status","IMP_004"),row("T-DOC","저장한 아이디는 어떻게 지워?",List.of("로그인 화면 아이디 저장은 무엇인가요?"),"document",null)));
        var output=work.resolve("out/answers.jsonl");var lines=run(questions,recordings,output);
        assertThat(Files.readAllLines(output,StandardCharsets.UTF_8)).hasSize(3).allSatisfy(line->assertThat(json.readTree(line).path("outputVersion").asInt()).isEqualTo(OUTPUT_VERSION));
        var active=AnswerEvalRevisions.active(context);

        var replayed=lines.get(0);var answered=replayed.path("turns").get(0);
        assertThat(replayed.path("replayComplete").asBoolean()).as("%s",replayed).isTrue();assertThat(replayed.path("eval").path("expected").get(0).path("subject").asString()).isEqualTo("IMP_003");
        assertThat(answered.path("referenceTime").asString()).isEqualTo(reference);assertThat(answered.path("referenceTimeSource").asString()).isEqualTo("RECORDING");
        assertThat(answered.path("classification").path("needs").get(0).path("intent").asString()).isEqualTo("status");
        assertThat(answered.path("plan")).singleElement().satisfies(step->assertThat(step.path("arguments").path("eqp").asString()).isEqualTo("IMP_003"));
        assertThat(answered.path("toolCalls")).singleElement().satisfies(call->{assertThat(call.path("replay").asString()).isEqualTo("RECORDED");assertThat(call.path("recordedToolExecutionId").asString()).isEqualTo(recordedCalls.getFirst().toolExecutionId());assertThat(call.has("payload")).isFalse();
            var payload=json.readTree(jdbc().sql("SELECT payload::text FROM gw.tool_execution WHERE id=:id").param("id",call.path("toolExecutionId").asString()).query(String.class).single());
            assertThat(payload.path("status").asString()).isEqualTo(recordedCalls.getFirst().payload().path("status").asString());assertThat(items(payload)).isEqualTo(items(recordedCalls.getFirst().payload()));});
        assertThat(answered.path("selectedEvidence").path("units")).isNotEmpty();assertThat(answered.path("compositions")).hasSize(1);
        assertThat(answered.path("llmCallCount").asInt()).isEqualTo(2);assertThat(answered.path("llmMessages").valueStream().map(call->call.path("type").asString()).toList()).containsExactly("CLASSIFY","COMPOSER");
        assertThat(answered.path("revision").path("revision").asString()).isEqualTo(active.revision());assertThat(answered.path("revision").path("bundleSha256").asString()).isEqualTo(active.bundleSha256());
        assertThat(answered.path("terminal").path("jobStatus").asString()).isEqualTo("SUCCEEDED");assertThat(answered.path("terminal").path("answer").path("text").asString()).isEqualTo("IMP_003 설비 관측 자료입니다.[1]");
        var timing=answered.path("jobTiming");assertThat(List.of("createdAt","startedAt","terminalAt")).allSatisfy(field->assertThat(timing.path(field).asString()).as("%s",timing).isNotBlank());assertThat(timing.path("totalMillis").asLong()).isGreaterThanOrEqualTo(timing.path("runMillis").asLong());assertThat(timing.path("runMillis").asLong()).isGreaterThanOrEqualTo(0L);

        var missed=lines.get(1).path("turns").get(0);
        assertThat(lines.get(1).path("replayComplete").asBoolean()).isFalse();
        assertThat(missed.path("toolCalls")).singleElement().satisfies(call->{assertThat(call.path("replay").asString()).isEqualTo("MISSING");assertThat(call.path("requestArguments").path("eqp").asString()).isEqualTo("IMP_004");assertThat(call.path("status").asString()).isEqualTo("SOURCE_UNAVAILABLE");});
        assertThat(missed.path("unusedRecordedCalls")).singleElement().satisfies(call->assertThat(call.path("arguments").path("eqp").asString()).isEqualTo("IMP_003"));

        var conversation=lines.get(2);
        assertThat(conversation.path("replayComplete").asBoolean()).as("%s",conversation).isTrue();assertThat(conversation.path("recorded").asBoolean()).isFalse();assertThat(conversation.path("corpusSeeded").asBoolean()).isTrue();
        assertThat(conversation.path("turns")).hasSize(2);assertThat(conversation.path("turns").get(0).path("conversationId").asString()).isEqualTo(conversation.path("turns").get(1).path("conversationId").asString());
        assertThat(conversation.path("turns").get(1).path("question").asString()).isEqualTo("저장한 아이디는 어떻게 지워?");assertThat(conversation.path("turns").get(1).path("referenceTimeSource").asString()).isEqualTo("NOW");
        for(var value:conversation.path("turns")) {
            assertThat(value.path("toolCalls")).isEmpty();assertThat(value.path("documentReplay").asString()).isEqualTo("LOCAL_CORPUS");
            assertThat(value.path("documentSearches")).isNotEmpty().allSatisfy(search->assertThat(search.path("status").asString()).isEqualTo("SUCCESS"));
            assertThat(value.path("documentCandidates")).isNotEmpty();assertThat(value.path("documentCandidates").toString()).contains(SECOND);
            assertThat(value.path("selectedEvidence").path("units").toString()).contains("아이디 저장");
        }
        assertThat(conversation.path("turns").get(1).path("terminal").path("answer").path("text").asString()).isEqualTo(SECOND+"[1]");
        // Git도 녹화로 재생하므로 code 의도를 빼지 않습니다.
        assertThat(conversation.path("excludedIntents")).isEmpty();
    }

    /** 운영 저장본과 같은 모양의 Source 실행 행 payload입니다. result는 직결 실행기가 만드는 결과 봉투를 다른 실행 id·범위로 만든 것입니다. */
    private JsonNode sourcePayload(String capability,List<?> items,Instant observed) {
        var manifest=context.getBean(com.nori.ai.gateway.core.registry.CapabilityRegistry.class).find(capability).orElseThrow();
        var envelope=ToolResults.result(manifest,scope("recorded-actor"),com.nori.ai.gateway.core.result.ResultStatus.SUCCESS,items,observed,List.of(),Set.of(),List.of(),null);
        var payload=json.createObjectNode().put("id",envelope.toolExecutionId()).put("capabilityId",capability).put("status","SUCCESS");payload.set("result",json.valueToTree(envelope));return payload;
    }

    @Test void recordedLogTraceAndGitCallsReplayIntoEvidence()throws Exception {
        String incident="최근 1시간 tc-gateway 오류 원인 알려줘",code="EquipmentContextRegistry 클래스는 어디서 쓰여?";
        String logText="tc-gateway 설비 연결 시간 초과 오류",codeText="EquipmentContextRegistry registry = new EquipmentContextRegistry();";
        scripts.put("T-INC",List.of(List.of(classify(intentWire("incident",null)),composeFacts("tc-gateway 설비 연결 시간 초과 오류가 관측되었습니다.","e1"))));
        scripts.put("T-CODE",List.of(List.of(classify(intentWire("code","EquipmentContextRegistry")),composeFacts("EquipmentContextRegistry를 생성해 사용합니다.","e1"))));
        var questions=set(List.of(row("T-INC",incident,List.of(),"incident",null),row("T-CODE",code,List.of(),"code","EquipmentContextRegistry")));

        // 녹화 없이 한 번 실행해 하네스 계획의 인자와 기준 시각을 얻습니다. 녹화가 없는 Source 실행은 MISSING·SOURCE_UNAVAILABLE입니다.
        var first=run(questions,Map.of(),work.resolve("out/source-missing.jsonl"));
        var capabilities=new TreeSet<String>();
        for(var line:first) {
            assertThat(line.path("replayComplete").asBoolean()).isFalse();
            assertThat(line.path("turns").get(0).path("toolCalls")).as("%s",line).isNotEmpty().allSatisfy(call->{
                assertThat(call.path("replay").asString()).isEqualTo("MISSING");assertThat(call.path("status").asString()).isEqualTo("SOURCE_UNAVAILABLE");capabilities.add(call.path("capabilityId").asString());});
        }
        assertThat(capabilities).containsExactly("git.searchCode","logs.search","trace.search");

        // 같은 계획 인자에 운영 저장본 모양의 결과를 녹화합니다.
        var recordings=new ArrayList<AnswerEvalRecording.Question>();var recordedItems=new HashMap<String,JsonNode>();
        for(var line:first) {
            var turn=line.path("turns").get(0);var reference=OffsetDateTime.parse(turn.path("referenceTime").asString()).toInstant();var calls=new ArrayList<AnswerEvalRecording.Call>();
            for(var step:turn.path("plan")) {
                String capability=step.path("capabilityId").asString();
                List<?> items=switch(capability) {
                    case "logs.search" -> List.of(new com.nori.ai.gateway.integration.loki.LokiLogConnector.LogLine("tc-gateway",reference.minusSeconds(600),logText,"tc"));
                    case "trace.search" -> List.of(new com.nori.ai.gateway.integration.tempo.TempoTraceConnector.Trace("0".repeat(28)+"0a01",List.of(new com.nori.ai.gateway.integration.tempo.TempoTraceConnector.Span("tc-gateway","span-0a01","equipment",
                        com.nori.ai.gateway.integration.source.SourceHttpClient.nanos(reference.minusSeconds(601)),com.nori.ai.gateway.integration.source.SourceHttpClient.nanos(reference.minusSeconds(600)),"1.4.2","tc"))));
                    case "git.searchCode" -> {
                        var item=new LinkedHashMap<String,Object>(json.convertValue(new com.nori.ai.gateway.integration.gitlab.GitLabCodeConnector.Snippet("nori-tc-gateway","gateway/src/main/java/EquipmentContext.java","main",codeText),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
                        item.put("codeRefKind","CURRENT_APPROVED_REF");item.put("deployedSourceCommit","UNKNOWN");item.put("missingEvidence",List.of("deployed source commit","plugin JAR digest","effectiveConfig","all callers","runtime cause"));item.put("deploymentBinding",List.of("UNVERIFIED"));
                        yield List.of(item);
                    }
                    default -> throw new AssertionError("예상 밖 계획 단계입니다: "+capability);
                };
                var payload=sourcePayload(capability,items,reference.minusSeconds(5));recordedItems.put(capability,items(payload));
                calls.add(new AnswerEvalRecording.Call(payload.path("id").asString(),step.path("stepId").asString(),capability,step.path("arguments"),payload));
            }
            recordings.add(new AnswerEvalRecording.Question(1,line.path("id").asString(),List.of(new AnswerEvalRecording.Turn(turn.path("question").asString(),turn.path("referenceTime").asString(),ZONE,List.of(),turn.path("jobId").asString(),calls))));
        }
        AnswerEvalRecording.writeQuestions(work.resolve("source-recording"),recordings);

        var lines=run(questions,AnswerEvalRecording.readQuestions(work.resolve("source-recording")),work.resolve("out/source-recorded.jsonl"));
        for(var line:lines) {
            var turn=line.path("turns").get(0);
            assertThat(line.path("replayComplete").asBoolean()).as("%s",line).isTrue();assertThat(turn.path("referenceTimeSource").asString()).isEqualTo("RECORDING");
            assertThat(turn.path("unusedRecordedCalls")).isEmpty();assertThat(turn.path("unmatchedReplayEvents")).isEmpty();
            assertThat(turn.path("toolCalls")).isNotEmpty().allSatisfy(call->{
                assertThat(call.path("replay").asString()).isEqualTo("RECORDED");assertThat(call.path("status").asString()).isEqualTo("SUCCESS");assertThat(call.has("payload")).isFalse();
                var stored=json.readTree(jdbc().sql("SELECT payload::text FROM gw.tool_execution WHERE id=:id").param("id",call.path("toolExecutionId").asString()).query(String.class).single());
                // 실행 id는 이번 Job 것이고 내용은 녹화 그대로입니다.
                assertThat(stored.path("id").asString()).isEqualTo(call.path("toolExecutionId").asString()).isNotEqualTo(call.path("recordedToolExecutionId").asString());
                assertThat(items(stored)).isEqualTo(recordedItems.get(call.path("capabilityId").asString()));});
            assertThat(turn.path("terminal").path("jobStatus").asString()).isEqualTo("SUCCEEDED");
        }
        var incidentTurn=lines.get(0).path("turns").get(0);
        assertThat(incidentTurn.path("toolCalls").valueStream().map(call->call.path("capabilityId").asString()).toList()).containsExactlyInAnyOrder("logs.search","trace.search");
        assertThat(incidentTurn.path("selectedEvidence").path("units").toString()).contains(logText,"span-0a01");
        assertThat(incidentTurn.path("terminal").path("answer").path("text").asString()).isEqualTo("tc-gateway 설비 연결 시간 초과 오류가 관측되었습니다.[1]");
        var codeTurn=lines.get(1).path("turns").get(0);
        assertThat(codeTurn.path("toolCalls")).singleElement().satisfies(call->assertThat(call.path("capabilityId").asString()).isEqualTo("git.searchCode"));
        assertThat(codeTurn.path("selectedEvidence").path("units").toString()).contains("EquipmentContextRegistry registry","nori-tc-gateway");
        assertThat(codeTurn.path("terminal").path("answer").path("citations")).anySatisfy(citation->{assertThat(citation.path("sourceType").asString()).isEqualTo("GIT");assertThat(citation.path("location").path("sourceRepo").asString()).isEqualTo("nori-tc-gateway");});
    }

    @Test void candidateRevisionCarriesPromptsAndIntentDescriptionsIntoTheMeasuredJob()throws Exception {
        corpus();var before=AnswerEvalRevisions.active(context);var prompts=RuntimeConfigRegistry.resourceSnapshot();
        var candidate=work.resolve("candidate");Files.createDirectories(candidate);
        Files.writeString(candidate.resolve(AnswerEvalRevisions.CLASSIFY),prompts.get("classify")+"\nEVAL_CLASSIFY_SENTINEL",StandardCharsets.UTF_8);
        Files.writeString(candidate.resolve(AnswerEvalRevisions.GROUNDED),prompts.get("grounded")+"\nEVAL_GROUNDED_SENTINEL",StandardCharsets.UTF_8);
        Files.writeString(candidate.resolve(AnswerEvalRevisions.INTENT_DESCRIPTIONS),json.writeValueAsString(Map.of("document","EVAL_INTENT_SENTINEL 운영 문서 안내 질문")),StandardCharsets.UTF_8);
        assertThatThrownBy(()->AnswerEvalRevisions.activate(context,new AnswerEvalRevisions.Candidate(Optional.empty(),Optional.empty(),Optional.empty(),Map.of("no-such-intent","설명")))).isInstanceOf(IllegalArgumentException.class);
        assertThat(AnswerEvalRevisions.active(context)).isEqualTo(before);
        var after=activateCandidate(AnswerEvalRevisions.read(candidate));
        assertThat(after.revision()).isNotEqualTo(before.revision());assertThat(after.contentSha256()).isNotEqualTo(before.contentSha256());assertThat(after.bundleSha256()).isNotEqualTo(before.bundleSha256());
        assertThat(AnswerEvalRevisions.active(context)).isEqualTo(after);

        scripts.put("T-CAND",List.of(List.of(classify(intentWire("document",null)),composeFacts(FIRST,"e1"))));
        var lines=run(set(List.of(row("T-CAND","로그인 화면 아이디 저장은 무엇인가요?",List.of(),"document",null))),Map.of(),work.resolve("candidate-answers.jsonl"));
        var turn=lines.getFirst().path("turns").get(0);
        assertThat(turn.path("revision").path("revision").asString()).isEqualTo(after.revision());assertThat(turn.path("terminal").path("jobStatus").asString()).isEqualTo("SUCCEEDED");
        // 넣어 둔 색인을 후보 revision에도 결속했으므로 문서 검색이 그 색인에서 후보를 찾습니다.
        assertThat(turn.path("documentReplay").asString()).isEqualTo("LOCAL_CORPUS");assertThat(turn.path("documentCandidates").toString()).contains(FIRST);
        var classify=turn.path("llmMessages").valueStream().filter(call->call.path("type").asString().equals("CLASSIFY")).findFirst().orElseThrow().path("messages").toString();
        var compose=turn.path("llmMessages").valueStream().filter(call->call.path("type").asString().equals("COMPOSER")).findFirst().orElseThrow().path("messages").toString();
        assertThat(classify).contains("EVAL_CLASSIFY_SENTINEL","EVAL_INTENT_SENTINEL");assertThat(compose).contains("EVAL_GROUNDED_SENTINEL").doesNotContain("EVAL_CLASSIFY_SENTINEL");
        assertThat(turn.path("terminal").path("answer").path("text").asString()).isEqualTo(FIRST+"[1]");
    }
}
