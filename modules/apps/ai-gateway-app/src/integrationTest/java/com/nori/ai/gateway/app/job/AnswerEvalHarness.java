package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import com.nori.ai.gateway.integration.inference.InferenceReadinessService;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import com.nori.ai.gateway.persistence.repository.DocumentIndexRepository;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.*;

/**
 * 답변 정확도 측정 하네스입니다. 평가 세트 질문 하나를 실제 앱 경로(접수 → 분류 → 계획 → 도구 실행 → 근거 선택 → 작성 → 종료 결과)로 실행하고,
 * 그 Job의 값을 JSONL 한 줄로 남깁니다. 업무·로그·트레이스·Git 조회는 운영 녹화를 재생하고({@link AnswerEvalReplay}), 문서 검색은 녹화한 색인을 격리 PG에 넣어 실제로 수행합니다.
 * Source 선언과 시스템 저장소는 운영 설정 그대로이므로 재생한 Git 결과도 운영과 같은 저장소 권한으로 근거가 됩니다. 추론 설정은 운영 설정 파일의 profile을 그대로 쓰고,
 * 하위 클래스가 추론 서버 주소와 LLM 호출 방식(고정 응답 또는 실제 호출)만 정합니다.
 */
abstract class AnswerEvalHarness extends LlmStubSupport {
    static final int OUTPUT_VERSION=1;
    /** 본인 조회 녹화가 없는 질문을 접수하는 요청자입니다(LlmStubSupport 기본 요청자와 같음). */
    static final String DEFAULT_ACTOR="actor";
    /** 녹화 결과로 재생하는 도구 종류입니다. 문서 검색(KNOWLEDGE)은 녹화 색인으로 다시 계산합니다. */
    static final Set<ToolKind> REPLAYED=EnumSet.of(ToolKind.BUSINESS,ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT);
    /** 평가 세트 한 행입니다. row는 출력에 그대로 싣는 원문이고, history는 같은 대화에서 먼저 보낸 질문입니다. */
    record EvalQuestion(String id,String question,String referenceTime,String timezone,List<Map<String,String>> selectedResourceRefs,List<String> history,JsonNode row) {}
    protected final AnswerEvalReplay replay=new AnswerEvalReplay();
    private UUID corpus;

    static List<EvalQuestion> readSet(Path file)throws IOException {
        var result=new ArrayList<EvalQuestion>();var ids=new HashSet<String>();
        for(String line:Files.readAllLines(file,StandardCharsets.UTF_8)) {
            if(line.isBlank())continue;var row=SchemaContracts.JSON.readTree(line);
            String id=required(row,"id"),question=required(row,"question"),timezone=required(row,"timezone");ZoneId.of(timezone);
            var reference=row.path("referenceTime");if(!reference.isNull()&&!reference.isString())throw new IllegalArgumentException("평가 질문 기준 시각 형식이 잘못되었습니다: "+id);
            if(reference.isString())OffsetDateTime.parse(reference.asString());
            var context=row.path("context");if(!context.path("selectedResourceRefs").isArray()||!context.path("history").isArray())throw new IllegalArgumentException("평가 질문 context 형식이 잘못되었습니다: "+id);
            var refs=new ArrayList<Map<String,String>>();for(var ref:context.path("selectedResourceRefs"))refs.add(Map.of("type",required(ref,"type"),"ref",required(ref,"ref")));
            var history=new ArrayList<String>();for(var previous:context.path("history"))history.add(required(previous,"question"));
            if(!ids.add(id))throw new IllegalArgumentException("평가 질문 id가 중복됩니다: "+id);
            result.add(new EvalQuestion(id,question,reference.isString()?reference.asString():null,timezone,List.copyOf(refs),List.copyOf(history),row));
        }
        return List.copyOf(result);
    }
    private static String required(JsonNode node,String field) {
        if(!node.path(field).isString()||node.path(field).asString().isBlank())throw new IllegalArgumentException("평가 세트 필드가 비어 있습니다: "+field);
        return node.path(field).asString();
    }

