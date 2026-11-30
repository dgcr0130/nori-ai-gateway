package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.GenerationSemaphore;
import com.nori.ai.gateway.integration.tokenizer.*;
import org.springframework.core.env.Environment;

/** revision 참조 수명에 묶인 모델·계수·전송 묶음입니다. 전역 permit 라우터는 동일 접점에서 연결합니다. */
public final class RevisionInferenceRuntime implements AutoCloseable {
    private final InferenceModelConfiguration models=new InferenceModelConfiguration();
    public final LlmSettings settings;
    public final HfTokenizerCounter tokenizer;
    public final PromptTokenCounter counter;
    public final SpringAiOpenAiInferenceClient client;
    public RevisionInferenceRuntime(Environment environment,GenerationSemaphore sharedGeneration){
        this(environment,sharedGeneration,(transport,counter)->transport);
    }
    public RevisionInferenceRuntime(Environment environment,GenerationSemaphore sharedGeneration,java.util.function.BiFunction<ChatTransport,PromptTokenCounting,ChatTransport> decorator){
        this(environment,sharedGeneration,decorator,null,null);
    }
    public RevisionInferenceRuntime(Environment environment,GenerationSemaphore sharedGeneration,java.util.function.BiFunction<ChatTransport,PromptTokenCounting,ChatTransport> decorator,String revision,com.nori.ai.gateway.core.port.InferencePermitPort permits){
        this(environment,sharedGeneration,decorator,revision,permits,null);
    }
    public RevisionInferenceRuntime(Environment environment,GenerationSemaphore sharedGeneration,java.util.function.BiFunction<ChatTransport,PromptTokenCounting,ChatTransport> decorator,String revision,com.nori.ai.gateway.core.port.InferencePermitPort permits,String inferenceIdentity){
        settings=LlmSettings.load(environment);var endpoint=new InferenceEndpointConfig(environment);
        tokenizer=new HfTokenizerCounter(settings);
        SpringAiOpenAiInferenceClient allocatedClient=null;
        try{
            var renderer=new ConfiguredChatTemplateRenderer(settings.tokenCounting().template());counter=new PromptTokenCounter(renderer,tokenizer);
            var selected=ModelProfileSettings.selected(environment);
            var truncation=selected==null?new TruncationDetector():TruncationDetector.fromUsage(selected.generation().usage());
            var preflight=new PreCallBudgetAssert(counter,settings.policy(),tokenizer::countText);
            var openai=models.inferenceOpenAiClient(endpoint);
            allocatedClient=new SpringAiOpenAiInferenceClient(decorator.apply(models.springAiChatTransport(models.openAiChatModel(openai,endpoint,settings.policy()),renderer),counter),
                models.configuredEmbeddingModel(openai,endpoint,environment),preflight,truncation,sharedGeneration,endpoint,environment);
            if(permits!=null)allocatedClient.durable(environment,revision,permits,inferenceIdentity);
            client=allocatedClient;
        }catch(RuntimeException|Error failure){
            if(allocatedClient!=null)cleanup(failure,allocatedClient::close);
            cleanup(failure,models::destroy);cleanup(failure,tokenizer::close);throw failure;
        }
    }
    /** 먼저 발생한 실패를 보존하고 나머지 소유 자원도 각각 정리합니다. */
    private static Throwable cleanup(Throwable failure,Runnable close){
        try{close.run();}catch(RuntimeException|Error cleanup){if(failure==null)return cleanup;if(failure!=cleanup)failure.addSuppressed(cleanup);}return failure;
    }
    @Override public void close(){
        var failure=cleanup(null,client::close);failure=cleanup(failure,models::destroy);failure=cleanup(failure,tokenizer::close);
        if(failure instanceof RuntimeException runtime)throw runtime;if(failure instanceof Error error)throw error;
    }
}
