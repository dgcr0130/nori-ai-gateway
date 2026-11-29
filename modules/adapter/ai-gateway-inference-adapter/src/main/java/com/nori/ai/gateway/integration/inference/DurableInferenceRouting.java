package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.llm.StructuredOutput;
import com.nori.ai.gateway.core.port.*;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.*;
import com.openai.core.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.locks.LockSupport;
import org.springframework.core.env.Environment;

/** 역할별 불변 프로필·endpoint pool과 호출별 durable handle을 결속합니다. */
final class DurableInferenceRouting implements InferenceClient,AutoCloseable {
    private record EndpointRuntime(InferencePermitPort.Endpoint reference,InferenceEndpointConfig config,PooledInferenceHttpClient pool) {}
    private final InferencePermitPort permits;
    private final InferenceWaitCoordinator waiting;
    private final Environment environment;
    private final String requestedRevision;
    private final String inferenceIdentity;
    private volatile String boundRevision;
    private final String instance=UUID.randomUUID().toString();
    private final ModelProfileSettings.Selected selected;
    private final ModelProfileSettings.Document document;
    private final LlmSettings settings;
    private final PreCallBudgetAssert budget;
    private final TruncationDetector truncation;
    private final java.util.function.UnaryOperator<ChatTransport> decorator;
    private final com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer renderer;
    private final Map<String,EndpointRuntime> endpoints=new HashMap<>();
    private final List<InferencePermitPort.Endpoint> generation,embedding;
    private final Set<String> contractChecked=java.util.concurrent.ConcurrentHashMap.newKeySet(),unavailable=java.util.concurrent.ConcurrentHashMap.newKeySet();
    DurableInferenceRouting(Environment environment,String revision,InferencePermitPort permits,PreCallBudgetAssert budget,TruncationDetector truncation,java.util.function.UnaryOperator<ChatTransport> decorator){
        this(environment,revision,permits,budget,truncation,decorator,null);
    }
    DurableInferenceRouting(Environment environment,String revision,InferencePermitPort permits,PreCallBudgetAssert budget,TruncationDetector truncation,java.util.function.UnaryOperator<ChatTransport> decorator,String inferenceIdentity){
        this.decorator=decorator;this.environment=environment;this.requestedRevision=revision!=null?revision:environment.getProperty("ai.gateway.runtime.configRevision");this.inferenceIdentity=inferenceIdentity!=null?inferenceIdentity:com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(ModelProfileSettings.inferenceIdentity(environment));this.permits=permits;this.budget=budget;this.truncation=truncation;
        selected=Objects.requireNonNull(ModelProfileSettings.selected(environment),"영속 추론은 정본 프로필이 필요합니다");document=ModelProfileSettings.document(environment);settings=ModelProfileSettings.settings(selected);
        renderer=new com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer(settings.tokenCounting().template());
        try{generation=configure(document.generation(),false);embedding=configure(document.embedding(),true);}catch(RuntimeException failure){endpoints.values().forEach(endpoint->endpoint.pool().close());throw failure;}
        waiting=new InferenceWaitCoordinator(permits);
    }
    private List<InferencePermitPort.Endpoint> configure(ModelProfileSettings.Role role,boolean embed){
        var result=new ArrayList<InferencePermitPort.Endpoint>();
        for(var endpoint:role.endpoints()){
            var group=document.resourceGroups().get(endpoint.resourceGroup());if(group==null||group.maxConcurrentRequests()<1||endpoint.maxConcurrentRequests()<1)throw new IllegalArgumentException("추론 정원이 잘못되었습니다");
            var reference=new InferencePermitPort.Endpoint(endpoint.id(),endpoint.resourceGroup(),group.physicalResourceId(),endpoint.baseUrl(),endpoint.maxConcurrentRequests(),group.maxConcurrentRequests());
            var target=new LlmSettings(endpoint.baseUrl(),settings.generationModel(),settings.embeddingModel(),settings.temperature(),settings.contextTokens(),embed?selected.embedding().requestTimeout():settings.requestTimeout(),endpoint.apiKeyFile(),settings.tokenCounting(),settings.budgets(),settings.evidenceTokens(),settings.generationConcurrency());
            var config=InferenceEndpointConfig.fromSettings(target,endpoint);
            if(endpoints.putIfAbsent(endpoint.id(),new EndpointRuntime(reference,config,new PooledInferenceHttpClient(config,endpoint.maxConcurrentRequests())))!=null)throw new IllegalArgumentException("중복 추론 endpoint입니다");result.add(reference);
        }
        return List.copyOf(result);
    }
    private String revision(){
        if(boundRevision!=null)return boundRevision;
        return boundRevision=permits.bindRevision(requestedRevision,inferenceIdentity);
    }
    private InferenceCallHandle acquire(InferenceCallContext context,boolean embed){
        return acquire(context,embed,(embed?embedding:generation).stream().filter(endpoint->!unavailable.contains(endpoint.id())).toList());
    }
    private InferenceCallHandle acquire(InferenceCallContext context,boolean embed,List<InferencePermitPort.Endpoint> candidates){
        Duration limit=embed?selected.embedding().requestTimeout():selected.generation().requestTimeout();
        var request=new InferencePermitPort.Request(UUID.randomUUID(),context.execution()==null?instance:context.execution().instanceId(),revision(),embed?selected.embedding().revision():selected.generation().revision(),context,candidates,context.cancellation().remaining(limit),(embed?selected.embedding().id():selected.generation().id())+":"+(embed?"EMBEDDING":"GENERATION"));
        long until=System.nanoTime()+request.remaining().toNanos();
        boolean handed=false;
        try{
            permits.enqueue(request);
            if(context.purpose()==InferenceCallContext.Purpose.READINESS){var reserved=permits.tryAcquire(request);if(reserved.isEmpty())throw new CapacityBusy();handed=true;return new InferenceCallHandle(permits,reserved.get(),waiting::wake);}
            var future=waiting.register(request);
            for(;;){
                if(Thread.currentThread().isInterrupted()||context.cancellation().reason().isPresent()||System.nanoTime()-until>=0)throw new IllegalStateException("추론 실행권 대기가 취소되거나 만료되었습니다");
                try{var permit=future.get(Math.max(1,Math.min(Duration.ofMillis(100).toNanos(),until-System.nanoTime())),java.util.concurrent.TimeUnit.NANOSECONDS);var handle=new InferenceCallHandle(permits,permit,waiting::wake);handed=true;return handle;}
                catch(java.util.concurrent.TimeoutException pending){continue;}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("추론 대기가 중단되었습니다");}
                catch(java.util.concurrent.ExecutionException failed){throw new IllegalStateException("추론 대기를 완료할 수 없습니다");}
            }
        }finally{waiting.remove(request.id());if(!handed)permits.abandon(request);}
    }

    private static final class CapacityBusy extends RuntimeException {}
    private SpringAiOpenAiInferenceClient client(InferenceCallHandle handle,Duration left){
        var endpoint=endpoints.get(handle.permit.endpoint().id());
        HttpClient bound=new HttpClient(){
            public HttpResponse execute(HttpRequest request,RequestOptions options){return endpoint.pool().execute(request,options,handle);}
            public java.util.concurrent.CompletableFuture<HttpResponse> executeAsync(HttpRequest request,RequestOptions options){throw new UnsupportedOperationException();}
            public void close(){}
        };
        var transport=new InferenceModelConfiguration.SingleAttemptHttpClient(bound,endpoint.config().apiKey(),left);
        var sdk=new OpenAIClientImpl(ClientOptions.builder().httpClient(transport).baseUrl(endpoint.config().sdkBaseUrl()).apiKey(InferenceModelConfiguration.NO_AUTH_PLACEHOLDER).maxRetries(0).logLevel(LogLevel.OFF).timeout(InferenceModelConfiguration.timeout(endpoint.config().settings().requestTimeout())).build());
        var models=new InferenceModelConfiguration();
        var client=new SpringAiOpenAiInferenceClient(decorator.apply(models.springAiChatTransport(models.openAiChatModel(sdk,endpoint.config(),settings.policy()),renderer)),models.openAiEmbeddingModel(sdk,endpoint.config()),budget,truncation,new GenerationSemaphore(Integer.MAX_VALUE),endpoint.config());client.embeddingProfile(selected.embedding());return client;
    }
    @Override public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){return chat(type,messages,max,new CancellationToken(),null);}
    @Override public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,CancellationToken token,StructuredOutput output){return chatScoped(type,messages,max,InferenceCallContext.operation("SYSTEM",InferenceCallContext.OwnerKind.READINESS,token,type==CallType.CLASSIFY?InferenceCallContext.Purpose.CLASSIFY:InferenceCallContext.Purpose.COMPOSER),output);}
    @Override public ChatOutcome chatScoped(CallType type,List<ChatMessage> messages,int max,InferenceCallContext context,StructuredOutput output){
        return chat(type,messages,max,context,output,null);
    }
    private ChatOutcome chat(CallType type,List<ChatMessage> messages,int max,InferenceCallContext context,StructuredOutput output,List<InferencePermitPort.Endpoint> candidates){
        var checked=budget.check(type,messages,max,output);if(checked instanceof PreCallBudgetAssert.Exceeded)return ChatOutcome.budgetExceeded(checked.count());
        long start=System.nanoTime();
        try(var handle=candidates==null?acquire(context,false):acquire(context,false,candidates)){
            var token=context.cancellation();token.register(handle);
            try{var call=remaining(context,start,selected.generation().requestTimeout());handle.arm(call);return traced(client(handle,call.remaining(selected.generation().requestTimeout())).chat(type,messages,max,call,output),metadata(context,handle));}finally{token.completed(handle);waiting.wake();}
        }catch(RuntimeException failure){return new CallFailed(failure instanceof CapacityBusy?FailureReason.BUSY:context.cancellation().reason().isPresent()||Thread.currentThread().isInterrupted()?FailureReason.INTERRUPTED:FailureReason.TRANSPORT,failure.getClass().getName(),Duration.ofNanos(System.nanoTime()-start),checked.count(),metadata(context,null));}
    }
    private CallMetadata metadata(InferenceCallContext context,InferenceCallHandle handle){
        String revision=handle!=null?handle.permit.revision():context.execution()!=null?context.execution().configRevision():boundRevision;
        if(revision==null)return null;return new CallMetadata(handle==null?null:handle.permit.id(),handle==null?null:handle.permit.endpoint().id(),handle==null?null:handle.permit.endpoint().group(),revision,selected.generation().id(),selected.generation().revision(),handle!=null&&handle.mayHaveSent());
    }
    private static ChatOutcome traced(ChatOutcome outcome,CallMetadata metadata){
        if(outcome instanceof Completed value)return new Completed(value.content(),value.finishReason(),value.promptTokens(),value.completionTokens(),value.latency(),value.inputTokens(),metadata);
        if(outcome instanceof CallFailed value)return new CallFailed(value.reason(),value.errorClass(),value.latency(),value.inputTokens(),metadata);return outcome;
    }
    @Override public List<float[]> embed(List<String> inputs){return embed(inputs,InferenceCallContext.operation("SYSTEM",InferenceCallContext.OwnerKind.INDEX,new CancellationToken(),InferenceCallContext.Purpose.INDEX_EMBEDDING));}
    @Override public List<float[]> embed(List<String> inputs,InferenceCallContext context){
        return embed(inputs,context,null);
    }
    private List<float[]> embed(List<String> inputs,InferenceCallContext context,List<InferencePermitPort.Endpoint> candidates){
        if(inputs.isEmpty())return List.of();selected.embedding().validateInputs(inputs);
        long start=System.nanoTime();
        try(var handle=candidates==null?acquire(context,true):acquire(context,true,candidates)){
            var token=context.cancellation();token.register(handle);
            try{var call=remaining(context,start,selected.embedding().requestTimeout());handle.arm(call);var vectors=client(handle,call.remaining(selected.embedding().requestTimeout())).embed(inputs);selected.embedding().validateVectors(inputs.size(),vectors);handle.responseEnded();if(call.remaining(selected.embedding().requestTimeout()).isZero())throw new EmbeddingFailed(FailureReason.INTERRUPTED,null);return vectors;}finally{token.completed(handle);}
        }catch(EmbeddingFailed failure){throw failure;}catch(RuntimeException failure){throw new EmbeddingFailed(failure instanceof CapacityBusy?FailureReason.BUSY:context.cancellation().reason().isPresent()?FailureReason.INTERRUPTED:FailureReason.TRANSPORT,failure.getClass().getName());}
    }
    private static CancellationToken remaining(InferenceCallContext context,long start,Duration limit){
        long nanos=limit.toNanos()-(System.nanoTime()-start);if(nanos<=0)throw new IllegalStateException("추론 호출 기한이 만료되었습니다");
        Duration left=context.cancellation().remaining(Duration.ofNanos(nanos));var token=new CancellationToken();token.deadline(java.time.Instant.now().plus(left),java.time.Clock.systemUTC());token.ownership(context.cancellation()::assertLive);return token;
    }
    OpenAiReadinessProbe.Observation prepare(){return prepare(null);}
    /** 준비 요청은 제공된 operation 취소/기한 안에서 공정 대기하며 주기 점검은 busy를 즉시 관측합니다. */
    OpenAiReadinessProbe.Observation prepare(CancellationToken operation){
        boolean busy=false;
        for(boolean embed:List.of(false,true))for(var endpoint:embed?embedding:generation){
            if(operation!=null)operation.assertLive();
            if(!metadata(endpoint,embed,operation)){unavailable.add(endpoint.id());continue;}
            if(contractChecked.contains(endpoint.id())){unavailable.remove(endpoint.id());continue;}
            var context=InferenceCallContext.operation("SYSTEM",InferenceCallContext.OwnerKind.READINESS,operation==null?new CancellationToken():operation,operation==null?InferenceCallContext.Purpose.READINESS:InferenceCallContext.Purpose.PREPARE);
            try{
                boolean ready;
                if(embed){embed(List.of("준비 확인"),context,List.of(endpoint));ready=true;}
                else {var answer=chat(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"응답")),settings.policy().budget(CallType.CLASSIFY).requestMaxTokens(),context,null,List.of(endpoint));
                    if(answer instanceof CallFailed failed&&failed.reason()==FailureReason.BUSY){busy=true;continue;}
                    ready=answer instanceof Completed completed&&completed.finishReason().equals("stop")&&!completed.content().isBlank();}
                if(ready){contractChecked.add(endpoint.id());unavailable.remove(endpoint.id());}else unavailable.add(endpoint.id());
            }catch(EmbeddingFailed failure){if(failure.reason()==FailureReason.BUSY)busy=true;else unavailable.add(endpoint.id());}
        }
        boolean ready=generation.stream().anyMatch(e->contractChecked.contains(e.id())&&!unavailable.contains(e.id()))&&embedding.stream().anyMatch(e->contractChecked.contains(e.id())&&!unavailable.contains(e.id()));
        return new OpenAiReadinessProbe.Observation(ready?OpenAiReadinessProbe.State.READY:busy?OpenAiReadinessProbe.State.BUSY:OpenAiReadinessProbe.State.INFERENCE_UNAVAILABLE,ready||busy?OpenAiReadinessProbe.Reason.NONE:OpenAiReadinessProbe.Reason.ENDPOINT_ERROR,ready?selected.embedding().dimensions():null);
    }
    private boolean metadata(InferencePermitPort.Endpoint endpoint,boolean embed,CancellationToken operation){
        var runtime=endpoints.get(endpoint.id());var request=HttpRequest.builder().method(HttpMethod.GET).baseUrl(runtime.config().readinessUri().toString()).build();
        Duration timeout=operation==null?runtime.config().settings().requestTimeout():operation.remaining(runtime.config().settings().requestTimeout());
        HttpClient transport=operation==null?runtime.pool():new HttpClient(){public HttpResponse execute(HttpRequest value,RequestOptions options){return runtime.pool().executeMetadata(value,options,operation);}public java.util.concurrent.CompletableFuture<HttpResponse> executeAsync(HttpRequest value,RequestOptions options){throw new UnsupportedOperationException();}public void close(){}};
        try(var response=new InferenceModelConfiguration.SingleAttemptHttpClient(transport,runtime.config().apiKey(),timeout).execute(request,RequestOptions.none())){
            if(operation!=null)operation.assertLive();
            if(response.statusCode()!=200)return false;var root=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(response.body().readAllBytes());
            String expected=embed?selected.embedding().serverModel():selected.generation().serverModel();return root.path("data").isArray()&&root.path("data").valueStream().anyMatch(model->expected.equals(model.path("id").asText()));
        }catch(Exception failure){return false;}
    }
    @Override public void close(){waiting.close();endpoints.values().forEach(endpoint->endpoint.pool().close());}
}
