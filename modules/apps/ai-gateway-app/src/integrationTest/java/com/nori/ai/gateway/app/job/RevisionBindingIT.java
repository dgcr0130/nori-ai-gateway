package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.hooks.*;
import com.nori.ai.gateway.core.budget.CallType;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class RevisionBindingIT extends LlmStubSupport {
    @Override protected boolean frozenClock(){return true;}
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    private void activate(String revision,String marker,long wait,long lifetime){
        var repository=context.getBean(RuntimeConfigRepository.class);String current=repository.snapshot().revision();var previous=repository.executionRevision(current);
        var gateway=json.readValue(previous.document(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});gateway.put("capacity",Map.of("maxRunningJobs",5,"maxQueuedJobs",20,"queueWaitLimit",wait+"s","jobLifetimeLimit",lifetime+"s"));var document=com.nori.ai.gateway.core.registry.SchemaContracts.canonicalize(json.writeValueAsString(gateway));
        repository.prepare(new RuntimeConfigRepository.Revision(revision,com.nori.ai.gateway.core.result.AnswerSnapshot.sha(document),document,"fixture","pipeline","job","commit","a".repeat(64),"c".repeat(64),"a".repeat(64),"a".repeat(64),"fixture-v2",5,25,wait,lifetime));
        var resources=json.readValue(previous.bundle(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        var prompts=RuntimeConfigRegistry.resourceSnapshot();resources.put("classify",prompts.get("classify")+"\n"+marker);resources.put("compose",prompts.get("compose")+"\n"+marker);resources.put("grounded",prompts.get("grounded")+"\n"+marker);resources.put("resolvedGateway",gateway);
        var payload=com.nori.ai.gateway.core.registry.SchemaContracts.canonicalize(json.writeValueAsString(resources));repository.prepareExecutionBundle(revision,payload,com.nori.ai.gateway.core.result.AnswerSnapshot.sha(payload));
        assertThat(repository.begin(revision,revision,repository.snapshot().version(),revision,null)).isTrue();assertThat(repository.activateTarget(revision,0,new RuntimeConfigRepository.Ack(revision,0,revision,"c".repeat(64),"a".repeat(64)))).isTrue();
    }
    @Test void oldQueuedJobUsesStoredPromptAWhileNewRevisionUsesBInActualClassifyAndComposer()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");activate("prompt-A","P03_STORED_A",60,180);
        var watch=Optional.of(new TestHookRegistry.PromptWatch(List.of("P03_STORED_A","P03_CURRENT_B")));
        var a=admitScripted("a","도움말",Map.of(),List.of(classify(wire("GQ",null,null,null,null)),compose("기능을 안내합니다.")),watch,null);
        activate("prompt-B","P03_CURRENT_B",60,180);var b=admitScripted("b","도움말",Map.of(),List.of(classify(wire("GQ",null,null,null,null)),compose("기능을 안내합니다.")),watch,null);
        pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");assertThat(terminal(a)).isEqualTo("SUCCEEDED");assertThat(terminal(b)).isEqualTo("SUCCEEDED");
        for(var type:List.of(CallType.CLASSIFY,CallType.COMPOSER)){
            assertThat(scripts().promptWatch(a.jobId()).orElseThrow()).contains(new LlmScriptRegistry.WatchRow(type,0,1),new LlmScriptRegistry.WatchRow(type,1,0));
            assertThat(scripts().promptWatch(b.jobId()).orElseThrow()).contains(new LlmScriptRegistry.WatchRow(type,0,0),new LlmScriptRegistry.WatchRow(type,1,1));
        }
        assertThat(jdbc().sql("SELECT config_revision FROM gw.job_runtime WHERE job_id=:id").param("id",a.jobId()).query(String.class).single()).isEqualTo("prompt-A");
    }
    @Test void jobSixHundredAllowsGeneralLlmAfter181SecondsWhileOriginalBusinessDelegationSendsNothing()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");activate("long-jobs","P03_LONG",600,600);
        var general=admitScripted("general","도움말",Map.of(),List.of(classify(wire("GQ",null,null,null,null)),compose("기능을 안내합니다.")),Optional.empty(),null);
        var business=admitScripted("business","EQP-001 상태",windowOnly(),List.of(classify(wire("LQ","EQP-001",null,null,null))),Optional.empty(),null);
        var before=jdbc().sql("SELECT delegation_id FROM gw.job WHERE id=:id").param("id",business.jobId()).query(String.class).single();assertThat(before).isNotBlank();clock().advance(181);pauses().release(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        assertThat(terminal(general)).isEqualTo("SUCCEEDED");terminal(business);assertThat(scripts().scriptedCalls(general.jobId(),CallType.CLASSIFY)).isOne();assertThat(scripts().scriptedCalls(general.jobId(),CallType.COMPOSER)).isOne();assertThat(calls().requests).isEmpty();
        assertThat(jdbc().sql("SELECT job_deadline-created_at=interval '600 seconds' FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE j.id=:id").param("id",business.jobId()).query(Boolean.class).single()).isTrue();
    }
    @Test void sameConversationStartsInOrderAndFutureUserTextNeverEntersEarlierClassification()throws Exception{
        var watch=Optional.of(new TestHookRegistry.PromptWatch(List.of("P03_FUTURE_USER")));
        hooks().arm("actor","first",new TestHookRegistry.Scenario(com.nori.ai.gateway.core.registry.TaskType.GENERAL_QUERY,Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION),null,false,Optional.empty(),List.of(classify(wire("GQ",null,null,null,null)),compose("기능을 안내합니다.")),watch,StandardSystemConfiguration.calls(com.nori.ai.gateway.core.registry.TaskType.GENERAL_QUERY)));
        var first=admitUnarmed("first","첫 도움말 질문",Map.of(),null);await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,first.jobId())==1);
        var second=admitScripted("second","두번째 도움말",Map.of(),List.of(classify(wire("GQ",null,null,null,null)),compose("기능을 안내합니다.")),watch,first.conversationId());
        var third=admitScripted("third","P03_FUTURE_USER 도움말",Map.of(),List.of(classify(wire("GQ",null,null,null,null)),compose("기능을 안내합니다.")),Optional.empty(),first.conversationId());
        assertThat(state(second.jobId())).isEqualTo("QUEUED");assertThat(state(third.jobId())).isEqualTo("QUEUED");
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,first.jobId());assertThat(terminal(first)).isEqualTo("SUCCEEDED");assertThat(terminal(second)).isEqualTo("SUCCEEDED");assertThat(terminal(third)).isEqualTo("SUCCEEDED");
        assertThat(observations().workflows.stream().map(com.nori.ai.gateway.core.job.JobContext::jobId)).containsExactly(first.jobId(),second.jobId(),third.jobId());
        assertThat(scripts().promptWatch(first.jobId()).orElseThrow()).contains(new LlmScriptRegistry.WatchRow(CallType.CLASSIFY,0,0));assertThat(scripts().promptWatch(second.jobId()).orElseThrow()).contains(new LlmScriptRegistry.WatchRow(CallType.CLASSIFY,0,0));
    }
    @Test void scriptedCallThreadLocalIsRemovedAfterExceptionalScopeOnReusedThread()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var job=admitScripted("threadlocal","도움말",Map.of(),List.of(classify(wire("GQ",null,null,null,null))),Optional.empty(),null);
        var field=LlmScriptRegistry.class.getDeclaredField("current");field.setAccessible(true);@SuppressWarnings("unchecked") var current=(ThreadLocal<String>)field.get(scripts());
        try(var executor=java.util.concurrent.Executors.newSingleThreadExecutor()){
            assertThatThrownBy(()->executor.submit(()->{try(var scope=scripts().open(job.jobId(),CallType.CLASSIFY,List.of())){assertThat(current.get()).isEqualTo(job.jobId());throw new java.util.concurrent.CancellationException();}}).get()).isInstanceOf(java.util.concurrent.ExecutionException.class);
            assertThat(executor.submit(current::get).get()).isNull();
        }
    }
}
