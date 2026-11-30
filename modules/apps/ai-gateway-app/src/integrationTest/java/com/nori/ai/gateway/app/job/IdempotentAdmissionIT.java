package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.*;
import java.util.*;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class IdempotentAdmissionIT extends P09QueueSupport {
    private final String wmServiceToken=UUID.randomUUID().toString();
    private final SystemOverlap overlap=new SystemOverlap();
    static final class SystemOverlap {
        volatile boolean enabled;final CountDownLatch entered=new CountDownLatch(2),release=new CountDownLatch(1);
        final java.util.concurrent.ConcurrentMap<com.nori.ai.gateway.core.scope.OwnerSystem,Object> blocks=new ConcurrentHashMap<>();
    }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false) static class ObserveSystems {
        @org.springframework.context.annotation.Bean static org.springframework.beans.factory.config.BeanPostProcessor actualHelpStageOverlap(org.springframework.core.env.ConfigurableEnvironment environment){
            var state=(SystemOverlap)((org.springframework.core.env.MapPropertySource)environment.getPropertySources().get("defaultProperties")).getSource().get("p09.system-overlap");
            return new org.springframework.beans.factory.config.BeanPostProcessor(){
                @Override public Object postProcessAfterInitialization(Object bean,String name){
                    if(!(bean instanceof com.nori.ai.gateway.core.blocks.GeneralQueryHelpBuilder help))return bean;
                    var actual=org.mockito.Mockito.spy(help);
                    org.mockito.Mockito.doAnswer(call->{var result=call.callRealMethod();if(state.enabled){var view=call.getArgument(0,com.nori.ai.gateway.core.registry.RegistryView.class);state.blocks.put(view.ownerSystem(),result);state.entered.countDown();state.release.await();}return result;}).when(actual).build(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anySet());
                    return actual;
                }
            };
        }
    }
    @Override protected Map<String,Object> extraApplicationProperties(){var properties=new HashMap<String,Object>(super.extraApplicationProperties());properties.put("aigw.test.register-wm-system",true);properties.put("aigw.test.wm-service-token",wmServiceToken);properties.put("p09.system-overlap",overlap);return properties;}
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,P09TestPorts.RegisteredSystems.class,ObserveSystems.class};}
    private java.net.http.HttpResponse<String> systemHttp(java.net.http.HttpClient client,boolean wm,String method,String path,String actor,Object body,String key)throws Exception{
        var identity=new HashMap<String,Object>(claims(actor,method.equals("POST")?dlg():null));
        if(wm){identity.put("iss","wm-ui-backend");identity.put("sys","WM");identity.put("perm",List.of());}
        var request=java.net.http.HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(15)).header("Authorization","Bearer "+(wm?wmServiceToken:serviceToken)).header("X-Actor-Assertion",signer.sign(identity,clock().instant())).header("Content-Type","application/json");
        if(key!=null)request.header("Idempotency-Key",key);
        request.method(method,body==null?java.net.http.HttpRequest.BodyPublishers.noBody():java.net.http.HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return client.send(request.build(),java.net.http.HttpResponse.BodyHandlers.ofString());
    }
    @Test void twoSystemsReachTheRealWorkflowStageTogetherAndKeepOwnerConversationAndResultsIsolated()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var runtime=context.getBean(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.class);String revision=RuntimeTestSnapshots.prepare(context,"two-systems-"+UUID.randomUUID(),2,4,60,180);
        assertThat(runtime.begin(revision,revision,runtime.snapshot().version(),revision,null)).isTrue();assertThat(runtime.activateTarget(revision,0,new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.Ack(revision,0,revision,"c".repeat(64),"a".repeat(64)))).isTrue();
        String actor="shared-system-owner";overlap.enabled=true;
        for(String key:List.of("tc-overlap","wm-overlap"))hooks().arm(actor,key,StandardSystemConfiguration.scenario(com.nori.ai.gateway.core.registry.TaskType.GENERAL_QUERY,Set.of()));
        try(var client=java.net.http.HttpClient.newHttpClient()){
            var tc=systemHttp(client,false,"POST","/v1/query",actor,Map.of("query","TC 기능 범위 질문"),"tc-overlap");var wm=systemHttp(client,true,"POST","/v1/query",actor,Map.of("query","WM 기능 범위 질문"),"wm-overlap");assertThat(tc.statusCode()).isEqualTo(202);assertThat(wm.statusCode()).isEqualTo(202);
            var tcInput=json.readTree(tc.body());var wmInput=json.readTree(wm.body());String tcJob=tcInput.path("jobId").asString(),wmJob=wmInput.path("jobId").asString();assertThat(tcJob).isNotEqualTo(wmJob);assertThat(tcInput.path("conversationId").asString()).isNotEqualTo(wmInput.path("conversationId").asString());
            pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");assertThat(overlap.entered.await(15,TimeUnit.SECONDS)).as("실제 core Workflow의 도움말 조립 단계 두 실행").isTrue();
            assertThat(overlap.blocks.keySet()).containsExactlyInAnyOrder(com.nori.ai.gateway.core.scope.OwnerSystem.TC,com.nori.ai.gateway.core.scope.OwnerSystem.WM);assertThat(state(tcJob)).isEqualTo("RUNNING");assertThat(state(wmJob)).isEqualTo("RUNNING");assertThat(context.getBean(SlotLedger.class).activeCount()).isEqualTo(2);
            for(var expected:Map.of(tcJob,Map.of("owner_system","TC","actor_ref",actor,"conversation_id",tcInput.path("conversationId").asString()),wmJob,Map.of("owner_system","WM","actor_ref",actor,"conversation_id",wmInput.path("conversationId").asString())).entrySet())assertThat(jdbc().sql("SELECT owner_system,actor_ref,conversation_id FROM gw.job WHERE id=:id").param("id",expected.getKey()).query().singleRow()).containsAllEntriesOf(expected.getValue());
            overlap.release.countDown();await(()->state(tcJob).equals("SUCCEEDED")&&state(wmJob).equals("SUCCEEDED")&&context.getBean(SlotLedger.class).activeCount()==0);
            var tcResult=systemHttp(client,false,"GET","/v1/analyses/"+tcJob,actor,null,null);var wmResult=systemHttp(client,true,"GET","/v1/analyses/"+wmJob,actor,null,null);assertThat(tcResult.statusCode()).isEqualTo(200);assertThat(wmResult.statusCode()).isEqualTo(200);
            var tcBody=json.readTree(tcResult.body());var wmBody=json.readTree(wmResult.body());assertThat(tcBody.path("jobId").asString()).isEqualTo(tcJob);assertThat(wmBody.path("jobId").asString()).isEqualTo(wmJob);assertThat(tcBody.path("result").path("status").asString()).isEqualTo("SUCCESS");assertThat(wmBody.path("result").path("status").asString()).isEqualTo("SUCCESS");
            assertThat(tcBody.path("result").path("payload").path("blocks").get(0).path("content").path("rows").isEmpty()).isFalse();assertThat(wmBody.path("result").path("payload").path("blocks").get(0).path("content").path("rows").isEmpty()).isTrue();
            for(var request:List.of(systemHttp(client,true,"GET","/v1/analyses/"+tcJob,actor,null,null),systemHttp(client,false,"GET","/v1/analyses/"+wmJob,actor,null,null))){assertThat(request.statusCode()).isEqualTo(404);assertThat(request.body()).isEmpty();}
            assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool").query(Long.class).single()).isZero();assertThat(calls().requests).isEmpty();
            System.out.println("P09_SYSTEM_WORKFLOW owners=TC,WM overlap=2 results=2 ownerGet200=2 crossSystem404=2 inference=disabled actualBusiness=false");
        }finally{overlap.release.countDown();}
    }
    @Test void duplicateConflictExpiredAndCrossIdentityAreDistinct()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");String delegation=dlg();var first=accept("actor","same","질문",null,delegation);
        var before=counts();var again=accept("actor","same","질문",null,dlg());assertThat(again.jobId()).isEqualTo(first.jobId());assertThat(counts()).isEqualTo(before);
        assertThat(jdbc().sql("SELECT delegation_id FROM gw.job WHERE id=:id").param("id",first.jobId()).query(String.class).single().equals(delegation)).isTrue();
        assertThatThrownBy(()->accept("actor","same","다른 질문",null,registeredDlg("actor"))).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->{assertThat(e.status()).isEqualTo(409);assertThat(e.error()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");});assertThat(counts()).isEqualTo(before);
        assertThat(accept("other","same","질문",null,dlg()).jobId()).isNotEqualTo(first.jobId());
        var wm=new com.nori.ai.gateway.core.scope.VerifiedSystemScope(com.nori.ai.gateway.core.scope.OwnerSystem.WM,"wm",new com.nori.ai.gateway.core.scope.ActorRef("actor"),"actor",Set.of(),P09TestPorts.PDG,NOW,NOW.plusSeconds(60),java.util.UUID.randomUUID().toString());
        assertThat(inRequestSpan(()->context.getBean(JobAdmissionService.class).accept(wm,new JobAdmissionService.AdmissionRequest("/v1/query",null,"질문",Map.of(),"same",registeredDlg("actor")))).jobId()).isNotEqualTo(first.jobId());
        clock().advance(Duration.ofDays(31).toSeconds());
        assertThat(accept("actor","same","질문",null,dlg()).jobId()).isEqualTo(first.jobId());
    }
    @Test void admitRaceAtQueueBoundary()throws Exception{
        var running=admit("actor","running",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->state(running.jobId()).equals("RUNNING"));for(int i=0;i<3;i++)admit("actor","fill"+i,Set.of());
        String point="actor:race";pauses().hold(PausePointRegistry.Point.ADMISSION_FAST_MISS,point);var before=counts();String firstDlg=dlg(),secondDlg=dlg();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var a=executor.submit(()->accept("actor","race","질문",null,firstDlg));var b=executor.submit(()->accept("actor","race","질문",null,secondDlg));
            await(()->pauses().reachedCount(PausePointRegistry.Point.ADMISSION_FAST_MISS,point)==2);pauses().release(PausePointRegistry.Point.ADMISSION_FAST_MISS,point);
            var accepted=a.get();assertThat(b.get().jobId()).isEqualTo(accepted.jobId());
            assertThat(count("job")-before.get(0)).isOne();assertThat(count("message")-before.get(1)).isOne();assertThat(count("job_event")-before.get(2)).isOne();
            // 경합한 두 접수 중 실제 새 Job 하나만 접수 감사 원점을 남깁니다.
            assertThat(count("audit_event")-before.get(4)).isOne();assertThat(jdbc().sql("SELECT count(*) FROM gw.audit_event WHERE event_type='JOB_ACCEPTED' AND job_id=:id").param("id",accepted.jobId()).query(Integer.class).single()).isOne();
            assertThat(context.getBean(com.nori.ai.gateway.persistence.queue.QueueJobRepository.class).count("QUEUED")).isEqualTo(4);
            assertThat(context.getBean(JobAdmissionService.class).uniqueFallbackCount()).isZero();
            String committed=jdbc().sql("SELECT delegation_id FROM gw.job WHERE id=:id").param("id",accepted.jobId()).query(String.class).single();assertThat(Set.of(firstDlg,secondDlg).contains(committed)).isTrue();
            assertThat(accept("actor","race","질문",null,dlg()).jobId()).isEqualTo(accepted.jobId());
        }pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,running.jobId());
    }
    @Test void nullableContextRemainsImmutableAcrossIdempotentAdmission(){
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        var callerContext=new LinkedHashMap<String,Object>();
        callerContext.put("timezone","+09:00");
        callerContext.put("referenceTime","2026-10-04T10:00:00+09:00");
        callerContext.put("timeWindow",null);
        var request=new JobAdmissionService.AdmissionRequest("/v1/query",null,"질문",Map.of("context",callerContext),"nullable-context",registeredDlg("actor"));
        callerContext.put("timezone","UTC");callerContext.remove("timeWindow");
        assertThat((Map<String,Object>)request.requestFields().get("context")).containsEntry("timezone","+09:00").containsEntry("timeWindow",null);
        assertThatThrownBy(()->request.requestFields().put("timezone","UTC")).isInstanceOf(UnsupportedOperationException.class);
        var service=context.getBean(JobAdmissionService.class);
        var first=inRequestSpan(()->service.accept(scope("actor"),request));
        assertThat(state(first.jobId())).isEqualTo("QUEUED");
        var before=counts();
        var reorderedContext=new LinkedHashMap<String,Object>();
        reorderedContext.put("timeWindow",null);
        reorderedContext.put("referenceTime","2026-10-04T10:00:00+09:00");
        reorderedContext.put("timezone","+09:00");
        var replay=new JobAdmissionService.AdmissionRequest("/v1/query",null,"질문",Map.of("context",reorderedContext),"nullable-context",registeredDlg("actor"));
        assertThat(inRequestSpan(()->service.accept(scope("actor"),replay)).jobId()).isEqualTo(first.jobId());
        assertThat(counts()).isEqualTo(before);
    }
    private List<Integer> counts(){return List.of(count("job"),count("message"),count("job_event"),count("conversation"),count("audit_event"));}
}
