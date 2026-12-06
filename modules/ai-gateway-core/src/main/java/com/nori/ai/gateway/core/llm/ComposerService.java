package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.CallType;
import com.nori.ai.gateway.core.budget.ChatMessage;
import com.nori.ai.gateway.core.budget.PromptDraft;
import com.nori.ai.gateway.core.budget.PromptReducer;
import com.nori.ai.gateway.core.budget.TokenBudgetPolicy;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.ErrorCode;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.ComposerOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import tools.jackson.databind.node.ObjectNode;

/**
 * Response Composer 서술(SPEC §14.5 설정된 작성 예산, §14.6 ②, §22.3). 입력은 Gateway가 선택한 마스킹 근거 전체 단위이고
 * Source 원문은 user 메시지의 자료 구획에만 둔다. 입력 조립 순서는 호출자 sanitizer 적용분 → {@link PromptReducer} → 관찰 → Client 내부 예산 assert 다.
 * 모델이 작성한 문장은 고치거나 지우거나 서버 문장으로 바꾸지 않고 그대로 답변으로 돌려준다. 추론 실패는 {@link ComposerOutcome} 으로 돌려준다.
 */
public final class ComposerService {
    /** 재시도 요지(분류 재시도와 같은 형식, 직전 출력 원문은 다시 싣지 않는다). */
    static final String RETRY_PREFIX = "직전 출력이 무효다(오류: ", RETRY_SUFFIX = "). 지정된 출력 형식과 토큰 상한을 지켜 다시 답한다.";

    /** 근거 하나의 결정론 요약. 호출자가 마스킹을 마친 값만 넣는다. 인용 표기 id 는 목록 순서의 {@code e1…eN} 이다. */
    public record EvidenceDigest(String sourceType, String eventTime, String observedAt) {
        public EvidenceDigest { Objects.requireNonNull(sourceType, "sourceType"); }
    }

    /**
     * 요구 근거 하나의 서버 수집 상태(SPEC §28.8, Plan §16.3 R4): 근거 코드·상태·근거 단계 ID·현재 READ 가 제공하지 않는 요청 항목. 원문·PII 는 없다.
     * 근거 계획이 없는 실행은 비어 있으며 그때 data 구획에 coverage 를 싣지 않는다.
     */
    public record CoverageDigest(String need, String status, List<String> sources, List<String> missingItems,
            @com.fasterxml.jackson.annotation.JsonIgnore com.nori.ai.gateway.core.workflow.EvidenceCoverage.Requirement requirement) {
        public CoverageDigest(String need,String status,List<String> sources,List<String> missingItems){this(need,status,sources,missingItems,null);}
        public CoverageDigest { Objects.requireNonNull(need); Objects.requireNonNull(status); sources = List.copyOf(sources); missingItems = List.copyOf(missingItems); }
    }

    /**
     * Composer 입력. 모든 문자열은 호출자가 ContentSanitizer 를 적용한 값이다.
     * @param toolResults 단계 결과(축소 4단계의 필수 필드 투영 포함)
     * @param logSummary 결정론 Log Summarizer 요약(없으면 빈 문자열)
     */
    public record Input(List<EvidenceDigest> evidence, List<PromptDraft.ToolResult> toolResults, String logSummary, List<String> rawLogLines, String question, List<CoverageDigest> coverage, Optional<String> selectedData, Optional<ClassificationService.HistoryPair> matchedHistory) {
        public Input(List<EvidenceDigest> evidence,List<PromptDraft.ToolResult> tools,String summary,List<String> lines,String question,List<CoverageDigest> coverage,Optional<String> selectedData) {
            this(evidence,tools,summary,lines,question,coverage,selectedData,Optional.empty());
        }
        public Input(List<EvidenceDigest> evidence,List<PromptDraft.ToolResult> tools,String summary,List<String> lines,String question,List<CoverageDigest> coverage) {
            this(evidence,tools,summary,lines,question,coverage,Optional.empty());
        }
        public Input(List<EvidenceDigest> evidence, List<PromptDraft.ToolResult> toolResults, String logSummary, List<String> rawLogLines, String question) {
            this(evidence, toolResults, logSummary, rawLogLines, question, List.of());
        }
        public Input {
            evidence = List.copyOf(evidence); toolResults = List.copyOf(toolResults); rawLogLines = List.copyOf(rawLogLines); coverage = List.copyOf(coverage);Objects.requireNonNull(selectedData);Objects.requireNonNull(matchedHistory);
            Objects.requireNonNull(logSummary, "logSummary"); Objects.requireNonNull(question, "question");
        }
        @Override public String toString() { return "ComposerInput[보호됨]"; }
    }

