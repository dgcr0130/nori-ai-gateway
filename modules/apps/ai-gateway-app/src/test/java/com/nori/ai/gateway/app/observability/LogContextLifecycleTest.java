package com.nori.ai.gateway.app.observability;

import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import static org.assertj.core.api.Assertions.*;

class LogContextLifecycleTest {
    @Test void reusedThreadRestoresMdcAfterFailureAndNestedCancellation()throws Exception{
        try(var executor=Executors.newSingleThreadExecutor()){
            executor.submit(()->MDC.put("ownerSystem","original")).get();
            try(var ignored=LogContext.open(Map.of("jobId","first","ownerSystem","TC"))){
                var action=LogContext.capture(()->{assertThat(MDC.get("jobId")).isEqualTo("first");try(var nested=LogContext.open(Map.of("jobId","nested"))){throw new CancellationException();}});
                assertThatThrownBy(()->executor.submit(action).get()).isInstanceOf(ExecutionException.class);
            }
            assertThat(executor.submit(()->MDC.getCopyOfContextMap()).get()).containsExactlyEntriesOf(Map.of("ownerSystem","original"));
            executor.submit(MDC::clear).get();assertThat(executor.submit(()->MDC.getCopyOfContextMap()).get()).isNull();
        }
    }
}
