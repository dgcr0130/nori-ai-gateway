package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.core.scope.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SseHubLifecycleTest {
    private static final Instant NOW=Instant.parse("2026-11-06T00:00:00Z");
    private VerifiedSystemScope scope(){return new VerifiedSystemScope(OwnerSystem.TC,"test",new ActorRef("actor"),"actor",Set.of(),"digest",NOW,NOW.plusSeconds(60),"request");}
    private static final class Output extends ServletOutputStream {
        WriteListener listener;final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        public boolean isReady(){return true;}public void setWriteListener(WriteListener value){listener=value;}public void write(int value){bytes.write(value);}
    }
    private static final class Connection {
        final HttpServletRequest request=mock(HttpServletRequest.class);final HttpServletResponse response=mock(HttpServletResponse.class);final AsyncContext async=mock(AsyncContext.class);final Output output=new Output();AsyncListener callbacks;
        Connection()throws Exception{when(request.startAsync()).thenReturn(async);when(response.getOutputStream()).thenReturn(output);doAnswer(call->{callbacks=call.getArgument(0);return null;}).when(async).addListener(any());}
    }
    private void await(java.util.function.BooleanSupplier test)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(!test.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(5);assertThat(test.getAsBoolean()).isTrue();}
    @Test void delayedServletReadinessDoesNotStartReplayOrBufferAndExpiredScopeSendsNoConnectedFrame()throws Exception{
        var now=new AtomicReference<>(NOW);var clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return now.get();}};
        var replay=mock(EventReplayService.class);doAnswer(call->{if(!scope().validAt(now.get()))throw new UniformNotFound();return null;}).when(replay).assertAccess(any(),any());
        try(var hub=new SseHub(replay,clock,Duration.ofSeconds(15),()->new SseHub.Limits(1,1024,Duration.ofSeconds(180)))){
            var connection=new Connection();hub.connect(scope(),"job",null,connection.request,connection.response);assertThat(hub.bufferedBytes()).isZero();verify(replay,never()).next(any(),any(),anyLong(),anyInt());
            now.set(NOW.plusSeconds(60));connection.output.listener.onWritePossible();await(()->hub.activeConnections()==0);assertThat(connection.output.bytes.size()).isZero();verify(connection.async).complete();
        }
    }
    @Test void pausedDatabaseValidationCannotBlockCloseReturnItsBudgetEarlyOrWriteAfterReturning()throws Exception{
        var replay=mock(EventReplayService.class);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var calls=new AtomicInteger();
        doAnswer(call->{assertThat(Thread.currentThread().isVirtual()).isTrue();if(calls.incrementAndGet()>1){entered.countDown();boolean interrupted=false;while(release.getCount()>0)try{release.await();}catch(InterruptedException closing){interrupted=true;}if(interrupted)Thread.currentThread().interrupt();}return null;}).when(replay).assertAccess(any(),any());
        var hub=new SseHub(replay,Clock.fixed(NOW,ZoneOffset.UTC),Duration.ofSeconds(15),()->new SseHub.Limits(1,1024,Duration.ofSeconds(180)));
        try{
            var connection=new Connection();hub.connect(scope(),"job",null,connection.request,connection.response);connection.output.listener.onWritePossible();assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();int before=connection.output.bytes.size();
            connection.callbacks.onTimeout(new AsyncEvent(connection.async));verify(connection.async).complete();assertThat(hub.bufferedBytes()).isZero();assertThat(hub.activeConnections()).isEqualTo(1);
            var extra=new Connection();assertThatThrownBy(()->hub.connect(scope(),"job",null,extra.request,extra.response)).isInstanceOf(com.nori.ai.gateway.app.job.JobAdmissionService.Rejected.class);
            release.countDown();await(()->hub.activeConnections()==0);assertThat(connection.output.bytes.size()).isEqualTo(before);
        }finally{release.countDown();hub.close();}
    }
    @Test void outputInitializationFailureCompletesAsyncAndReturnsTheUnstartedReservation()throws Exception{
        var replay=mock(EventReplayService.class);try(var hub=new SseHub(replay,Clock.fixed(NOW,ZoneOffset.UTC),Duration.ofSeconds(15),()->new SseHub.Limits(1,1024,Duration.ofSeconds(180)))){
            var failed=new Connection();when(failed.response.getOutputStream()).thenThrow(new IOException("격리 output 초기화 실패"));assertThatThrownBy(()->hub.connect(scope(),"job",null,failed.request,failed.response)).isInstanceOf(IOException.class);verify(failed.async).complete();assertThat(hub.activeConnections()).isZero();
            var next=new Connection();hub.connect(scope(),"job",null,next.request,next.response);assertThat(hub.activeConnections()).isEqualTo(1);next.callbacks.onTimeout(new AsyncEvent(next.async));assertThat(hub.activeConnections()).isZero();
        }
    }
}
