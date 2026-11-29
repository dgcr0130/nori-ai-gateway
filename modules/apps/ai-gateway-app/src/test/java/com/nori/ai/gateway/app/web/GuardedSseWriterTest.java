package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.persistence.repository.JobEventRepository;
import jakarta.servlet.*;
import java.io.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class GuardedSseWriterTest {
    static final class Output extends ServletOutputStream {
        final ByteArrayOutputStream bytes=new ByteArrayOutputStream();boolean writable=true,stallAfterFrame;int writes,flushes;
        public boolean isReady(){return writable;}
        public void setWriteListener(WriteListener listener){}
        public void write(int value){if(!writable)throw new AssertionError("준비되지 않은 출력");bytes.write(value);writes++;}
        @Override public void write(byte[] value,int offset,int length){if(!writable)throw new AssertionError("준비되지 않은 출력");bytes.write(value,offset,length);writes+=length;if(stallAfterFrame)writable=false;}
        @Override public void flush(){if(!writable)throw new AssertionError("준비되지 않은 flush");flushes++;}
        String text(){return bytes.toString(java.nio.charset.StandardCharsets.UTF_8);}
    }
    @Test void delayedServletInitializationNeverMovesFramesIntoAnUnboundedEmitterBuffer(){
        var output=new Output();var started=new AtomicInteger();var done=new AtomicInteger();
        var writer=new GuardedSseWriter(output,32,()->{},started::incrementAndGet,done::incrementAndGet);
        assertThat(writer.connected()).isTrue();assertThat(output.writes).isZero();assertThat(started).hasValue(0);assertThat(writer.bufferedBytes()).isEqualTo(12);
        writer.onWritePossible();writer.flushReady();assertThat(output.text()).isEqualTo(":connected\n\n");assertThat(writer.bufferedBytes()).isZero();assertThat(started).hasValue(1);
        writer.close();assertThat(done).hasValue(1);
    }
    @Test void stalledOutputIsBoundedAndClosesOnlyItsOwnWriter(){
        var slow=new Output();var fast=new Output();var closed=new AtomicInteger();
        var one=new GuardedSseWriter(slow,24,()->{},()->{},closed::incrementAndGet);
        var two=new GuardedSseWriter(fast,24,()->{},()->{},()->{});one.onWritePossible();two.onWritePossible();slow.writable=false;
        assertThat(one.connected()).isTrue();assertThat(one.heartbeat()).isTrue();assertThat(one.bufferedBytes()).isEqualTo(24);
        assertThat(one.heartbeat()).isFalse();assertThat(one.closed()).isTrue();assertThat(one.bufferedBytes()).isZero();assertThat(closed).hasValue(1);
        assertThat(two.heartbeat()).isTrue();assertThat(fast.text()).contains("heartbeat");two.close();
    }
    @Test void queuedTerminalWaitsForActualOutputAndPreservesPublicIdAndAllowedFields(){
        var output=new Output();var done=new AtomicInteger();var writer=new GuardedSseWriter(output,1024,()->{},()->{},done::incrementAndGet);
        writer.onWritePossible();output.writable=false;
        assertThat(writer.send("job",new JobEventRepository.Event(7,"job.completed","{\"jobStatus\":\"SUCCEEDED\",\"answer\":\"PRIVATE\"}",false))).isTrue();
        assertThat(done).hasValue(0);assertThat(output.writes).isZero();output.writable=true;writer.onWritePossible();
        writer.flushReady();assertThat(output.text()).startsWith("id:7\nevent:job.completed\ndata:").contains("SUCCEEDED").doesNotContain("PRIVATE","answer");assertThat(done).hasValue(1);assertThat(writer.bufferedBytes()).isZero();
    }
    @Test void accessLostAfterQueueingPreventsEveryByteOfThatFrame(){
        var output=new Output();var allowed=new AtomicBoolean(true);var writer=new GuardedSseWriter(output,1024,()->{if(!allowed.get())throw new UniformNotFound();},()->{},()->{});
        writer.onWritePossible();output.writable=false;assertThat(writer.heartbeat()).isTrue();allowed.set(false);output.writable=true;writer.onWritePossible();
        writer.flushReady();assertThat(output.writes).isZero();assertThat(writer.closed()).isTrue();
    }
    @Test void overlargeFrameCannotGrowTheQueueAndSuppressedEventsAreNeverWritten(){
        var output=new Output();var writer=new GuardedSseWriter(output,64,()->{},()->{},()->{});writer.onWritePossible();
        assertThat(writer.send("job",new JobEventRepository.Event(1,"job.progress","{}",true))).isTrue();assertThat(output.writes).isZero();
        assertThat(writer.send("job",new JobEventRepository.Event(2,"job.progress","{\"toolId\":\""+"x".repeat(128)+"\"}",false))).isFalse();assertThat(writer.bufferedBytes()).isZero();assertThat(writer.closed()).isTrue();
    }
    @Test void writeThatBecomesUnreadyRetainsItsBytesUntilAReadyFlushAndTerminalClose(){
        var output=new Output();var done=new AtomicInteger();var writer=new GuardedSseWriter(output,1024,()->{},()->{},done::incrementAndGet);writer.onWritePossible();output.stallAfterFrame=true;
        assertThat(writer.send("job",new JobEventRepository.Event(9,"job.completed","{}",false))).isTrue();assertThat(output.flushes).isZero();assertThat(done).hasValue(0);assertThat(writer.bufferedBytes()).isPositive();
        output.stallAfterFrame=false;output.writable=true;writer.onWritePossible();writer.flushReady();assertThat(output.flushes).isEqualTo(1);assertThat(writer.bufferedBytes()).isZero();assertThat(done).hasValue(1);
    }
}
