package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.llm.ClassificationService;
import com.nori.ai.gateway.integration.inference.LlmSettings;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 현재 공통 코드에서 실제 singleton과 저장 revision 조립의 차이만 대조합니다. P03 이전 전체 재현은 아닙니다. */
class RuntimeWorkflowParityIT extends LlmStubSupport {
    static final class Control {volatile boolean singleton;volatile Error assemblyFailure;volatile com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter allocatedTokenizer;}
    @TestConfiguration(proxyBeanMethods=false) static class GraphControl {
        @Bean Control workflowGraphControl(){return new Control();}
        @Bean static org.springframework.beans.factory.config.BeanPostProcessor currentSingletonControl(org.springframework.context.ConfigurableApplicationContext context){return new org.springframework.beans.factory.config.BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                if(bean instanceof WorkflowExecutionAdapter adapter&&name.startsWith("runtimeWorkflow-")){
                    var control=context.getBean(Control.class);
                    if(control.assemblyFailure!=null){
                        var composer=(Optional<?>)org.springframework.test.util.ReflectionTestUtils.getField(adapter,"composer");
                        var reducer=org.springframework.test.util.ReflectionTestUtils.getField(composer.orElseThrow(),"reducer");
                        var counter=org.springframework.test.util.ReflectionTestUtils.getField(reducer,"counter");
                        control.allocatedTokenizer=(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter)org.springframework.test.util.ReflectionTestUtils.getField(counter,"tokenizer");
                        throw control.assemblyFailure;
                    }
                }
                if(!(bean instanceof RuntimeWorkflowFactory original))return bean;var factory=spy(original);
                doAnswer(call->{
                    @SuppressWarnings("unchecked") var resources=(Map<String,Object>)call.getArgument(2);var gateway=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.convertValue(resources.get("resolvedGateway"),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
                    assertThat(LlmSettings.load(RuntimeWorkflowFactory.environment(gateway))).isEqualTo(context.getBean(LlmSettings.class));
                    if(!context.getBean(Control.class).singleton)return call.callRealMethod();
                    return new RuntimeConfigRegistry.Bundle(){
                        public GatewaySystemsProperties systems(){return context.getBean(GatewaySystemsProperties.class);}
                        public Optional<ClassificationService> classifier(){return Optional.of(context.getBean(ClassificationService.class));}
                        public InferenceMode mode(){return InferenceMode.ENABLED;}
                        public WorkflowExecutor workflow(){return context.getBean(WorkflowExecutor.class);}
                        public void close(){} // singleton의 수명은 원래 Spring context가 소유합니다.
                    };
                }).when(factory).create(anyString(),anyMap(),anyMap());return factory;
            }
        };}
    }
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,WorkflowSourceFixture.class,GraphControl.class};}
    private Map<String,Object> observe(String variant,String graph)throws Exception{
        context.getBean(Control.class).singleton=graph.equals("singleton");var repo=context.getBean(RuntimeConfigRepository.class);String id=RuntimeTestSnapshots.prepare(context,"parity-"+UUID.randomUUID(),1,4,60,180);assertThat(repo.begin(id,id,repo.snapshot().version(),id,null)).isTrue();assertThat(repo.activateTarget(id,0,new RuntimeConfigRepository.Ack(id,0,id,"c".repeat(64),"a".repeat(64)))).isTrue();
        calls().requests.clear();calls().responder=request->LlmConnectionScopeIT.reply(request,variant.equals("empty")?"EMPTY":"SUCCESS","PARTIAL");String observed=LlmConnectionScopeIT.OBSERVED;
        var replies=new ArrayList<com.nori.ai.gateway.app.hooks.TestHookRegistry.LlmReply>();replies.add(classify(intentWire("connection","ETC_001")));
        if(!variant.equals("empty"))replies.add(variant.equals("sentence-rejected")?composeSentences(List.of(Map.of("text",observed,"factIds",List.of("e1")),Map.of("text","ETC_001 설비의 온도는 987654321도입니다.","factIds",List.of("e1")))):composeFacts(observed,"e1"));
        var job=admitScripted("parity-"+variant+"-"+graph,"ETC_001 연결 상태",windowOnly(),replies,Optional.empty(),null);String state=terminal(job);var value=payload(job.jobId());
        var shape=new LinkedHashMap<String,Object>();shape.put("job",state);shape.put("result",result(job.jobId()).get("status"));shape.put("answerKind",value.path("answer").path("kind").asString());shape.put("answerText",value.path("answer").path("text").asString());shape.put("coverage",value.path("coverage"));shape.put("missingFields",value.path("missingFields"));
        shape.put("steps",value.path("toolSummary").valueStream().map(step->Map.of("step",step.path("stepId").asString(),"status",step.path("status").asString())).toList());
        shape.put("evidence",jdbc().sql("SELECT count(*) FROM gw.evidence WHERE job_id=:job").param("job",job.jobId()).query(Long.class).single());
        shape.put("calls",calls().requests.stream().map(call->call.body().path("toolId").asString()).toList());
        shape.put("tokens",jdbc().sql("SELECT token_usage::text AS tokens,versions::text AS versions,reduction::text AS reduction,status,error_code FROM gw.audit_event WHERE job_id=:job AND event_type='LLM_CALL' ORDER BY id").param("job",job.jobId()).query().listOfRows());
        assertThat(state).isIn("SUCCEEDED","PARTIAL");assertThat(calls().requests).singleElement().satisfies(call->assertThat(call.body().path("toolId").asString()).isEqualTo(LlmConnectionScopeIT.CONNECTION));
        assertThat(shape.get("evidence")).isEqualTo((long)value.path("evidence").size());assertThat(scripts().scriptedCalls(job.jobId(),com.nori.ai.gateway.core.budget.CallType.CLASSIFY)).isOne();assertThat(scripts().scriptedCalls(job.jobId(),com.nori.ai.gateway.core.budget.CallType.COMPOSER)).isEqualTo(variant.equals("empty")?0:1);
        System.out.println("P03_GRAPH_PARITY variant="+variant+" graph="+graph+" value="+shape);return shape;
    }
    @Test void actualCurrentSingletonAndRevisionBundleHaveTheSameBusinessGroundingMeaningAndBudgets()throws Exception{
        for(String variant:List.of("success","empty","sentence-rejected"))assertThat(observe(variant,"revision")).as(variant).isEqualTo(observe(variant,"singleton"));
    }
    @Test void factoryErrorAfterRuntimeAllocationReleasesNativeResourcesAndAllowsRetry(){
        var repository=context.getBean(RuntimeConfigRepository.class);String active=repository.snapshot().revision();
        String revision=RuntimeTestSnapshots.prepare(context,"factory-error-"+UUID.randomUUID(),1,4,60,180);
        var registry=context.getBean(RuntimeConfigRegistry.class);int before=registry.referencedRevisions();var control=context.getBean(Control.class);var failure=new AssertionError("fixture-runtime-publication");control.assemblyFailure=failure;
        try{
            assertThatThrownBy(()->registry.acquireRevision(revision)).isSameAs(failure);
            assertThat(control.allocatedTokenizer).isNotNull();
            var nativeTokenizer=(ai.djl.huggingface.tokenizers.HuggingFaceTokenizer)org.springframework.test.util.ReflectionTestUtils.getField(control.allocatedTokenizer,"tokenizer");
            assertThat(nativeTokenizer.isReleased()).isTrue();assertThat(registry.referencedRevisions()).isEqualTo(before);
        }finally{control.assemblyFailure=null;}
        try(var handle=registry.acquireRevision(revision)){assertThat(handle.bundle().inference()).isPresent();}
        assertThat(repository.snapshot().revision()).isEqualTo(active);
    }
}
