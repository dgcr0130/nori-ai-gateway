package com.nori.ai.gateway.app.knowledge;

import static com.nori.ai.gateway.core.logging.DiagnosticLog.*;
import static java.lang.System.Logger.Level.*;
import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
import com.nori.ai.gateway.app.job.recovery.*;
import com.nori.ai.gateway.app.security.*;
import com.nori.ai.gateway.core.feedback.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.persistence.repository.*;
import org.springframework.beans.factory.ObjectProvider;
import java.util.*;
import java.util.concurrent.*;

/** DB 확정 자료만 투영하며 실패한 시스템은 재구성될 때까지 접수를 닫습니다. */
public final class FeedbackKnowledge implements ReadinessPrecondition,ReviewedGlossary,AutoCloseable {
    private final FeedbackRepository feedback;
    private final DocumentIndexRepository indexes;
    private final DocumentKeywordIndex keywords;
    private final GatewaySystemsProperties systems;
    private final ScopeAssembler scopes;
    private final SecurityCredentialFiles credentials;
    private final ObjectProvider<ReadinessGate> readiness;
    private record Projection(long version,Map<String,String> glossary,UUID indexId){Projection{glossary=Map.copyOf(glossary);}}
    private final ConcurrentHashMap<String,Projection> projections=new ConcurrentHashMap<>();
    private final Set<String> pending=ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService retry;
    private final Map<String,Map<String,String>> pendingContexts=new ConcurrentHashMap<>();
    private final Set<String> projectionHints=ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService hintWorker=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("feedback-hints").factory());
    public FeedbackKnowledge(FeedbackRepository feedback,DocumentIndexRepository indexes,DocumentKeywordIndex keywords,GatewaySystemsProperties systems,ScopeAssembler scopes,SecurityCredentialFiles credentials,ObjectProvider<ReadinessGate> readiness) {
        this.feedback=feedback;this.indexes=indexes;this.keywords=keywords;this.systems=systems;this.scopes=scopes;this.credentials=credentials;this.readiness=readiness;
        hintWorker.scheduleWithFixedDelay(()->{for(String system:List.copyOf(projectionHints)){projectionHints.remove(system);try{ensureReady(scope(system));}catch(RuntimeException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"FEEDBACK_HINT_FAILED",failure);}}},1,1,TimeUnit.SECONDS);
    }
    @org.springframework.context.event.EventListener public void notified(com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener.Hint hint){if(Set.of("*","aigw_projection").contains(hint.channel())){if(hint.key().isEmpty())projectionHints.addAll(systems.systems().keySet());else if(systems.systems().containsKey(hint.key()))projectionHints.add(hint.key());}}
    @Override public int order(){return 1;}
    @Override public void run(){for(String system:new TreeSet<>(systems.systems().keySet())){var scope=scope(system);feedback.initializeGlossary(scope,systems.systems().get(system).glossary());if(!rebuild(system))throw new FeedbackFailure(503,"KNOWLEDGE_UNAVAILABLE");event(System.getLogger(getClass().getName()),INFO,"FEEDBACK_GLOSSARY_INITIALIZED","system",system,"entries",projections.get(system).glossary().size());}}
    @Override public Map<String,String> current(VerifiedSystemScope scope,Map<String,String> initial) {
        if(scope.execution()!=null){var bound=feedback.boundProjection(scope);if(bound.isPresent())return bound.get().glossary();}
        ensureReady(scope);var result=new TreeMap<>(initial);result.putAll(projections.get(scope.boundSystem().name()).glossary());return Collections.unmodifiableMap(result);
    }
    @Override public void ensureReady(VerifiedSystemScope scope){
        String system=scope.boundSystem().name();
        try{for(int attempt=0;attempt<8;attempt++){
            long latest=feedback.projectionVersion(scope);
            if(!pending.contains(system)&&projections.containsKey(system)&&projections.get(system).version()==latest){readiness.getObject().knowledgeRestored(system);return;}
            if(rebuild(system)&&projections.get(system).version()==feedback.projectionVersion(scope)){pending.remove(system);readiness.getObject().knowledgeRestored(system);return;}
        }throw new IllegalStateException("검토 투영이 계속 변경됩니다");}
        catch(RuntimeException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"FEEDBACK_CATCHUP_FAILED",failure);readiness.getObject().knowledgeUnavailable(system);throw new FeedbackFailure(503,"KNOWLEDGE_UNAVAILABLE");}
    }
    @Override public void confirmReady(VerifiedSystemScope scope){
        var projection=projections.get(scope.boundSystem().name());if(projection==null||!feedback.confirmProjection(scope,projection.version()))throw new com.nori.ai.gateway.app.job.JobAdmissionService.Rejected(503,"INFERENCE_UNAVAILABLE",60);
    }
    @Override public Binding bind(VerifiedSystemScope scope,Map<String,String> initial){
        var existing=feedback.boundProjection(scope);if(existing.isPresent())return existing.get();
        for(int attempt=0;attempt<8;attempt++){
            ensureReady(scope);String system=scope.boundSystem().name();var projection=projections.get(system);
            var merged=new TreeMap<>(initial);merged.putAll(projection.glossary());
            var bound=feedback.bindProjection(scope,projection.version(),merged);if(bound.isPresent())return bound.get();
        }
        readiness.getObject().knowledgeUnavailable(scope.boundSystem().name());throw new FeedbackFailure(503,"KNOWLEDGE_UNAVAILABLE");
    }
    public synchronized void refresh(VerifiedSystemScope scope) {
        String system=scope.boundSystem().name();var logContext=org.slf4j.MDC.getCopyOfContextMap();pendingContexts.put(system,logContext==null?Map.of():logContext);pending.add(system);project(system);
        if(!pending.isEmpty()&&retry==null) {
            retry=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("feedback-rebuild").factory());
            retry.scheduleWithFixedDelay(this::retryPending,1,1,TimeUnit.SECONDS);
        }
    }
    private synchronized void retryPending() {
        for(String system:List.copyOf(pending))project(system);
    }
    private void project(String system) {
        try(var ignored=com.nori.ai.gateway.app.observability.LogContext.open(pendingContexts.get(system))) {
        long started=System.nanoTime();event(System.getLogger(getClass().getName()),INFO,"FEEDBACK_KNOWLEDGE_STARTED","system",system);
        try {
            if(rebuild(system)){pending.remove(system);pendingContexts.remove(system);readiness.getObject().knowledgeRestored(system);event(System.getLogger(getClass().getName()),INFO,"FEEDBACK_KNOWLEDGE_COMPLETED","system",system,"glossaryEntries",projections.containsKey(system)?projections.get(system).glossary().size():0,"durationMs",(System.nanoTime()-started)/1_000_000);}
        } catch(RuntimeException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(FeedbackKnowledge.class.getName()),"FEEDBACK_KNOWLEDGE_FAILED",failure);
            // DB 확정 응답은 보존하고 실제 투영 실패에만 새 질문 접수를 닫습니다.
            readiness.getObject().knowledgeUnavailable(system);
        }
        }
    }
    private boolean rebuild(String system) {
        var scope=scope(system);
        // 겹친 커밋은 실패가 아닙니다. 최신 DB 상태의 다음 투영을 남깁니다.
        long before=feedback.projectionVersion(scope);var values=feedback.reviewedGlossary(scope);var state=indexes.searchState(scope);
        if(state.isPresent()) {
            var settings=state.get();
            // 검토 사전/답변이 바뀌어도 문서 묶음이 같으면 reader를 다시 만들지 않습니다.
            try(var reference=keywords.retain(scope,settings.id(),()->indexes.load(scope,settings.id()),new com.nori.ai.gateway.core.job.CancellationToken())) {
                if(before!=feedback.projectionVersion(scope))return false;
                var identity=indexes.activeIdentity(scope);if(identity.isPresent()){if(!identity.get().id().equals(settings.id()))return false;keywords.observeActive(scope,identity.get());}
            }
        }
        if(before!=feedback.projectionVersion(scope)||!state.map(DocumentCorpus.Bundle::id).equals(indexes.searchState(scope).map(DocumentCorpus.Bundle::id)))return false;
        projections.compute(system,(key,current)->current!=null&&current.version()>before?current:new Projection(before,values,state.map(DocumentCorpus.Bundle::id).orElse(null)));return true;
    }
    private VerifiedSystemScope scope(String system){return scopes.forDocumentStartup(OwnerSystem.valueOf(system),credentials);}
    @Override public void close(){hintWorker.shutdownNow();ScheduledExecutorService executor;synchronized(this){executor=retry;retry=null;}if(executor!=null)executor.shutdownNow();try{if(!hintWorker.awaitTermination(5,TimeUnit.SECONDS)||executor!=null&&!executor.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("검토 재구성이 종료되지 않았습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("검토 재구성 종료가 중단되었습니다",interrupted);}}
}
