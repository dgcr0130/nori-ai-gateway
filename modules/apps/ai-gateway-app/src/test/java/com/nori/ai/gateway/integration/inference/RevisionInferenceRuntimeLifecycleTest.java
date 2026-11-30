package com.nori.ai.gateway.integration.inference;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import com.nori.ai.gateway.core.job.GenerationSemaphore;
import com.nori.ai.gateway.integration.testing.InferenceFixtures;
import com.nori.ai.gateway.integration.tokenizer.PromptTokenCounter;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 조립 모듈의 기존 시험 의존성으로 실제 추론 자원의 실패 정리를 확인합니다. */
class RevisionInferenceRuntimeLifecycleTest {
    private MockEnvironment environment(){var environment=new MockEnvironment();InferenceFixtures.properties().forEach((key,value)->environment.setProperty(key,value.toString()));return environment;}
    private HuggingFaceTokenizer nativeTokenizer(Object counter){return (HuggingFaceTokenizer)ReflectionTestUtils.getField(ReflectionTestUtils.getField((PromptTokenCounter)counter,"tokenizer"),"tokenizer");}
    @Test void constructorErrorReleasesTheAlreadyAllocatedNativeTokenizer(){
        var allocated=new AtomicReference<HuggingFaceTokenizer>();var failure=new AssertionError("fixture-decorator-error");
        try {
            assertThatThrownBy(()->new RevisionInferenceRuntime(environment(),new GenerationSemaphore(1),(transport,counter)->{
                allocated.set(nativeTokenizer(counter));assertThat(allocated.get().isReleased()).isFalse();throw failure;
            })).isSameAs(failure);
            assertThat(allocated.get()).isNotNull();assertThat(allocated.get().isReleased()).isTrue();
        }finally{if(allocated.get()!=null&&!allocated.get().isReleased())allocated.get().close();}
    }
    @Test void cleanupFailureIsSuppressedAndDoesNotSkipTheNativeTokenizer(){
        var allocated=new AtomicReference<HuggingFaceTokenizer>();var failure=new AssertionError("fixture-decorator-error");var cleanup=new IllegalStateException("fixture-transport-close");
        try(var transports=mockConstruction(PooledInferenceHttpClient.class,(transport,context)->doThrow(cleanup).when(transport).close())){
            assertThatThrownBy(()->new RevisionInferenceRuntime(environment(),new GenerationSemaphore(1),(transport,counter)->{
                allocated.set(nativeTokenizer(counter));throw failure;
            })).isSameAs(failure).hasSuppressedException(cleanup);
            assertThat(transports.constructed()).hasSize(1);verify(transports.constructed().getFirst()).close();
            assertThat(allocated.get()).isNotNull();assertThat(allocated.get().isReleased()).isTrue();
        }finally{if(allocated.get()!=null&&!allocated.get().isReleased())allocated.get().close();}
    }
    @Test void clientCloseFailureDoesNotSkipTheOwnedHttpPoolOrNativeTokenizer(){
        var failure=new AssertionError("fixture-client-close");var cleanup=new IllegalStateException("fixture-transport-close");
        try(var clients=mockConstruction(SpringAiOpenAiInferenceClient.class,(client,context)->doThrow(failure).when(client).close());
            var transports=mockConstruction(PooledInferenceHttpClient.class,(transport,context)->doThrow(cleanup).when(transport).close())){
            var runtime=new RevisionInferenceRuntime(environment(),new GenerationSemaphore(1));
            var nativeTokenizer=(HuggingFaceTokenizer)ReflectionTestUtils.getField(runtime.tokenizer,"tokenizer");
            try{
                assertThatThrownBy(runtime::close).isSameAs(failure).hasSuppressedException(cleanup);
                assertThat(clients.constructed()).hasSize(1);verify(clients.constructed().getFirst()).close();
                assertThat(transports.constructed()).hasSize(1);verify(transports.constructed().getFirst()).close();
                assertThat(nativeTokenizer.isReleased()).isTrue();
            }finally{if(!nativeTokenizer.isReleased())nativeTokenizer.close();}
        }
    }
}
