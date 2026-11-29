package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.core.job.CancellationToken;
import java.time.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class WorkerCancellationReasonTest {
    @Test void inclusiveStoredJobDeadlineUsesTheSameOneNanosecondBindingAsWorkerScope(){
        var deadline=Instant.parse("2026-11-06T00:03:00Z");var token=new CancellationToken();token.deadline(deadline.plusNanos(1),Clock.fixed(deadline,ZoneOffset.UTC));assertThatCode(token::assertLive).doesNotThrowAnyException();assertThat(token.remaining(Duration.ofSeconds(60))).isEqualTo(Duration.ofNanos(1));
        token.deadline(deadline.plusNanos(1),Clock.fixed(deadline.plusNanos(1),ZoneOffset.UTC));assertThatThrownBy(token::assertLive).isInstanceOf(IllegalStateException.class);assertThat(token.reason()).contains(CancellationToken.Reason.TIMEOUT);
    }
    @Test void jobDeadlineBecomesTimeoutBeforeOwnershipCallbackCanReplaceTheCause(){
        var token=new CancellationToken();var now=Instant.parse("2026-11-06T00:00:00Z");var checks=new AtomicInteger();token.deadline(now,Clock.fixed(now.plusNanos(1),ZoneOffset.UTC));
        token.ownership(()->{checks.incrementAndGet();token.signal(CancellationToken.Reason.OWNER_LOST);});assertThat(token.remaining(Duration.ofSeconds(60))).isZero();assertThat(token.reason()).contains(CancellationToken.Reason.TIMEOUT);assertThat(checks).hasValue(0);
    }
}