    @Override protected Map<String,Object> extraApplicationProperties() {
        var values=new HashMap<String,Object>(super.extraApplicationProperties());
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("answer-eval-profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))
            for(String key:((org.springframework.core.env.EnumerablePropertySource<?>)source).getPropertyNames())if(key.startsWith("ai.gateway.inference."))values.put(key,source.getProperty(key));
        }catch(IOException failure){throw new IllegalStateException("운영 추론 profile을 읽을 수 없습니다",failure);}
        // 운영은 profile 설정만 씁니다. 예전 단일 서버 설정(ai.gateway.llm.*)이 함께 있으면 profile 대신 그것을 쓰게 되므로 지웁니다.
        values.keySet().removeIf(key->key.startsWith("ai.gateway.llm."));
        // Git도 녹화로 재생하므로 code 의도를 켜고, 시스템 저장소는 시험 저장소 대신 운영 설정 파일의 저장소를 씁니다.
        values.put("test.git-enabled",true);values.put("test.git-repositories","config");
        inferenceEndpoints(values);return values;
    }
    /** 추론 서버 주소를 정합니다. 운영 측정은 설정 파일 값을 그대로 두고, 자체 시험은 로컬 대역으로 바꿉니다. */
    protected abstract void inferenceEndpoints(Map<String,Object> properties);
    /** 대화 차례 하나를 actor 요청자로 무장 없이 접수합니다. 자체 시험은 추론 서버 대역이 고정 응답을 HTTP로 돌려주고, 운영 측정은 실제 추론 서버로 보냅니다. */
    protected abstract JobAdmissionService.Accepted admit(EvalQuestion question,int turn,String actor,String key,String text,Map<String,Object> fields,String conversation);
    /**
     * 무장 고정 응답(ScriptedChatTransport)은 profile 추론에서 쓸 수 없습니다. profile 추론은 호출마다 실행권 handle의 실제 HTTP 송신 여부를 감사 metadata.sent로 남기는데,
     * 고정 응답 전송은 HTTP 없이 Completed를 돌려주므로 metadata.sent=false와 시도 sent=true가 어긋나 LLM_CALL 감사가 callBinding으로 거절되고 Job이 CONTRACT_INVALID로 끝납니다.
     */
    @Override protected final JobAdmissionService.Accepted admitScripted(String key,String question,Map<String,Object> fields,List<com.nori.ai.gateway.app.hooks.TestHookRegistry.LlmReply> script,
            Optional<com.nori.ai.gateway.app.hooks.TestHookRegistry.PromptWatch> watch,String conversation) {
        throw new UnsupportedOperationException("측정 하네스는 profile 추론이라 무장 고정 응답을 쓸 수 없습니다. 고정 응답은 추론 서버 대역의 HTTP 응답으로 돌려주십시오");
    }
    /**
     * 로그·트레이스·Git은 녹화 재생기({@link AnswerEvalReplay.Sources})로 실행하므로 시험 Source 서버({@link WorkflowSourceFixture})를 넣지 않습니다.
     * 그래서 Source 선언은 운영 선언(classpath config/sources/shared-v1.json) 그대로이며, Git 결과의 저장소 이름과 프로젝트 대응도 그 선언에서 옵니다.
     */
    @Override protected Class<?>[] extraSources() {
        return new Class<?>[]{HarnessObservationsEndpoint.class,AnswerEvalCapture.class,AnswerEvalReplay.SourceConfiguration.class};
    }
    @Override @BeforeEach void inferenceReady()throws Exception {
        // 최초 Boot 확인은 대역 응답 준비보다 빠를 수 있으므로 저장 revision으로 다시 확인합니다.
        context.getBean(InferenceReadinessService.class).refresh();super.inferenceReady();
    }
    /** 측정 사용자는 등록된 모든 도구 권한과 문서 권한을 가집니다. 업무 대역과 Source 실행기는 이 시험의 재생기로 답합니다. */
    @BeforeEach void prepareHarness() {
        var permissions=new TreeSet<String>(Set.of("AI_DOC_READ","AI_ADMIN_DOC_READ"));
        context.getBean(CapabilityRegistry.class).all().forEach(manifest->permissions.addAll(manifest.requiredPermission()));
        perms=Set.copyOf(permissions);
        context.getBean(AnswerEvalReplay.Sources.class).replay=replay;
        calls().responder=replay;
    }

