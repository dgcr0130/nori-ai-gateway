package com.nori.ai.gateway.core.job;

import java.time.Duration;
import java.util.*;

public final class CancellationToken {
    public enum Reason { CANCELLED, TIMEOUT, OWNER_LOST }
    public interface InFlightCall {
        void abort();
        boolean awaitTermination(Duration timeout) throws InterruptedException;
    }
    private final Set<InFlightCall> calls = new HashSet<>();
    private Reason reason;
    private Thread worker;
    private java.time.Instant deadline;
    private java.time.Clock clock;
    private Runnable ownership = () -> {};
    public synchronized void ownership(Runnable check) { ownership=Objects.requireNonNull(check); }
    public void assertLive() {
        if(remaining(Duration.ofDays(36500)).isZero())throw new IllegalStateException("작업 실행권 또는 기한이 만료되었습니다");
    }
    public synchronized void deadline(java.time.Instant value, java.time.Clock source) { deadline = Objects.requireNonNull(value); clock = Objects.requireNonNull(source); }
    public Duration remaining(Duration limit) {
        var before=timeRemaining(limit);if(before.isZero())return Duration.ZERO;
        Runnable check;synchronized(this){if(reason!=null)return Duration.ZERO;check=ownership;}
        check.run();return timeRemaining(limit);
    }
    /** 로컬 CPU/큐 대기는 lease monitor의 취소를 받습니다. 실제 작업/외부 호출 진입에서는 assertLive로 소유권을 다시 확인합니다. */
    public Duration localRemaining(Duration limit){return timeRemaining(limit);}
    private synchronized Duration timeRemaining(Duration limit) {
        if (reason != null) return Duration.ZERO;
        if (deadline == null) return limit;
        Duration left = Duration.between(clock.instant(), deadline);
        if (left.isNegative() || left.isZero()) { signal(Reason.TIMEOUT); return Duration.ZERO; }
        return left.compareTo(limit) < 0 ? left : limit;
    }
    public synchronized void attachWorker(Thread value) { worker = value; if (reason != null) value.interrupt(); }
    public synchronized void register(InFlightCall call) {
        Objects.requireNonNull(call); calls.add(call);
        if (reason != null) call.abort();
    }
    public synchronized void completed(InFlightCall call) { calls.remove(call); }
    public synchronized Optional<Reason> reason() { return Optional.ofNullable(reason); }
    public synchronized void signal(Reason value) {
        if (reason == null) reason = Objects.requireNonNull(value);
        for (InFlightCall call : calls) call.abort();
        if (worker != null) worker.interrupt();
    }
    public void awaitTermination(Duration timeout) throws InterruptedException {
        for (;;) {
            List<InFlightCall> pending;
            synchronized (this) { pending = List.copyOf(calls); }
            if (pending.isEmpty()) return;
            for (InFlightCall call : pending) if (call.awaitTermination(timeout)) completed(call);
            // 종료 미확인 호출이 있으면 terminal과 슬롯 반납을 보류합니다.
        }
    }
}
