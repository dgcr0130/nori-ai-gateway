package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.*;
import com.nori.ai.gateway.integration.testing.InferenceFixtures;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class GlobalInferenceRoutingTest {
    /** 제품 정본의 지원 프로필을 재사용하되 네트워크·차원·C만 격리 대역에 명시 결속합니다. */
    private static org.springframework.core.env.ConfigurableEnvironment profileEnvironment(String baseUrl,int capacity) {
        var env=new org.springframework.core.env.StandardEnvironment();env.getPropertySources().remove("systemProperties");env.getPropertySources().remove("systemEnvironment");
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("profile-fixture",new org.springframework.core.io.FileSystemResource(java.nio.file.Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))env.getPropertySources().addLast(source);}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        var values=new java.util.LinkedHashMap<String,Object>();values.put("ai.gateway.inference.resourceGroups.gpu-77.maxConcurrentRequests",capacity);
        values.put("ai.gateway.inference.generation.endpoints[0].id","generation-77");values.put("ai.gateway.inference.generation.endpoints[0].resourceGroup","gpu-77");values.put("ai.gateway.inference.embedding.endpoints[0].id","embedding-77");values.put("ai.gateway.inference.embedding.endpoints[0].resourceGroup","gpu-77");values.put("ai.gateway.inference.generation.endpoints[0].baseUrl",baseUrl);values.put("ai.gateway.inference.embedding.endpoints[0].baseUrl",baseUrl);
        values.put("ai.gateway.inference.generation.endpoints[0].maxConcurrentRequests",capacity);values.put("ai.gateway.inference.embedding.endpoints[0].maxConcurrentRequests",capacity);
        values.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");values.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");
        values.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);values.put("ai.gateway.runtime.configRevision","fixture");
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolated-profile",values));return env;
    }

    static class Permits implements InferencePermitPort {
        final int capacity;int held,max;long polls,acquires;final LinkedHashMap<UUID,Request> waiters=new LinkedHashMap<>();final Map<UUID,Permit> calls=new HashMap<>();final Map<UUID,String> states=new HashMap<>();
        Permits(int capacity){this.capacity=capacity;}
        public String bindRevision(String preferred,String document){return preferred;}
        public synchronized void enqueue(Request r){waiters.put(r.id(),r);}
        public synchronized Optional<UUID> nextWaiting(Collection<UUID> local){polls++;return held<capacity?waiters.keySet().stream().filter(local::contains).findFirst():Optional.empty();}
        public synchronized Optional<Permit> tryAcquire(Request r){acquires++;if(held>=capacity)return Optional.empty();var p=new Permit(r.id(),r.instance(),r.context().execution()==null?0:r.context().execution().attempt(),r.revision(),r.endpoints().getFirst());held++;max=Math.max(max,held);calls.put(p.id(),p);states.put(p.id(),"RESERVED");waiters.remove(r.id());return Optional.of(p);}
        public synchronized boolean arm(Permit p){states.put(p.id(),"ARMED");return true;}
        public synchronized boolean finish(Permit p,boolean closed,boolean ended,boolean unsent){if(!calls.containsKey(p.id())||states.get(p.id()).equals("RELEASED"))return false;boolean safe=closed&&(ended||unsent);states.put(p.id(),safe?"RELEASED":"HELD_UNKNOWN");if(safe)held--;return safe;}
        public synchronized void abandon(UUID id,String instance){waiters.remove(id);}
    }
    static final class Server implements AutoCloseable {
        final HttpServer http;final ExecutorService threads=Executors.newVirtualThreadPerTaskExecutor();final AtomicInteger active=new AtomicInteger(),max=new AtomicInteger(),requests=new AtomicInteger();final Set<String> connections=ConcurrentHashMap.newKeySet();volatile CountDownLatch release;volatile int barrierSize;final CountDownLatch barrier=new CountDownLatch(1);volatile String embeddingReply=InferenceTransportContractTest.EMBEDDING;volatile int status=200;long lastEmpty,maxEmptyGap;
        private synchronized int enter(){int count=active.incrementAndGet();if(count==1&&lastEmpty!=0)maxEmptyGap=Math.max(maxEmptyGap,System.nanoTime()-lastEmpty);return count;}
        private synchronized void leave(){if(active.decrementAndGet()==0)lastEmpty=System.nanoTime();}
        Server()throws Exception{http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);http.setExecutor(threads);http.createContext("/v1",x->{
            int count=enter();max.accumulateAndGet(count,Math::max);requests.incrementAndGet();connections.add(x.getRemoteAddress().toString());
            try{var body=new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);if(barrierSize>0){if(active.get()>=barrierSize)barrier.countDown();try{if(!barrier.await(10,TimeUnit.SECONDS))throw new IllegalStateException("C barrier 미진입");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}}var latch=release;if(latch!=null)try{latch.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
                String response=status!=200?"{}":x.getRequestURI().getPath().endsWith("models")?"{\"data\":[{\"id\":\"qwen3:4b\"},{\"id\":\"bge-m3\"}]}":x.getRequestURI().getPath().endsWith("embeddings")?embeddingReply:InferenceTransportContractTest.completion("답변",50).replace("\"length\"","\"stop\"");byte[] bytes=response.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json");if(status==503)x.getResponseHeaders().set("Retry-After","0");x.sendResponseHeaders(status,bytes.length);x.getResponseBody().write(bytes);
            }finally{x.close();leave();}
        });http.start();}
        String url(){return "http://127.0.0.1:"+http.getAddress().getPort()+"/v1";}
        public void close(){if(release!=null)release.countDown();http.stop(0);threads.shutdownNow();}
    }
    private DurableInferenceRouting routing(Server server,Permits permits){var env=profileEnvironment(server.url(),permits.capacity);return new DurableInferenceRouting(env,"fixture",permits,new PreCallBudgetAssert(messages->50,TokenBudgetPolicy.current()),new TruncationDetector(),java.util.function.UnaryOperator.identity());}
    private InferenceCallContext context(int i){return InferenceCallContext.operation("TC",InferenceCallContext.OwnerKind.REVIEW,new CancellationToken(),i%3==0?InferenceCallContext.Purpose.QUERY_EMBEDDING:i%2==0?InferenceCallContext.Purpose.CLASSIFY:InferenceCallContext.Purpose.COMPOSER);}
    @ParameterizedTest @ValueSource(ints={1,5,10}) void sameBuildRunsOneHundredMixedCallsWithIndependentWorkflowProgressAndBoundedC(int capacity)throws Exception{
        var permits=new Permits(capacity);try(var server=new Server();var routing=routing(server,permits);var workers=Executors.newVirtualThreadPerTaskExecutor()){
            server.barrierSize=capacity;var futures=new ArrayList<Future<?>>();var stages=new CountDownLatch(100);long started=System.nanoTime();
            for(int i=0;i<100;i++){final int n=i;futures.add(workers.submit(()->{stages.countDown();var c=context(n);if(n%3==0)assertThat(routing.embed(List.of("probe"),c)).hasSize(1);else assertThat(routing.chatScoped(n%2==0?CallType.CLASSIFY:CallType.COMPOSER,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(n%2==0?CallType.CLASSIFY:CallType.COMPOSER).requestMaxTokens(),c,null)).isInstanceOf(InferenceClient.Completed.class);}));}
            assertThat(stages.await(10,TimeUnit.SECONDS)).isTrue();for(var future:futures)future.get(30,TimeUnit.SECONDS);
            assertThat(server.requests.get()).isEqualTo(100);assertThat(permits.max).isLessThanOrEqualTo(capacity);assertThat(server.max.get()).isEqualTo(capacity);assertThat(permits.held).isZero();assertThat(server.connections.size()).isLessThan(100);
            System.out.println("P04_ROUTING C="+capacity+" N=100 remoteMax="+server.max+" polls="+permits.polls+" acquireTx="+permits.acquires+" connections="+server.connections.size()+" timeouts=0 maxRemoteEmptyGapUs="+TimeUnit.NANOSECONDS.toMicros(server.maxEmptyGap)+" elapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        }
    }

    @Test void aCancelledPreSendGateReturnsOnceButAnEnteredSenderWithoutRemoteProofStaysHeld(){
        var port=new Permits(1);var context=context(1);var request=new InferencePermitPort.Request(UUID.randomUUID(),"instance","fixture","model",context,List.of(new InferencePermitPort.Endpoint("endpoint","group","physical","http://local/v1",1,1)),Duration.ofSeconds(60));port.enqueue(request);var p=port.tryAcquire(request).orElseThrow();
        var before=new InferenceCallHandle(port,p);before.arm(context.cancellation());before.abort();assertThatThrownBy(before::enterExecute).isInstanceOf(IllegalStateException.class);before.close();before.close();assertThat(port.held).isZero();
        port.enqueue(request);p=port.tryAcquire(request).orElseThrow();var entered=new InferenceCallHandle(port,p);entered.arm(context.cancellation());entered.enterExecute();entered.httpPossible();entered.abort();entered.executeEnded();entered.close();assertThat(port.held).isOne();assertThat(port.states.get(p.id())).isEqualTo("HELD_UNKNOWN");
    }
    @Test void oneHundredWaitingCallsSharePollAndCancelledWaitersNeverSend()throws Exception{
        var permits=new Permits(1);try(var server=new Server();var routing=routing(server,permits);var workers=Executors.newVirtualThreadPerTaskExecutor()){
            server.release=new CountDownLatch(1);var holder=workers.submit(()->routing.embed(List.of("probe"),context(1)));long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(server.active.get()!=1&&System.nanoTime()<until)Thread.onSpinWait();assertThat(server.active.get()).isOne();
            var tokens=new ArrayList<CancellationToken>();var futures=new ArrayList<Future<?>>();for(int i=0;i<100;i++){var token=new CancellationToken();tokens.add(token);var c=InferenceCallContext.operation("TC",InferenceCallContext.OwnerKind.REVIEW,token,InferenceCallContext.Purpose.QUERY_EMBEDDING);futures.add(workers.submit(()->{try{routing.embed(List.of("probe"),c);}catch(InferenceClient.EmbeddingFailed cancelled){assertThat(cancelled.reason()).isEqualTo(InferenceClient.FailureReason.INTERRUPTED);}}));}
            // 제어 서버가 송신을 보류하는 실제 2초 동안 DB selector 수를 계측합니다.
            var heldFor=new CountDownLatch(1);assertThat(heldFor.await(2,TimeUnit.SECONDS)).isFalse();tokens.forEach(t->t.signal(CancellationToken.Reason.CANCELLED));for(var future:futures)future.get(10,TimeUnit.SECONDS);
            assertThat(permits.polls).isLessThan(150);assertThat(server.requests.get()).isOne();System.out.println("P04_WAIT N=100 holdSeconds=2 selectorQueries="+permits.polls+" acquireTx="+permits.acquires);server.release.countDown();holder.get(10,TimeUnit.SECONDS);
        }
    }
    @Test void completeEmbeddingEnvelopeEndsRemoteWorkEvenWhenItsDimensionCannotBeAdopted()throws Exception{
        var permits=new Permits(1);try(var server=new Server();var routing=routing(server,permits)){
            server.embeddingReply=InferenceTransportContractTest.EMBEDDING.replace("0.25,0.5,0.75","0.25");
            assertThatThrownBy(()->routing.embed(List.of("probe"),context(1))).isInstanceOf(InferenceClient.EmbeddingFailed.class);assertThat(permits.held).isZero();
            server.embeddingReply=InferenceTransportContractTest.EMBEDDING;assertThat(routing.embed(List.of("probe"),context(2))).hasSize(1);assertThat(permits.held).isZero();
        }
    }
    @Test void cancellationOfAnEnteredSocketDoesNotClaimThatTheRemoteHandlerEnded()throws Exception{
        var permits=new Permits(1);try(var server=new Server();var routing=routing(server,permits);var workers=Executors.newVirtualThreadPerTaskExecutor()){
            server.release=new CountDownLatch(1);var token=new CancellationToken();var callContext=InferenceCallContext.operation("TC",InferenceCallContext.OwnerKind.REVIEW,token,InferenceCallContext.Purpose.CLASSIFY);
            var result=workers.submit(()->routing.chatScoped(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(CallType.CLASSIFY).requestMaxTokens(),callContext,null));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(server.active.get()!=1&&System.nanoTime()<deadline)Thread.onSpinWait();assertThat(server.active.get()).isOne();token.signal(CancellationToken.Reason.CANCELLED);
            assertThat(result.get(5,TimeUnit.SECONDS)).isInstanceOf(InferenceClient.CallFailed.class);assertThat(server.active.get()).isOne();assertThat(permits.held).isOne();server.release.countDown();
        }
    }
    @Test void logicalCallDeadlineIncludesPermitWaitAndIsNotRestartedWhenSending()throws Exception{
        var permits=new Permits(1);permits.held=1;try(var server=new Server();var workers=Executors.newVirtualThreadPerTaskExecutor()){
            server.release=new CountDownLatch(1);var env=profileEnvironment(server.url(),1);env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("short-call",Map.of("ai.gateway.inference.profiles.generation.tc-chat-current.requestTimeout","1s")));
            try(var routing=new DurableInferenceRouting(env,"fixture",permits,new PreCallBudgetAssert(messages->50,TokenBudgetPolicy.current()),new TruncationDetector(),java.util.function.UnaryOperator.identity())){
                long started=System.nanoTime();var result=workers.submit(()->routing.chatScoped(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(CallType.CLASSIFY).requestMaxTokens(),context(1),null));
                assertThat(new CountDownLatch(1).await(250,TimeUnit.MILLISECONDS)).isFalse();synchronized(permits){permits.held=0;}
                assertThat(result.get(3,TimeUnit.SECONDS)).isInstanceOf(InferenceClient.CallFailed.class);long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
                assertThat(elapsed).isBetween(800L,1700L);assertThat(server.requests.get()).isOne();assertThat(permits.held).isOne();server.release.countDown();System.out.println("P04_FIXED_CALL_DEADLINE limitMs=1000 waitMs=250 elapsedMs="+elapsed);
            }
        }
    }
    @Test void readinessContractIsCheckedOnceAndBusyIsNotAnEndpointFailure()throws Exception{
        var permits=new Permits(1);try(var server=new Server();var routing=routing(server,permits)){
            assertThat(routing.prepare().state()).isEqualTo(OpenAiReadinessProbe.State.READY);assertThat(permits.acquires).isEqualTo(2);
            permits.held=1;assertThat(routing.prepare().state()).isEqualTo(OpenAiReadinessProbe.State.READY);assertThat(permits.acquires).isEqualTo(2);permits.held=0;
            var second=new Permits(1);second.held=1;try(var busy=routing(server,second)){assertThat(busy.prepare().state()).isEqualTo(OpenAiReadinessProbe.State.BUSY);assertThat(second.held).isOne();}
        }
    }
    @Test void preparationUsesTheSuppliedDeadlineAndFairlyWaitsForTheExistingSlot()throws Exception{
        var permits=new Permits(1);permits.held=1;try(var server=new Server();var routing=routing(server,permits);var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var operation=new CancellationToken();operation.deadline(java.time.Instant.now().plusSeconds(5),java.time.Clock.systemUTC());var result=workers.submit(()->routing.prepare(operation));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);boolean queued=false;while(System.nanoTime()<deadline){synchronized(permits){queued=!permits.waiters.isEmpty();}if(queued)break;Thread.onSpinWait();}assertThat(queued).isTrue();synchronized(permits){permits.held=0;}
            assertThat(result.get(5,TimeUnit.SECONDS).state()).isEqualTo(OpenAiReadinessProbe.State.READY);assertThat(permits.max).isOne();assertThat(permits.held).isZero();
        }
    }
    @Test void contextFreeGenerationQueuesAsItsActualRoleInsteadOfPeriodicReadiness()throws Exception{
        var permits=new Permits(1);permits.held=1;try(var server=new Server();var routing=routing(server,permits);var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var result=workers.submit(()->routing.chat(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(CallType.CLASSIFY).requestMaxTokens()));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);boolean queued=false;while(System.nanoTime()<deadline){synchronized(permits){queued=permits.waiters.values().stream().anyMatch(r->r.context().purpose()==InferenceCallContext.Purpose.CLASSIFY);}if(queued)break;Thread.onSpinWait();}assertThat(queued).isTrue();assertThat(result.isDone()).isFalse();synchronized(permits){permits.held=0;}
            assertThat(result.get(5,TimeUnit.SECONDS)).isInstanceOf(InferenceClient.Completed.class);assertThat(server.requests.get()).isOne();assertThat(permits.held).isZero();
        }
    }
    @Test void bootAndStoredRevisionUseTheDeclaredArrayIdentityWithoutReadingEnvironmentDuringCalls()throws Exception{
        try(var server=new Server()){
            var env=profileEnvironment(server.url(),1);String original=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(ModelProfileSettings.inferenceIdentity(env));
            assertThat(com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(original).path("embedding").path("endpoints").isArray()).isTrue();var reads=new AtomicInteger();
            var source=(org.springframework.core.env.MapPropertySource)env.getPropertySources().get("isolated-profile");env.getPropertySources().replace("isolated-profile",new org.springframework.core.env.MapPropertySource("isolated-profile",source.getSource()){@Override public Object getProperty(String name){reads.incrementAndGet();return super.getProperty(name);}});
            for(boolean stored:List.of(false,true)){
                var permits=new Permits(1){@Override public String bindRevision(String preferred,String document){assertThat(preferred).isEqualTo("fixture");assertThat(com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(document)).isEqualTo(com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(original));return preferred;}};
                try(var routing=new DurableInferenceRouting(env,stored?"fixture":null,permits,new PreCallBudgetAssert(messages->50,TokenBudgetPolicy.current()),new TruncationDetector(),java.util.function.UnaryOperator.identity(),stored?original:null)){
                    reads.set(0);assertThat(routing.embed(List.of("probe"),context(1))).hasSize(1);assertThat(reads).hasValue(0);
                }
            }
        }
    }
    @Test void aBoundCallDoesNotSelectProfilesOrReloadTheirHashedAssets()throws Exception{
        var permits=new Permits(1);try(var server=new Server()){
            var env=profileEnvironment(server.url(),1);var source=(org.springframework.core.env.MapPropertySource)env.getPropertySources().get("isolated-profile");var reads=new AtomicInteger();
            env.getPropertySources().replace("isolated-profile",new org.springframework.core.env.MapPropertySource("isolated-profile",source.getSource()){@Override public Object getProperty(String name){reads.incrementAndGet();return super.getProperty(name);}});
            try(var routing=new DurableInferenceRouting(env,"fixture",permits,new PreCallBudgetAssert(messages->50,TokenBudgetPolicy.current()),new TruncationDetector(),java.util.function.UnaryOperator.identity())){
                routing.embed(List.of("warmup"),context(1));assertThat(reads.get()).isPositive();reads.set(0);
                assertThat(routing.embed(List.of("probe"),context(1))).hasSize(1);assertThat(routing.chat(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(CallType.CLASSIFY).requestMaxTokens())).isInstanceOf(InferenceClient.Completed.class);assertThat(reads).hasValue(0);
            }
        }
    }
    @Test void aConnectionFailureBeforeTheHttpBoundaryReturnsAnUnsentCallInsteadOfPoisoningC()throws Exception{
        var permits=new Permits(1);try(var reserved=new java.net.Socket()){
            reserved.bind(new InetSocketAddress("127.0.0.1",0));var env=profileEnvironment("http://127.0.0.1:"+reserved.getLocalPort()+"/v1",1);
            try(var routing=new DurableInferenceRouting(env,"fixture",permits,new PreCallBudgetAssert(messages->50,TokenBudgetPolicy.current()),new TruncationDetector(),java.util.function.UnaryOperator.identity())){
                assertThat(routing.chatScoped(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(CallType.CLASSIFY).requestMaxTokens(),context(1),null)).isInstanceOfSatisfying(InferenceClient.CallFailed.class,failed->assertThat(failed.callMetadata().sent()).isFalse());assertThat(permits.held).isZero();
            }
        }
    }
    @Test void aRetryAfterZeroMetadataResponseStillProducesOnlyOneRequestPerEndpoint()throws Exception{
        var permits=new Permits(1);try(var server=new Server();var routing=routing(server,permits)){
            server.status=503;assertThat(routing.prepare().state()).isEqualTo(OpenAiReadinessProbe.State.INFERENCE_UNAVAILABLE);assertThat(server.requests.get()).isEqualTo(2);assertThat(permits.acquires).isZero();
        }
    }
    @Test void aLostReservationAcknowledgementFinalizesItsUnsentOwnerBeforeReturningFailure()throws Exception{
        var permits=new Permits(1){
            @Override public synchronized Optional<Permit> tryAcquire(Request r){super.tryAcquire(r).orElseThrow();throw new IllegalStateException("격리 commit ACK 유실");}
            @Override public synchronized void abandon(Request r){var p=calls.get(r.id());if(p!=null)finish(p,true,false,true);super.abandon(r.id(),r.instance());}
        };
        try(var server=new Server();var routing=routing(server,permits)){
            assertThat(routing.chatScoped(CallType.CLASSIFY,List.of(new ChatMessage(ChatMessage.Role.USER,"질문")),TokenBudgetPolicy.current().budget(CallType.CLASSIFY).requestMaxTokens(),context(1),null)).isInstanceOf(InferenceClient.CallFailed.class);assertThat(server.requests.get()).isZero();assertThat(permits.held).isZero();assertThat(permits.waiters).isEmpty();
        }
    }
}
