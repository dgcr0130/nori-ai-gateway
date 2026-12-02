package com.nori.ai.gateway.app.inference;

import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferencePermitPort;
import com.nori.ai.gateway.integration.testing.DockerRequiredExtension;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.testing.PgTestDatabase;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

@Tag("stage-F1") @Tag("label-MOCK_API") @ExtendWith(DockerRequiredExtension.class) @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InferencePermitSafetyIT {
    private PgTestDatabase database;private JdbcClient jdbc;private RuntimeConfigRepository config;private InferencePermitRepository permits;private TransactionTemplate tx;
    private final AtomicBoolean unavailable=new AtomicBoolean();
    private static final String HASH="a".repeat(64);
    @BeforeAll void start(){database=new PgTestDatabase(System.getProperty("aigw.pgTestImage"),Path.of(System.getProperty("aigw.rootDir"))).start();database.bootstrap();database.migrate();
        var real=new DriverManagerDataSource(database.jdbcUrl(),database.user(),database.passwordFor(database.user()));
        var source=new org.springframework.jdbc.datasource.AbstractDataSource(){public java.sql.Connection getConnection()throws java.sql.SQLException{if(unavailable.get())throw new java.sql.SQLException("격리 연결 장애","08006");return real.getConnection();}public java.sql.Connection getConnection(String user,String password)throws java.sql.SQLException{return getConnection();}};
        jdbc=JdbcClient.create(source);tx=new TransactionTemplate(new JdbcTransactionManager(source));config=new RuntimeConfigRepository(jdbc,tx);permits=new InferencePermitRepository(jdbc,tx);
    }
    @AfterAll void close(){if(permits!=null)permits.close();if(database!=null)database.close();}
    private String id(){return UUID.randomUUID().toString();}
    private InferencePermitPort.Endpoint endpoint(String name,String group,long c){return new InferencePermitPort.Endpoint(name,group,"physical-"+group,"http://"+name+"/v1",c,c);}
    private String prepare(String revision,List<InferencePermitPort.Endpoint> endpoints){
        var limits=new HashMap<String,Long>();for(var endpoint:endpoints){limits.put("ENDPOINT:"+endpoint.id(),endpoint.capacity());limits.put("GROUP:"+endpoint.group(),endpoint.groupCapacity());}
        config.prepare(new RuntimeConfigRepository.Revision(revision,HASH,"{\"systems\":{\"TC\":{}}}","fixture","pipeline","job","commit",HASH,HASH,HASH,HASH,"fixture-v2",100,120,60,180,limits));return revision;
    }
    private InferencePermitPort.Request request(String revision,List<InferencePermitPort.Endpoint> endpoints,String instance,InferenceCallContext.Purpose purpose){
        return new InferencePermitPort.Request(UUID.randomUUID(),instance,revision,"model-immutable",InferenceCallContext.operation("TC",purpose==InferenceCallContext.Purpose.INDEX_EMBEDDING?InferenceCallContext.OwnerKind.INDEX:InferenceCallContext.OwnerKind.READINESS,new CancellationToken(),purpose),endpoints,Duration.ofSeconds(30));
    }
    private InferencePermitPort.Permit acquire(InferencePermitPort.Request request){permits.enqueue(request);return permits.tryAcquire(request).orElseThrow();}
    private long held(String group){return jdbc.sql("SELECT held FROM gw.capacity_pool WHERE pool_key=:key").param("key","GROUP:"+group).query(Long.class).single();}
    @Test void multipleReplicasAndRevisionsSharePhysicalCapacityAndAllRoles(){
        String group=id(),a=id(),b=id();var endpoint=endpoint(id(),group,1);prepare(a,List.of(endpoint));prepare(b,List.of(endpoint));
        var first=acquire(request(a,List.of(endpoint),"replica-A",InferenceCallContext.Purpose.CLASSIFY));
        for(var purpose:InferenceCallContext.Purpose.values()){var r=request(b,List.of(endpoint),"replica-B",purpose);permits.enqueue(r);assertThat(permits.tryAcquire(r)).isEmpty();permits.abandon(r);}
        assertThat(held(group)).isOne();assertThat(permits.arm(first)).isTrue();assertThat(permits.finish(first,true,true,false)).isTrue();assertThat(held(group)).isZero();
    }
    @Test void endpointOccupancyRatioAndEqualRatiosRotate(){
        String group=id(),revision=id();var one=endpoint(id(),group,4);var two=endpoint(id(),group,4);prepare(revision,List.of(one,two));
        var a=acquire(request(revision,List.of(one,two),"A",InferenceCallContext.Purpose.CLASSIFY));var b=acquire(request(revision,List.of(one,two),"B",InferenceCallContext.Purpose.COMPOSER));
        assertThat(a.endpoint().id()).isNotEqualTo(b.endpoint().id());assertThat(held(group)).isEqualTo(2);permits.finish(a,true,false,true);permits.finish(b,true,false,true);
    }
    @Test void embeddingBetweenGenerationCallsCannotResetTheGenerationTieCursor(){
        String group=id(),revision=id();var a=endpoint("a-"+id(),group,1);var b=endpoint("b-"+id(),group,1);var embedding=endpoint("z-"+id(),group,1);prepare(revision,List.of(a,b,embedding));
        var first=acquire(request(revision,List.of(a,b),"A",InferenceCallContext.Purpose.CLASSIFY));permits.finish(first,true,true,false);
        var middle=acquire(request(revision,List.of(embedding),"B",InferenceCallContext.Purpose.QUERY_EMBEDDING));permits.finish(middle,true,true,false);
        var second=acquire(request(revision,List.of(a,b),"C",InferenceCallContext.Purpose.CLASSIFY));assertThat(second.endpoint().id()).isNotEqualTo(first.endpoint().id());permits.finish(second,true,true,false);
    }
    @Test void classifyAndComposerRotateWhileIndexUsesOnlyRemainingCapacity(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));
        var first=acquire(request(revision,List.of(e),"A",InferenceCallContext.Purpose.CLASSIFY));
        var a=request(revision,List.of(e),"A",InferenceCallContext.Purpose.CLASSIFY);var index=request(revision,List.of(e),"I",InferenceCallContext.Purpose.INDEX_EMBEDDING);var c=request(revision,List.of(e),"C",InferenceCallContext.Purpose.COMPOSER);
        for(var r:List.of(a,index,c))permits.enqueue(r);permits.finish(first,true,true,false);
        assertThat(permits.tryAcquire(index)).isEmpty();assertThat(permits.tryAcquire(a)).isEmpty();var composer=permits.tryAcquire(c).orElseThrow();permits.finish(composer,true,true,false);
        var classify=permits.tryAcquire(a).orElseThrow();permits.finish(classify,true,true,false);var loaded=permits.tryAcquire(index).orElseThrow();permits.finish(loaded,true,true,false);
    }
    @Test void expiredLeaseRemoteIdleSocketCloseAndJobAbsenceCannotReleaseUnknownCall(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var p=acquire(request(revision,List.of(e),"old",InferenceCallContext.Purpose.READINESS));assertThat(permits.arm(p)).isTrue();
        jdbc.sql("UPDATE gw.inference_operation SET lease_until=clock_timestamp()-interval '1 day',deadline=clock_timestamp()-interval '1 day' WHERE operation_id=(SELECT operation_id FROM gw.inference_call WHERE call_id=:id)").param("id",p.id()).update();
        assertThat(permits.finish(p,true,false,false)).isFalse();assertThat(held(group)).isOne();assertThat(config.executionReferenced(revision)).isTrue();
        var next=request(revision,List.of(e),"new",InferenceCallContext.Purpose.CLASSIFY);permits.enqueue(next);assertThat(permits.tryAcquire(next)).isEmpty();permits.abandon(next);
        assertThat(jdbc.sql("SELECT state FROM gw.inference_call WHERE call_id=:id").param("id",p.id()).query(String.class).single()).isEqualTo("HELD_UNKNOWN");
        assertThat(permits.finish(p,false,false,false)).isFalse();assertThat(held(group)).isOne();assertThat(permits.finish(p,false,true,false)).isTrue();assertThat(held(group)).isZero();assertThat(permits.finish(p,true,true,false)).isFalse();
    }
    @Test void unrelatedPhysicalResourceContinuesAndForeignAttemptCannotReturnHeldCall(){
        String group=id(),other=id(),revision=id();var e=endpoint(id(),group,1);var healthy=endpoint(id(),other,1);prepare(revision,List.of(e,healthy));var p=acquire(request(revision,List.of(e),"old",InferenceCallContext.Purpose.CLASSIFY));permits.arm(p);permits.finish(p,true,false,false);
        assertThat(permits.finish(new InferencePermitPort.Permit(p.id(),"other-owner",p.attempt(),p.revision(),p.endpoint()),true,true,false)).isFalse();
        var good=acquire(request(revision,List.of(healthy),"other-owner",InferenceCallContext.Purpose.COMPOSER));assertThat(held(group)).isOne();assertThat(held(other)).isOne();permits.finish(good,true,true,false);permits.finish(p,true,true,false);
    }
    @Test void dbFailureRetainsPositiveCompletionProofAndRetriesWithoutHeavyObjects(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var p=acquire(request(revision,List.of(e),"owner",InferenceCallContext.Purpose.CLASSIFY));permits.arm(p);
        unavailable.set(true);try{assertThat(permits.finish(p,true,true,false)).isFalse();assertThat(permits.pendingCompletions()).isOne();}finally{unavailable.set(false);}
        assertThat(held(group)).isOne();permits.retryCompletions();assertThat(held(group)).isZero();assertThat(permits.pendingCompletions()).isZero();assertThat(permits.finish(p,true,true,false)).isFalse();
    }
    @Test void unreturnedReservedHandleAndUnsentProofSurviveCleanupFailure(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var r=request(revision,List.of(e),"owner",InferenceCallContext.Purpose.CLASSIFY);acquire(r);
        unavailable.set(true);try{permits.abandon(r);}finally{unavailable.set(false);}assertThat(held(group)).isOne();permits.retryCompletions();assertThat(held(group)).isZero();
    }
    @Test void aRealCommittedReservationWithLostAcknowledgementKeepsItsUnsentFinalizationOwner(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var request=request(revision,List.of(e),"owner",InferenceCallContext.Purpose.CLASSIFY);var lose=new AtomicBoolean(true);
        var acknowledgementLoss=new TransactionTemplate(tx.getTransactionManager()){
            @Override public <T>T execute(org.springframework.transaction.support.TransactionCallback<T> action){T value=super.execute(action);if(value instanceof Optional<?> result&&result.orElse(null) instanceof InferencePermitPort.Permit&&lose.compareAndSet(true,false))throw new org.springframework.dao.DataAccessResourceFailureException("격리 commit ACK 유실");return value;}
        };
        try(var repo=new InferencePermitRepository(jdbc,acknowledgementLoss)){repo.enqueue(request);assertThatThrownBy(()->repo.tryAcquire(request)).isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);assertThat(held(group)).isOne();repo.abandon(request);assertThat(held(group)).isZero();}
    }
    @Test void preActivePreparationConsumesDeclaredCapacityWithoutOpeningAdmissionOrInventingLease(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var p=acquire(request(revision,List.of(e),"preparer",InferenceCallContext.Purpose.READINESS));
        assertThat(config.snapshot().admissionOpen()).isFalse();assertThat(config.snapshot().revision()).isNull();assertThat(held(group)).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM gw.inference_operation WHERE lease_until>clock_timestamp() AND deadline>clock_timestamp() AND config_revision=:id").param("id",revision).query(Long.class).single()).isOne();permits.finish(p,true,false,true);
    }
    @Test void preparingSmallerTargetUsesCurrentActiveCWithoutDrainingNormalBaseCalls(){
        var before=config.snapshot();String group=id(),base=id(),target=id();var a=endpoint(id(),group,5);var r=new InferencePermitPort.Endpoint(a.id(),a.group(),a.physicalResource(),a.address(),1,1);prepare(base,List.of(a));
        assertThat(config.begin(base,base,before.version(),base,null)).isTrue();assertThat(config.activateTarget(base,0,new RuntimeConfigRepository.Ack(base,0,base,HASH,HASH))).isTrue();
        var owned=new ArrayList<InferencePermitPort.Permit>();
        try{
            for(int i=0;i<4;i++)owned.add(acquire(request(base,List.of(a),"base-"+i,InferenceCallContext.Purpose.CLASSIFY)));prepare(target,List.of(r));
            var probe=acquire(request(target,List.of(r),"preparer",InferenceCallContext.Purpose.READINESS));owned.add(probe);assertThat(held(group)).isEqualTo(5);assertThat(config.snapshot().revision()).isEqualTo(base);
        }finally{
            owned.forEach(p->permits.finish(p,true,false,true));
            // 이 클래스의 격리 fixture 초기 상태만 복원합니다. 제품의 활성화/rollback 경로가 아닙니다.
            jdbc.sql("UPDATE gw.runtime_active SET revision=:revision,version=:version,operation_id=:operation,admission_open=:open,limit_epoch=:epoch,normalization_pending=:pending,guard_request_id=:guard WHERE id=1").param("revision",before.revision()).param("version",before.version()).param("operation",before.operation()).param("open",before.admissionOpen()).param("epoch",before.epoch()).param("pending",before.normalizationPending()).param("guard",before.guard()).update();
            jdbc.sql("UPDATE gw.capacity_pool SET desired=0 WHERE pool_key IN (:keys)").param("keys",List.of("ENDPOINT:"+a.id(),"GROUP:"+a.group())).update();
        }
    }
    @Test void physicalAliasesAcrossRevisionsAreRejectedWithoutHidingExistingHeld(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var p=acquire(request(revision,List.of(e),"A",InferenceCallContext.Purpose.CLASSIFY));
        var alias=new InferencePermitPort.Endpoint(id(),id(),e.physicalResource(),"http://alias/v1",1,1);String other=id();prepare(other,List.of(alias));assertThatThrownBy(()->permits.enqueue(request(other,List.of(alias),"B",InferenceCallContext.Purpose.CLASSIFY))).isInstanceOf(IllegalStateException.class);assertThat(held(group)).isOne();permits.finish(p,true,false,true);
    }
    @Test void aHundredSaturatedWaitersUseOneReadPerCoordinatorPollWithoutHoldingTransactions(){
        String group=id(),revision=id();var e=endpoint(id(),group,1);prepare(revision,List.of(e));var p=acquire(request(revision,List.of(e),"holder",InferenceCallContext.Purpose.CLASSIFY));var waiters=new ArrayList<InferencePermitPort.Request>();
        for(int i=0;i<100;i++){var r=request(revision,List.of(e),"replica-"+(i%2),InferenceCallContext.Purpose.COMPOSER);permits.enqueue(r);waiters.add(r);}
        long started=System.nanoTime();for(int poll=0;poll<20;poll++){assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();assertThat(permits.nextWaiting(waiters.stream().map(InferencePermitPort.Request::id).toList())).isEmpty();}
        System.out.println("P04_DB_WAIT N=100 saturatedSelectorQueries=20 elapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        waiters.forEach(permits::abandon);permits.finish(p,true,true,false);
    }
    private com.nori.ai.gateway.integration.inference.RevisionInferenceRuntime preparedRuntime(String address,String revision,String modelRevision){
        var env=new org.springframework.core.env.StandardEnvironment();env.getPropertySources().remove("systemProperties");env.getPropertySources().remove("systemEnvironment");
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))env.getPropertySources().addLast(source);}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        String group=id(),generation=id(),embedding=id();var overrides=new HashMap<String,Object>();
        for(var role:List.of("generation","embedding")){String prefix="ai.gateway.inference."+role+".endpoints[0].";overrides.put(prefix+"id",role.equals("generation")?generation:embedding);overrides.put(prefix+"baseUrl",address);overrides.put(prefix+"resourceGroup",group);overrides.put(prefix+"maxConcurrentRequests",1);}
        overrides.put("ai.gateway.inference.resourceGroups."+group+".maxConcurrentRequests",1);overrides.put("ai.gateway.inference.resourceGroups."+group+".physicalResourceId","physical-"+group);
        overrides.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");overrides.put("ai.gateway.inference.profiles.generation.tc-chat-current.revision",modelRevision);overrides.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");overrides.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolation",overrides));
        var inference=com.nori.ai.gateway.integration.inference.ModelProfileSettings.inferenceIdentity(env);String document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(Map.of("systems",Map.of("TC",Map.of()),"inference",inference));
        config.prepare(new RuntimeConfigRepository.Revision(revision,HASH,document,"fixture","pipeline","job","commit",HASH,HASH,HASH,HASH,"fixture-v2",5,25,60,180,Map.of("GROUP:"+group,1L,"ENDPOINT:"+generation,1L,"ENDPOINT:"+embedding,1L)));
        return new com.nori.ai.gateway.integration.inference.RevisionInferenceRuntime(env,new GenerationSemaphore(1),(transport,counts)->transport,revision,permits);
    }
    @Test void preparedRevisionReadinessCanReplaceAnUnhealthyBootEndpointWithoutMixingItsProfile(){
        var aCounts=new AtomicReference<com.nori.ai.gateway.core.budget.PromptTokenCounting>();var rCounts=new AtomicReference<com.nori.ai.gateway.core.budget.PromptTokenCounting>();
        java.util.function.Function<AtomicReference<com.nori.ai.gateway.core.budget.PromptTokenCounting>,java.util.function.Function<OllamaEndpointStub.Received,OllamaEndpointStub.Reply>> responder=counts->request->request.path().endsWith("chat/completions")?new OllamaEndpointStub.Json(200,OllamaEndpointStub.completion("응답",counts.get().count(List.of(new com.nori.ai.gateway.core.budget.ChatMessage(com.nori.ai.gateway.core.budget.ChatMessage.Role.USER,"응답"))))):OllamaEndpointStub.healthy(request);
        try(var baseServer=new OllamaEndpointStub(responder.apply(aCounts));var targetServer=new OllamaEndpointStub(responder.apply(rCounts))){
            String base=id(),target=id();try(var a=preparedRuntime(baseServer.baseUrl()+"/v1",base,"b".repeat(64));var r=preparedRuntime(targetServer.baseUrl()+"/v1",target,"c".repeat(64))){
                aCounts.set(a.counter);rCounts.set(r.counter);
                var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
                try(var probe=new com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe(new com.nori.ai.gateway.integration.inference.InferenceEndpointConfig(a.settings),a.client,a.tokenizer)){
                    var readiness=new com.nori.ai.gateway.integration.inference.InferenceReadinessService(probe,java.time.Clock.systemUTC(),meters);assertThat(readiness.refresh().state()).isEqualTo(com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.State.READY);
                    baseServer.respond(request->new OllamaEndpointStub.Json(503,"{}"));assertThat(readiness.refresh().state()).isEqualTo(com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.State.INFERENCE_UNAVAILABLE);
                    var operation=new CancellationToken();operation.deadline(java.time.Instant.now().plusSeconds(10),java.time.Clock.systemUTC());assertThat(r.client.prepareModels(operation).orElseThrow().state()).isEqualTo(com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.State.READY);
                    long previous=baseServer.received().size();var embeddedRevision=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(config.revisionDocument(target)).path("inference").path("profiles").path("embedding").path("tc-embedding-current").path("revision").asText();var identity=new com.nori.ai.gateway.integration.inference.InferenceReadinessService.RevisionIdentity(target,"tc-chat-current","c".repeat(64),"tc-embedding-current",embeddedRevision);readiness.revisionSource(identity,()->r.client.prepareModels().orElseThrow());assertThat(readiness.ready()).isFalse();assertThat(readiness.refresh().state()).isEqualTo(com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.State.READY);assertThat(baseServer.received()).hasSize((int)previous);assertThat(readiness.snapshot().identity()).isEqualTo(identity);assertThat(readiness.ready()).isTrue();
                    assertThat(jdbc.sql("SELECT DISTINCT model_revision FROM gw.inference_call WHERE config_revision=:revision AND purpose='PREPARE' AND model_revision=:model AND state='RELEASED'").param("revision",target).param("model","c".repeat(64)).query(String.class).list()).containsExactly("c".repeat(64));assertThat(config.snapshot().revision()).isNull();
                }finally{meters.close();}
            }
        }
    }
    @Test void actualRevisionRuntimeUsesOneGlobalSlotAcrossFiveConcurrentHttpCalls()throws Exception{
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);var threads=Executors.newVirtualThreadPerTaskExecutor();server.setExecutor(threads);
        var counter=new AtomicReference<com.nori.ai.gateway.core.budget.PromptTokenCounting>();var active=new AtomicInteger();var maximum=new AtomicInteger();
        server.createContext("/v1/chat/completions",exchange->{int n=active.incrementAndGet();maximum.accumulateAndGet(n,Math::max);try{
            var root=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(exchange.getRequestBody().readAllBytes());var messages=new ArrayList<com.nori.ai.gateway.core.budget.ChatMessage>();
            for(var message:root.path("messages"))messages.add(new com.nori.ai.gateway.core.budget.ChatMessage(com.nori.ai.gateway.core.budget.ChatMessage.Role.valueOf(message.path("role").asText().toUpperCase(Locale.ROOT)),message.path("content").asText()));
            int tokens=counter.get().count(messages);String response="{\"id\":\"call\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"qwen3:4b\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"응답\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":"+tokens+",\"completion_tokens\":2,\"total_tokens\":"+(tokens+2)+"}}";
            byte[] bytes=response.getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
        }finally{active.decrementAndGet();exchange.close();}});server.start();
        try{
            var environment=new org.springframework.core.env.StandardEnvironment();environment.getPropertySources().remove("systemProperties");environment.getPropertySources().remove("systemEnvironment");
            for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))environment.getPropertySources().addLast(source);
            var overrides=new HashMap<String,Object>();String address="http://127.0.0.1:"+server.getAddress().getPort()+"/v1",group=id(),generation=id(),embedding=id(),revision=id();
            overrides.put("ai.gateway.inference.generation.endpoints[0].id",generation);overrides.put("ai.gateway.inference.generation.endpoints[0].resourceGroup",group);overrides.put("ai.gateway.inference.generation.endpoints[0].baseUrl",address);overrides.put("ai.gateway.inference.generation.endpoints[0].maxConcurrentRequests",1);
            overrides.put("ai.gateway.inference.embedding.endpoints[0].id",embedding);overrides.put("ai.gateway.inference.embedding.endpoints[0].resourceGroup",group);overrides.put("ai.gateway.inference.embedding.endpoints[0].baseUrl",address);overrides.put("ai.gateway.inference.embedding.endpoints[0].maxConcurrentRequests",1);
            overrides.put("ai.gateway.inference.resourceGroups."+group+".maxConcurrentRequests",1);overrides.put("ai.gateway.inference.resourceGroups."+group+".physicalResourceId","physical-"+group);
            overrides.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");overrides.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");
            environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolation",overrides));
            var inference=com.nori.ai.gateway.integration.inference.ModelProfileSettings.inferenceIdentity(environment);
            String document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(Map.of("systems",Map.of("TC",Map.of()),"inference",inference));
            config.prepare(new RuntimeConfigRepository.Revision(revision,HASH,document,"fixture","pipeline","job","commit",HASH,HASH,HASH,HASH,"fixture-v2",5,25,60,180,Map.of("GROUP:"+group,1L,"ENDPOINT:"+generation,1L,"ENDPOINT:"+embedding,1L)));
            String secondRevision=id();config.prepare(new RuntimeConfigRepository.Revision(secondRevision,HASH,document,"fixture","pipeline","job","commit",HASH,HASH,HASH,HASH,"fixture-v2",5,25,60,180,Map.of("GROUP:"+group,1L,"ENDPOINT:"+generation,1L,"ENDPOINT:"+embedding,1L)));
            try(var replica=new com.nori.ai.gateway.integration.inference.RevisionInferenceRuntime(environment,new GenerationSemaphore(1),(transport,counts)->transport,secondRevision,permits);var runtime=new com.nori.ai.gateway.integration.inference.RevisionInferenceRuntime(environment,new GenerationSemaphore(1),(transport,counts)->transport,revision,permits);var workers=Executors.newVirtualThreadPerTaskExecutor()){
                counter.set(runtime.counter);var calls=new ArrayList<Future<com.nori.ai.gateway.core.port.InferenceClient.ChatOutcome>>();
                for(int i=0;i<5;i++){final int number=i;calls.add(workers.submit(()->(number%2==0?runtime:replica).client.chatScoped(com.nori.ai.gateway.core.budget.CallType.CLASSIFY,List.of(new com.nori.ai.gateway.core.budget.ChatMessage(com.nori.ai.gateway.core.budget.ChatMessage.Role.USER,"질문"+number)),runtime.settings.policy().budget(com.nori.ai.gateway.core.budget.CallType.CLASSIFY).requestMaxTokens(),InferenceCallContext.operation("TC",InferenceCallContext.OwnerKind.REVIEW,new CancellationToken(),InferenceCallContext.Purpose.CLASSIFY),null)));}
                for(var call:calls)assertThat(call.get(15,TimeUnit.SECONDS)).isInstanceOf(com.nori.ai.gateway.core.port.InferenceClient.Completed.class);
                assertThat(maximum.get()).isOne();assertThat(held(group)).isZero();assertThat(jdbc.sql("SELECT count(DISTINCT instance_id) FROM gw.inference_call WHERE config_revision IN (:ids)").param("ids",List.of(revision,secondRevision)).query(Long.class).single()).isEqualTo(2);assertThat(jdbc.sql("SELECT count(*) FROM gw.inference_call WHERE config_revision IN (:ids) AND state='RELEASED'").param("ids",List.of(revision,secondRevision)).query(Long.class).single()).isEqualTo(5);
            }
        }finally{server.stop(0);threads.shutdownNow();}
    }
    @Test void anOperationContextHoldsOneCallSoPrecedentBatchesTakeAFreshContextEach()throws Exception{
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);var threads=Executors.newVirtualThreadPerTaskExecutor();server.setExecutor(threads);
        var batches=new CopyOnWriteArrayList<Integer>();
        server.createContext("/v1/embeddings",exchange->{try{
            int count=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(exchange.getRequestBody().readAllBytes()).path("input").size();batches.add(count);
            var rows=new StringJoiner(",");for(int i=0;i<count;i++)rows.add("{\"object\":\"embedding\",\"index\":"+i+",\"embedding\":[1.0,0.0,0.0]}");
            byte[] bytes=("{\"object\":\"list\",\"data\":["+rows+"],\"model\":\"bge-m3\",\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
        }finally{exchange.close();}});server.start();
        try{
            var environment=new org.springframework.core.env.StandardEnvironment();environment.getPropertySources().remove("systemProperties");environment.getPropertySources().remove("systemEnvironment");
            for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))environment.getPropertySources().addLast(source);
            var overrides=new HashMap<String,Object>();String address="http://127.0.0.1:"+server.getAddress().getPort()+"/v1",group=id(),generation=id(),embedding=id(),revision=id();
            overrides.put("ai.gateway.inference.generation.endpoints[0].id",generation);overrides.put("ai.gateway.inference.generation.endpoints[0].resourceGroup",group);overrides.put("ai.gateway.inference.generation.endpoints[0].baseUrl",address);overrides.put("ai.gateway.inference.generation.endpoints[0].maxConcurrentRequests",1);
            overrides.put("ai.gateway.inference.embedding.endpoints[0].id",embedding);overrides.put("ai.gateway.inference.embedding.endpoints[0].resourceGroup",group);overrides.put("ai.gateway.inference.embedding.endpoints[0].baseUrl",address);overrides.put("ai.gateway.inference.embedding.endpoints[0].maxConcurrentRequests",1);
            overrides.put("ai.gateway.inference.resourceGroups."+group+".maxConcurrentRequests",1);overrides.put("ai.gateway.inference.resourceGroups."+group+".physicalResourceId","physical-"+group);
            overrides.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");overrides.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");overrides.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
            environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolation",overrides));
            var inference=com.nori.ai.gateway.integration.inference.ModelProfileSettings.inferenceIdentity(environment);
            String document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(Map.of("systems",Map.of("TC",Map.of()),"inference",inference));
            config.prepare(new RuntimeConfigRepository.Revision(revision,HASH,document,"fixture","pipeline","job","commit",HASH,HASH,HASH,HASH,"fixture-v2",5,25,60,180,Map.of("GROUP:"+group,1L,"ENDPOINT:"+generation,1L,"ENDPOINT:"+embedding,1L)));
            try(var runtime=new com.nori.ai.gateway.integration.inference.RevisionInferenceRuntime(environment,new GenerationSemaphore(1),(transport,counts)->transport,revision,permits)){
                var needs=List.of(new com.nori.ai.gateway.core.llm.ClassificationExamples.Need("status",null));
                var examples=List.of(new com.nori.ai.gateway.core.llm.ClassificationExamples.Example("PHOTO_001 설비 상태 알려줘",needs),
                    new com.nori.ai.gateway.core.llm.ClassificationExamples.Example("모델 새로 만들려면 어떻게 해?",needs),new com.nori.ai.gateway.core.llm.ClassificationExamples.Example("로그인 화면은 어디야?",needs));
                java.util.function.Supplier<InferenceCallContext> fresh=()->InferenceCallContext.operation("SYSTEM",InferenceCallContext.OwnerKind.INDEX,new CancellationToken(),InferenceCallContext.Purpose.INDEX_EMBEDDING);
                // 작업 단위 문맥은 실행권 장부에 작업 행 하나로 기록되므로, 같은 문맥으로 두 번째 묶음을 보내면 작업 행이 겹쳐 임베딩 실패가 됩니다.
                var reused=fresh.get();
                assertThatThrownBy(()->new com.nori.ai.gateway.core.llm.ClassificationExamples(1).prepare(runtime.client,examples,()->reused))
                    .isInstanceOfSatisfying(com.nori.ai.gateway.core.port.InferenceClient.EmbeddingFailed.class,failure->assertThat(org.springframework.dao.DataIntegrityViolationException.class.isAssignableFrom(load(failure.errorClass()))).as(failure.errorClass()).isTrue());
                assertThat(batches).containsExactly(1);
                // 묶음마다 새 문맥을 받으면 모든 묶음이 실행권을 얻어 임베딩되고, 분류할 때는 질문만 임베딩합니다.
                batches.clear();var precedents=new com.nori.ai.gateway.core.llm.ClassificationExamples(1);precedents.prepare(runtime.client,examples,fresh);
                assertThat(batches).containsExactly(1,1,1);
                assertThat(precedents.nearest(runtime.client,examples,"PHOTO_002 설비 상태 알려줘",2,fresh.get())).hasSize(2);
                assertThat(batches).containsExactly(1,1,1,1);assertThat(held(group)).isZero();
            }
        }finally{server.stop(0);threads.shutdownNow();}
    }
    private static Class<?> load(String name){try{return Class.forName(name);}catch(ClassNotFoundException missing){throw new AssertionError("임베딩 실패 원인 클래스를 찾을 수 없습니다: "+name,missing);}}
}
