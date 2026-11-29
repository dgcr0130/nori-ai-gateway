package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
import com.nori.ai.gateway.app.knowledge.FeedbackKnowledge;
import com.nori.ai.gateway.app.job.recovery.ReadinessGate;
import com.nori.ai.gateway.app.security.*;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.feedback.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.persistence.repository.*;
import com.nori.ai.gateway.persistence.knowledge.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

class ReviewedProjectionIT extends P09QueueSupport {
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,com.nori.ai.gateway.app.web.P06JdbcProbe.class};}
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    @Override protected Map<String,Object> extraApplicationProperties(){var values=new HashMap<String,Object>(super.extraApplicationProperties());values.put("ai.gateway.search.cpuParallelism",2);return values;}
    private final DocumentLocation location=new DocumentLocation("bucket","rag/a.md","a".repeat(64),"설정",1,1);
    private VerifiedSystemScope reviewer(){return new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("reviewer"),"reviewer",Set.of("READ"),"a".repeat(64),Instant.MIN,Instant.MAX,UUID.randomUUID().toString());}
    private UUID seedReview(){
        var store=context.getBean(DocumentIndexRepository.class);
        if(!store.hasActiveIndex(reviewer())){
            var child=new DocumentCorpus.Child(UUID.randomUUID(),0,location,"설정","설비 T3 코드는 100입니다.",List.of(),new float[]{1,0});
            var parent=new DocumentCorpus.Parent(UUID.randomUUID(),location,"설정",child.bodyMasked(),EmbeddingSpace.digest(child.bodyMasked()),List.of(child));
            var document=new DocumentCorpus.Document(UUID.randomUUID(),location.bucket(),location.objectKey(),location.revision(),"설정",Set.of("READ"),List.of(),List.of(parent));
            var bundle=new DocumentCorpus.Bundle(UUID.randomUUID(),"model",2,"c".repeat(64),List.of(document),List.of());store.saveBuilding(reviewer(),bundle);store.activate(reviewer(),bundle);
            var index=context.getBean(MemoryDocumentKeywordIndex.class);try(var prepared=index.prepare(reviewer(),bundle)){index.install(reviewer(),prepared);}
        }
        UUID snapshot=UUID.randomUUID(),feedback=UUID.randomUUID();jdbc().sql("INSERT INTO kn.answer_snapshot VALUES('TC',:id,:job,'actor','설비 T3 코드','{}','[]',repeat('c',64),now())").param("id",snapshot).param("job",UUID.randomUUID().toString()).update();
        jdbc().sql("INSERT INTO kn.feedback VALUES('TC',:id,:answer,'actor','DOWN','지적','OPEN',1,now(),now())").param("id",feedback).param("answer",snapshot).update();return feedback;
    }
    private void review(UUID id,String term,String value){
        var request=SchemaContracts.JSON.valueToTree(Map.of("version",1,"cause","RETRIEVAL","action",Map.of("terms",Map.of(term,value),"locations",List.of(location),"expectedFacts",List.of("100"),"correctAnswer",Map.of("sentences",List.of(Map.of("text","설비 T3 코드는 100입니다.","citations",List.of(1)))))));
        new FeedbackService(context.getBean(FeedbackRepository.class),new ContentSanitizer(),context.getBean(MemoryDocumentKeywordIndex.class),text->{assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();return new float[]{1,0};},scope->{}).resolve(reviewer(),id,request,Map.of());
    }
    private FeedbackKnowledge replica(DocumentKeywordIndex index){
        var provider=new DefaultListableBeanFactory();provider.registerSingleton("gate",context.getBean(ReadinessGate.class));
        return new FeedbackKnowledge(context.getBean(FeedbackRepository.class),context.getBean(DocumentIndexRepository.class),index,context.getBean(GatewaySystemsProperties.class),context.getBean(ScopeAssembler.class),context.getBean(SecurityCredentialFiles.class),provider.getBeanProvider(ReadinessGate.class));
    }
    private VerifiedSystemScope execution(JobAdmissionService.Accepted accepted){
        var claimed=context.getBean(TransactionTemplate.class).execute(status->context.getBean(com.nori.ai.gateway.persistence.queue.QueueJobRepository.class).claimBatch("projection-worker",Duration.ofMinutes(5),clock().instant(),5));
        return context.getBean(ScopeAssembler.class).forWorker(claimed.stream().filter(job->job.jobId().equals(accepted.jobId())).findFirst().orElseThrow());
    }
    private Map<String,String> classify(FeedbackKnowledge replica,VerifiedSystemScope scope,JobAdmissionService.Accepted accepted){
        var systems=context.getBean(GatewaySystemsProperties.class);var registry=context.getBean(CapabilityRegistry.class);var jobs=context.getBean(JobRepository.class);
        var inputs=new ClassificationInputs(systems,registry,context.getBean(MessageRepository.class),context.getBean(com.nori.ai.gateway.app.web.ResultResponseAssembler.class),0,jobs,replica);
        return inputs.load(new com.nori.ai.gateway.core.llm.ClassificationService.Request(scope,accepted.conversationId(),accepted.jobId(),new CancellationToken(),jobs.findRequestInput(scope,accepted.jobId()).orElseThrow())).glossary();
    }
    @Test void reviewAtAIsCaughtUpByAdmissionAndBindingAtBWithoutNotificationAndBoundJobIsImmutable()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");UUID one=seedReview(),two=seedReview();
        try(var local=new MemoryDocumentKeywordIndex();var b=replica(local)){
            b.run();long preparations=local.preparationCount();long before=context.getBean(FeedbackRepository.class).projectionVersion(reviewer());review(one,"T3","첫 검토 풀이");
            var admission=context.getBean(JobAdmissionService.class).knowledge(b);var first=accept("actor","before-bind","질문",null,dlg());var scope=execution(first);
            assertThat(classify(b,scope,first)).containsEntry("T3","첫 검토 풀이");long bound=jdbc().sql("SELECT projection_version FROM gw.job_runtime WHERE job_id=:id").param("id",first.jobId()).query(Long.class).single();assertThat(bound).isGreaterThan(before);
            review(two,"T3","다음 검토 풀이");assertThat(classify(b,scope,first)).containsEntry("T3","첫 검토 풀이");
            var next=accept("actor","after-bind","다음 질문",null,dlg());assertThat(classify(b,execution(next),next)).containsEntry("T3","다음 검토 풀이");assertThat(local.preparationCount()).isEqualTo(preparations);
            try(var restartedIndex=new MemoryDocumentKeywordIndex();var restarted=replica(restartedIndex)){restarted.run();assertThat(restarted.current(reviewer(),Map.of())).containsEntry("T3","다음 검토 풀이");}
            assertThat(new DatabaseDocumentStateReader(jdbc()).states(Set.of("READ"),Set.of(DocumentReferences.key(OwnerSystem.TC,location))).values()).containsExactly(KnowledgeDocumentStateReader.State.AVAILABLE);
            jdbc().sql("UPDATE kn.verified_answer SET active=false WHERE system_id='TC'").update();assertThat(context.getBean(DocumentIndexRepository.class).searchState(reviewer()).orElseThrow().answers()).isEmpty();
            jdbc().sql("UPDATE kn.index_set SET state='INACTIVE' WHERE state='ACTIVE'").update();assertThat(new DatabaseDocumentStateReader(jdbc()).states(Set.of("READ"),Set.of(DocumentReferences.key(OwnerSystem.TC,location))).values()).containsExactly(KnowledgeDocumentStateReader.State.UNKNOWN);
            admission.knowledge(context.getBean(FeedbackKnowledge.class));
        }
    }
    @Test void reconstructionFailureRejectsOnlyNewAdmissionAndPreservesAlreadyBoundInput()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var one=seedReview();var two=seedReview();var fail=new AtomicBoolean();
        try(var local=new MemoryDocumentKeywordIndex()){
            var proxy=new DocumentKeywordIndex(){public Prepared prepare(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle){if(fail.get())throw new IllegalStateException("고정 재구성 실패");return local.prepare(scope,bundle);}public void install(VerifiedSystemScope scope,Prepared prepared){local.install(scope,prepared);}};
            try(var b=replica(proxy)){
                b.run();review(one,"T3","고정 풀이");var admission=context.getBean(JobAdmissionService.class).knowledge(b);var first=accept("actor","bound","질문",null,dlg());var scope=execution(first);assertThat(classify(b,scope,first)).containsEntry("T3","고정 풀이");
                review(two,"S1F2","새 검토");fail.set(true);assertThatThrownBy(()->accept("actor","blocked","질문",null,dlg())).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,e->assertThat(e.status()).isEqualTo(503));assertThat(classify(b,scope,first)).containsEntry("T3","고정 풀이");
                fail.set(false);var recovered=accept("actor","recovered","질문",null,dlg());assertThat(classify(b,execution(recovered),recovered)).containsEntry("S1F2","새 검토");admission.knowledge(context.getBean(FeedbackKnowledge.class));
            }
        }
    }
    @Test void bindingVersionRowOrdersReviewCommitAfterCheckAndRejectsStaleSnapshot()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var id=seedReview();var store=context.getBean(FeedbackRepository.class);var tx=context.getBean(TransactionTemplate.class);long version=store.projectionVersion(reviewer());
        var locked=new CountDownLatch(1);var release=new CountDownLatch(1);try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var binding=executor.submit(()->tx.execute(status->{assertThat(store.confirmProjection(reviewer(),version)).isTrue();locked.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("binding 해제 누락");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return store.bindProjection(reviewer(),version,Map.of("T3","옛 풀이"));}));
            assertThat(locked.await(10,TimeUnit.SECONDS)).isTrue();var reviewing=executor.submit(()->review(id,"T3","확정 풀이"));Thread.sleep(100);assertThat(reviewing.isDone()).isFalse();release.countDown();assertThat(binding.get(10,TimeUnit.SECONDS)).isPresent();reviewing.get(10,TimeUnit.SECONDS);
            assertThat(store.bindProjection(reviewer(),version,Map.of("T3","옛 풀이"))).isEmpty();assertThat(store.projectionVersion(reviewer())).isGreaterThan(version);
        }finally{release.countDown();}
    }
    @Test void hotFiveToHundredAdmissionUsesTheSameBoundedCpuExecutorWithoutRejection()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var tx=context.getBean(TransactionTemplate.class);var queue=context.getBean(com.nori.ai.gateway.persistence.queue.QueueJobRepository.class);var cpu=context.getBean(SearchExecution.class);var release=new CountDownLatch(1);var entered=new CountDownLatch(2);var active=new AtomicInteger();var max=new AtomicInteger();
        for(int i=0;i<5;i++)accept("actor"+i,"hot-"+i,"질문",null,dlg());var first=tx.execute(status->queue.claimBatch("hot-cpu",Duration.ofMinutes(5),clock().instant(),5));assertThat(first).hasSize(5);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            try{
                var futures=new ArrayList<Future<Integer>>();java.util.function.Function<com.nori.ai.gateway.persistence.queue.JobScopeRecord,Future<Integer>> submit=job->executor.submit(()->cpu.executeAdmitted(context.getBean(ScopeAssembler.class).forWorker(job),new CancellationToken(),()->{int count=active.incrementAndGet();max.accumulateAndGet(count,Math::max);entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("CPU 해제 누락");return Math.toIntExact(job.execution().jobSeq());}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}finally{active.decrementAndGet();}}));
                first.forEach(job->futures.add(submit.apply(job)));assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
                var config=context.getBean(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.class);String revision=RuntimeTestSnapshots.prepare(context,"hot-hundred",100,20,60,180);assertThat(config.begin(revision,revision,config.snapshot().version(),revision,null)).isTrue();assertThat(config.activateTarget(revision,0,new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.Ack(revision,0,revision,"c".repeat(64),"a".repeat(64)))).isTrue();
                for(int i=5;i<100;i++)accept("actor"+i,"hot-"+i,"질문",null,dlg());var next=tx.execute(status->queue.claimBatch("hot-cpu",Duration.ofMinutes(5),clock().instant(),100));assertThat(next).hasSize(95);next.forEach(job->futures.add(submit.apply(job)));await(()->cpu.queued()==25);assertThat(cpu.running()).isEqualTo(2);assertThat(futures).allMatch(future->!future.isDone());release.countDown();var results=new HashSet<Integer>();for(var future:futures)results.add(future.get(15,TimeUnit.SECONDS));assertThat(results).hasSize(100);assertThat(max).hasValue(2);assertThat(cpu.queued()).isZero();
            }finally{release.countDown();}
        }
    }
    @Test void activationReviewAndAdmissionUseAnAcyclicLockOrder()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");UUID id=seedReview();var store=context.getBean(DocumentIndexRepository.class);var tx=context.getBean(TransactionTemplate.class);var systemLocked=new CountDownLatch(1);var releaseReview=new CountDownLatch(1);var reviewPid=new AtomicInteger();var finishPid=new AtomicInteger();
        String revision=context.getBean(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.class).snapshot().revision();
        try(var lease=store.beginSynchronization(reviewer(),"lock-order",revision);var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var fresh=new DocumentCorpus.Bundle(UUID.randomUUID(),"model",2,"c".repeat(64),List.of(),List.of());store.saveBuilding(reviewer(),fresh,lease);
            try{
                var reviewing=executor.submit(()->tx.execute(status->{reviewPid.set(jdbc().sql("SELECT pg_backend_pid()").query(Integer.class).single());jdbc().sql("SELECT pg_advisory_xact_lock(hashtextextended('TC',806008))").query((rs,n)->true).single();systemLocked.countDown();try{if(!releaseReview.await(30,TimeUnit.SECONDS))throw new AssertionError("검토 잠금 해제 누락");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
                    var request=SchemaContracts.JSON.valueToTree(Map.of("version",1,"cause","REJECT","action",Map.of("note","검토 거절")));return new FeedbackService(context.getBean(FeedbackRepository.class),new ContentSanitizer(),context.getBean(MemoryDocumentKeywordIndex.class),text->{throw new AssertionError("비LLM 검토");},scope->{}).resolve(reviewer(),id,request,Map.of());}));
                assertThat(systemLocked.await(10,TimeUnit.SECONDS)).isTrue();var finishing=executor.submit(()->tx.execute(status->{finishPid.set(jdbc().sql("SELECT pg_backend_pid()").query(Integer.class).single());store.finish(reviewer(),fresh,Set.of(),lease,revision,true);return true;}));
                await(()->finishPid.get()>0&&jdbc().sql("SELECT :blocker=ANY(pg_blocking_pids(:pid))").param("blocker",reviewPid.get()).param("pid",finishPid.get()).query(Boolean.class).single());
                var admission=executor.submit(()->accept("new-actor","three-locks","질문",null,dlg()));await(()->jdbc().sql("SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE datname=current_database() AND :blocker=ANY(pg_blocking_pids(pid)) AND query LIKE '%gw.runtime_active%')").param("blocker",finishPid.get()).query(Boolean.class).single());
                releaseReview.countDown();assertThat(reviewing.get(10,TimeUnit.SECONDS).state()).isEqualTo("REJECTED");assertThat(finishing.get(10,TimeUnit.SECONDS)).isTrue();
                try{assertThat(admission.get(10,TimeUnit.SECONDS)).isNotNull();}catch(ExecutionException stale){assertThat(stale.getCause()).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,failure->assertThat(failure.status()).isEqualTo(503));assertThat(accept("new-actor","three-locks","질문",null,dlg())).isNotNull();}
            }finally{releaseReview.countDown();}
        }
    }
    @Test void admissionAndFeedbackEvaluationUseConversationBeforeProjectionWithoutDeadlock()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var first=accept("actor","original","질문",null,dlg());var snapshot=UUID.randomUUID();jdbc().sql("INSERT INTO kn.answer_snapshot VALUES('TC',:id,:job,'actor','질문','{}','[]',repeat('c',64),now())").param("id",snapshot).param("job",first.jobId()).update();
        var tx=context.getBean(TransactionTemplate.class);var locked=new CountDownLatch(1);var release=new CountDownLatch(1);try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            try{
                var blocker=executor.submit(()->tx.execute(status->{jdbc().sql("SELECT id FROM gw.conversation WHERE id=:id FOR UPDATE").param("id",first.conversationId()).query(String.class).single();locked.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("대화 잠금 해제 누락");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return true;}));assertThat(locked.await(10,TimeUnit.SECONDS)).isTrue();
                var feedback=executor.submit(()->context.getBean(FeedbackRepository.class).evaluate(scope("actor"),first.jobId(),"DOWN","지적"));await(()->jdbc().sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'").query(Integer.class).single()>=1);
                var admission=executor.submit(()->accept("actor","followup","후속 질문",first.conversationId(),dlg()));await(()->jdbc().sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'").query(Integer.class).single()>=2);release.countDown();assertThat(blocker.get(10,TimeUnit.SECONDS)).isTrue();assertThat(feedback.get(10,TimeUnit.SECONDS).state()).isEqualTo("OPEN");
                try{assertThat(admission.get(10,TimeUnit.SECONDS).conversationId()).isEqualTo(first.conversationId());}catch(ExecutionException transientProjection){assertThat(transientProjection.getCause()).isInstanceOfSatisfying(JobAdmissionService.Rejected.class,failure->assertThat(failure.status()).isEqualTo(503));assertThat(accept("actor","followup","후속 질문",first.conversationId(),dlg()).conversationId()).isEqualTo(first.conversationId());}
            }finally{release.countDown();}
        }
    }
    @Test void notificationFailureCannotRollbackReviewOrProjectionAndAnotherReplicaCatchesUp()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");UUID id=seedReview();var feedback=context.getBean(FeedbackRepository.class);
        String corrected=java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("aigw.rootDir"),"flyway/sql/V13__optional_projection_notification.sql"));
        var measurements=context.getBean(com.nori.ai.gateway.app.web.P06JdbcProbe.Measurements.class);
        try(var index=new MemoryDocumentKeywordIndex();var b=replica(index)){
            b.run();long before=feedback.projectionVersion(reviewer());
            jdbc().sql("CREATE FUNCTION kn.p06_notification_failure(text) RETURNS void LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '격리 notification 함수 실패'; END $$").update();
            try{
                jdbc().sql("CREATE OR REPLACE FUNCTION kn.advance_projection() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN INSERT INTO kn.projection_version(system_id,version) VALUES(NEW.system_id,1) ON CONFLICT(system_id) DO UPDATE SET version=kn.projection_version.version+1; PERFORM kn.p06_notification_failure(NEW.system_id); RETURN NEW; END $$").update();
                assertThatThrownBy(()->review(id,"T3","확정 풀이")).isInstanceOf(org.springframework.dao.DataAccessException.class);
                assertThat(feedback.projectionVersion(reviewer())).isEqualTo(before);assertThat(jdbc().sql("SELECT count(*) FROM kn.review WHERE feedback_id=:id").param("id",id).query(Integer.class).single()).isZero();
                assertThat(jdbc().sql("SELECT state FROM kn.feedback WHERE id=:id").param("id",id).query(String.class).single()).isEqualTo("OPEN");
            }finally{jdbc().sql(corrected).update();jdbc().sql("DROP FUNCTION kn.p06_notification_failure(text)").update();}
            measurements.failNotifications=true;
            try{
                review(id,"T3","확정 풀이");await(()->measurements.notificationFailures.get()>0);
                assertThat(jdbc().sql("SELECT state FROM kn.feedback WHERE id=:id").param("id",id).query(String.class).single()).isEqualTo("RESOLVED");assertThat(feedback.projectionVersion(reviewer())).isGreaterThan(before);
                assertThat(b.current(reviewer(),Map.of())).containsEntry("T3","확정 풀이");
                assertThat(jdbc().sql("SELECT count(*) FROM kn.review WHERE feedback_id=:id").param("id",id).query(Integer.class).single()).isOne();
                System.out.println("P06_PROJECTION oldTopologyRollback=1 correctedCommittedReview=1 optionalHintFailures="+measurements.notificationFailures.get()+" catchup=LATEST");
            }finally{measurements.failNotifications=false;}
        }
    }
}
