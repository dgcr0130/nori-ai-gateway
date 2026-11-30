package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 현재 원격 모델과 실제 Gateway 경로를 사용합니다. 업무 서버는 로컬 HTTP fixture이며 실제 TC 브라우저 종단은 아닙니다. */
@Tag("llm-golden")
class CurrentModelWorkflowIT extends P09QueueSupport {
    record WorkflowInterval(String job,String actor,String conversation,java.time.Instant entered,java.time.Instant terminal){}
    static final class PipelineEntries implements com.nori.ai.gateway.core.llm.LlmCallObserver {
        final ConcurrentMap<String,java.util.concurrent.CopyOnWriteArrayList<java.time.Instant>> classifications=new ConcurrentHashMap<>();
        private final com.nori.ai.gateway.app.hooks.LlmScriptRegistry delegate;private final java.time.Clock clock;
        PipelineEntries(com.nori.ai.gateway.app.hooks.LlmScriptRegistry delegate,java.time.Clock clock){this.delegate=delegate;this.clock=clock;}
        @Override public Scope open(String job,com.nori.ai.gateway.core.budget.CallType type,List<com.nori.ai.gateway.core.budget.ChatMessage> messages){
            if(type==com.nori.ai.gateway.core.budget.CallType.CLASSIFY)classifications.computeIfAbsent(job,key->new java.util.concurrent.CopyOnWriteArrayList<>()).add(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
            return delegate.open(job,type,messages);
        }
        @Override public void diagnostic(String job,com.nori.ai.gateway.core.budget.CallType type,com.nori.ai.gateway.core.llm.LlmDiagnostic reason){delegate.diagnostic(job,type,reason);}
    }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="aigw.test.current-model-observation",havingValue="true")
    static class ObservationConfiguration {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        PipelineEntries pipelineEntries(com.nori.ai.gateway.app.hooks.LlmScriptRegistry delegate,java.time.Clock clock){return new PipelineEntries(delegate,clock);}
    }
    @Override protected Class<?>[] extraSources(){var sources=super.extraSources();var all=Arrays.copyOf(sources,sources.length+1);all[sources.length]=ObservationConfiguration.class;return all;}
    @Override protected long runtimeJobs(){return 5;}
    @Override protected Map<String,Object> extraApplicationProperties(){
        var values=new HashMap<String,Object>(super.extraApplicationProperties());
        values.put("aigw.test.current-model-observation",true);
        values.put("ai.gateway.test-hooks.clock.mode","SYSTEM");
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("current-model",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))for(String key:((org.springframework.core.env.EnumerablePropertySource<?>)source).getPropertyNames())if(key.startsWith("ai.gateway.inference."))values.put(key,source.getProperty(key));}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        return values;
    }
    @Test void fiveCurrentModelWorkflowsCompleteThroughIndependentCallAdmission()throws Exception{
        assertThat(System.getProperty("aigw.workflowMeasurementId")).isNotBlank();
        var settings=com.nori.ai.gateway.integration.inference.ModelProfileSettings.selected(context.getEnvironment());assertThat(settings.concurrency()).isEqualTo(1);
        var readiness=context.getBean(com.nori.ai.gateway.integration.inference.InferenceReadinessService.class);readiness.refresh();assertThat(readiness.ready()).isTrue();readiness.stop();
        calls().responder=request->LlmConnectionScopeIT.reply(request,"SUCCESS","SUCCESS");
        assertThat(context.getEnvironment().getProperty("ai.gateway.test-hooks.clock.mode")).isEqualTo("SYSTEM");
        pauses().hold(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");var jobs=new ArrayList<JobAdmissionService.Accepted>();long started=System.nanoTime();var startedAt=clock().instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        {
            for(int i=0;i<5;i++)jobs.add(accept("live-model-"+i,"current-five","ETC_001 설비의 연결 상태를 알려 주세요.",null,dlg()));
            await(()->context.getBean(SlotLedger.class).activeCount()==5);assertThat(jobs).hasSize(5);pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,"*");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(170);while(jobs.stream().anyMatch(job->Set.of("QUEUED","RUNNING").contains(state(job.jobId())))&&System.nanoTime()<deadline)Thread.sleep(50);
            for(var job:jobs){assertThat(state(job.jobId())).isEqualTo("SUCCEEDED");var payload=json.readTree(jdbc().sql("SELECT payload::text FROM gw.result WHERE job_id=:id").param("id",job.jobId()).query(String.class).single());assertThat(payload.path("answer").path("kind").asString()).isEqualTo("ANSWER");assertThat(payload.path("answer").path("text").asString()).contains("ETC_001","OFFLINE");assertThat(payload.path("evidence").isEmpty()).isFalse();}
            var ids=jobs.stream().map(JobAdmissionService.Accepted::jobId).toList();
            // 감사와 종결 모두 같은 주입 Clock을 마이크로초로 내린 실제 저장 시점입니다.
            var intervals=jdbc().sql("SELECT j.id,j.actor_ref,j.conversation_id,a.recorded_at,e.created_at FROM gw.job j JOIN gw.audit_event a ON a.job_id=j.id AND a.event_type='JOB_CLASSIFIED' JOIN gw.job_event e ON e.job_id=j.id AND e.type='job.completed' WHERE j.id IN (:ids)").param("ids",ids)
                .query((row,index)->new WorkflowInterval(row.getString(1),row.getString(2),row.getString(3),row.getTimestamp(4).toInstant(),row.getTimestamp(5).toInstant())).list();
            assertThat(intervals).hasSize(5);assertThat(intervals.stream().map(WorkflowInterval::job)).containsExactlyInAnyOrderElementsOf(ids);assertThat(intervals.stream().map(WorkflowInterval::actor).distinct()).hasSize(5);assertThat(intervals.stream().map(WorkflowInterval::conversation).distinct()).hasSize(5);
            for(int i=0;i<jobs.size();i++){var job=jobs.get(i);var interval=intervals.stream().filter(value->value.job().equals(job.jobId())).findFirst().orElseThrow();assertThat(interval.actor()).isEqualTo("live-model-"+i);assertThat(interval.conversation()).isEqualTo(job.conversationId());assertThat(interval.entered()).isAfterOrEqualTo(startedAt).isBefore(interval.terminal());}
            var firstTerminal=intervals.stream().map(WorkflowInterval::terminal).min(java.time.Instant::compareTo).orElseThrow();
            var observed=context.getBean(PipelineEntries.class).classifications;assertThat(observed.keySet()).containsExactlyInAnyOrderElementsOf(ids);
            // 분류도 질문 처리 파이프라인이며, 개별 C1 호출 대기는 실제 분류 실행 진입 뒤에 발생합니다.
            // 모든 분류의 완료를 첫 질문 종결보다 앞서도록 강제하면 정상적인 C1 단계 교차를 거절합니다.
            for(var interval:intervals){assertThat(observed.get(interval.job())).hasSize(1);var classificationEntry=observed.get(interval.job()).getFirst();assertThat(classificationEntry).isAfterOrEqualTo(startedAt).isBefore(firstTerminal).isBefore(interval.entered());}
            var lastClassificationEntry=observed.values().stream().map(List::getFirst).max(java.time.Instant::compareTo).orElseThrow();
            assertThat(jdbc().sql("SELECT count(*) FROM gw.inference_call WHERE job_id IN (:ids) AND state='RELEASED'").param("ids",ids).query(Long.class).single()).isEqualTo(10);
            assertThat(jdbc().sql("SELECT count(*) FROM gw.inference_call WHERE job_id IN (:ids) GROUP BY job_id").param("ids",ids).query(Long.class).list()).hasSize(5).allSatisfy(count->assertThat(count).isEqualTo(2));
            assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool").query(Long.class).single()).isZero();
            System.out.println("P09_CURRENT_MODEL measurement="+System.getProperty("aigw.workflowMeasurementId")+" N=5 C=1 classificationEntries=5 workflowEntries=5 results=5 generationCalls=10 pipelineOverlapBeforeFirstTerminalMs="+java.time.Duration.between(lastClassificationEntry,firstTerminal).toMillis()+" elapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)+" remoteMaximumConcurrency=UNOBSERVED actualTcBusiness=false");
        }
    }
}
