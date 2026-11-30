package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.inference.OllamaEndpointStub;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.integration.inference.InferenceReadinessService;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;

/** 실제 Job·분류·업무 HTTP·작성·DB 추론권을 연결하며 원격 LLM 품질/TC 운영 종단으로 보고하지 않습니다. */
class InferenceWorkflowConcurrencyIT extends P09QueueSupport {
    private final OllamaEndpointStub inference=new OllamaEndpointStub();
    private final CountDownLatch businessEntered=new CountDownLatch(1),businessRelease=new CountDownLatch(1);
    private final AtomicReference<String> businessJob=new AtomicReference<>();
    private final AtomicInteger classifyCalls=new AtomicInteger(),composeCalls=new AtomicInteger();
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    @Override protected Map<String,Object> extraApplicationProperties(){
        var properties=new HashMap<String,Object>(super.extraApplicationProperties());
        properties.put("ai.gateway.test-hooks.clock.mode","SYSTEM");
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))for(String key:((org.springframework.core.env.EnumerablePropertySource<?>)source).getPropertyNames())if(key.startsWith("ai.gateway.inference."))properties.put(key,source.getProperty(key));}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        properties.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");properties.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");properties.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
        properties.put("ai.gateway.inference.generation.endpoints[0].baseUrl",inference.baseUrl()+"/v1");properties.put("ai.gateway.inference.embedding.endpoints[0].baseUrl",inference.baseUrl()+"/v1");properties.put("ai.gateway.capacity.max-running-jobs",5);properties.put("ai.gateway.capacity.queued-depth",20);return properties;
    }
    @BeforeEach void prepareInference(){
        inference.respond(request->{
            if(!request.path().equals("/v1/chat/completions"))return OllamaEndpointStub.healthy(request);
            var body=json.readTree(request.body());String schema=body.path("response_format").toString(),answer;
            if(schema.contains("needs")){classifyCalls.incrementAndGet();answer=LlmStubSupport.intentWire("connection","ETC_001");}
            else if(schema.contains("sentences")){composeCalls.incrementAndGet();answer=json.writeValueAsString(Map.of("sentences",List.of(Map.of("text",LlmConnectionScopeIT.OBSERVED,"factIds",List.of("e1")))));}
            else answer="응답";
            var messages=new ArrayList<ChatMessage>();for(var message:body.path("messages"))messages.add(new ChatMessage(ChatMessage.Role.valueOf(message.path("role").asString().toUpperCase(Locale.ROOT)),message.path("content").asString()));
            int prompt=context.getBean(PromptTokenCounting.class).count(messages),completion=context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class).countText(answer);
            var response=json.createObjectNode().put("id","call").put("object","chat.completion").put("created",1).put("model","qwen3:4b");response.putArray("choices").addObject().put("index",0).put("finish_reason","stop").putObject("message").put("role","assistant").put("content",answer);response.putObject("usage").put("prompt_tokens",prompt).put("completion_tokens",completion).put("total_tokens",prompt+completion);return new OllamaEndpointStub.Json(200,response.toString());
        });
        var readiness=context.getBean(InferenceReadinessService.class);readiness.refresh();assertThat(readiness.ready()).isTrue();readiness.stop();
        calls().responder=request->{String job=request.body().path("jobId").asString();if(businessJob.compareAndSet(null,job)){businessEntered.countDown();try{businessRelease.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}return LlmConnectionScopeIT.reply(request,"SUCCESS","SUCCESS");};
    }
    @AfterEach void releaseServers(){businessRelease.countDown();inference.close();}
    @Test void fiveRealJobsReleaseInferenceBetweenStagesAndOneBlockedBusinessDoesNotBlockOtherJobsOrCancellation()throws Exception{
        var jobs=new ArrayList<JobAdmissionService.Accepted>();for(int i=0;i<5;i++)jobs.add(accept("actor"+i,"parallel-"+i,"ETC_001 연결 상태",null,dlg()));
        try{
            assertThat(businessEntered.await(15,TimeUnit.SECONDS)).isTrue();await(()->classifyCalls.get()==5);
            await(()->jobs.stream().filter(job->!job.jobId().equals(businessJob.get())).allMatch(job->Set.of("SUCCEEDED","PARTIAL").contains(state(job.jobId()))));
            assertThat(composeCalls.get()).isEqualTo(4);assertThat(state(businessJob.get())).isEqualTo("RUNNING");
            assertThat(jdbc().sql("SELECT count(*) FROM gw.inference_call WHERE job_id=:id AND held_count=1").param("id",businessJob.get()).query(Long.class).single()).isZero();
            assertThat(jdbc().sql("SELECT max(held) FROM gw.capacity_pool WHERE pool_key LIKE 'GROUP:%'").query(Long.class).single()).isLessThanOrEqualTo(1);
            int cancelled=java.util.stream.IntStream.range(0,jobs.size()).filter(i->jobs.get(i).jobId().equals(businessJob.get())).findFirst().orElseThrow();
            context.getBean(JobCancellationService.class).cancel(scope("actor"+cancelled),businessJob.get());await(()->state(businessJob.get()).equals("CANCELLED"));
            assertThat(jdbc().sql("SELECT count(*) FROM gw.inference_call WHERE job_id IN (:ids) AND state='RELEASED'").param("ids",jobs.stream().map(JobAdmissionService.Accepted::jobId).toList()).query(Long.class).single()).isEqualTo(9);
            assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool WHERE pool_key LIKE 'ENDPOINT:%' OR pool_key LIKE 'GROUP:%'").query(Long.class).single()).isZero();
            assertThat(jdbc().sql("SELECT count(*) FROM gw.audit_event a JOIN gw.inference_call c ON c.call_id=(a.versions->>'callId')::uuid AND c.job_id=a.job_id AND c.config_revision=a.versions->>'configRevision' AND c.model_revision=a.versions->>'modelRevision' WHERE a.job_id IN (:ids) AND a.event_type='LLM_CALL' AND a.versions->>'modelProfile'='tc-chat-current'").param("ids",jobs.stream().map(JobAdmissionService.Accepted::jobId).toList()).query(Long.class).single()).isEqualTo(9);
            System.out.println("P04_ACTUAL_WORKFLOW N=5 C=1 classify=5 compose=4 businessBlocked=1 cancelled=1 inferenceHeld=0");
        }finally{businessRelease.countDown();}
    }
}
