package com.nori.ai.gateway.integration.system;

import com.nori.ai.gateway.core.job.CancellationToken;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpOutboundLimiterTest {
    private static final Clock CLOCK=Clock.systemUTC();
    private static SystemQuerySettings.Endpoint endpoint(int n,int q){return new SystemQuerySettings.Endpoint(URI.create("http://127.0.0.1"),Path.of("token"),1,n,q,Duration.ofSeconds(5));}
    private static int active(HttpOutboundLimiter limiter){return ((Number)((Map<?,?>)limiter.snapshot().get("TC")).get("activeHttp")).intValue();}
    private static int queued(HttpOutboundLimiter limiter){return limiter.snapshot().containsKey("TC")?((Number)((Map<?,?>)limiter.snapshot().get("TC")).get("queuedHttp")).intValue():0;}
    private static void until(java.util.function.BooleanSupplier value)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(!value.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(10);assertThat(value.getAsBoolean()).isTrue();}
    @Test void oldAndNewReferencesShareOneInstancePoolAndShrinkWaitsForActualRelease()throws Exception{
        var desired=new AtomicReference<>(new HttpOutboundLimiter.Limits(2,3,Duration.ofSeconds(5)));
        try(var limiter=new HttpOutboundLimiter(system->Optional.of(desired.get()));var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var one=limiter.acquire(OwnerSystem.TC,endpoint(2,3),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK);
            var two=limiter.acquire(OwnerSystem.TC,endpoint(2,3),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK);
            desired.set(new HttpOutboundLimiter.Limits(1,3,Duration.ofSeconds(5)));
            var next=callers.submit(()->limiter.acquire(OwnerSystem.TC,endpoint(2,3),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK));until(()->queued(limiter)==1);assertThat(active(limiter)).isEqualTo(2);
            one.close();assertThat(next.isDone()).isFalse();two.close();try(var acquired=next.get(5,TimeUnit.SECONDS)){assertThat(active(limiter)).isOne();}
            assertThat(active(limiter)).isZero();
        }
    }
    @Test void futureCancellationIsNotActualLocalClientTermination()throws Exception{
        var ended=new AtomicBoolean();var client=mock(HttpClient.class);when(client.isTerminated()).thenAnswer(call->ended.get());
        try(var limiter=new HttpOutboundLimiter()){
            var permit=limiter.acquire(OwnerSystem.TC,endpoint(1,0),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK);assertThat(limiter.attach(client,permit)).isTrue();
            limiter.releaseWhenTerminated(client,permit);assertThat(active(limiter)).isOne();
            assertThatThrownBy(()->limiter.acquire(OwnerSystem.TC,endpoint(1,0),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK)).isInstanceOf(HttpOutboundLimiter.Busy.class);
            ended.set(true);until(()->active(limiter)==0);
        }
    }
    @Test void queuedCancellationReturnsOnlyItsWaitingReservation()throws Exception{
        try(var limiter=new HttpOutboundLimiter();var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var first=limiter.acquire(OwnerSystem.TC,endpoint(1,1),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK);var cancellation=new CancellationToken();
            var waiting=callers.submit(()->limiter.acquire(OwnerSystem.TC,endpoint(1,1),cancellation,CLOCK.instant().plusSeconds(5),CLOCK));until(()->queued(limiter)==1);
            assertThatThrownBy(()->limiter.acquire(OwnerSystem.TC,endpoint(1,1),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK)).isInstanceOf(HttpOutboundLimiter.Busy.class);
            cancellation.signal(CancellationToken.Reason.CANCELLED);assertThatThrownBy(()->waiting.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(HttpOutboundLimiter.Expired.class);assertThat(active(limiter)).isOne();assertThat(queued(limiter)).isZero();first.close();
        }
    }
    @Test void actualHttpShutdownAndLateFinallyCannotCreateACleanerAfterClose()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var serverThreads=Executors.newVirtualThreadPerTaskExecutor();server.setExecutor(serverThreads);
        server.createContext("/",exchange->{try(exchange){entered.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}try{exchange.sendResponseHeaders(200,-1);}catch(java.io.IOException disconnected){/* 실제 소켓 종료 뒤 응답은 폐기됩니다. */}}});server.start();
        var limiter=new HttpOutboundLimiter();var client=HttpClient.newHttpClient();
        try{
            var permit=limiter.acquire(OwnerSystem.TC,endpoint(1,1),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK);assertThat(limiter.attach(client,permit)).isTrue();
            client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort())).GET().build(),HttpResponse.BodyHandlers.discarding());assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();limiter.close();assertThat(client.isTerminated()).isTrue();assertThat(active(limiter)).isZero();
            limiter.releaseWhenTerminated(client,permit);until(()->Thread.getAllStackTraces().keySet().stream().noneMatch(t->t.isAlive()&&t.getName().equals("gateway-http-close")));
            var lateClient=HttpClient.newHttpClient();assertThat(limiter.attach(lateClient,permit)).isFalse();limiter.releaseWhenTerminated(lateClient,permit);assertThat(lateClient.isTerminated()).isTrue();
        }finally{release.countDown();server.stop(0);serverThreads.shutdownNow();assertThat(serverThreads.awaitTermination(5,TimeUnit.SECONDS)).isTrue();client.shutdownNow();limiter.close();}
    }
    @Test void interruptedAndExpiredCallersDoNotWaitForAnotherCallersSettingsIo()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var limiter=new HttpOutboundLimiter(system->{entered.countDown();try{release.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new IllegalStateException(stopped);}return Optional.empty();});var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var first=callers.submit(()->limiter.acquire(OwnerSystem.TC,endpoint(1,2),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK));
            try{
                assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();var failure=new AtomicReference<Throwable>();var stopped=new CountDownLatch(1);
                var interrupted=Thread.ofVirtual().start(()->{try{limiter.acquire(OwnerSystem.TC,endpoint(1,2),new CancellationToken(),CLOCK.instant().plusSeconds(5),CLOCK);}catch(Throwable expected){failure.set(expected);}finally{stopped.countDown();}});
                interrupted.interrupt();assertThat(stopped.await(5,TimeUnit.SECONDS)).isTrue();assertThat(failure.get()).isInstanceOf(HttpOutboundLimiter.Expired.class);
                var expired=callers.submit(()->limiter.acquire(OwnerSystem.TC,endpoint(1,2),new CancellationToken(),CLOCK.instant().plusMillis(50),CLOCK));
                assertThatThrownBy(()->expired.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(HttpOutboundLimiter.Expired.class);
            }finally{release.countDown();}
            try(var permit=first.get(5,TimeUnit.SECONDS)){assertThat(active(limiter)).isOne();permit.close();permit.close();assertThat(active(limiter)).isZero();}
        }finally{release.countDown();}
    }
}