    /** 녹화한 문서 색인을 활성 색인으로 넣고 현재 revision에 결속합니다. 색인의 임베딩 공간이 측정 설정과 다르면 거절합니다. */
    protected void seedCorpus(AnswerEvalRecording.Corpus value) {
        if(!"TC".equals(value.systemId()))throw new IllegalArgumentException("측정 하네스는 TC 색인만 재현합니다: "+value.systemId());
        String revision=context.getBean(RuntimeConfigRepository.class).snapshot().revision();
        try(var handle=context.getBean(RuntimeConfigRegistry.class).acquireRevision(revision)) {
            var space=handle.bundle().embeddingSpace().orElseThrow(()->new IllegalStateException("추론 profile이 없어 문서 색인을 재현할 수 없습니다"));
            if(!space.equals(value.embeddingSpace()))throw new IllegalArgumentException("녹화 색인의 임베딩 공간이 측정 설정과 다릅니다: "+value.embeddingSpace()+" != "+space);
        }
        var bundle=value.bundle();var store=context.getBean(DocumentIndexRepository.class);var index=context.getBean(MemoryDocumentKeywordIndex.class);var scope=scope("actor");
        store.saveBuilding(scope,bundle);
        try(var prepared=index.prepare(scope,store.load(scope,bundle.id()))){store.activate(scope,bundle);store.bindRevision(scope,revision,bundle.id());index.install(scope,prepared);}
        corpus=bundle.id();
    }
    /** 후보 설정 revision을 활성화하고, 넣어 둔 문서 색인을 그 revision에도 결속합니다. */
    protected AnswerEvalRevisions.Fingerprint activateCandidate(AnswerEvalRevisions.Candidate candidate) {
        var fingerprint=AnswerEvalRevisions.activate(context,candidate);
        if(corpus!=null)context.getBean(DocumentIndexRepository.class).bindRevision(scope("actor"),fingerprint.revision(),corpus);
        return fingerprint;
    }

    /** 질문마다 한 줄을 output에 덧붙여 쓰고(중단돼도 끝난 질문은 남습니다) 쓴 줄을 돌려줍니다. */
    protected List<ObjectNode> run(List<EvalQuestion> questions,Map<String,AnswerEvalRecording.Question> recordings,Path output)throws Exception {
        Files.createDirectories(output.toAbsolutePath().getParent());var lines=new ArrayList<ObjectNode>();
        var known=new HashSet<String>();questions.forEach(question->known.add(question.id()));
        var orphan=recordings.keySet().stream().filter(id->!known.contains(id)).sorted().toList();
        if(!orphan.isEmpty())throw new IllegalArgumentException("평가 세트에 없는 녹화 질문입니다: "+orphan);
        try(var writer=Files.newBufferedWriter(output,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE)) {
            for(var question:questions) {
                var line=measure(question,Optional.ofNullable(recordings.get(question.id())));
                writer.write(SchemaContracts.JSON.writeValueAsString(line));writer.write('\n');writer.flush();lines.add(line);
            }
        }
        return List.copyOf(lines);
    }