    /**
     * {@code narrative} 는 {@link ComposerOutcome#COMPOSED} 일 때만 있다. 사실 답변의 answer는 모델이 쓴 문장을 그대로 담는다.
     * {@code reductionSteps} 는 적용한 축소 단계와 전후 토큰 수(원문 없음)다.
     */
    public record Result(ComposerOutcome outcome, Optional<String> narrative, int calls, List<PromptReducer.Step> reductionSteps,Optional<GroundedAnswer> answer) {
        public Result(ComposerOutcome outcome,Optional<String> narrative,int calls,List<PromptReducer.Step> steps){this(outcome,narrative,calls,steps,Optional.empty());}
        public Result {
            Objects.requireNonNull(outcome, "outcome"); Objects.requireNonNull(narrative, "narrative"); reductionSteps = List.copyOf(reductionSteps); Objects.requireNonNull(answer, "answer");
            if (outcome == ComposerOutcome.NOT_INVOKED || narrative.isPresent() != (outcome == ComposerOutcome.COMPOSED)) throw new IllegalArgumentException("서술 결과 조합이 잘못되었습니다");
        }
        @Override public String toString() { return "ComposerResult[" + outcome + "]"; }
    }

    private final InferenceClient inference;
    private final PromptReducer reducer;
    private final TokenBudgetPolicy.CallBudget budget;
    private final int evidenceTokens;
    private final AnswerTokenCounting answers;
    private final ExpiryCheckpoint expiry;
    private final LlmCallObserver observer;
    private final LlmCallAudit audit;
    private final String systemPrompt;
    private final String groundedPrompt;
    private final String configurationSha256;
    public String configurationSha256(){return configurationSha256;}

    public ComposerService(InferenceClient inference, PromptReducer reducer, TokenBudgetPolicy policy, AnswerTokenCounting answers, ExpiryCheckpoint expiry,
            LlmCallObserver observer, LlmCallAudit audit, String systemPrompt) {
        this(inference,reducer,policy,answers,expiry,observer,audit,systemPrompt,fingerprint(systemPrompt,policy));
    }
    public ComposerService(InferenceClient inference,PromptReducer reducer,TokenBudgetPolicy policy,AnswerTokenCounting answers,ExpiryCheckpoint expiry,LlmCallObserver observer,LlmCallAudit audit,String systemPrompt,String configurationSha256) {
        this(inference,reducer,policy,answers,expiry,observer,audit,systemPrompt,configurationSha256,GroundedFacts.prompt());
    }
    public ComposerService(InferenceClient inference,PromptReducer reducer,TokenBudgetPolicy policy,AnswerTokenCounting answers,ExpiryCheckpoint expiry,LlmCallObserver observer,LlmCallAudit audit,String systemPrompt,String configurationSha256,String groundedPrompt) {
        this.groundedPrompt=Objects.requireNonNull(groundedPrompt);
        this.configurationSha256=Objects.requireNonNull(configurationSha256);
        this.inference = Objects.requireNonNull(inference, "inference");
        this.reducer = Objects.requireNonNull(reducer, "reducer");
        this.budget = Objects.requireNonNull(policy, "policy").budget(CallType.COMPOSER);
        this.evidenceTokens = policy.evidenceTokens();
        this.answers = Objects.requireNonNull(answers, "answers");
        this.expiry = Objects.requireNonNull(expiry, "expiry");
        this.observer = Objects.requireNonNull(observer, "observer");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.systemPrompt = Objects.requireNonNull(systemPrompt, "systemPrompt");
        if (systemPrompt.isBlank() || systemPrompt.indexOf('\r') >= 0) throw new IllegalArgumentException("서술 프롬프트 형식이 잘못되었습니다");
    }

