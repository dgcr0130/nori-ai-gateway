package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.AiGatewayApplication;
import com.nori.ai.gateway.app.StackContextSupport;
import com.nori.ai.gateway.app.config.RuntimeConfigRegistry;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.integration.fixtures.StandardSystemStub;
import com.nori.ai.gateway.integration.inference.InferenceReadinessService;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.core.env.*;
import static org.assertj.core.api.Assertions.*;

/** 두 실제 Boot replica·PG·제품 분류/업무 HTTP/작성/결과를 연결합니다. 원격 GPU·TC 운영 성능은 측정하지 않습니다. */
class ParallelEndToEndIT extends P09QueueSupport {
    private int n=5,c=1;
    private HttpServer inference;
    private final ExecutorService serverThreads=Executors.newVirtualThreadPerTaskExecutor();
    private ConfigurableApplicationContext replica;
    private Control control;
    private final Map<String,org.springframework.boot.logging.LogLevel> previousLogLevels=new HashMap<>();
    static final class Control {
        final CountDownLatch workflowRelease=new CountDownLatch(1),inferenceRelease=new CountDownLatch(1),businessRelease=new CountDownLatch(1);
        final AtomicInteger workflows=new AtomicInteger(),classifications=new AtomicInteger(),compositions=new AtomicInteger(),active=new AtomicInteger(),peak=new AtomicInteger();
        final Set<String> jobs=ConcurrentHashMap.newKeySet();
        final AtomicReference<String> blockedBusiness=new AtomicReference<>();
        volatile boolean measuring;
        volatile long delayMillis;
        final ConcurrentMap<UUID,Long> enqueued=new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.LongAdder waitNanos=new java.util.concurrent.atomic.LongAdder(),waitCalls=new java.util.concurrent.atomic.LongAdder();
    }
    @TestConfiguration(proxyBeanMethods=false) static class Observe {
        @Bean static org.springframework.beans.factory.config.BeanPostProcessor observedInferenceWait(ConfigurableEnvironment environment){
            var state=(Control)((MapPropertySource)environment.getPropertySources().get("defaultProperties")).getSource().get("p09.control");
            return new org.springframework.beans.factory.config.BeanPostProcessor(){
                @Override public Object postProcessAfterInitialization(Object bean,String name){
                    if(!(bean instanceof com.nori.ai.gateway.persistence.queue.InferencePermitRepository repository))return bean;
                    var actual=org.mockito.Mockito.spy(repository);
                    org.mockito.Mockito.doAnswer(call->{var request=call.getArgument(0,com.nori.ai.gateway.core.port.InferencePermitPort.Request.class);if(state.measuring&&request.context().execution()!=null)state.enqueued.putIfAbsent(request.id(),System.nanoTime());return call.callRealMethod();}).when(actual).enqueue(org.mockito.ArgumentMatchers.any());
                    org.mockito.Mockito.doAnswer(call->{var request=call.getArgument(0,com.nori.ai.gateway.core.port.InferencePermitPort.Request.class);@SuppressWarnings("unchecked") var result=(Optional<com.nori.ai.gateway.core.port.InferencePermitPort.Permit>)call.callRealMethod();if(result.isPresent()){var began=state.enqueued.remove(request.id());if(began!=null){state.waitNanos.add(System.nanoTime()-began);state.waitCalls.increment();}}return result;}).when(actual).tryAcquire(org.mockito.ArgumentMatchers.any());
                    return actual;
                }
            };
        }
        @Bean P09TestPorts.WorkflowObserver parallelWorkflowObserver(ConfigurableEnvironment environment){
            var state=(Control)((MapPropertySource)environment.getPropertySources().get("defaultProperties")).getSource().get("p09.control");
            return job->{state.jobs.add(job.jobId());state.workflows.incrementAndGet();};
        }
    }
    // 매개변수 확정 뒤 같은 제품 초기화 경로를 사용합니다.
    @Override @BeforeEach protected void setupQueue(){
        org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader()).getLoggerConfigurations().forEach(logger->previousLogLevels.put(logger.getName(),logger.getConfiguredLevel()));
    }
    @Override protected long runtimeJobs(){return n;}
    @Override protected long runtimeQueued(){return 20;}
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,Observe.class};}
    @Override protected Map<String,Object> extraApplicationProperties(){
        var properties=new HashMap<String,Object>(super.extraApplicationProperties());
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))for(String key:((EnumerablePropertySource<?>)source).getPropertyNames())if(key.startsWith("ai.gateway.inference."))properties.put(key,source.getProperty(key));}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        properties.put("p09.control",control);
        properties.put("ai.gateway.test-hooks.clock.mode","SYSTEM");
        // Gradle의 동기 stdout 캡처를 100개 VT의 성능 측정 대상으로 만들지 않습니다.
        properties.put("logging.level.root","WARN");properties.put("logging.level.com.nori.ai.gateway","WARN");properties.put("logging.level.org.springframework","WARN");properties.put("logging.level.org.springframework.jdbc","WARN");properties.put("logging.level.org.springframework.boot.env","WARN");
        properties.put("ai.gateway.capacity.generation-concurrency",c);
        properties.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");
        properties.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");
        properties.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
        for(String role:List.of("generation","embedding")){
            properties.put("ai.gateway.inference."+role+".endpoints[0].baseUrl","http://127.0.0.1:"+inference.getAddress().getPort()+"/v1");
            properties.put("ai.gateway.inference."+role+".endpoints[0].maxConcurrentRequests",c);
        }
        properties.put("ai.gateway.inference.resourceGroups.gpu-77.maxConcurrentRequests",c);
        return properties;
    }
    private void server()throws Exception{
        inference=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);inference.setExecutor(serverThreads);
        inference.createContext("/",exchange->{try(exchange){
            String path=exchange.getRequestURI().getPath(),body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),response;
            if(path.equals("/v1/models"))response="{\"object\":\"list\",\"data\":[{\"id\":\"qwen3:4b\"},{\"id\":\"bge-m3\"}]}";
            else if(path.equals("/v1/embeddings"))response=com.nori.ai.gateway.app.inference.OllamaEndpointStub.embeddingResponse(3);
            else{
                var request=json.readTree(body);String schema=request.path("response_format").toString();boolean classify=schema.contains("needs"),compose=schema.contains("sentences");
                boolean measured=control.measuring&&(classify||compose);int active=measured?control.active.incrementAndGet():0;
                if(measured)control.peak.accumulateAndGet(active,Math::max);
                try{
                    if(measured&&control.delayMillis>0)Thread.sleep(control.delayMillis);
                    if(measured&&classify){control.classifications.incrementAndGet();if(c>=n&&!control.inferenceRelease.await(170,TimeUnit.SECONDS))throw new IllegalStateException("추론 시험 정지점 만료");}
                    if(measured&&compose)control.compositions.incrementAndGet();
                    var identifiers=java.util.regex.Pattern.compile("ETC_[0-9]{3}").matcher(body);String eqp="ETC_001";while(identifiers.find())eqp=identifiers.group();
                    String answer=classify?LlmStubSupport.intentWire("connection",eqp):compose?json.writeValueAsString(Map.of("sentences",List.of(Map.of("text",LlmConnectionScopeIT.OBSERVED.replace("ETC_001",eqp),"factIds",List.of("e1"))))):"응답";
                    var messages=new ArrayList<ChatMessage>();for(var message:request.path("messages"))messages.add(new ChatMessage(ChatMessage.Role.valueOf(message.path("role").asString().toUpperCase(Locale.ROOT)),message.path("content").asString()));
                    int prompt,completion;
                    if(context==null){prompt=com.nori.ai.gateway.app.inference.OllamaEndpointStub.promptTokens(new com.nori.ai.gateway.app.inference.OllamaEndpointStub.Received("POST",path,Map.of(),body));try(var tokenizer=new com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter()){completion=tokenizer.countText(answer);}}
                    else{prompt=context.getBean(PromptTokenCounting.class).count(messages);completion=context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class).countText(answer);}
                    var value=json.createObjectNode().put("id",UUID.randomUUID().toString()).put("object","chat.completion").put("created",1).put("model","qwen3:4b");value.putArray("choices").addObject().put("index",0).put("finish_reason","stop").putObject("message").put("role","assistant").put("content",answer);value.putObject("usage").put("prompt_tokens",prompt).put("completion_tokens",completion).put("total_tokens",prompt+completion);response=value.toString();
                }finally{if(measured)control.active.decrementAndGet();}
            }
            byte[] bytes=response.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}});inference.start();
    }
    private void ready(ConfigurableApplicationContext app)throws Exception{var service=app.getBean(InferenceReadinessService.class);service.refresh();assertThat(service.ready()).isTrue();service.stop();app.getBean(com.nori.ai.gateway.app.config.RuntimeConfigReloadService.class).stop();for(String logger:List.of("com.nori.ai.gateway","org.springframework.jdbc.core.JdbcTemplate","org.springframework.transaction.support.TransactionTemplate"))assertThat(org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader()).getLoggerConfiguration(logger).getEffectiveLevel()).as(logger).isEqualTo(org.springframework.boot.logging.LogLevel.WARN);}
    private void second()throws Exception{
        var values=new HashMap<String,Object>(((MapPropertySource)context.getEnvironment().getPropertySources().get("defaultProperties")).getSource());
        var shared=context.getBean(StandardSystemStub.class);
        replica=new SpringApplicationBuilder(AiGatewayApplication.class).sources(P09TestPorts.class,StackContextSupport.LocalSourceIsolation.class,HarnessObservationsEndpoint.class,Observe.class)
            .initializers(app->app.addBeanFactoryPostProcessor(factory->factory.registerSingleton("standardBackend",shared)))
            .properties(values).profiles("verify").web(WebApplicationType.SERVLET).run("--debug=false","--trace=false","--spring.config.import=optional:file:config/ai-gateway-db.properties","--spring.flyway.enabled=false","--nori.storage.s3.enabled=true","--nori.storage.s3.endpoint=http://127.0.0.1:1","--nori.storage.s3.bucket=p09-fixture","--nori.storage.s3.access-key=p09-dummy","--nori.storage.s3.secret-key=p09-dummy","--nori.storage.s3.region=us-east-1","--ai.gateway.otlp.metrics.enabled=false","--ai.gateway.otlp.traces.enabled=false","--ai.gateway.otlp.logs.enabled=false");
        ready(replica);replica.getBean(PausePointRegistry.class).hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
    }
    private void eventual(BooleanSupplier condition)throws Exception{long deadline=System.nanoTime()+Duration.ofSeconds(170).toNanos();while(!condition.getAsBoolean()&&System.nanoTime()<deadline)Thread.sleep(20);assertThat(condition.getAsBoolean()).as("P09 N=%s C=%s 조건",n,c).isTrue();}
    @Test void fiveWorkflowsUseFiveIndependentInferenceSlots()throws Exception{twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(5,5);}
    @Test void tenWorkflowsUseTenIndependentInferenceSlots()throws Exception{twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(10,10);}
    @Test void hundredWorkflowsUseHundredIndependentInferenceSlots()throws Exception{twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(100,100);}
    @Test void fiveWorkflowsShareOneInferenceSlot()throws Exception{twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(5,1);}
    @Test void tenWorkflowsShareOneInferenceSlot()throws Exception{twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(10,1);}
    @Test void hundredWorkflowsShareOneInferenceSlot()throws Exception{twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(100,1);}
    private void twoReplicasRespectIndependentGlobalLimitsAndCompleteEveryIsolatedWorkflow(int jobs,int inferenceLimit)throws Exception{
        n=jobs;c=inferenceLimit;control=new Control();server();super.setupQueue();ready(context);pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");second();
        pauses().hold(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");replica.getBean(PausePointRegistry.class).hold(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");
        var accepted=new ArrayList<JobAdmissionService.Accepted>();long begin=System.nanoTime();
        calls().responder=request->{String id=request.body().path("jobId").asString();if(c<n&&control.blockedBusiness.compareAndSet(null,id))try{control.businessRelease.await(170,TimeUnit.SECONDS);}catch(InterruptedException failure){Thread.currentThread().interrupt();throw new IllegalStateException(failure);}return LlmConnectionScopeIT.reply(request,"SUCCESS","SUCCESS");};
        try{
            for(int i=0;i<n/2;i++)accepted.add(accept("actor-"+i,"parallel-"+i,String.format("ETC_%03d 연결 상태",i),null,dlg()));
            pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");eventual(()->context.getBean(SlotLedger.class).activeCount()==n/2);pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
            for(int i=n/2;i<n;i++)accepted.add(accept("actor-"+i,"parallel-"+i,String.format("ETC_%03d 연결 상태",i),null,dlg()));
            replica.getBean(PausePointRegistry.class).release(PausePointRegistry.Point.DISPATCH_HOLD,"*");eventual(()->context.getBean(SlotLedger.class).activeCount()+replica.getBean(SlotLedger.class).activeCount()==n);
            assertThat(context.getBean(SlotLedger.class).activeCount()).isPositive();assertThat(replica.getBean(SlotLedger.class).activeCount()).isPositive();
            assertThat(jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'").query(Long.class).single()).isEqualTo(n);
            assertThat(jdbc().sql("SELECT count(DISTINCT owner_instance) FROM gw.job_runtime WHERE owner_instance IS NOT NULL").query(Long.class).single()).isEqualTo(2);
            control.measuring=true;pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");replica.getBean(PausePointRegistry.class).release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");
            if(c>=n){eventual(()->control.classifications.get()==n);assertThat(control.peak.get()).isEqualTo(n);control.inferenceRelease.countDown();}
            else{eventual(()->control.blockedBusiness.get()!=null);eventual(()->accepted.stream().filter(job->!job.jobId().equals(control.blockedBusiness.get())).anyMatch(job->Set.of("SUCCEEDED","PARTIAL").contains(state(job.jobId()))));assertThat(state(control.blockedBusiness.get())).isEqualTo("RUNNING");control.businessRelease.countDown();}
            eventual(()->accepted.stream().allMatch(job->Set.of("SUCCEEDED","PARTIAL").contains(state(job.jobId()))));
            assertThat(control.classifications.get()).isEqualTo(n);assertThat(control.compositions.get()).isEqualTo(n);assertThat(control.peak.get()).isLessThanOrEqualTo(c);
            assertThat(control.jobs).hasSize(n);
            assertThat(jdbc().sql("SELECT count(*) FROM gw.result").query(Long.class).single()).isEqualTo(n);
            assertThat(jdbc().sql("SELECT count(DISTINCT conversation_id) FROM gw.job").query(Long.class).single()).isEqualTo(n);
            assertThat(jdbc().sql("SELECT count(*) FROM gw.inference_call WHERE held_count=1").query(Long.class).single()).isZero();
            assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool").query(Long.class).single()).isZero();
            try(var client=HttpClient.newHttpClient()){
                for(int i=0;i<n;i++){var job=accepted.get(i);String eqp=String.format("ETC_%03d",i);
                    var result=jdbc().sql("SELECT status,payload::text AS payload FROM gw.result WHERE job_id=:id").param("id",job.jobId()).query().singleRow();assertThat(result.get("status")).isEqualTo("SUCCESS");
                    var payload=json.readTree((String)result.get("payload"));assertThat(payload.path("answer").path("kind").asString()).isEqualTo("ANSWER");assertThat(payload.path("answer").path("text").asString()).contains(eqp,"OFFLINE");assertThat(payload.path("evidence").isEmpty()).isFalse();
                    assertThat(jdbc().sql("SELECT actor_ref FROM gw.job WHERE id=:id AND conversation_id=:conversation").param("id",job.jobId()).param("conversation",job.conversationId()).query(String.class).single()).isEqualTo("actor-"+i);
                    for(String actor:List.of("actor-"+i,"not-owner")){
                    var request=HttpRequest.newBuilder(uri("/v1/analyses/"+job.jobId())).header("Authorization","Bearer "+serviceToken).header("X-Actor-Assertion",signer.sign(claims(actor,null),clock().instant())).GET().build();
                    var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).isEqualTo(actor.equals("not-owner")?404:200);
                    }
                }
            }
            System.out.println("P09_PARALLEL replica=2 N="+n+" C="+c+" workflowOverlap="+control.workflows.get()+" measuredHttpPeak="+control.peak.get()+" results="+n+" elapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin)+" remoteGpuMeasured=false");
        }finally{control.workflowRelease.countDown();control.inferenceRelease.countDown();control.businessRelease.countDown();}
    }
    @Test void sameFiveInputsCompareSerialAndParallelWithOneInferenceSlot()throws Exception{
        c=1;control=new Control();server();
        for(int capacity:List.of(1,5)){
            n=capacity;control=new Control();control.measuring=true;control.delayMillis=25;control.inferenceRelease.countDown();
            super.setupQueue();ready(context);pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");calls().responder=request->LlmConnectionScopeIT.reply(request,"SUCCESS","SUCCESS");
            var jobs=new ArrayList<JobAdmissionService.Accepted>();var starts=new LinkedHashMap<String,Long>();var latency=new LinkedHashMap<String,Long>();
            var os=(com.sun.management.OperatingSystemMXBean)java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            long begin=System.nanoTime(),cpu=os.getProcessCpuTime(),heap=java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
            for(int i=0;i<5;i++){long acceptedAt=System.nanoTime();var job=accept("benchmark-"+i,"same-five-"+i,"ETC_001 연결 상태",null,dlg());jobs.add(job);starts.put(job.jobId(),acceptedAt);}
            pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");int peakDb=0;long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(170);
            var pool=context.getBean(javax.sql.DataSource.class).unwrap(com.zaxxer.hikari.HikariDataSource.class);
            while(latency.size()!=5&&System.nanoTime()<deadline){for(var job:jobs)if(!latency.containsKey(job.jobId())&&!Set.of("QUEUED","RUNNING").contains(state(job.jobId())))latency.put(job.jobId(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-starts.get(job.jobId())));peakDb=Math.max(peakDb,pool.getHikariPoolMXBean().getActiveConnections());Thread.sleep(10);}
            for(var job:jobs){assertThat(state(job.jobId())).isEqualTo("SUCCEEDED");assertThat(jdbc().sql("SELECT payload->'answer'->>'text' FROM gw.result WHERE job_id=:id").param("id",job.jobId()).query(String.class).single()).contains("ETC_001","OFFLINE");}
            assertThat(latency).hasSize(5);assertThat(control.peak.get()).isEqualTo(1);
            assertThat(control.waitCalls.sum()).isEqualTo(10);
            double queueMs=jdbc().sql("SELECT sum(extract(epoch FROM (started_at-created_at))*1000)::double precision FROM gw.job").query(Double.class).single();
            long inferenceMs=jdbc().sql("SELECT sum((timings->>'latencyMs')::bigint) FROM gw.audit_event WHERE event_type='LLM_CALL' AND job_id IS NOT NULL").query(Long.class).single();
            var sorted=latency.values().stream().sorted().toList();long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin);
            System.out.println("P09_CONTROLLED_BENCH N="+n+" C=1 sameInputs=5 logLevel=WARN fixtureDelayMs=25 elapsedMs="+elapsed+" throughputPerSecond="+(5000d/elapsed)+" p50Ms="+sorted.get(2)+" p95Ms="+sorted.get(4)+" totalJobQueueMs="+queueMs+" totalInferenceAdmissionWaitMs="+TimeUnit.NANOSECONDS.toMillis(control.waitNanos.sum())+" totalInferenceClientMs="+inferenceMs+" cpuMs="+TimeUnit.NANOSECONDS.toMillis(os.getProcessCpuTime()-cpu)+" heapDeltaBytes="+(java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed()-heap)+" sampledPeakBorrowedDb="+peakDb+" inferencePeak="+control.peak.get()+" completionObservation=poll10ms gpu=UNOBSERVED");
            context.close();context=null;database.close();database=null;
        }
    }
    @Override @AfterEach protected void close(){
        if(control!=null){control.workflowRelease.countDown();control.inferenceRelease.countDown();control.businessRelease.countDown();}
        try{if(replica!=null)replica.close();super.close();}finally{
            try{if(inference!=null)inference.stop(0);serverThreads.shutdownNow();try{assertThat(serverThreads.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}
            finally{
                // Boot의 logger 설정은 JVM 전역이므로 통제 측정의 WARN을 다음 시험에 남기지 않습니다.
                var logging=org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader());
                logging.getLoggerConfigurations().forEach(logger->logging.setLogLevel(logger.getName(),previousLogLevels.get(logger.getName())));
                previousLogLevels.forEach(logging::setLogLevel);
            }
        }
    }
}
