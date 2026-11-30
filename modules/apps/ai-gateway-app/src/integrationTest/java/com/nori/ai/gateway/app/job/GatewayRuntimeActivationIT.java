package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.inference.OllamaEndpointStub;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.repository.DocumentIndexRepository;
import com.nori.ai.gateway.integration.inference.InferenceReadinessService;
import com.nori.ai.gateway.integration.system.*;
import java.nio.file.*;
import java.time.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;

/** 실제 Boot 조립·영속 의도·준비·활성·normalization·worker를 로컬 PG/HTTP에 연결합니다. */
class GatewayRuntimeActivationIT extends P09QueueSupport {
    private final OllamaEndpointStub a=new OllamaEndpointStub(),b=new OllamaEndpointStub();
    private com.sun.net.httpserver.HttpServer objects;
    private ExecutorService objectThreads;
    private Map<String,Object> base;
    private volatile boolean startupDocuments;
    private volatile boolean capacityOnly;
    private com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter responseTokenizer;
    private com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer responseRenderer;
    private volatile CountDownLatch modelEntered,modelRelease;
    static final class StartupEvents {
        final java.util.concurrent.atomic.AtomicInteger completed=new java.util.concurrent.atomic.AtomicInteger();
        volatile Runnable onClosing=()->{};
        @org.springframework.context.event.EventListener public void recovered(com.nori.ai.gateway.app.job.recovery.ReadinessGate.RecoveryCompleted event){completed.incrementAndGet();}
        @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
        @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE+1)
        public void closing(){onClosing.run();}
    }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false) static class StartupObservation {
        @org.springframework.context.annotation.Bean StartupEvents startupEvents(){return new StartupEvents();}
    }
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,StartupObservation.class};}
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    @Override protected Map<String,Object> extraApplicationProperties(){
        var values=new HashMap<String,Object>(super.extraApplicationProperties());
        if(startupDocuments){values.put("test.document-prefix","rag/");values.put("ai.gateway.documents.s3Endpoint","http://127.0.0.1:"+objects.getAddress().getPort());values.put("ai.gateway.documents.accessKeyFile",securityDirectory.resolve("s3-access").toString());values.put("ai.gateway.documents.secretKeyFile",securityDirectory.resolve("s3-secret").toString());}
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))for(String key:((org.springframework.core.env.EnumerablePropertySource<?>)source).getPropertyNames())if(key.startsWith("ai.gateway.inference."))values.put(key,source.getProperty(key));}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        values.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");values.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");values.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
        values.put("ai.gateway.inference.generation.endpoints[0].baseUrl",a.baseUrl()+"/v1");values.put("ai.gateway.inference.embedding.endpoints[0].baseUrl",a.baseUrl()+"/v1");values.put("ai.gateway.test-hooks.clock.mode","SYSTEM");if(capacityOnly)values.put("ai.gateway.inference.mode","disabled");return values;
    }
    @BeforeEach void prepare()throws Exception{
        context.getBean(RuntimeConfigReloadService.class).stop();pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        var responseSettings=context.getBean(com.nori.ai.gateway.integration.inference.LlmSettings.class);
        responseTokenizer=new com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter(responseSettings);responseRenderer=new com.nori.ai.gateway.integration.tokenizer.ConfiguredChatTemplateRenderer(responseSettings.tokenCounting().template());
        for(var server:List.of(a,b))server.respond(request->{
            if(!request.path().equals("/v1/chat/completions"))return OllamaEndpointStub.healthy(request);
            if(modelRelease!=null){modelEntered.countDown();try{if(!modelRelease.await(45,TimeUnit.SECONDS))throw new IllegalStateException("모델 준비 시험 정지점 만료");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}
            var body=json.readTree(request.body());var messages=new ArrayList<ChatMessage>();for(var message:body.path("messages"))messages.add(new ChatMessage(ChatMessage.Role.valueOf(message.path("role").asString().toUpperCase(Locale.ROOT)),message.path("content").asString()));
            String answer=body.path("response_format").toString().contains("needs")?LlmStubSupport.intentWire("help",null):"응답";int prompt=responseTokenizer.countText(responseRenderer.render(messages)),completion=responseTokenizer.countText(answer);
            var response=json.createObjectNode().put("id","fixture").put("object","chat.completion").put("created",1).put("model","qwen3:4b");response.putArray("choices").addObject().put("index",0).put("finish_reason","stop").putObject("message").put("role","assistant").put("content",answer);response.putObject("usage").put("prompt_tokens",prompt).put("completion_tokens",completion).put("total_tokens",prompt+completion);return new OllamaEndpointStub.Json(200,response.toString());
        });
        var readiness=context.getBean(InferenceReadinessService.class);readiness.refresh();assertThat(readiness.ready()).isTrue();readiness.stop();
        base=json.readValue(repository().revisionDocument(repository().snapshot().revision()),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        objects=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);objectThreads=Executors.newVirtualThreadPerTaskExecutor();objects.setExecutor(objectThreads);
        byte[] markdown="# 설정\n## 절\nETC_001 설정과 상태를 확인합니다.\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        objects.createContext("/",exchange->{try(exchange){String query=exchange.getRequestURI().getRawQuery();byte[] bytes=query!=null&&query.contains("list-type")?("<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><IsTruncated>false</IsTruncated><Contents><Key>rag/a.md</Key><Size>"+markdown.length+"</Size></Contents></ListBucketResult>").getBytes(java.nio.charset.StandardCharsets.UTF_8):markdown;exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}});objects.start();
        Files.writeString(securityDirectory.resolve("s3-access"),"fixture-access");Files.writeString(securityDirectory.resolve("s3-secret"),"fixture-secret");
    }
    @AfterEach void servers()throws Exception{if(context!=null)context.getBeansOfType(InferenceReadinessService.class).values().forEach(InferenceReadinessService::stop);a.close();b.close();if(responseTokenizer!=null)responseTokenizer.close();if(objects!=null)objects.stop(0);if(objectThreads!=null){objectThreads.shutdownNow();assertThat(objectThreads.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}}
    private RuntimeConfigRepository repository(){return context.getBean(RuntimeConfigRepository.class);}
    private RuntimeConfigReloadService consumer(){return context.getBean(RuntimeConfigReloadService.class);}
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object v){return (Map<String,Object>)v;}
    private RuntimeConfigDocument input(int n,int c,boolean enabled,boolean second,boolean docs,boolean remove)throws Exception{
        var value=json.readValue(json.writeValueAsString(base),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});value.put("derivationContractVersion",3);value.put("deployment",Map.of("replicas",1));value.put("capacity",Map.of("maxRunningJobs",n,"maxQueuedJobs",20,"queueWaitLimit","PT60S","jobLifetimeLimit","PT180S"));
        var inference=map(value.get("inference"));inference.put("mode",enabled?"enabled":"disabled");map(inference.get("resourceGroups")).values().forEach(v->map(v).put("maxConcurrentRequests",c));
        for(String role:List.of("generation","embedding"))for(Object endpoint:(List<?>)map(inference.get(role)).get("endpoints")){map(endpoint).put("maxConcurrentRequests",c);map(endpoint).put("baseUrl",(second?b:a).baseUrl()+"/v1");if(second)map(endpoint).put("id",role+"-new");}
        if(second){var embedding=map(map(map(inference.get("profiles")).get("embedding")).values().iterator().next());embedding.put("embeddingSpaceId","fixture-space-b");embedding.put("revision","b".repeat(64));}
        if(remove){value.put("systems",Map.of());value.remove("systemQuery");}else if(docs){map(map(value.get("systems")).get("TC")).put("documents",List.of(Map.of("bucket","bucket","prefix","rag/","requiredPermissions",List.of("EQP_READ"))));value.put("documents",Map.of("s3Endpoint","http://127.0.0.1:"+objects.getAddress().getPort(),"accessKeyFile",securityDirectory.resolve("s3-access").toString(),"secretKeyFile",securityDirectory.resolve("s3-secret").toString()));}
        Path file=securityDirectory.resolve("runtime-input.yaml");Files.writeString(file,new org.yaml.snakeyaml.Yaml().dump(Map.of("ai",Map.of("gateway",value))));return RuntimeConfigDocument.read(file);
    }
    private String stage(RuntimeConfigDocument input,String request)throws Exception{return RuntimeConfigCoordinator.stage(input,new RuntimeConfigCoordinator.Source(request,"fixture","pipeline","job","commit"),repository(),repository().snapshot().version());}
    private String activate(RuntimeConfigDocument input,String request)throws Exception{String revision=stage(input,request);consumer().reloadNow();assertThat(repository().snapshot().revision()).isEqualTo(revision);assertThat(repository().snapshot().normalizationPending()).isFalse();return revision;}
    private long held(){return jdbc().sql("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'").query(Long.class).single();}
    @Test void lateApplyAfterApiBootResumesOnlyUnfinishedStartupPreparation()throws Exception{
        jdbc().sql("UPDATE gw.runtime_active SET revision=NULL,operation_id=NULL,admission_open=false,normalization_pending=false,version=version+1 WHERE id=1").update();
        context.close();context=null;startupDocuments=true;startApplication(extraSources());consumer().stop();
        var gate=context.getBean(com.nori.ai.gateway.app.job.recovery.ReadinessGate.class);var events=context.getBean(StartupEvents.class);
        assertThat(gate.apiReady()).isTrue();assertThat(gate.admissionReady()).isFalse();assertThat(events.completed.get()).isZero();
        assertThatThrownBy(()->accept("before-ready","before-ready","질문",null,dlg())).isInstanceOf(JobAdmissionService.Rejected.class);
        base.put("systems",json.convertValue(context.getBean(GatewaySystemsProperties.class).systems(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        modelEntered=new CountDownLatch(1);modelRelease=new CountDownLatch(1);String revision=stage(input(5,1,true,false,true,false),"late-apply");
        try(var caller=Executors.newVirtualThreadPerTaskExecutor()){
            var applying=caller.submit(()->consumer().reloadNow());
            try{assertThat(modelEntered.await(15,TimeUnit.SECONDS)).isTrue();assertThat(gate.admissionReady()).isFalse();assertThat(repository().snapshot().revision()).isNull();}
            finally{modelRelease.countDown();}
            applying.get(60,TimeUnit.SECONDS);
        }
        assertThat(repository().snapshot().revision()).isEqualTo(revision);assertThat(gate.admissionReady()).isTrue();assertThat(events.completed.get()).isOne();
        for(int i=0;i<3;i++)consumer().reloadNow();assertThat(events.completed.get()).isOne();
        var accepted=accept("after-ready","after-ready","질문",null,dlg());await(()->!Set.of("QUEUED","RUNNING").contains(state(accepted.jobId())));assertThat(state(accepted.jobId())).isEqualTo("SUCCEEDED");
        context.close();context=null;startApplication(extraSources());assertThat(context.getBean(com.nori.ai.gateway.app.job.recovery.ReadinessGate.class).admissionReady()).isTrue();assertThat(context.getBean(StartupEvents.class).completed.get()).isOne();
    }
    @Test void actualBootCloseDuringModelPreparationCannotReopenAdmissionOrStartWorkers()throws Exception{
        jdbc().sql("UPDATE gw.runtime_active SET revision=NULL,operation_id=NULL,admission_open=false,normalization_pending=false,version=version+1 WHERE id=1").update();
        context.close();context=null;startupDocuments=true;startApplication(extraSources());consumer().stop();
        var gate=context.getBean(com.nori.ai.gateway.app.job.recovery.ReadinessGate.class);var events=context.getBean(StartupEvents.class);var dispatcher=context.getBean(JobDispatcher.class);var reload=consumer();
        assertThat(gate.apiReady()).isTrue();assertThat(gate.ready()).isFalse();assertThat(dispatcher.started()).isFalse();
        base.put("systems",json.convertValue(context.getBean(GatewaySystemsProperties.class).systems(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        modelEntered=new CountDownLatch(1);modelRelease=new CountDownLatch(1);stage(input(5,1,true,false,true,false),"closing-apply");
        events.onClosing=()->{assertThat(gate.apiReady()).isFalse();modelRelease.countDown();};
        try{reload.start();assertThat(modelEntered.await(15,TimeUnit.SECONDS)).isTrue();context.close();context=null;}
        finally{modelRelease.countDown();}
        assertThat(reload.isRunning()).isFalse();assertThat(gate.ready()).isFalse();assertThat(gate.apiReady()).isFalse();assertThat(events.completed.get()).isZero();assertThat(dispatcher.started()).isFalse();gate.resumePreparation();assertThat(events.completed.get()).isZero();
    }
    @Test void actualWorkerCapacityTransitionsAndOldBootRestartNeverCreateRollbackIntent()throws Exception{
        // 새 앱 bootstrap도 기존 TC 변경 없이 같은 명시 의도/consumer를 사용합니다.
        jdbc().sql("UPDATE gw.runtime_active SET revision=NULL,operation_id=NULL,admission_open=false,normalization_pending=false,version=version+1 WHERE id=1").update();
        String five=stage(input(5,1,false,false,false,false),"five-a");capacityOnly=true;context.close();startApplication(extraSources());
        await(()->five.equals(repository().snapshot().revision())&&!repository().snapshot().normalizationPending());consumer().stop();pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        stage(input(10,1,false,false,false,false),"normalization");context.getBean(RuntimeConfigCoordinator.class).reconcile();assertThat(repository().snapshot().normalizationPending()).isTrue();
        assertThatThrownBy(()->accept("blocked","normalizing","질문",null,dlg())).isInstanceOf(JobAdmissionService.Rejected.class);consumer().reloadNow();
        activate(input(10,1,false,false,false,false),"ten-a");String hundred=activate(input(100,1,false,false,false,false),"hundred");
        pauses().hold(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");var jobs=new ArrayList<JobAdmissionService.Accepted>();for(int i=0;i<100;i++)jobs.add(admit("actor-"+i,"capacity-"+i,Set.of()));
        pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*")==100);assertThat(held()).isEqualTo(100);
        activate(input(10,1,false,false,false,false),"ten-b");activate(input(5,1,false,false,false,false),"five-b");assertThat(repository().snapshot().revision()).isEqualTo(five);assertThat(held()).isEqualTo(100);
        assertThat(jdbc().sql("SELECT count(*) FROM gw.job_runtime WHERE config_revision=:revision AND owner_instance IS NOT NULL").param("revision",hundred).query(Long.class).single()).isEqualTo(100);
        assertThatThrownBy(()->accept("new","over-limit","질문",null,dlg())).isInstanceOf(JobAdmissionService.Rejected.class);
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");await(()->jobs.stream().allMatch(j->Set.of("SUCCEEDED","PARTIAL").contains(state(j.jobId()))));assertThat(held()).isZero();
        String request=repository().snapshot().operation();long version=repository().snapshot().version();context.close();startApplication(extraSources());
        await(()->repository().snapshot().revision().equals(five));assertThat(repository().snapshot().operation()).isEqualTo(request);assertThat(repository().snapshot().version()).isEqualTo(version);
        System.out.println("P08C_CONTROLLED_WORKFLOW count=100 oldHeldAtShrink=100 target=5 GPU_MEASURED=false");
    }
    @Test void staleConcurrentIntentAndLostActivationResponseAreFencedAndRetryable()throws Exception{
        String old=activate(input(5,1,false,false,false,false),"cas-base");
        var ten=input(10,1,false,false,false,false);var hundred=input(100,1,false,false,false,false);long expected=repository().snapshot().version();
        var start=new CountDownLatch(1);var won=new java.util.concurrent.atomic.AtomicReference<String>();
        try(var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var attempts=new ArrayList<Future<Boolean>>();
            for(var entry:Map.of("race-ten",ten,"race-hundred",hundred).entrySet())attempts.add(callers.submit(()->{start.await();try{RuntimeConfigCoordinator.stage(entry.getValue(),new RuntimeConfigCoordinator.Source(entry.getKey(),"fixture","p","j","c"),repository(),expected);won.set(entry.getKey());return true;}catch(IllegalStateException stale){return false;}}));
            start.countDown();int successes=0;for(var result:attempts)if(result.get(10,TimeUnit.SECONDS))successes++;assertThat(successes).isOne();
        }
        var snapshot=repository().snapshot();String target=(String)repository().operationDetails(snapshot.operation()).get("target_revision");
        context.getBean(RuntimeConfigRegistry.class).prepare(target);
        assertThatThrownBy(()->repository().activateGateway(won.get(),snapshot.version(),target,()->{throw new IllegalStateException("index-activation-fixture");})).isInstanceOf(IllegalStateException.class);
        assertThat(repository().snapshot().revision()).isEqualTo(old);assertThat(repository().snapshot().version()).isEqualTo(snapshot.version());
        consumer().reloadNow();assertThat(repository().snapshot().revision()).isEqualTo(target);
        long after=repository().snapshot().version();assertThat(repository().activateGateway(won.get(),snapshot.version(),target,()->{throw new AssertionError("replay must not reapply indexes");})).isTrue();
        assertThat(repository().requestGateway(won.get(),expected,target)).isTrue();assertThat(repository().snapshot().version()).isEqualTo(after);
        context.close();startApplication(extraSources());assertThat(repository().snapshot().revision()).isEqualTo(target);assertThat(repository().snapshot().version()).isEqualTo(after);
    }
    @Test void realModelAndS3PreparationFailurePreservesActiveAndFrozenCallsSurviveRemovedPools()throws Exception{
        String old=activate(input(5,1,true,false,true,false),"model-a");var registry=context.getBean(RuntimeConfigRegistry.class);var store=context.getBean(DocumentIndexRepository.class);
        var accepted=accept("old-actor","frozen","질문",null,registeredDlg("old-actor"));var row=context.getBean(org.springframework.transaction.support.TransactionTemplate.class).execute(status->context.getBean(QueueJobRepository.class).claimBatch("fixture-owner",Duration.ofSeconds(120),clock().instant(),1)).getFirst();
        var scope=context.getBean(com.nori.ai.gateway.app.security.ScopeAssembler.class).forWorker(row);var cancellation=new CancellationToken();cancellation.deadline(row.jobDeadline(),Clock.systemUTC());
        try(var handle=registry.acquire(row.execution());var reader=handle.bundle().bindKnowledge(scope,cancellation)){
            var oldIndex=store.searchState(scope).orElseThrow().id();
            String next=activate(input(10,5,true,true,true,false),"model-b");assertThat(context.getBean(InferenceReadinessService.class).snapshot().identity().configRevision()).isEqualTo(next);var nextIndex=store.searchState(scope).orElseThrow().id();assertThat(nextIndex).isNotEqualTo(oldIndex);
            var invalid=input(20,5,true,true,true,false);var bad=json.readValue(json.writeValueAsString(invalid.gateway()),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});var profiles=map(map(bad.get("inference")).get("profiles"));map(map(profiles.get("generation")).values().iterator().next()).put("serverModel","missing-model");
            Path badFile=securityDirectory.resolve("bad-runtime.yaml");Files.writeString(badFile,new org.yaml.snakeyaml.Yaml().dump(Map.of("ai",Map.of("gateway",bad))));stage(RuntimeConfigDocument.read(badFile),"invalid-model");assertThatThrownBy(()->consumer().reloadNow()).isInstanceOf(IllegalStateException.class);
            assertThat(repository().snapshot().revision()).isEqualTo(next);assertThat(store.searchState(scope).orElseThrow().id()).isEqualTo(nextIndex);assertThat(repository().operationDetails(repository().snapshot().operation()).get("preparation_reason")).isEqualTo("CONFIG_PREPARATION_FAILED");
            String removed=activate(input(10,5,true,true,false,true),"remove-tc");int before=a.received().size();assertThat(handle.bundle().inference().orElseThrow().embed(List.of("old frozen input"),InferenceCallContext.job(scope,cancellation,InferenceCallContext.Purpose.QUERY_EMBEDDING))).hasSize(1);assertThat(a.received().size()).isGreaterThan(before);
            assertThat(repository().outboundSettings("TC")).isEmpty();
            assertThat(repository().referencedSystemBackends().get("TC")).contains(handle.bundle().systems().systems().get("TC").backendUrl());
            calls().responder=request->{var envelope=new LinkedHashMap<String,Object>(Map.of("version","1","systemId","TC","jobId",request.body().path("jobId").asString(),"toolId","example.read","status","EMPTY","observedAt",clock().instant().toString(),"data",Map.of("items",List.of()),"missingFields",List.of(),"warnings",List.of(),"retentionMeta",Map.of("missingRanges",List.of(),"unverifiedRanges",List.of())));envelope.put("errorCode",null);return new com.nori.ai.gateway.integration.fixtures.StandardSystemStub.Reply(200,envelope);};
            var endpoint=handle.bundle().systems().systems().get("TC");var settings=new SystemQuerySettings(Map.of(OwnerSystem.TC,new SystemQuerySettings.Endpoint(URI.create(endpoint.backendUrl()),Path.of(endpoint.gatewayTokenFile()),1,20,Duration.ofSeconds(2))));
            var tool=ConfiguredTool.create(OwnerSystem.TC,"example.read","조회",ToolKind.BUSINESS,SchemaContracts.parse("{\"type\":\"object\",\"additionalProperties\":false}"),SchemaContracts.parse("{\"type\":\"object\"}"),List.of("EQP_READ"),5000);
            String delegation=jdbc().sql("SELECT delegation_id FROM gw.job WHERE id=:id").param("id",row.jobId()).query(String.class).single();
            var response=new HttpSystemQueryAdapter(settings,Clock.systemUTC(),new com.nori.ai.gateway.core.sanitize.ContentSanitizer(),context.getBean(ToolCallGate.class),context.getBean(HttpOutboundLimiter.class)).query(new SystemQueryPort.Request(scope,tool,SchemaContracts.parse("{}"),List.of(),delegation,ZoneOffset.UTC,cancellation));assertThat(response.status()).isEqualTo(com.nori.ai.gateway.core.result.ResultStatus.EMPTY);
            assertThat(repository().executionReferenced(old)).isTrue();assertThat(repository().snapshot().revision()).isEqualTo(removed);
        }finally{context.getBean(JobTerminalCommitter.class).commit(accepted.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED));}
        String current=repository().snapshot().revision();context.close();startApplication(extraSources());await(()->context.getBean(InferenceReadinessService.class).ready()&&context.getBean(InferenceReadinessService.class).snapshot().identity()!=null&&context.getBean(InferenceReadinessService.class).snapshot().identity().configRevision().equals(current));assertThat(repository().snapshot().revision()).isEqualTo(current);
    }
}