    private ObjectNode measure(EvalQuestion question,Optional<AnswerEvalRecording.Question> recording)throws Exception {
        var texts=new ArrayList<>(question.history());texts.add(question.question());
        recording.ifPresent(value->{
            if(value.turns().size()!=texts.size())throw new IllegalArgumentException("녹화 대화 수가 평가 질문과 다릅니다: "+question.id());
            for(int i=0;i<texts.size();i++)if(!value.turns().get(i).question().equals(texts.get(i)))throw new IllegalArgumentException("녹화 대화 질문이 평가 질문과 다릅니다: "+question.id()+"#"+i);
        });
        String actor=recording.map(this::recordedActor).orElse(DEFAULT_ACTOR);
        var line=SchemaContracts.JSON.createObjectNode();line.put("outputVersion",OUTPUT_VERSION).put("id",question.id());line.set("eval",question.row().deepCopy());
        line.put("recorded",recording.isPresent()).put("corpusSeeded",corpus!=null).put("actor",actor);line.set("permissions",SchemaContracts.JSON.valueToTree(new TreeSet<>(perms)));line.set("excludedIntents",SchemaContracts.JSON.valueToTree(excludedIntents()));
        var turns=line.putArray("turns");String conversation=null;boolean complete=true;
        for(int i=0;i<texts.size();i++) {
            int index=i;boolean last=index==texts.size()-1;var recorded=recording.map(value->value.turns().get(index));
            String zone=last||recorded.isEmpty()?question.timezone():recorded.get().timezone(),reference,source;
            if(last&&question.referenceTime()!=null){reference=question.referenceTime();source="EVAL";}
            else if(recorded.isPresent()){reference=recorded.get().referenceTime();source="RECORDING";}
            else{reference=DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(OffsetDateTime.now(ZoneId.of(zone)).withNano(0));source="NOW";}
            var refs=last?question.selectedResourceRefs():recorded.map(AnswerEvalRecording.Turn::selectedResourceRefs).orElse(List.of());
            var fields=new LinkedHashMap<String,Object>();fields.put("context",Map.of("timezone",zone,"referenceTime",reference));if(!refs.isEmpty())fields.put("resourceRefs",refs);
            // 재생기는 업무·로그·트레이스·Git 실행만 받으므로 그 녹화 실행만 결속합니다. 다른 종류의 녹화 실행은 출력의 도구 호출로 비교합니다.
            replay.begin(recorded.map(AnswerEvalRecording.Turn::calls).orElse(List.of()).stream().filter(call->REPLAYED.contains(kind(call.capabilityId()))).toList());
            JobAdmissionService.Accepted job;
            try{job=admit(question,i,actor,"answer-eval-"+question.id()+"-"+i+"-"+UUID.randomUUID(),texts.get(i),fields,conversation);awaitTerminal(job.jobId());}
            catch(Exception|AssertionError failure){try{replay.end();}catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;}
            var replayed=replay.end();conversation=job.conversationId();
            var turn=turn(job,texts.get(i),zone,reference,source,refs,replayed);complete&=turn.path("replayComplete").asBoolean();turns.add(turn);
        }
        line.put("replayComplete",complete);return line;
    }
    private List<String> excludedIntents() {
        var configured=new TreeSet<String>();
        try{var data=new org.yaml.snakeyaml.Yaml().load(Files.readString(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml")));
            for(var intent:SchemaContracts.JSON.valueToTree(data).path("ai").path("gateway").path("systems").path("TC").path("intents"))configured.add(intent.path("id").asString());}
        catch(IOException failure){throw new IllegalStateException("설정 파일 의도를 읽을 수 없습니다",failure);}
        context.getBean(com.nori.ai.gateway.app.config.GatewaySystemsProperties.class).systems().get("TC").intents().forEach(intent->configured.remove(intent.id()));
        return List.copyOf(configured);
    }
    /** 접수한 Job이 종료할 때까지 기다립니다. 기다리는 한도는 그 Job revision의 대기·수명 한도에 정리 여유 60초를 더한 값이며, 넘으면 하네스 결함으로 실패합니다. */
    protected void awaitTerminal(String jobId)throws InterruptedException {
        long limits=jdbc().sql("SELECT c.queue_wait_seconds+c.job_lifetime_seconds AS seconds FROM gw.job_runtime r JOIN gw.config_revision c ON c.revision=r.config_revision WHERE r.job_id=:job").param("job",jobId).query(Long.class).single();
        long deadline=System.nanoTime()+Duration.ofSeconds(limits+60).toNanos();
        while(Set.of("QUEUED","RUNNING").contains(state(jobId))){if(System.nanoTime()>deadline)throw new IllegalStateException("Job이 revision 수명 한도 안에 끝나지 않았습니다: "+jobId);Thread.sleep(100);}
    }

    private ObjectNode turn(JobAdmissionService.Accepted job,String text,String zone,String reference,String source,List<Map<String,String>> refs,AnswerEvalReplay.Turn replayed) {
        String id=job.jobId();var record=SchemaContracts.JSON.createObjectNode();var json=SchemaContracts.JSON;
        record.put("question",text).put("jobId",id).put("conversationId",job.conversationId()).put("timezone",zone).put("referenceTime",reference).put("referenceTimeSource",source);record.set("resourceRefs",json.valueToTree(refs));
        String revision=jdbc().sql("SELECT config_revision FROM gw.job_runtime WHERE job_id=:job").param("job",id).query(String.class).single();
        record.set("revision",json.valueToTree(AnswerEvalRevisions.fingerprint(jdbc(),revision)));
        var classified=observations().workflows.stream().filter(value->value.jobId().equals(id)).findFirst();
        record.set("classification",classified.<JsonNode>map(value->json.valueToTree(value.classification())).orElse(NullNode.getInstance()));
        var captured=context.getBean(AnswerEvalCapture.Store.class).job(id);
        List<com.nori.ai.gateway.core.plan.PlanStep> steps=captured.plans.isEmpty()?List.of():captured.plans.getLast().toolPlan().plan();
        var plan=record.putArray("plan");for(var step:steps)plan.addObject().put("stepId",step.stepId()).put("capabilityId",step.capabilityId()).set("arguments",step.arguments().deepCopy());
        boolean complete=replayed.unused().isEmpty();
        var calls=record.putArray("toolCalls");var remaining=new ArrayList<>(steps);var events=new ArrayList<>(replayed.events());
        for(var row:executions(id)) {
            String capability=(String)row.get("capability_id");var payload=json.readTree((String)row.get("payload"));var kind=kind(capability);
            var call=calls.addObject();call.put("toolExecutionId",(String)row.get("id")).put("capabilityId",capability).put("toolKind",kind.name()).put("status",(String)row.get("status"));
            call.set("errorCode",payload.path("errorCode").isMissingNode()?NullNode.getInstance():payload.get("errorCode"));
            var step=remaining.stream().filter(value->value.capabilityId().equals(capability)).findFirst();step.ifPresent(remaining::remove);
            call.put("planned",step.isPresent());if(step.isPresent())call.put("stepId",step.get().stepId()).set("arguments",step.get().arguments().deepCopy());
            call.put("payloadSha256",AnswerSnapshot.sha((String)row.get("payload")));
            String replaySource;
            switch(kind) {
                case BUSINESS,LOG,TRACE,GIT -> {
                    var event=events.stream().filter(value->value.capabilityId().equals(capability)).findFirst();event.ifPresent(events::remove);
                    // 요청을 보내기 전에 Gateway 안에서 끝난 실행(입력 거절 등)은 외부 자료가 없으므로 그대로 재현된 결과입니다.
                    replaySource=event.map(value->value.source().name()).orElse("NOT_SENT");
                    if(event.isPresent())call.set("requestArguments",event.get().arguments());
                    if(event.isPresent()&&event.get().source()==AnswerEvalReplay.Source.RECORDED)call.put("recordedToolExecutionId",event.get().recordedToolExecutionId());
                    else{call.set("payload",payload);complete&=event.isEmpty();}
                }
                case KNOWLEDGE -> {replaySource=corpus==null?"CORPUS_NOT_SEEDED":"LOCAL_CORPUS";call.set("payload",payload);complete&=corpus!=null;}
                default -> {replaySource="NOT_REPLAYED";call.set("payload",payload);complete=false;}
            }
            call.put("replay",replaySource);
        }
        // 문서 검색은 도구 실행 행이 아니라 근거 준비 단계(documents.search)로 남습니다. 검색 결과는 넣어 둔 색인에서 실제로 다시 계산한 값입니다.
        var searches=record.putArray("documentSearches");
        var stages=captured.prepared.isEmpty()?List.<com.nori.ai.gateway.core.workflow.WorkflowOutcome.Stage>of():captured.prepared.getFirst().outcome().stages().stream().filter(stage->stage.result().capabilityId().equals("documents.search")).toList();
        for(var stage:stages)searches.addObject().put("stepId",stage.stepId()).put("status",stage.result().status().name()).put("count",stage.count());
        var rounds=record.putArray("documentCandidates");
        for(var round:captured.documentRounds){var value=rounds.addObject();value.put("query",round.query());value.set("semantic",hits(round.round().semantic()));value.set("keyword",hits(round.round().keyword()));value.set("identifier",hits(round.round().identifier()));
            var verified=value.putArray("verified");for(var answer:round.round().verified()){var item=verified.addObject();item.put("id",answer.id().toString());item.set("parents",hits(answer.parents()));}}
        if(!stages.isEmpty()||!captured.documentRounds.isEmpty()){record.put("documentReplay",corpus==null?"CORPUS_NOT_SEEDED":"LOCAL_CORPUS");complete&=corpus!=null;}
        else record.putNull("documentReplay");
        // 실행 행 없이 끝난 업무 조회(전송 실패)는 재생 기록에만 남으므로 따로 싣습니다.
        var unmatched=record.putArray("unmatchedReplayEvents");for(var event:events){unmatched.add(json.valueToTree(event));complete&=event.source()==AnswerEvalReplay.Source.RECORDED;}
        var unused=record.putArray("unusedRecordedCalls");for(var call:replayed.unused())unused.addObject().put("toolExecutionId",call.toolExecutionId()).put("capabilityId",call.capabilityId()).set("arguments",call.arguments());
        if(captured.prepared.isEmpty())record.putNull("selectedEvidence");
        else{var prepared=captured.prepared.getLast();var selected=record.putObject("selectedEvidence");selected.set("units",json.valueToTree(prepared.selected().units()));selected.put("truncatedItems",prepared.selected().truncatedItems()).put("sufficient",prepared.sufficient());
            selected.set("businessTargets",json.valueToTree(prepared.businessTargets()));selected.set("codeTargets",json.valueToTree(prepared.codeTargets()));}
        var compositions=record.putArray("compositions");for(var composition:captured.compositions){var value=compositions.addObject();value.set("input",json.valueToTree(composition.input()));value.set("result",json.valueToTree(composition.result()));}
        var audits=jdbc().sql("SELECT status,error_code,timings::text AS timings,token_usage::text AS tokens,versions::text AS versions FROM gw.audit_event WHERE job_id=:job AND event_type='LLM_CALL' ORDER BY id").param("job",id).query().listOfRows();
        record.put("llmCallCount",audits.size());var llm=record.putArray("llmCalls");
        for(var audit:audits){var value=llm.addObject();value.put("status",(String)audit.get("status")).put("errorCode",(String)audit.get("error_code"));for(String key:List.of("timings","tokens","versions"))value.set(key.equals("tokens")?"tokenUsage":key,audit.get(key)==null?NullNode.getInstance():json.readTree((String)audit.get(key)));}
        var observed=record.putArray("llmMessages");for(var call:captured.llmCalls){var value=observed.addObject();value.put("type",call.type().name()).put("elapsedMillis",call.elapsedMillis());value.set("messages",json.valueToTree(call.messages()));}
        var terminal=record.putObject("terminal");var jobRow=jdbc().sql("SELECT status,error_code,created_at::text AS created,started_at::text AS started,terminal_at::text AS ended,(EXTRACT(EPOCH FROM terminal_at-created_at)*1000)::bigint AS total_ms,(EXTRACT(EPOCH FROM terminal_at-started_at)*1000)::bigint AS run_ms FROM gw.job WHERE id=:job").param("job",id).query().singleRow();
        terminal.put("jobStatus",(String)jobRow.get("status")).put("jobErrorCode",(String)jobRow.get("error_code"));
        // 접수부터 종결까지의 시간입니다. 채택 규칙의 지연 p95는 totalMillis로 잽니다.
        var timing=record.putObject("jobTiming");timing.put("createdAt",(String)jobRow.get("created")).put("startedAt",(String)jobRow.get("started")).put("terminalAt",(String)jobRow.get("ended"));
        timing.put("totalMillis",(Long)jobRow.get("total_ms")).put("runMillis",(Long)jobRow.get("run_ms"));
        var results=jdbc().sql("SELECT status,error_code,payload::text AS payload FROM gw.result WHERE job_id=:job").param("job",id).query().listOfRows();
        if(results.isEmpty()){terminal.putNull("resultStatus");terminal.putNull("resultErrorCode");terminal.putNull("payload");terminal.putNull("answer");terminal.putNull("coverage");terminal.putNull("clarification");}
        else{var result=results.getFirst();var payload=json.readTree((String)result.get("payload"));terminal.put("resultStatus",(String)result.get("status")).put("resultErrorCode",(String)result.get("error_code"));terminal.set("payload",payload);
            for(String key:List.of("answer","coverage","clarification"))terminal.set(key,payload.has(key)?payload.get(key):NullNode.getInstance());}
        record.put("replayComplete",complete);return record;
    }
    /** 검색 결과 문단을 임베딩 없이 싣습니다. 부모 문단 본문이 작성기로 가는 근거 단위의 원문입니다. */
    private static ArrayNode hits(List<com.nori.ai.gateway.core.knowledge.DocumentSearch.Hit> hits) {
        var result=SchemaContracts.JSON.createArrayNode();
        for(var hit:hits){var item=result.addObject();item.put("parentId",hit.parent().id().toString()).put("childId",hit.child().id().toString());item.set("location",SchemaContracts.JSON.valueToTree(hit.child().location()));
            item.put("header",hit.child().header()).put("childBody",hit.child().bodyMasked()).put("parentBody",hit.parent().bodyMasked());item.set("permissions",SchemaContracts.JSON.valueToTree(new TreeSet<>(hit.permissions())));}
        return result;
    }
    /** 그 Job이 기록한 도구 실행 행을 기록 시각 순서로 읽습니다. 같은 도구를 병렬로 여러 번 부른 경우 계획 단계와의 짝은 이 순서를 따릅니다. */
    private List<Map<String,Object>> executions(String jobId) {
        return jdbc().sql("SELECT id,capability_id,status,payload::text AS payload FROM gw.tool_execution WHERE job_id=:job ORDER BY created_at,id").param("job",jobId).query().listOfRows();
    }
    /**
     * 녹화한 대화의 요청자입니다. 본인 조회 도구는 요청 Job의 sub를 결과 subject로 돌려주고 근거 변환은 둘이 같아야 받으므로(GroundingInputs),
     * 녹화된 본인 조회 결과가 있으면 그 subject로 접수합니다. 본인 조회 녹화가 없으면 결속할 요청자가 없어 기본 요청자를 씁니다.
     */
    private String recordedActor(AnswerEvalRecording.Question recording) {
        var registry=context.getBean(CapabilityRegistry.class);var subjects=new TreeSet<String>();
        for(var turn:recording.turns())for(var call:turn.calls()) {
            var manifest=registry.find(call.capabilityId()).orElseThrow(()->new IllegalStateException("등록되지 않은 도구입니다: "+call.capabilityId()));
            if(!manifest.authenticatedSelfRead())continue;
            for(var block:call.payload().path("result").path("blocks"))for(var item:block.path("content").path("items")) {
                var subject=item.path("values").path("subject");
                if(!subject.isString()||subject.asString().isBlank())throw new IllegalArgumentException("녹화 본인 조회 결과에 subject가 없습니다: "+recording.id());
                subjects.add(subject.asString());
            }
        }
        if(subjects.size()>1)throw new IllegalArgumentException("녹화 본인 조회 결과의 요청자가 하나가 아닙니다: "+recording.id()+" "+subjects);
        return subjects.isEmpty()?DEFAULT_ACTOR:subjects.first();
    }
    private ToolKind kind(String capability) {
        return context.getBean(CapabilityRegistry.class).find(capability).orElseThrow(()->new IllegalStateException("등록되지 않은 도구입니다: "+capability)).toolKind();
    }
}
