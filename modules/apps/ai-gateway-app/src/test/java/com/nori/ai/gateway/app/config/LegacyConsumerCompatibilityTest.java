package com.nori.ai.gateway.app.config;

import com.nori.ai.integration.api.*;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.tool.*;
import com.nori.ai.integration.web.AiInternalQueryController;
import com.nori.ai.gateway.core.job.CancellationToken;
import com.nori.ai.gateway.core.port.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.integration.system.*;
import com.sun.net.httpserver.HttpServer;
import java.nio.file.*;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;
import static org.assertj.core.api.Assertions.*;

/** 실제 1.0.6 controller/위임/dispatcher를 HTTP로 소비합니다. TC 운영 성능 시험이 아닙니다. */
class LegacyConsumerCompatibilityTest {
    @TempDir Path directory;
    private HttpServer server;private ExecutorService http;private AiToolDispatcher dispatcher;
    private AiIntegrationProperties properties;private Clock clock=Clock.systemUTC();
    private final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),finished=new CountDownLatch(1);
    private final AtomicInteger calls=new AtomicInteger(),httpStatus=new AtomicInteger();private volatile boolean hold;
    private final Gate gate=new Gate();
    private final HttpOutboundLimiter outbound=new HttpOutboundLimiter();
    private int queue=20;
    @BeforeEach void setup()throws Exception{
        System.out.println("P08C_TEMP_DIRECTORY="+directory.toAbsolutePath());
        Path token=directory.resolve("token"),key=directory.resolve("delegation");Files.writeString(token,"fixture-token");Files.writeString(key,Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
        properties=new AiIntegrationProperties(true,AiIntegrationProperties.BrowserCredential.COOKIE,"TC","fixture","http://127.0.0.1",null,null,token,key,List.of("EQP_READ"),"AI_REVIEW",List.of(new AiIntegrationProperties.Tool("example.read",List.of("EQP_READ"))));
        dispatcher=new AiToolDispatcher(clock);
        var handler=AiToolRegistration.of("example.read",call->{calls.incrementAndGet();entered.countDown();try{while(hold&&release.getCount()!=0)try{release.await();}catch(InterruptedException ignored){/* 취소 무시 처리기의 실제 종료를 별도로 관측합니다. */}
            return new AiToolResult(AiToolResult.Status.EMPTY,List.of(),List.of(),List.of(),new AiToolResult.RetentionMeta(List.of(),List.of()));
        }finally{finished.countDown();}});
        var controller=new AiInternalQueryController(properties,new AiDelegationCodec(properties,clock),dispatcher,new AiToolEnvelopeAssembler(),List.of(handler),clock);
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);http=Executors.newVirtualThreadPerTaskExecutor();server.setExecutor(http);
        server.createContext(AiInternalQueryController.PATH,exchange->{try(exchange){var request=new MockHttpServletRequest("POST",AiInternalQueryController.PATH);request.setContentType("application/json");request.setContent(exchange.getRequestBody().readAllBytes());exchange.getRequestHeaders().forEach((name,values)->values.forEach(value->request.addHeader(name,value)));var response=new MockHttpServletResponse();controller.handle(request,response);httpStatus.set(response.getStatus());exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(response.getStatus(),response.getContentAsByteArray().length);exchange.getResponseBody().write(response.getContentAsByteArray());}});server.start();
    }
    @AfterEach void close()throws Exception{release.countDown();if(server!=null)server.stop(0);if(dispatcher!=null)dispatcher.close();if(http!=null){http.shutdownNow();assertThat(http.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}outbound.close();}
    private int activeHttp(){return outbound.snapshot().containsKey("TC")?((Number)((Map<?,?>)outbound.snapshot().get("TC")).get("activeHttp")).intValue():0;}
    private SystemQueryPort.Response invoke(CancellationToken cancellation,boolean nearExpiry)throws Exception{
        Set<String> permissions=Set.of("EQP_READ");Clock issued=nearExpiry?Clock.fixed(clock.instant().minusSeconds(179),ZoneOffset.UTC):clock;
        String delegation=new AiDelegationCodec(properties,issued).issue("actor",permissions);
        var scope=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("actor"),"actor",permissions,AiDelegationCodec.digest(permissions),issued.instant(),clock.instant().plusSeconds(60),UUID.randomUUID().toString());
        var tool=ConfiguredTool.create(OwnerSystem.TC,"example.read","자료 조회",ToolKind.BUSINESS,SchemaContracts.parse("{\"type\":\"object\",\"additionalProperties\":false}"),SchemaContracts.parse("{\"type\":\"object\"}"),List.of("EQP_READ"),5000);
        var settings=new SystemQuerySettings(Map.of(OwnerSystem.TC,new SystemQuerySettings.Endpoint(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),properties.gatewayTokenFile(),1,queue,Duration.ofSeconds(2))));
        return new HttpSystemQueryAdapter(settings,clock,new ContentSanitizer(),gate,outbound).query(new SystemQueryPort.Request(scope,tool,SchemaContracts.parse("{}"),List.of(),delegation,ZoneOffset.UTC,cancellation));
    }
    @Test void existingSdkV1CompletesWithoutTcMetadataOrUpgrade()throws Exception{
        Path jar=Path.of(AiInternalQueryController.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)))).isEqualTo("5a4188fc8c2c9c8645a8f04d2113535566593f7e608f88721fbd535f99a4f4b0");
        assertThat(invoke(new CancellationToken(),false).status()).isEqualTo(com.nori.ai.gateway.core.result.ResultStatus.EMPTY);
        assertThat(calls).hasValue(1);assertThat(activeHttp()).isZero();
    }
    @Test void realLegacyHttp504ReturnsOnlyTheHttpSlotWhileRemoteHandlerRemainsUnknown()throws Exception{
        hold=true;assertThat(invoke(new CancellationToken(),true).status()).isEqualTo(com.nori.ai.gateway.core.result.ResultStatus.TIMEOUT);
        assertThat(httpStatus).hasValue(504);assertThat(entered.getCount()).isZero();assertThat(finished.getCount()).isOne();
        assertThat(dispatcher.activeCount()).isPositive();assertThat(activeHttp()).isZero();
        hold=false;assertThat(invoke(new CancellationToken(),false).status()).isEqualTo(com.nori.ai.gateway.core.result.ResultStatus.EMPTY);assertThat(dispatcher.activeCount()).isPositive();assertThat(activeHttp()).isZero();
        release.countDown();assertThat(finished.await(5,TimeUnit.SECONDS)).isTrue();
    }
    @Test void cancellationWhileWaitingAtGatewayNeverSendsToLegacyHandler()throws Exception{
        gate.state=ToolCallGate.State.WAITING;var cancellation=new CancellationToken();
        try(var caller=Executors.newVirtualThreadPerTaskExecutor()){
            var pending=caller.submit(()->invoke(cancellation,false));assertThat(gate.waiting.await(5,TimeUnit.SECONDS)).isTrue();cancellation.signal(CancellationToken.Reason.CANCELLED);
            assertThat(pending.get(5,TimeUnit.SECONDS).status()).isEqualTo(com.nori.ai.gateway.core.result.ResultStatus.TIMEOUT);
        }
        assertThat(calls).hasValue(0);assertThat(activeHttp()).isZero();
    }
    @Test void hundredLocalCallersUseTheExistingEightSlotSdkWithoutATcUpgrade()throws Exception{
        queue=(100+20)*com.nori.ai.gateway.core.workflow.ToolCallBudget.TOTAL;
        try(var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var start=new CountDownLatch(1);var results=new ArrayList<Future<SystemQueryPort.Response>>();for(int i=0;i<100;i++)results.add(callers.submit(()->{start.await();return invoke(new CancellationToken(),false);}));start.countDown();
            for(var result:results)assertThat(result.get(10,TimeUnit.SECONDS).status()).isEqualTo(com.nori.ai.gateway.core.result.ResultStatus.EMPTY);
        }
        assertThat(calls).hasValue(100);assertThat(activeHttp()).isZero();
    }
    private static final class Gate implements ToolCallGate {
        volatile State state=State.STARTED;final CountDownLatch waiting=new CountDownLatch(1);
        public Ticket register(VerifiedSystemScope scope,Instant deadline,String body,String delegation,String credential,java.util.function.BooleanSupplier cancelled){return new Ticket(UUID.randomUUID(),"x".repeat(43));}
        public void close(Ticket ticket){}
        public List<Decision> control(String system,String credential,List<Probe> probes){waiting.countDown();return probes.stream().map(probe->new Decision(probe.id(),state,state==State.STARTED?probe.deadline():null)).toList();}
    }
}
