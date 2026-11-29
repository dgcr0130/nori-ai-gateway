package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.job.InferenceReadiness;
import com.nori.ai.gateway.core.result.AdmissionErrorCode;
import com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.Observation;
import com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.Reason;
import com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.State;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;

/**
 * 추론 readiness 상태 기계(SPEC §14.6). 30s 마다 {@link OpenAiReadinessProbe} 를 실행하고, Gateway {@link Clock} 기준으로
 * 공통 API 준비 실패가 600s를 넘으면 지속 경보를 올린다.
 * 경보는 READY 를 관측할 때만 해제한다. 모델 pull·변경·로드·재시작 같은 복구 동작은 하지 않는다.
 */
@ConditionalOnProperty(name = "ai.gateway.inference.mode", havingValue = "enabled")
public final class InferenceReadinessService implements InferenceReadiness, SmartLifecycle {
    static final Duration PROBE_INTERVAL = Duration.ofSeconds(30);
    static final Duration ALERT_GRACE = Duration.ofSeconds(600);

    private static final Set<State> GRACE_ALERT = EnumSet.of(State.MODEL_LOADING, State.INFERENCE_UNAVAILABLE);
    private static final System.Logger LOG = System.getLogger(InferenceReadinessService.class.getName());

    public record RevisionIdentity(String configRevision,String generationProfile,String generationRevision,String embeddingProfile,String embeddingRevision){
        public RevisionIdentity{for(String value:java.util.List.of(configRevision,generationProfile,generationRevision,embeddingProfile,embeddingRevision))if(!value.matches("[A-Za-z0-9_.:-]{1,256}"))throw new IllegalArgumentException("준비 관측 식별자가 잘못되었습니다");}
    }
    private record RevisionSource(RevisionIdentity identity,Supplier<Observation> source){}
    public record Snapshot(State state, Reason reason, Instant since, Integer embeddingDimension, Set<State> alerts,RevisionIdentity identity) {
        public Snapshot(State state,Reason reason,Instant since,Integer embeddingDimension,Set<State> alerts){this(state,reason,since,embeddingDimension,alerts,null);}
        public Snapshot { alerts = Set.copyOf(alerts); }
    }

    private final OpenAiReadinessProbe probe;
    private final Clock clock;
    private final AtomicReference<RevisionSource> revisionSource = new AtomicReference<>();
    private final AtomicReference<Supplier<Observation>> override = new AtomicReference<>();
    private volatile Snapshot current;
    private ScheduledExecutorService scheduler;

    public InferenceReadinessService(OpenAiReadinessProbe probe, Clock clock, MeterRegistry meters) {
        this.probe = Objects.requireNonNull(probe, "probe");
        this.clock = Objects.requireNonNull(clock, "clock");
        // 첫 확인 전에는 응답을 본 적이 없으므로 무응답과 같이 접수하지 않는다.
        this.current = new Snapshot(State.INFERENCE_UNAVAILABLE, Reason.NO_RESPONSE, clock.instant(), null, Set.of());
        for (State state : State.values())
            Gauge.builder("aigw.inference.readiness.state", () -> current.state() == state ? 1 : 0).tag("state", state.name()).register(meters);
        for (State state : State.values()) if (state != State.READY)
            Gauge.builder("aigw.inference.alert", () -> current.alerts().contains(state) ? 1 : 0).tag("state", state.name()).register(meters);
    }

    /** 한 번 확인하고 상태·경보를 갱신한다. 주기 실행과 verify readiness stub hook 이 같은 경로를 쓴다. */
    public synchronized Snapshot refresh() {
        var source=override.get();if(source!=null)return record(source.get(),null,false);
        var revision=revisionSource.get();return revision==null?record(probe.probe(),null,true):record(revision.source().get(),revision.identity(),false);
    }

    /** P08 활성 포인터 소비자가 참조 수명을 지키는 현재 revision 관측을 공급합니다. 갱신 직후 refresh로 준비 상태를 대사합니다. */
    public void revisionSource(RevisionIdentity identity,Supplier<Observation> source){revisionSource.set(new RevisionSource(Objects.requireNonNull(identity),Objects.requireNonNull(source)));}