    public Result compose(JobContext job, Input input) {
        // 취소면 Prompt 조립도 하지 않는다.
        expiry.assertLive(job.cancellation());
        if(input.selectedData().isPresent())return composeGrounded(job,input);
        var draft = new PromptDraft(systemPrompt, "boundSystem: " + job.scope().boundSystem().name(), List.of(), List.of(), input.logSummary(),
            input.rawLogLines(), input.toolResults(), input.question());
        var reduction = reducer.reduce(CallType.COMPOSER, draft, value -> messages(value,input.evidence(),input.coverage()));
        if (!reduction.withinBudget()) return failed(ComposerOutcome.INPUT_BUDGET_EXCEEDED, 0, reduction.steps());
        String data = reduction.messages().getLast().content();
        // 이후 검색 단계가 선택한 근거도 설정한 상한을 넘겨 전송할 수 없습니다. 질문은 줄이지 않습니다.
        try {
            String evidence = ClassificationService.canonical(SchemaContracts.JSON.readTree(data).path("data"));
            if (answers.count(evidence) > evidenceTokens) return failed(ComposerOutcome.INPUT_BUDGET_EXCEEDED, 0, reduction.steps());
        } catch (IllegalArgumentException uncountable) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ComposerService.class.getName()),"COMPOSER_SERVICE_FAILED",uncountable); return failed(ComposerOutcome.LLM_UNAVAILABLE, 0, reduction.steps()); }
        List<ChatMessage> messages = reduction.messages();
        StructuredOutput output=null;
        int calls = 0;
        for (int attempt = 0; attempt < 2; attempt++) {
            expiry.assertLive(job.cancellation());
            InferenceClient.ChatOutcome outcome;
            try (var scope = observer.open(job.jobId(), CallType.COMPOSER, messages)) {
                outcome = inference.chatScoped(CallType.COMPOSER, messages, budget.requestMaxTokens(), com.nori.ai.gateway.core.job.InferenceCallContext.job(job.scope(),job.cancellation(),com.nori.ai.gateway.core.job.InferenceCallContext.Purpose.COMPOSER), output);
            }
            String failure = outcome instanceof InferenceClient.Completed answered ? AnswerCheck.failure(answered, budget, answers) : null;
            // 시도마다 같은 축소 단계(첫 조립 기준)를 함께 남긴다. 재시도 입력 계수는 Client 의 호출 직전 계수다.
            audit.record(LlmCallAudit.attempt(job.scope(), job.conversationId(), job.jobId(), CallType.COMPOSER, budget.requestMaxTokens(), outcome,
                failure == null ? null : ErrorCode.LLM_UNAVAILABLE, reduction.steps()));
            expiry.assertLive(job.cancellation());
            if (outcome instanceof InferenceClient.BudgetExceeded) return failed(ComposerOutcome.INPUT_BUDGET_EXCEEDED, calls, reduction.steps());
            calls++;
            if (outcome instanceof InferenceClient.CallFailed) return failed(ComposerOutcome.LLM_UNAVAILABLE, calls, reduction.steps());
            var completed = (InferenceClient.Completed) outcome;
            if (failure == null) return new Result(ComposerOutcome.COMPOSED, Optional.of(completed.content()), calls, reduction.steps());
            List<ChatMessage> retry = new ArrayList<>(reduction.messages());
            retry.add(new ChatMessage(ChatMessage.Role.USER, RETRY_PREFIX + AnswerCheck.retryCode(failure) + RETRY_SUFFIX));
            messages = List.copyOf(retry);
        }
        return failed(ComposerOutcome.LLM_UNAVAILABLE, calls, reduction.steps());
    }

    private static String fingerprint(String systemPrompt,TokenBudgetPolicy policy) {
        var values=java.util.Map.of("helpPrompt",systemPrompt,"budget",policy.budget(CallType.COMPOSER),"evidenceTokens",policy.evidenceTokens(),
            "groundedPrompt",GroundedFacts.prompt(),"groundedSchema",SchemaContracts.parse(GroundedFacts.output(1).schema()));
        return com.nori.ai.gateway.core.result.AnswerSnapshot.sha(SchemaContracts.canonicalize(SchemaContracts.JSON.writeValueAsString(values)));
    }
    private record Grounded(List<com.nori.ai.gateway.core.workflow.EvidenceUnit> units,String data,StructuredOutput output,PromptReducer.Reduction reduction) {}

    /** 근거 부족으로 생략해도 질문·필수 지시의 예산 초과는 자료 부족으로 바꾸지 않습니다. */
    public boolean groundedQuestionFits(JobContext job) {
        expiry.assertLive(job.cancellation());
        return fits(grounded(job,job.requestInput().maskedQuestion(),List.of(),Optional.empty(),List.of()));
    }
    public boolean fitsGrounded(JobContext job,List<com.nori.ai.gateway.core.workflow.EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history) {
        return fitsGrounded(job,units,history,List.of());
    }
    public boolean fitsGrounded(JobContext job,List<com.nori.ai.gateway.core.workflow.EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history,List<CoverageDigest> coverage) {
        try {return fits(grounded(job,job.requestInput().maskedQuestion(),units,history,coverage));}
        catch(IllegalArgumentException invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ComposerService.class.getName()),"COMPOSER_SERVICE_FAILED",invalid);return false;}
    }
    private boolean fits(Grounded value) {return value.reduction().withinBudget()&&answers.count(value.data())<=evidenceTokens&&answers.count(value.output().schema())<=evidenceTokens;}
    private Grounded grounded(JobContext job,String question,List<com.nori.ai.gateway.core.workflow.EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history,List<CoverageDigest> coverage) {
        String data=GroundedFacts.data(question,units,history,coverage);var output=GroundedFacts.output(units.size());
        var draft=new PromptDraft(groundedPrompt,"boundSystem: "+job.scope().boundSystem().name(),List.of(),List.of(),"",List.of(),List.of(),question);
        var reduction=reducer.reduce(CallType.COMPOSER,draft,value->List.of(new ChatMessage(ChatMessage.Role.SYSTEM,groundedPrompt+"\nboundSystem: "+job.scope().boundSystem().name()),new ChatMessage(ChatMessage.Role.USER,data)));
        return new Grounded(List.copyOf(units),data,output,reduction);
    }
    private Grounded selectedGrounded(JobContext job,Input input) {
            String original=input.selectedData().orElseThrow();SchemaContracts.canonicalize(original);
            var root=SchemaContracts.JSON.readTree(original);if(!root.isObject()||root.size()!=1||!root.path("evidence").isArray())throw new IllegalArgumentException();
            var values=root.get("evidence").deepCopy();for(int i=0;i<values.size();i++) {
                var value=values.get(i);if(!value.isObject()||value.path("number").asInt()!=i+1||!value.path("id").asString().equals("e"+(i+1)))throw new IllegalArgumentException();
                ((ObjectNode)value).remove("id");((ObjectNode)value).remove("number");
            }
            var units=SchemaContracts.JSON.convertValue(values,new tools.jackson.core.type.TypeReference<List<com.nori.ai.gateway.core.workflow.EvidenceUnit>>(){});
            if(!com.nori.ai.gateway.core.evidence.EvidenceJson.write(root).equals(com.nori.ai.gateway.core.workflow.EvidenceSelection.json(units)))throw new IllegalArgumentException();
            return grounded(job,input.question(),units,input.matchedHistory(),input.coverage());
    }
    /** 근거 답변은 모델이 쓴 문장을 그대로 답변으로 사용합니다. 문장을 검사해 지우거나 서버 문장으로 바꾸지 않습니다. */
    private Result composeGrounded(JobContext job,Input input) {
        final Grounded prepared;
        try {prepared=selectedGrounded(job,input);}
        catch(IllegalArgumentException invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ComposerService.class.getName()),"COMPOSER_SERVICE_FAILED",invalid);observer.diagnostic(job.jobId(),CallType.COMPOSER,LlmDiagnostic.COMPOSE_SELECTION);return failed(ComposerOutcome.LLM_UNAVAILABLE,0,List.of());}
        try {
            if(answers.count(prepared.output().schema())>evidenceTokens){observer.diagnostic(job.jobId(),CallType.COMPOSER,LlmDiagnostic.OUTPUT_CONSTRAINT_BUDGET);return failed(ComposerOutcome.INPUT_BUDGET_EXCEEDED,0,prepared.reduction().steps());}
            if(!fits(prepared))return failed(ComposerOutcome.INPUT_BUDGET_EXCEEDED,0,prepared.reduction().steps());
        }catch(IllegalArgumentException uncountable){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ComposerService.class.getName()),"COMPOSER_SERVICE_FAILED",uncountable);return failed(ComposerOutcome.LLM_UNAVAILABLE,0,prepared.reduction().steps());}
        expiry.assertLive(job.cancellation());InferenceClient.ChatOutcome outcome;
        try(var observed=observer.open(job.jobId(),CallType.COMPOSER,prepared.reduction().messages())) {
            outcome=inference.chatScoped(CallType.COMPOSER,prepared.reduction().messages(),budget.requestMaxTokens(),com.nori.ai.gateway.core.job.InferenceCallContext.job(job.scope(),job.cancellation(),com.nori.ai.gateway.core.job.InferenceCallContext.Purpose.COMPOSER),prepared.output());
        }
        String failure=outcome instanceof InferenceClient.Completed completed?AnswerCheck.failure(completed,budget,answers):null;
        audit.record(LlmCallAudit.attempt(job.scope(),job.conversationId(),job.jobId(),CallType.COMPOSER,budget.requestMaxTokens(),outcome,failure==null?null:ErrorCode.LLM_UNAVAILABLE,prepared.reduction().steps()));
        expiry.assertLive(job.cancellation());
        if(outcome instanceof InferenceClient.BudgetExceeded)return failed(ComposerOutcome.INPUT_BUDGET_EXCEEDED,0,prepared.reduction().steps());
        if(!(outcome instanceof InferenceClient.Completed completed)||failure!=null)return failed(ComposerOutcome.LLM_UNAVAILABLE,1,prepared.reduction().steps());
        var sentences=sentences(completed.content(),prepared.units().size());
        if(sentences.isEmpty()){observer.diagnostic(job.jobId(),CallType.COMPOSER,LlmDiagnostic.SENTENCE_JSON);return failed(ComposerOutcome.LLM_UNAVAILABLE,1,prepared.reduction().steps());}
        var answer=GroundedAnswerAssembly.assemble(sentences.get(),prepared.units());
        return new Result(ComposerOutcome.COMPOSED,Optional.of(answer.text()),1,prepared.reduction().steps(),Optional.of(answer));
    }
    /**
     * 요청한 출력 형식({@code sentences[].text}, {@code sentences[].factIds})에서 문장 본문을 그대로 꺼냅니다.
     * 근거 번호는 전송한 근거 범위 안의 것만 인용으로 연결하며 문장 본문은 바꾸지 않습니다. 형식이 아니면 비어 있습니다.
     */
    private static Optional<List<GroundedAnswer.Sentence>> sentences(String content,int facts) {
        final tools.jackson.databind.JsonNode root;
        try {root=SchemaContracts.JSON.readTree(content);}
        catch(RuntimeException invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ComposerService.class.getName()),"COMPOSER_OUTPUT_NOT_JSON",invalid);return Optional.empty();}
        if(root==null||!root.path("sentences").isArray()||root.get("sentences").isEmpty())return Optional.empty();
        var result=new ArrayList<GroundedAnswer.Sentence>();
        for(var row:root.get("sentences")) {
            if(!row.path("text").isString()||row.path("text").asString().isBlank())return Optional.empty();
            var numbers=new TreeSet<Integer>();
            for(var id:row.path("factIds")) {
                String value=id.asString("");
                if(!value.matches("e[1-9][0-9]{0,8}"))continue;
                int number=Integer.parseInt(value.substring(1));if(number<=facts)numbers.add(number);
            }
            result.add(new GroundedAnswer.Sentence(row.get("text").asString(),List.copyOf(numbers)));
        }
        return Optional.of(List.copyOf(result));
    }

    /** system = 고정 지시 + boundSystem 제약, user = 질문과 data 구획(canonical JSON). 같은 draft 는 같은 메시지를 만든다. */
    static List<ChatMessage> messages(PromptDraft draft, List<EvidenceDigest> evidence) { return messages(draft, evidence, List.of()); }

    static List<ChatMessage> messages(PromptDraft draft, List<EvidenceDigest> evidence, List<CoverageDigest> coverage) {
        ObjectNode user = SchemaContracts.JSON.createObjectNode();
        user.put("question", draft.currentQuestion());
        ObjectNode data = user.putObject("data");
        var digests = data.putArray("evidence");
        for (int i = 0; i < evidence.size(); i++) {
            var item = digests.addObject().put("id", "e" + (i + 1)).put("sourceType", evidence.get(i).sourceType());
            item.put("eventTime", evidence.get(i).eventTime()); item.put("observedAt", evidence.get(i).observedAt());
        }
        var history = data.putArray("history");
        for (var turn : draft.history()) history.addObject().put("user", turn.user()).put("assistant", turn.assistant());
        var chunks = data.putArray("ragChunks");
        for (var chunk : draft.ragChunks()) chunks.addObject().put("id", chunk.id()).put("text", chunk.text());
        data.put("logSummary", draft.logSummary());
        var lines = data.putArray("rawLogLines"); draft.rawLogLines().forEach(lines::add);
        var tools = data.putArray("toolResults");
        for (var tool : draft.toolResults()) tools.addObject().put("ref", tool.ref()).put("text", tool.text());
        if (!coverage.isEmpty()) {
            var needs = data.putArray("coverage");
            for (var value : coverage) {
                var item = needs.addObject().put("need", value.need()).put("status", value.status());
                var sources = item.putArray("sources"); value.sources().forEach(sources::add);
                var missing = item.putArray("missingItems"); value.missingItems().forEach(missing::add);
            }
        }
        return List.of(new ChatMessage(ChatMessage.Role.SYSTEM, draft.systemPrompt() + "\n" + draft.boundSystemConstraint()),
            new ChatMessage(ChatMessage.Role.USER, ClassificationService.canonical(user)));
    }

    private static Result failed(ComposerOutcome outcome, int calls, List<PromptReducer.Step> steps) {
        return new Result(outcome, Optional.empty(), calls, steps);
    }
}
