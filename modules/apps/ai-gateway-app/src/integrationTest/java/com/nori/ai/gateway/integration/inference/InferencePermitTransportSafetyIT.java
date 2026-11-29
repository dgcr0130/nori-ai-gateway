package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.app.inference.OllamaEndpointStub;
import com.nori.ai.gateway.app.job.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferencePermitPort;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.integration.testing.InferenceFixtures;
import com.openai.core.RequestOptions;
import com.openai.core.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

/** app 모듈에서 실제 DB/Job 회수와 adapter 내부 송신 경계를 함께 검사합니다. */
class InferencePermitTransportSafetyIT extends P09QueueSupport {
    private record Binding(InferencePermitRepository port,InferencePermitPort.Request request,InferencePermitPort.Permit permit,JobScopeRecord job) {}
    private Binding reserve(String url){
        pauses().hold(com.nori.ai.gateway.app.hooks.PausePointRegistry.Point.DISPATCH_HOLD,"*");
        var config=context.getBean(RuntimeConfigRepository.class);String revision=UUID.randomUUID().toString(),document=config.revisionDocument(config.snapshot().revision());String hash=com.nori.ai.gateway.core.result.AnswerSnapshot.sha(SchemaContracts.canonicalize(document));
        config.prepare(new RuntimeConfigRepository.Revision(revision,hash,document,"fixture","pipeline","job","commit",hash,"c".repeat(64),hash,hash,"fixture-v2",1,5,60,180,Map.of("ENDPOINT:transport",1L,"GROUP:transport",1L)));
        context.getBean(RuntimeConfigRegistry.class).prepare(revision);assertThat(config.begin(revision,revision,config.snapshot().version(),revision,null)).isTrue();assertThat(config.activateTarget(revision,0,new RuntimeConfigRepository.Ack(revision,0,revision,"c".repeat(64),"a".repeat(64)))).isTrue();
        admit("actor","transport",Set.of());var job=context.getBean(TransactionTemplate.class).execute(tx->context.getBean(QueueJobRepository.class).claimBatch("old-instance",Duration.ofSeconds(30),clock().instant(),1)).getFirst();
        var endpoint=new InferencePermitPort.Endpoint("transport","transport","isolated-transport",url,1,1);
        var token=new CancellationToken();var callContext=new InferenceCallContext("TC",InferenceCallContext.OwnerKind.JOB,job.jobId(),job.execution(),token,InferenceCallContext.Purpose.CLASSIFY);
        var request=new InferencePermitPort.Request(UUID.randomUUID(),job.execution().instanceId(),revision,"fixture-model",callContext,List.of(endpoint),Duration.ofSeconds(60));
        var port=new InferencePermitRepository(jdbc(),context.getBean(TransactionTemplate.class));port.enqueue(request);return new Binding(port,request,port.tryAcquire(request).orElseThrow(),job);
    }
    private static HttpRequest request(String url){return request(url,()->{});}
    private static HttpRequest request(String url,Runnable beforeBody){
        byte[] bytes="{\"model\":\"qwen3:4b\",\"messages\":[{\"role\":\"user\",\"content\":\"질문\"}],\"max_tokens\":2048,\"stream\":false}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var body=new HttpRequestBody(){public void writeTo(java.io.OutputStream output){beforeBody.run();try{output.write(bytes);}catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}}public String contentType(){return "application/json";}public long contentLength(){return bytes.length;}public boolean repeatable(){return false;}public void close(){}};
        return HttpRequest.builder().method(HttpMethod.POST).baseUrl(url).addPathSegments("chat","completions").body(body).build();
    }
    @Test void ownerRecoveryDoesNotPretendToFenceAnArmedPausedSenderAndLateJobWritesRemainRejected()throws Exception{
        var remoteFinish=new CountDownLatch(1);try(var server=new OllamaEndpointStub(received->{try{remoteFinish.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return new OllamaEndpointStub.Json(200,OllamaEndpointStub.completion("응답",10));});var workers=Executors.newVirtualThreadPerTaskExecutor()){
            String url=server.baseUrl()+"/v1";var binding=reserve(url);try(var port=binding.port();var http=new PooledInferenceHttpClient(new InferenceEndpointConfig(InferenceFixtures.settings(url)),1)){
                var armed=new CountDownLatch(1);var resume=new CountDownLatch(1);var handle=new InferenceCallHandle(port,binding.permit());
                // owner 전체 정지를 모델링하므로 heartbeat/취소 등록이 gate를 먼저 닫는 양성 경로를 의도적으로 사용하지 않습니다.
                var old=workers.submit(()->{try(handle){handle.arm(binding.request().context().cancellation());try(var response=http.execute(request(url,()->{armed.countDown();try{resume.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}),RequestOptions.none(),handle)){assertThat(response.statusCode()).isEqualTo(200);}return true;}});
                try{assertThat(armed.await(5,TimeUnit.SECONDS)).isTrue();assertThat(server.count("/v1/chat/completions")).isZero();
                    jdbc().sql("UPDATE gw.job_runtime SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id").param("id",binding.job().jobId()).update();context.getBean(WorkerLeaseManager.class).recoverExpired();assertThat(state(binding.job().jobId())).isEqualTo("FAILED");
                    assertThat(jdbc().sql("SELECT state FROM gw.inference_call WHERE call_id=:id").param("id",binding.permit().id()).query(String.class).single()).isEqualTo("HELD_UNKNOWN");assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='GROUP:transport'").query(Long.class).single()).isOne();
                    var waiting=new InferencePermitPort.Request(UUID.randomUUID(),"new-instance",binding.permit().revision(),"fixture-model",InferenceCallContext.operation("TC",InferenceCallContext.OwnerKind.READINESS,new CancellationToken(),InferenceCallContext.Purpose.READINESS),binding.request().endpoints(),Duration.ofSeconds(60));port.enqueue(waiting);assertThat(port.tryAcquire(waiting)).isEmpty();port.abandon(waiting);
                    resume.countDown();await(()->server.count("/v1/chat/completions")==1);assertThat(jdbc().sql("SELECT held_count FROM gw.inference_call WHERE call_id=:id").param("id",binding.permit().id()).query(Integer.class).single()).isOne();
                    assertThat(context.getBean(JobTerminalCommitter.class).commit(binding.job().execution(),TerminalSpec.outcome(JobStatus.SUCCEEDED,ResultStatus.SUCCESS,null,Map.of()))).isFalse();
                    remoteFinish.countDown();assertThat(old.get(10,TimeUnit.SECONDS)).isTrue();assertThat(jdbc().sql("SELECT held_count FROM gw.inference_call WHERE call_id=:id").param("id",binding.permit().id()).query(Integer.class).single()).isZero();assertThat(state(binding.job().jobId())).isEqualTo("FAILED");
                    assertThat(port.finish(binding.permit(),true,true,false)).isFalse();
                }finally{resume.countDown();remoteFinish.countDown();}
            }
        }finally{remoteFinish.countDown();}
    }
    @Test void closingThePreSendGateProvesNoRequestCanReachHttpAndReturnsTheReservationOnce()throws Exception{
        try(var server=new OllamaEndpointStub()){
            String url=server.baseUrl()+"/v1";var binding=reserve(url);try(var port=binding.port();var http=new PooledInferenceHttpClient(new InferenceEndpointConfig(InferenceFixtures.settings(url)),1)){
                var handle=new InferenceCallHandle(port,binding.permit());handle.arm(binding.request().context().cancellation());handle.abort();
                assertThatThrownBy(()->http.execute(request(url),RequestOptions.none(),handle)).isInstanceOf(IllegalStateException.class);handle.close();handle.close();
                assertThat(server.count("/v1/chat/completions")).isZero();assertThat(jdbc().sql("SELECT held_count FROM gw.inference_call WHERE call_id=:id").param("id",binding.permit().id()).query(Integer.class).single()).isZero();
                assertThat(port.finish(binding.permit(),true,false,true)).isFalse();context.getBean(JobCancellationService.class).cancel(scope("actor"),binding.job().jobId());
            }
        }
    }
}