    /**
     * verify readiness stub hook 전용: 다음 확인부터 실제 endpoint 대신 고정 준비 관측값을 판정한다.
     * {@code null} 을 넘기면 실제 endpoint 로 돌아간다.
     */
    public void overrideSource(Supplier<Observation> source) { override.set(source); }

    private Snapshot record(Observation observation,RevisionIdentity identity,boolean boot) {
        if(observation.state()==State.BUSY)return current;
        Instant now = clock.instant();
        Snapshot previous = current;
        Instant since = previous.state() == observation.state()&&Objects.equals(previous.identity(),identity) ? previous.since() : now;
        EnumSet<State> alerts = EnumSet.noneOf(State.class);
        if (observation.state() != State.READY) {
            alerts.addAll(previous.alerts());
            if (GRACE_ALERT.contains(observation.state()) && Duration.between(since, now).compareTo(ALERT_GRACE) > 0) alerts.add(observation.state());
        }
        current = new Snapshot(observation.state(), observation.reason(), since, observation.embeddingDimension(), alerts,identity);
        if (previous.state() != observation.state() || previous.reason() != observation.reason())
            LOG.log(System.Logger.Level.INFO, "INFERENCE_READINESS_" + observation.state() + (observation.reason() == Reason.NONE ? "" : "_" + observation.reason()));
        for (State raised : alerts) if (!previous.alerts().contains(raised)) LOG.log(System.Logger.Level.WARNING, "INFERENCE_ALERT_RAISED_" + raised);
        if (!previous.alerts().isEmpty() && alerts.isEmpty()) LOG.log(System.Logger.Level.INFO, "INFERENCE_ALERT_CLEARED");
        if(previous.state()!=current.state()||previous.reason()!=current.reason()||!Objects.equals(previous.identity(),identity))com.nori.ai.gateway.core.logging.DiagnosticLog.event(LOG,System.Logger.Level.INFO,"INFERENCE_READINESS_CHANGED","models",boot?probe.modelNames():null,"configRevision",identity==null?null:identity.configRevision(),"generationProfile",identity==null?null:identity.generationProfile(),"generationRevision",identity==null?null:identity.generationRevision(),"embeddingProfile",identity==null?null:identity.embeddingProfile(),"embeddingRevision",identity==null?null:identity.embeddingRevision(),"previous",previous.state(),"state",current.state(),"reason",current.reason(),"embeddingDimension",current.embeddingDimension());
        return current;
    }

    private void refreshSafely() {
        try { refresh(); }
        catch (RuntimeException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(InferenceReadinessService.class.getName()),"INFERENCE_READINESS_SERVICE_FAILED",failure);
            // 판정 자체가 실패해도 주기를 멈추지 않고 fail-closed 로 기록한다.
            synchronized (this) { var binding=revisionSource.get();record(new Observation(State.INFERENCE_UNAVAILABLE, Reason.ENDPOINT_ERROR, null),binding==null?null:binding.identity(),binding==null&&override.get()==null); }
        }
    }

    @Override public boolean ready() { var snapshot=current;var binding=revisionSource.get();return snapshot.state()==State.READY&&(binding==null||Objects.equals(snapshot.identity(),binding.identity())); }
    public Snapshot snapshot() { return current; }
    /** READY가 아니면 그 상태 이름의 접수 거절 errorCode를 반환합니다. */
    public Optional<AdmissionErrorCode> admissionBlock() {
        State state = current.state();
        return ready()?Optional.empty():Optional.of(state==State.READY?AdmissionErrorCode.INFERENCE_UNAVAILABLE:AdmissionErrorCode.valueOf(state.name()));
    }

    @Override public synchronized void start() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("inference-readiness-", 0).daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::refreshSafely, 0, PROBE_INTERVAL.toSeconds(), TimeUnit.SECONDS);
    }
    @Override public synchronized void stop() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        scheduler = null;
    }
    @Override public synchronized boolean isRunning() { return scheduler != null; }
}
