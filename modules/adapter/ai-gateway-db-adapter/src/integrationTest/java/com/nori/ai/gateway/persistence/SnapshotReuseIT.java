package com.nori.ai.gateway.persistence;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.DocumentIndexRepository;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static com.nori.ai.gateway.core.knowledge.DocumentCorpus.*;

class SnapshotReuseIT extends PgIntegrationSupport {
    private final VerifiedSystemScope scope=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("actor"),"actor",Set.of("READ"),"pdg",Instant.MIN,Instant.MAX,"request");
    private static final Limits LIMITS=new Limits(1048576,200,450,60);
    private static final List<Source> SOURCES=List.of(new Source("bucket","",Set.of("READ")));
    private static final EmbeddingSpace SPACE=new EmbeddingSpace("space-a","a".repeat(64),"pre-v1","markdown-mask-v1",2);
    private static Document document(String text,Set<String> permissions){
        String sha=EmbeddingSpace.digest(text);var location=new DocumentLocation("bucket","a.md",sha,"절",1,1);
        var child=new Child(UUID.randomUUID(),0,location,"제목",text,List.of("T3"),new float[]{1,0});
        return new Document(UUID.randomUUID(),"bucket","a.md",sha,"제목",permissions,List.of(),List.of(new Parent(UUID.randomUUID(),location,"제목",text,sha,List.of(child))));
    }
    private static Bundle bundle(String text){return new Bundle(UUID.randomUUID(),"embed",2,"b".repeat(64),List.of(document(text,Set.of("READ"))),List.of());}
    @Test void fiveSearchesOverlapInsideSnapshotAndOldReaderSurvivesReplacementAndCancellation()throws Exception{
        var entered=new CountDownLatch(5);var release=new CountDownLatch(1);var old=bundle("T3 옛 본문");var next=bundle("T3 새 본문");var max=new AtomicInteger();var active=new AtomicInteger();
        try(var index=MemoryDocumentKeywordIndex.observed(id->{if(id.equals(old.id())){int n=active.incrementAndGet();max.accumulateAndGet(n,Math::max);entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("실제 검색 임계구역이 겹치지 않았습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("취소",interrupted);}finally{active.decrementAndGet();}}});var cpu=new SearchExecution(5,1);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            try(var prepared=index.prepare(scope,old)){index.install(scope,prepared);}
            var futures=new ArrayList<Future<DocumentSearch.Round>>();var tokens=new ArrayList<CancellationToken>();
            for(int i=0;i<5;i++){var token=new CancellationToken();tokens.add(token);futures.add(callers.submit(()->cpu.execute(token,()->index.search(scope,"T3",List.of(),new float[]{1,0},SearchSettings.defaults(),old))));}
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();assertThat(max).hasValue(5);assertThat(index.references(scope,old.id())).isEqualTo(5);
            try(var prepared=index.prepare(scope,next)){index.install(scope,prepared);}
            assertThat(index.snapshotCount()).isEqualTo(2);tokens.getFirst().signal(CancellationToken.Reason.CANCELLED);
            assertThatThrownBy(()->futures.getFirst().get(10,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
            release.countDown();for(var future:futures.subList(1,5))assertThat(future.get(10,TimeUnit.SECONDS).semantic()).singleElement().satisfies(hit->assertThat(hit.child().bodyMasked()).isEqualTo("T3 옛 본문"));
            assertThat(index.references(scope,old.id())).isZero();assertThat(index.snapshotCount()).isOne();assertThat(index.activeBundle(scope)).contains(next.id());
        }finally{release.countDown();}
    }
    @Test void cpuSaturationBoundsExecutionAndQueueAndCancelledWaitNeverSearches()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var searches=new AtomicInteger();var bundle=bundle("T3 본문");
        try(var index=MemoryDocumentKeywordIndex.observed(id->{searches.incrementAndGet();entered.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}});var cpu=new SearchExecution(1,1);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            try(var prepared=index.prepare(scope,bundle)){index.install(scope,prepared);}
            java.util.function.Supplier<DocumentSearch.Round> search=()->index.search(scope,"T3",List.of(),new float[]{1,0},SearchSettings.defaults(),bundle);
            var first=callers.submit(()->cpu.execute(new CancellationToken(),search));assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();var cancelled=new CancellationToken();var second=callers.submit(()->cpu.execute(cancelled,search));
            await(()->cpu.queued()==1);assertThatThrownBy(()->cpu.execute(new CancellationToken(),search)).hasMessageContaining("포화");assertThat(cpu.running()).isOne();
            cancelled.signal(CancellationToken.Reason.CANCELLED);assertThatThrownBy(()->second.get(10,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);assertThat(cpu.queued()).isZero();assertThat(searches).hasValue(1);
            release.countDown();first.get(10,TimeUnit.SECONDS);assertThat(index.references(scope,bundle.id())).isZero();
        }finally{release.countDown();}
    }
    @Test void coldOldSnapshotCoalescesLoadAndCpuPreparationWhileAnotherSnapshotSearchesAndOneWaiterCancels()throws Exception{
        var current=bundle("T3 현재 본문");var old=bundle("T3 옛 본문");var loads=new AtomicInteger();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var index=new MemoryDocumentKeywordIndex();var callers=Executors.newVirtualThreadPerTaskExecutor()){
            try{
                try(var prepared=index.prepare(scope,current)){index.install(scope,prepared);}long before=index.preparationCount();
                var tokens=new ArrayList<CancellationToken>();var futures=new ArrayList<Future<DocumentKeywordIndex.Snapshot>>();
                for(int i=0;i<5;i++){var cancellation=new CancellationToken();tokens.add(cancellation);futures.add(callers.submit(()->index.retain(scope,old.id(),()->{loads.incrementAndGet();entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("cold load 해제 누락");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}return old;},cancellation)));}
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();await(()->index.pendingSnapshotWaiters(scope,old.id())==5);tokens.getFirst().signal(CancellationToken.Reason.CANCELLED);assertThatThrownBy(()->futures.getFirst().get(10,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);await(()->index.pendingSnapshotWaiters(scope,old.id())==4);
                assertThat(index.search(scope,"T3",List.of(),new float[]{1,0},SearchSettings.defaults(),current).semantic()).hasSize(1);release.countDown();var references=new ArrayList<DocumentKeywordIndex.Snapshot>();for(var future:futures.subList(1,5))references.add(future.get(10,TimeUnit.SECONDS));assertThat(loads).hasValue(1);assertThat(index.preparationCount()-before).isEqualTo(1);assertThat(index.references(scope,old.id())).isEqualTo(4);references.forEach(DocumentKeywordIndex.Snapshot::close);assertThat(index.snapshotCount()).isOne();await(()->index.loaderCount()==0);
                assertThatThrownBy(()->index.retain(scope,UUID.randomUUID(),()->{loads.incrementAndGet();throw new IllegalArgumentException("고정 load 실패");})).hasMessage("고정 load 실패");assertThat(loads).hasValue(2);await(()->index.loaderCount()==0);index.close();assertThatThrownBy(()->index.retain(scope,old.id(),()->{loads.incrementAndGet();return old;})).hasMessageContaining("종료");assertThat(loads).hasValue(2);
            }finally{release.countDown();}
        }
    }
    private static void await(java.util.function.BooleanSupplier condition)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(!condition.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(5);assertThat(condition.getAsBoolean()).isTrue();}
    @Test void closingCpuExecutorCancelsQueuedFutureAndStopsRunningSearch()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);try(var cpu=new SearchExecution(1,1);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            try{var first=callers.submit(()->cpu.execute(new CancellationToken(),()->{entered.countDown();try{release.await();return 1;}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}));assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();var second=callers.submit(()->cpu.execute(new CancellationToken(),()->2));await(()->cpu.queued()==1);cpu.close();assertThatThrownBy(()->first.get(10,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);assertThatThrownBy(()->second.get(10,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);assertThat(cpu.queued()).isZero();assertThat(cpu.running()).isZero();}finally{release.countDown();}
        }
    }
    @Test void restartAndUnrelatedConfigurationReuseVectorsAndSpacePreparationDoesNotActivate() {
        try(var database=rawDatabase()){
            database.bootstrap();database.migrate();try(var context=application(database)){
                var store=context.getBean(DocumentIndexRepository.class);var index=context.getBean(MemoryDocumentKeywordIndex.class);var jdbc=context.getBean(JdbcClient.class);var calls=new AtomicInteger();var dimension=new AtomicInteger(2);var text=new AtomicReference<>("T3 본문");
                var sync=synchronization(store,index,calls,dimension,text,null,null);
                var first=sync.synchronize(scope,SOURCES,LIMITS,"embed","c".repeat(64),2,SPACE,null);assertThat(calls).hasValue(1);
                var second=sync.synchronize(scope,SOURCES,LIMITS,"embed","d".repeat(64),2,SPACE,null);assertThat(calls).hasValue(1);assertThat(second.id()).isNotEqualTo(first.id());
                try(var restarted=new MemoryDocumentKeywordIndex()){synchronization(store,restarted,calls,dimension,text,null,null).synchronize(scope,SOURCES,LIMITS,"embed","e".repeat(64),2,SPACE,null);assertThat(calls).hasValue(1);}
                var active=store.searchState(scope).orElseThrow();dimension.set(3);var nextSpace=new EmbeddingSpace("space-b","b".repeat(64),"pre-v2","markdown-mask-v1",3);
                var prepared=sync.prepare(scope,SOURCES,LIMITS,"embed-b","f".repeat(64),nextSpace,null);assertThat(calls).hasValue(2);assertThat(store.searchState(scope).orElseThrow().id()).isEqualTo(active.id());assertThat(index.activeBundle(scope)).contains(second.id());
                assertThat(jdbc.sql("SELECT state FROM kn.index_set WHERE id=:id").param("id",prepared.id()).query(String.class).single()).isEqualTo("PREPARED");
                assertThat(store.load(scope,prepared.id()).space()).isEqualTo(nextSpace);assertThat(store.load(scope,prepared.id()).documents().getFirst().parents().getFirst().children().getFirst().embedding()).hasSize(3);
                dimension.set(2);text.set("T3 변경 본문");sync.synchronize(scope,SOURCES,LIMITS,"embed","c".repeat(64),2,SPACE,null);assertThat(calls).hasValue(3);
                assertThat(jdbc.sql("SELECT count(*) FROM kn.vector_cache").query(Integer.class).single()).isEqualTo(1);assertThat(jdbc.sql("SELECT count(*) FROM kn.index_set WHERE id=:id").param("id",prepared.id()).query(Integer.class).single()).isZero();
            }
        }
    }
    @Test void simultaneousReplicasShareCompletedBundleAndExpiredOwnerCannotPublish()throws Exception{
        try(var database=rawDatabase()){
            database.bootstrap();database.migrate();try(var context=application(database);var secondIndex=new MemoryDocumentKeywordIndex();var executor=Executors.newVirtualThreadPerTaskExecutor()){
                var store=context.getBean(DocumentIndexRepository.class);var firstIndex=context.getBean(MemoryDocumentKeywordIndex.class);var calls=new AtomicInteger();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var text=new AtomicReference<>("T3 본문");
                var first=executor.submit(()->synchronization(store,firstIndex,calls,new AtomicInteger(2),text,entered,release).synchronize(scope,SOURCES,LIMITS,"embed","c".repeat(64),2,SPACE,null));
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();var second=executor.submit(()->synchronization(store,secondIndex,calls,new AtomicInteger(2),text,null,null).synchronize(scope,SOURCES,LIMITS,"embed","c".repeat(64),2,SPACE,null));
                Thread.sleep(150);release.countDown();var one=first.get(10,TimeUnit.SECONDS);var two=second.get(10,TimeUnit.SECONDS);assertThat(two.id()).isEqualTo(one.id());assertThat(calls).hasValue(1);assertThat(secondIndex.activeBundle(scope)).contains(one.id());
                try(var old=store.beginSynchronization(scope,"old")){
                    var abandoned=bundle("중단된 BUILDING");store.saveBuilding(scope,abandoned,old);
                    context.getBean(JdbcClient.class).sql("UPDATE kn.synchronization_lease SET lease_until=clock_timestamp()-interval '1 second' WHERE system_id='TC'").update();
                    try(var next=store.beginSynchronization(scope,"new")){assertThat(next.attempt()).isGreaterThan(old.attempt());store.cleanNonActive(scope);assertThat(context.getBean(JdbcClient.class).sql("SELECT count(*) FROM kn.index_set WHERE id=:id").param("id",abandoned.id()).query(Integer.class).single()).isZero();assertThat(store.activeIdentity(scope).orElseThrow().id()).isEqualTo(one.id());assertThatThrownBy(()->store.saveBuilding(scope,bundle("늦은 본문"),old)).hasMessageContaining("실행권");}
                }
            }
        }
    }
    @Test void reviewedVectorWithKnownSpaceIsReusedButLegacyOrChangedSpaceMustReembed(){
        try(var database=rawDatabase()){
            database.bootstrap();database.migrate();try(var context=application(database)){
                var jdbc=context.getBean(JdbcClient.class);var store=context.getBean(DocumentIndexRepository.class);var index=context.getBean(MemoryDocumentKeywordIndex.class);var calls=new AtomicInteger();var dimension=new AtomicInteger(2);var text=new AtomicReference<>("T3 본문");var sync=synchronization(store,index,calls,dimension,text,null,null);sync.synchronize(scope,SOURCES,LIMITS,"embed","c".repeat(64),2,SPACE,null);
                var snapshot=UUID.randomUUID();var feedback=UUID.randomUUID();var review=UUID.randomUUID();var answer=UUID.randomUUID();String question="검증 질문";var location=document(text.get(),Set.of("READ")).parents().getFirst().location();
                jdbc.sql("INSERT INTO kn.answer_snapshot VALUES('TC',:id,'historical-job','actor',:question,'{}','[]',repeat('a',64),now())").param("id",snapshot).param("question",question).update();jdbc.sql("INSERT INTO kn.feedback VALUES('TC',:id,:answer,'actor','DOWN','지적','RESOLVED',2,now(),now())").param("id",feedback).param("answer",snapshot).update();jdbc.sql("INSERT INTO kn.review VALUES('TC',:id,:feedback,1,'reviewer','ANSWER','{}',now())").param("id",review).param("feedback",feedback).update();
                jdbc.sql("INSERT INTO kn.verified_answer(system_id,id,review_id,question_masked,answer_masked,embedding_model,embedding_dimension,config_sha256,locations,permissions,embedding,active,embedding_space,vector_key) VALUES('TC',:id,:review,:question,CAST(:answer AS jsonb),'embed',2,repeat('c',64),CAST(:locations AS jsonb),'[\"READ\"]','[1,0]',true,CAST(:space AS jsonb),:key)").param("answer",com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(Map.of("sentences",List.of(Map.of("text","검증 본문","citations",List.of(1)))))).param("id",answer).param("review",review).param("question",question).param("locations",com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(List.of(location))).param("space",com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(SPACE)).param("key",SPACE.key(question)).update();
                sync.synchronize(scope,SOURCES,LIMITS,"embed","d".repeat(64),2,SPACE,null);assertThat(calls).hasValue(1);assertThat(store.activeAnswers(scope)).hasSize(1);
                jdbc.sql("UPDATE kn.verified_answer SET embedding_space=NULL,vector_key=NULL WHERE id=:id").param("id",answer).update();jdbc.sql("DELETE FROM kn.vector_cache WHERE vector_key=:key").param("key",SPACE.key(question)).update();sync.synchronize(scope,SOURCES,LIMITS,"embed","e".repeat(64),2,SPACE,null);assertThat(calls).hasValue(2);
                var next=new EmbeddingSpace("space-b","b".repeat(64),"pre-v2","markdown-mask-v1",2);sync.prepare(scope,SOURCES,LIMITS,"embed","f".repeat(64),next,null);assertThat(calls).hasValue(4);
            }
        }
    }
    @Test void activationEpochFollowsActivationOrderAndRejectsDelayedLocalPublishIncludingRollback(){
        try(var database=rawDatabase()){
            database.bootstrap();database.migrate();try(var context=application(database);var index=new MemoryDocumentKeywordIndex()){
                var store=context.getBean(DocumentIndexRepository.class);var a=bundle("처음");var b=bundle("먼저 준비");var c=bundle("나중 준비");
                store.saveBuilding(scope,a);store.activate(scope,a);var first=store.activeIdentity(scope).orElseThrow();
                store.saveBuilding(scope,b);store.saveBuilding(scope,c);assertThat(store.activeIdentity(scope)).contains(first);
                store.activate(scope,c);var delayed=store.activeIdentity(scope).orElseThrow();var delayedReader=index.prepare(scope,store.load(scope,c.id()));
                store.activate(scope,b);var newest=store.activeIdentity(scope).orElseThrow();assertThat(newest.epoch()).isGreaterThan(delayed.epoch());
                try(var current=index.prepare(scope,store.load(scope,b.id()))){index.install(scope,current,newest);}
                try(delayedReader){index.install(scope,delayedReader,delayed);}
                assertThat(index.activeBundle(scope)).contains(b.id());assertThat(index.activationEpoch(scope)).isEqualTo(newest.epoch());
                store.activate(scope,a);var rollback=store.activeIdentity(scope).orElseThrow();try(var prepared=index.prepare(scope,store.load(scope,a.id()))){index.install(scope,prepared,rollback);}
                assertThat(index.activeBundle(scope)).contains(a.id());assertThat(rollback.epoch()).isGreaterThan(newest.epoch());
            }
        }
    }
    private DocumentSynchronization synchronization(DocumentIndexRepository store,MemoryDocumentKeywordIndex index,AtomicInteger calls,AtomicInteger dimension,AtomicReference<String> text,CountDownLatch entered,CountDownLatch release){
        var objects=new DocumentObjectStore(){public List<ObjectKey> list(Source source){return List.of(new ObjectKey("a.md",1));}public Content download(Source source,ObjectKey key,int max){return new Content(EmbeddingSpace.digest(text.get()),new byte[0],false);}};
        var inference=new InferenceClient(){public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError();}public List<float[]> embed(List<String> inputs){calls.incrementAndGet();assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();if(entered!=null){entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("임베딩 해제 누락");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}return inputs.stream().map(input->{var vector=new float[dimension.get()];vector[0]=1;return vector;}).toList();}};
        return new DocumentSynchronization(objects,(source,key,content,limits)->document(text.get(),source.permissions()),store,index,inference);
    }
}
