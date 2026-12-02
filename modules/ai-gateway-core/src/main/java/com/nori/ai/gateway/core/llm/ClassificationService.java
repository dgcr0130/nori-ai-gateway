package com.nori.ai.gateway.core.llm;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.ErrorCode;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import tools.jackson.databind.JsonNode;
import java.util.*;
/** 현재 대화의 접근 가능한 쌍만 넣고 한 번 호출합니다. 무효 출력의 재시도는 없습니다. */
public final class ClassificationService {
    public record Request(VerifiedSystemScope scope,String conversationId,String jobId,CancellationToken cancellation,JobRequestInput input) {}
    public record HistoryPair(String question,String answer) {}
    /** @param examples 소유 시스템 설정의 분류 선례. 현재 공개된 의도만으로 이뤄진 선례 중 가까운 것을 모델에 보입니다. */
    public record Context(RegistryView tools,List<HistoryPair> history,Map<String,String> glossary,int historyPairs,List<CitedHistoryContext.Pair> references,List<ClassificationIntent> intents,List<ClassificationExamples.Example> examples){
        public Context(RegistryView tools,List<HistoryPair> history,Map<String,String> glossary,int historyPairs){this(tools,history,glossary,historyPairs,List.of(),List.of());}
        public Context(RegistryView tools,List<HistoryPair> history,Map<String,String> glossary,int historyPairs,List<CitedHistoryContext.Pair> references){this(tools,history,glossary,historyPairs,references,List.of());}
        public Context(RegistryView tools,List<HistoryPair> history,Map<String,String> glossary,int historyPairs,List<CitedHistoryContext.Pair> references,List<ClassificationIntent> intents){this(tools,history,glossary,historyPairs,references,intents,List.of());}
        public Context{intents=ClassificationIntent.checked(intents);history=List.copyOf(history);glossary=Map.copyOf(glossary);references=List.copyOf(references);examples=List.copyOf(examples);if(historyPairs<0||historyPairs>4||references.size()>4)throw new IllegalArgumentException("대화 쌍 상한이 잘못되었습니다");}
    }
    /** 모델에 보이는 선례 수입니다. */
    static final int EXAMPLES=4;
    @FunctionalInterface public interface ContextSource {Context load(Request request);}
    public sealed interface Result permits Classified,Rejected,Unavailable,BudgetExceeded{int calls();}
    public record Classified(Classification classification,int calls)implements Result{}
    public record Rejected(ErrorCode code,int calls,List<String> fields)implements Result{public Rejected{fields=List.copyOf(fields);}}
    public record Unavailable(int calls)implements Result{}
    public record BudgetExceeded(int calls)implements Result{}
    private final InferenceClient inference;private final TokenBudgetPolicy policy;private final AnswerTokenCounting answers;private final PromptTokenCounting counter;
    private final ExpiryCheckpoint expiry;private final LlmCallObserver observer;private final LlmCallAudit audit;private final String prompt;private final ContextSource source;private final ClassificationExamples precedents;
    /** 선례 벡터를 다른 서비스와 나누지 않고 선례를 한 건씩 임베딩하는 단독 서비스입니다. */
    public ClassificationService(InferenceClient inference,TokenBudgetPolicy policy,AnswerTokenCounting answers,PromptTokenCounting counter,ExpiryCheckpoint expiry,LlmCallObserver observer,LlmCallAudit audit,String prompt,ContextSource source){
        this(inference,policy,answers,counter,expiry,observer,audit,prompt,source,new ClassificationExamples(1));
    }
    /** @param precedents 선례 벡터 보관소. 같은 임베딩 모델을 쓰는 서비스들이 함께 쓰며 운영 묶음은 만들 때 선례 벡터를 미리 채웁니다. */
    public ClassificationService(InferenceClient inference,TokenBudgetPolicy policy,AnswerTokenCounting answers,PromptTokenCounting counter,ExpiryCheckpoint expiry,LlmCallObserver observer,LlmCallAudit audit,String prompt,ContextSource source,ClassificationExamples precedents){
        this.inference=inference;this.policy=policy;this.answers=answers;this.counter=counter;this.expiry=expiry;this.observer=observer;this.audit=audit;this.prompt=Objects.requireNonNull(prompt);this.source=source;this.precedents=Objects.requireNonNull(precedents);
    }
    public Result classify(Request request){
        expiry.assertLive(request.cancellation());var context=source.load(request);if(!context.tools().ownerSystem().equals(request.scope().boundSystem()))throw new IllegalArgumentException("분류 시스템 결속이 다릅니다");
        var history=new ArrayList<>(context.history());while(history.size()>context.historyPairs())history.removeFirst();
        List<ChatMessage> messages;List<ClassificationExamples.Example> examples;
        // 선례를 고르는 임베딩이 실패하면 선례 없이 분류하지 않고 분류를 실패시킵니다.
        try{examples=examples(request,context);}
        catch(InferenceClient.EmbeddingFailed unavailable){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ClassificationService.class.getName()),"CLASSIFICATION_EXAMPLES_UNAVAILABLE",unavailable);expiry.assertLive(request.cancellation());return new Unavailable(0);}
        // 이력은 선례 없이 예산에 맞춥니다. 선례는 남은 예산에 가까운 것부터 들어가는 만큼만 붙이므로 선례 때문에 이력이 빠지거나 분류가 실패하지 않습니다.
        for(;;){messages=messages(request,context,history,List.of());int tokens=counter.count(messages);if(fits(tokens))break;if(history.isEmpty()){try(var observed=observer.open(request.jobId(),CallType.CLASSIFY,messages)){audit.record(LlmCallAudit.attempt(request.scope(),request.conversationId(),request.jobId(),CallType.CLASSIFY,policy.budget(CallType.CLASSIFY).requestMaxTokens(),InferenceClient.ChatOutcome.budgetExceeded(tokens),ErrorCode.INPUT_BUDGET_EXCEEDED,List.of()));}return new BudgetExceeded(0);}history.removeFirst();}
        for(int shown=examples.size();shown>0;shown--){var withExamples=messages(request,context,history,examples.subList(0,shown));if(fits(counter.count(withExamples))){messages=withExamples;break;}}
        var visible=ClassificationIntent.visible(context.intents(),context.tools());
        var baseOutput=ClassificationOutputSchema.create(visible,candidates(request,context,history),candidates(request,context,history,false),intent->selfRead(intent,context));
        var references=retainedReferences(context,request.input().maskedQuestion(),history);
        var output=references.isEmpty()?baseOutput:CitedHistoryContext.output(baseOutput,request.input().maskedQuestion(),references);
        if(answers.count(output.schema())>policy.budget(CallType.CLASSIFY).inputLimit()) {
            observer.diagnostic(request.jobId(),CallType.CLASSIFY,LlmDiagnostic.OUTPUT_CONSTRAINT_BUDGET);
            try(var observed=observer.open(request.jobId(),CallType.CLASSIFY,messages)) {
                audit.record(LlmCallAudit.attempt(request.scope(),request.conversationId(),request.jobId(),CallType.CLASSIFY,policy.budget(CallType.CLASSIFY).requestMaxTokens(),InferenceClient.ChatOutcome.budgetExceeded(counter.count(messages)),ErrorCode.INPUT_BUDGET_EXCEEDED,List.of()));
            }
            return new BudgetExceeded(0);
        }
        InferenceClient.ChatOutcome outcome;try(var observed=observer.open(request.jobId(),CallType.CLASSIFY,messages)){outcome=inference.chatScoped(CallType.CLASSIFY,messages,policy.budget(CallType.CLASSIFY).requestMaxTokens(),InferenceCallContext.job(request.scope(),request.cancellation(),InferenceCallContext.Purpose.CLASSIFY),output);}
        Result result;
        if(outcome instanceof InferenceClient.BudgetExceeded)result=new BudgetExceeded(0);
        else if(outcome instanceof InferenceClient.CallFailed)result=new Unavailable(1);
        else{
            var completed=(InferenceClient.Completed)outcome;
            if(AnswerCheck.failure(completed,policy.budget(CallType.CLASSIFY),answers)!=null){
                observer.diagnostic(request.jobId(),CallType.CLASSIFY,LlmDiagnostic.CLASSIFY_ANSWER_CHECK);
                result=new Rejected(ErrorCode.CONTRACT_INVALID,1,List.of());
            }else try{
                if(references.isEmpty())result=decode(completed.content(),request,context,history);
                else {
                    var projected=CitedHistoryContext.decode(ClassificationOutputSchema.compatible(baseOutput),request.input().maskedQuestion(),references,
                        request.input().selectedResourceRefs().stream().map(ResourceRef::ref).collect(java.util.stream.Collectors.toSet()),completed.content());
                    result=decode(projected.classificationJson(),request,context,history);
                    if(result instanceof Classified classified) {
                        var value=classified.classification();
                        if(projected.reference().isPresent()&&value.needs().stream().anyMatch(need->context.intents().stream().noneMatch(intent->intent.id().equals(need.intent())&&intent.documentSearch()&&intent.toolIds().isEmpty()&&intent.taskType()==TaskType.KNOWLEDGE_QUERY)))throw invalid();
                        result=new Classified(new Classification(value.taskType(),value.toolCalls(),value.targets(),value.timeWindow(),value.searchQuery(),value.retryQuery(),projected.reference(),value.needs()),1);
                    }
                }
            }
            catch(InvalidOutput invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ClassificationService.class.getName()),"CLASSIFICATION_SERVICE_FAILED",invalid);observer.diagnostic(request.jobId(),CallType.CLASSIFY,invalid.reason);result=new Rejected(ErrorCode.CONTRACT_INVALID,1,List.of());}
            catch(RuntimeException invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ClassificationService.class.getName()),"CLASSIFICATION_SERVICE_FAILED",invalid);observer.diagnostic(request.jobId(),CallType.CLASSIFY,LlmDiagnostic.CLASSIFY_SHAPE);result=new Rejected(ErrorCode.CONTRACT_INVALID,1,List.of());}
        }
        var debug=System.getLogger(ClassificationService.class.getName());
        if(debug.isLoggable(System.Logger.Level.DEBUG))debug.log(System.Logger.Level.DEBUG,"CLASSIFICATION_CONTEXT job={0} retainedPairs={1} refsSha={2} historySourceJob={3}",
            request.jobId(),history.size(),com.nori.ai.gateway.core.result.AnswerSnapshot.sha(SchemaContracts.JSON.writeValueAsString(CitedHistoryContext.modelReferences(references))),
            result instanceof Classified classified?classified.classification().historyReference().map(ref->ref.pair().sourceJobId()).orElse("NONE"):"NONE");
        audit.record(LlmCallAudit.attempt(request.scope(),request.conversationId(),request.jobId(),CallType.CLASSIFY,policy.budget(CallType.CLASSIFY).requestMaxTokens(),outcome,result instanceof Rejected rejected?rejected.code():null,List.of()));
        expiry.assertLive(request.cancellation());return result;
    }
    private List<ChatMessage> messages(Request request,Context context,List<HistoryPair> history,List<ClassificationExamples.Example> examples){
        var user=SchemaContracts.JSON.createObjectNode().put("question",request.input().maskedQuestion());user.set("context",modelContext(request.input()));
        user.set("historyPairs",SchemaContracts.JSON.valueToTree(history));user.set("glossary",SchemaContracts.JSON.valueToTree(context.glossary()));
        var intents=user.putArray("intents");for(var intent:ClassificationIntent.visible(context.intents(),context.tools())){var item=intents.addObject().put("id",intent.id()).put("description",intent.description());var acts=item.putArray("acts");intent.acts().forEach(acts::add);}
        user.set("subjectCandidates",SchemaContracts.JSON.valueToTree(candidates(request,context,history)));
        var references=retainedReferences(context,request.input().maskedQuestion(),history);
        if(!references.isEmpty())user.set("historyReferences",SchemaContracts.JSON.valueToTree(CitedHistoryContext.modelReferences(references)));
        if(!examples.isEmpty()){
            var values=user.putArray("examples");var acts=context.intents().stream().collect(java.util.stream.Collectors.toMap(ClassificationIntent::id,ClassificationIntent::acts));
            for(var example:examples){var item=values.addObject().put("question",example.question());var needs=item.putArray("needs");
                for(var need:example.needs()){var value=needs.addObject().put("act",exampleAct(need,acts.get(need.intent()))).put("intent",need.intent());
                    // 선례 질문에 적힌 식별자만 대상으로 보입니다. 이력·선택 설비로 정한 대상과 null 은 그 선례의 이력 없이 따라 할 수 없어 뺍니다.
                    if(need.subject()!=null&&example.question().contains(need.subject()))value.put("subject",need.subject());}}
        }
        return List.of(new ChatMessage(ChatMessage.Role.SYSTEM,references.isEmpty()?prompt:CitedHistoryContext.classificationPrompt(prompt)),new ChatMessage(ChatMessage.Role.USER,SchemaContracts.JSON.writeValueAsString(user)));
    }
    /** 분류 입력 토큰 수가 분류 호출 예산(입력 한도·문맥 창) 안인지 봅니다. */
    private boolean fits(int tokens){return policy.violations(CallType.CLASSIFY,tokens,policy.budget(CallType.CLASSIFY).requestMaxTokens()).isEmpty();}
    /** 선례 need 의 동작입니다. 선언된 act 를 쓰고, 생략됐으면 의도의 유일한 동작을 씁니다. 동작이 여럿인 의도의 생략은 설정 오류입니다. */
    private static String exampleAct(ClassificationExamples.Need need,List<String> acts){
        if(need.act()!=null){if(!acts.contains(need.act()))throw new IllegalStateException("분류 선례 동작이 의도와 맞지 않습니다: "+need.intent()+" "+need.act());return need.act();}
        if(acts.size()!=1)throw new IllegalStateException("동작이 여럿인 의도의 분류 선례에 동작이 없습니다: "+need.intent());
        return acts.getFirst();
    }
    /** 지금 고를 수 있는 의도만으로 이뤄진 선례 중 현재 질문과 뜻이 가장 가까운 것을 고릅니다. 고를 수 없는 의도를 답으로 보이지 않습니다. */
    private List<ClassificationExamples.Example> examples(Request request,Context context){
        var visible=ClassificationIntent.visible(context.intents(),context.tools()).stream().map(ClassificationIntent::id).collect(java.util.stream.Collectors.toSet());
        var usable=context.examples().stream().filter(example->example.needs().stream().allMatch(need->visible.contains(need.intent()))).toList();
        return precedents.nearest(inference,usable,request.input().maskedQuestion(),EXAMPLES,InferenceCallContext.job(request.scope(),request.cancellation(),InferenceCallContext.Purpose.QUERY_EMBEDDING));
    }
    private static List<String> candidates(Request request,Context context,List<HistoryPair> history){
        boolean codeTerms=ClassificationIntent.visible(context.intents(),context.tools()).stream().anyMatch(intent->intent.subjectKind()==ClassificationIntent.SubjectKind.CODE_TERM);
        return candidates(request,context,history,codeTerms);
    }
    private static List<String> candidates(Request request,Context context,List<HistoryPair> history,boolean codeTerms){
        var tools=new LinkedHashSet<String>();context.tools().capabilities().forEach(tool->{tools.add(tool.toolId());tools.add(tool.capabilityId());});
        context.intents().forEach(intent->tools.addAll(intent.toolIds()));
        return ClassificationSubjects.candidates(request.input(),history,tools,codeTerms);
    }
    static List<CitedHistoryContext.Pair> retainedReferences(Context context,String question,List<HistoryPair> retained) {
        if(!CitedHistoryContext.referential(question))return List.of();
        int dropped=context.history().size()-retained.size();
        return context.references().stream().filter(ref->{int index=ref.ref().charAt(1)-'1';return index>=dropped&&index<context.history().size()
            &&retained.get(index-dropped).equals(new HistoryPair(ref.question(),ref.answer()));}).toList();
    }
    static String canonical(JsonNode node) { return SchemaContracts.canonicalize(SchemaContracts.JSON.writeValueAsString(node)); }
    static JsonNode modelContext(JobRequestInput input){var node=SchemaContracts.JSON.createObjectNode();Object raw=input.requestFields().get("context");Map<?,?> values=raw instanceof Map<?,?> map?map:Map.of();for(String field:List.of("timezone","referenceTime","timeWindow"))node.set(field,SchemaContracts.JSON.valueToTree(values.get(field)));node.set("resourceRefs",SchemaContracts.JSON.valueToTree(input.selectedResourceRefs()));return node;}
    private Result decode(String json,Request request,Context context,List<HistoryPair> history){
        var mapper=SchemaContracts.JSON.rebuild().enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
        final JsonNode node;
        try{node=mapper.readTree(json);SchemaContracts.canonicalize(json);}catch(RuntimeException invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ClassificationService.class.getName()),"CLASSIFICATION_SERVICE_FAILED",invalid);throw invalid(LlmDiagnostic.CLASSIFY_JSON);}
        keys(node,Set.of("needs"));
        var values=node.get("needs");if(!values.isArray()||values.isEmpty()||values.size()>4)throw invalid();
        var candidates=candidates(request,context,history);
        var eqpCandidates=candidates(request,context,history,false);
        var historySubject=ClassificationSubjects.historySubject(request.input(),history).filter(eqpCandidates::contains);
        var visible=ClassificationIntent.visible(context.intents(),context.tools());
        var needs=new ArrayList<Classification.Need>();var selected=new ArrayList<ClassificationIntent>();
        var targets=new LinkedHashSet<ResourceRef>();var missing=new LinkedHashSet<String>();
        for(var value:values){
            // 저장된 구 응답은 읽되 새 응답의 요구 문구는 앞뒤 공백을 뺀 토큰이 현재 질문에 순서대로 모두 있어야 하며, 아래에서 원문 구간으로 맞춥니다.
            // 동작은 판단 순서용이라 정해진 이름이기만 하면 되고 의도 선택을 제한하지 않습니다.
            boolean hasRequest=value.has("request"),hasAct=value.has("act");if(hasAct&&!hasRequest)throw invalid();
            keys(value,hasAct?Set.of("act","intent","subject","request"):hasRequest?Set.of("intent","subject","request"):Set.of("intent","subject"));String id=string(value.get("intent"),128);
            String requestText=hasRequest?string(value.get("request"),1000).strip():null;
            if(requestText!=null&&(requestText.isEmpty()||!ClassificationRequestSpans.alignable(request.input().maskedQuestion(),requestText)))throw invalid(LlmDiagnostic.CLASSIFY_SHAPE);
            if(hasAct&&!ClassificationIntent.ACTS.contains(string(value.get("act"),32)))throw invalid(LlmDiagnostic.CLASSIFY_SHAPE);
            var intent=visible.stream().filter(i->i.id().equals(id)).findFirst().orElseThrow(()->invalid(LlmDiagnostic.CLASSIFY_TOOL));
            String subject=value.get("subject").isNull()?null:string(value.get("subject"),256);
            if(subject!=null&&selfRead(intent,context))throw invalid(LlmDiagnostic.CLASSIFY_TARGET);
            boolean codeTerm=intent.subjectKind()==ClassificationIntent.SubjectKind.CODE_TERM;
            if(subject!=null&&!(codeTerm?candidates:eqpCandidates).contains(subject))throw invalid(LlmDiagnostic.CLASSIFY_TARGET);
            // 대상이 필요한 설비 의도를 대상 없이 골랐어도 이전 대화가 가리킨 설비가 하나뿐이면 그 설비입니다. 여럿이거나 없으면 되묻습니다.
            if(subject==null&&intent.subjectRequired()&&intent.subjectKind()==ClassificationIntent.SubjectKind.EQP)subject=historySubject.orElse(null);
            if(intent.subjectKind()==ClassificationIntent.SubjectKind.SCENARIO_KIND||intent.subjectRequired()&&subject==null)missing.add(intent.subjectField());
            if(!codeTerm&&subject!=null&&(intent.subjectRequired()||intent.documentSearch()))targets.add(new ResourceRef("EQP",subject));
            needs.add(new Classification.Need(id,subject,requestText));selected.add(intent);
        }
        var spans=ClassificationRequestSpans.align(request.input().maskedQuestion(),needs.stream().map(Classification.Need::request).toList()).orElseThrow(()->invalid(LlmDiagnostic.CLASSIFY_SHAPE));
        for(int i=0;i<needs.size();i++)needs.set(i,new Classification.Need(needs.get(i).intent(),needs.get(i).subject(),spans.get(i)));
        if(!missing.isEmpty()){observer.diagnostic(request.jobId(),CallType.CLASSIFY,LlmDiagnostic.CLASSIFY_MISSING_INPUT);return new Rejected(ErrorCode.PLAN_INVALID,1,List.copyOf(missing));}
        String search=request.input().maskedQuestion();for(var need:needs)if(need.subject()!=null&&!search.contains(need.subject()))search+=" "+need.subject();
        String retry=context.glossary().isEmpty()?search:search+" "+String.join(" ",new TreeMap<>(context.glossary()).values());
        return new Classified(new Classification(ClassificationIntent.taskType(selected),List.of(),List.copyOf(targets),Map.of(),search,retry,Optional.empty(),needs),1);
    }
    /** 인증된 본인 정보만 읽는 의도는 대상을 받지 않습니다. */
    private static boolean selfRead(ClassificationIntent intent,Context context){return intent.toolIds().stream().map(context.tools()::find).flatMap(Optional::stream).anyMatch(com.nori.ai.gateway.core.registry.CapabilityManifest::authenticatedSelfRead);}
    private static void keys(JsonNode node,Set<String> keys){if(node==null||!node.isObject()||!Set.copyOf(node.propertyNames()).equals(keys))throw invalid();}
    private static String string(JsonNode node,int max){if(node==null||!node.isString()||node.asString().isEmpty()||node.asString().codePointCount(0,node.asString().length())>max)throw invalid();return node.asString();}
    private static InvalidOutput invalid(){return invalid(LlmDiagnostic.CLASSIFY_SHAPE);}
    private static InvalidOutput invalid(LlmDiagnostic reason){return new InvalidOutput(reason);}
    private static final class InvalidOutput extends RuntimeException {
        final LlmDiagnostic reason;
        InvalidOutput(LlmDiagnostic reason){super("분류 출력 계약이 잘못되었습니다",null,false,false);this.reason=reason;}
    }
}
