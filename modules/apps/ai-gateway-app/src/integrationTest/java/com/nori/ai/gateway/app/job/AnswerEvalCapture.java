package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
import com.nori.ai.gateway.app.hooks.LlmScriptRegistry;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.core.knowledge.DocumentSearch;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.ArgumentMatchers.any;

/**
 * 답변 정확도 측정 하네스의 관측 지점입니다. 제품 코드를 바꾸지 않고, 실행 revision마다 만들어지는 {@link WorkflowExecutionAdapter}의
 * 계획 작성·근거 선택·작성기 호출을 감싸 결과를 Job별로 모으고, LLM 호출의 조립 메시지와 소요 시간을 남깁니다.
 * 시험 고정 응답 결속({@link LlmScriptRegistry})은 그대로 위임합니다.
 */
@TestConfiguration(proxyBeanMethods=false)
public class AnswerEvalCapture {
    /** LLM 호출 1회(재시도 포함)의 조립 메시지와 관찰 범위가 열려 있던 시간입니다. */
    public record LlmCall(CallType type,List<ChatMessage> messages,long elapsedMillis) {}
    /** 작성기 호출 1회의 입력과 결과입니다. */
    public record Composition(ComposerService.Input input,ComposerService.Result result) {}
    /** 문서 검색 1회의 검색식과 선택 전 후보(의미·키워드·식별자 검색 결과와 검토 확정 답변)입니다. */
    public record DocumentRound(String query,DocumentSearch.Round round) {}
    /** Job 하나에서 관측한 값입니다. prepared는 근거 준비와 작성 직전 재확인 결과를 호출 순서대로 담습니다. */
    public static final class Job {
        public final List<WorkflowExecutionPlan> plans=new CopyOnWriteArrayList<>();
        public final List<DocumentRound> documentRounds=new CopyOnWriteArrayList<>();
        public final List<WorkflowGrounding.Prepared> prepared=new CopyOnWriteArrayList<>();
        public final List<Composition> compositions=new CopyOnWriteArrayList<>();
        public final List<LlmCall> llmCalls=new CopyOnWriteArrayList<>();
    }
    public static final class Store {
        private final Map<String,Job> jobs=new ConcurrentHashMap<>();
        public Job job(String jobId){return jobs.computeIfAbsent(Objects.requireNonNull(jobId,"관측할 Job이 없습니다"),key->new Job());}
    }
    @Bean Store answerEvalStore(){return new Store();}
    @Bean @Primary LlmCallObserver answerEvalObserver(LlmScriptRegistry scripts,Store store) {
        return (jobId,type,messages)->{
            long started=System.nanoTime();var delegate=scripts.open(jobId,type,messages);
            return ()->{try{delegate.close();}finally{store.job(jobId).llmCalls.add(new LlmCall(type,List.copyOf(messages),Duration.ofNanos(System.nanoTime()-started).toMillis()));}};
        };
    }
    /** 실행 revision의 Workflow 구현이 초기화될 때 계획 작성기·근거 선택·작성기를 결과를 기록하는 spy로 바꿉니다. 실제 동작은 그대로 호출합니다. */
    @Bean static BeanPostProcessor answerEvalSpies(ObjectProvider<Store> stores) {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if(!(bean instanceof WorkflowExecutionAdapter adapter))return bean;
                var store=stores.getObject();
                var builder=Mockito.spy((WorkflowPlanBuilder)Objects.requireNonNull(ReflectionTestUtils.getField(adapter,"builder")));
                Mockito.doAnswer(call->{var plan=(WorkflowExecutionPlan)call.callRealMethod();store.job(call.getArgument(2,JobContext.class).jobId()).plans.add(plan);return plan;}).when(builder).build(any(),any(),any(),any());
                ReflectionTestUtils.setField(adapter,"builder",builder);
                @SuppressWarnings("unchecked")var composer=(Optional<ComposerService>)Objects.requireNonNull(ReflectionTestUtils.getField(adapter,"composer"));
                composer.ifPresent(service->{
                    var spy=Mockito.spy(service);
                    Mockito.doAnswer(call->{var result=(ComposerService.Result)call.callRealMethod();store.job(call.getArgument(0,JobContext.class).jobId()).compositions.add(new Composition(call.getArgument(1,ComposerService.Input.class),result));return result;}).when(spy).compose(any(),any());
                    ReflectionTestUtils.setField(adapter,"composer",Optional.of(spy));
                });
                @SuppressWarnings("unchecked")var grounding=(Optional<WorkflowGrounding>)Objects.requireNonNull(ReflectionTestUtils.getField(adapter,"grounding"));
                grounding.ifPresent(value->{
                    // 문서 검색은 Job을 인자로 받지 않으므로, 근거 준비가 도는 동안 그 스레드의 Job을 표시해 검색 결과를 같은 Job에 붙입니다.
                    var current=new ThreadLocal<String>();
                    var search=Mockito.spy((DocumentSearch)Objects.requireNonNull(ReflectionTestUtils.getField(value,"search")));
                    Mockito.doAnswer(call->{var round=(DocumentSearch.Round)call.callRealMethod();String jobId=current.get();if(jobId==null)throw new IllegalStateException("근거 준비 밖의 문서 검색입니다");store.job(jobId).documentRounds.add(new DocumentRound(call.getArgument(1,String.class),round));return round;})
                        .when(search).search(any(),any(),any(),any(),any(),any(),any());
                    ReflectionTestUtils.setField(value,"search",search);
                    var spy=Mockito.spy(value);
                    Mockito.doAnswer(call->{String jobId=call.getArgument(0,JobContext.class).jobId();current.set(jobId);try{var prepared=(WorkflowGrounding.Prepared)call.callRealMethod();store.job(jobId).prepared.add(prepared);return prepared;}finally{current.remove();}}).when(spy).prepare(any(),any(),any(),any());
                    Mockito.doAnswer(call->{String jobId=call.getArgument(0,JobContext.class).jobId();current.set(jobId);try{var prepared=(WorkflowGrounding.Prepared)call.callRealMethod();store.job(jobId).prepared.add(prepared);return prepared;}finally{current.remove();}}).when(spy).refresh(any(),any());
                    ReflectionTestUtils.setField(adapter,"grounding",Optional.of(spy));
                });
                return adapter;
            }
        };
    }
    /**
     * 운영 분류는 설정 파일 TC 시스템의 분류 선례를 함께 씁니다. 시험 시스템 설정(fixtureSystems)은 선례를 싣지 않으므로
     * 같은 파일의 선례 중 시험 설정에 남은 의도만 가리키는 것을 더합니다(Git 대역이 없어 제외된 의도의 선례는 뺍니다).
     */
    @Bean static BeanPostProcessor answerEvalPrecedents() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if(!name.equals("fixtureSystems")||!(bean instanceof GatewaySystemsProperties systems))return bean;
                var tc=systems.systems().get("TC");if(tc==null)throw new IllegalStateException("측정 하네스는 TC 시험 시스템 설정이 필요합니다");
                var intents=new HashSet<String>();tc.intents().forEach(intent->intents.add(intent.id()));
                var examples=yamlExamples().stream().filter(example->example.needs().stream().allMatch(need->intents.contains(need.intent()))).toList();
                var registered=new HashMap<>(systems.systems());
                registered.put("TC",new GatewaySystemsProperties.SystemConfig(tc.issuer(),tc.serviceTokenSha256File(),tc.actorJwksFile(),tc.backendUrl(),tc.gatewayTokenFile(),tc.tools(),tc.documents(),tc.apps(),tc.repositories(),tc.traces(),tc.reviewPermission(),tc.glossary(),tc.intents(),examples));
                return new GatewaySystemsProperties(registered);
            }
        };
    }
    static List<ClassificationExamples.Example> yamlExamples() {
        try {
            Object data=new org.yaml.snakeyaml.Yaml().load(Files.readString(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml")));
            var node=SchemaContracts.JSON.valueToTree(data).path("ai").path("gateway").path("systems").path("TC").path("classificationExamples");
            if(!node.isArray())throw new IllegalStateException("설정 파일의 TC 분류 선례가 목록이 아닙니다");
            return SchemaContracts.JSON.convertValue(node,new tools.jackson.core.type.TypeReference<List<ClassificationExamples.Example>>(){});
        } catch(java.io.IOException failure){throw new IllegalStateException("설정 파일의 분류 선례를 읽을 수 없습니다",failure);}
    }
}
