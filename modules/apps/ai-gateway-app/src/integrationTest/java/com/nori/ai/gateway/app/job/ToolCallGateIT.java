package com.nori.ai.gateway.app.job;

import static org.assertj.core.api.Assertions.*;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.port.ToolCallGate;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.persistence.queue.ToolCallGateRepository;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionTemplate;

class ToolCallGateIT extends ToolCallGateFixture {
    @BeforeEach void holdDispatcher(){pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");}
    private final Map<UUID,Instant> ends=new ConcurrentHashMap<>();
    private String job(){return create("actor-"+UUID.randomUUID(),dlg());}
    private ToolCallGate.Ticket register(String job){Instant end=Instant.now().plusSeconds(20).truncatedTo(java.time.temporal.ChronoUnit.MICROS);var ticket=gate().register(savedScope(job),end,"a".repeat(64),delegation(job),ToolCallGateRepository.hash("fixture-credential"),()->false);ends.put(ticket.id(),end);return ticket;}
    private String delegation(String job){return jdbc().sql("SELECT delegation_id FROM gw.job WHERE id=:id").param("id",job).query(String.class).single();}
    private ToolCallGate.Probe probe(ToolCallGate.Ticket ticket,UUID claim,boolean start){return new ToolCallGate.Probe(ticket.id(),ticket.secret(),"a".repeat(64),claim,start,ends.get(ticket.id()));}
    private ToolCallGate.Decision control(ToolCallGate.Probe probe){return gate().control("TC","fixture-credential",List.of(probe)).getFirst();}
    @Test void cancellationBeforeFirstArrivalAndBeforeRegistrationNeverStarts(){
        var job=job();var ticket=register(job);assertThat(cancel(job)).isTrue();
        assertThat(control(probe(ticket,UUID.randomUUID(),true)).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        assertThat(metadataCount()).isZero();gate().close(ticket);assertThat(metadataCount()).isZero();
        var other=job();String delegation=delegation(other);cancel(other);
        assertThatThrownBy(()->gate().register(savedScope(other),Instant.now().plusSeconds(10),"a".repeat(64),delegation,ToolCallGateRepository.hash("fixture-credential"),()->false)).isInstanceOf(IllegalStateException.class);
    }
    @Test void startFirstIsDurableAndOnlySameTcClaimCanReconfirm(){
        String job=job();var ticket=register(job);UUID claim=UUID.randomUUID();
        var started=control(probe(ticket,claim,true));assertThat(started.state()).isEqualTo(ToolCallGate.State.STARTED);assertThat(started.validUntil()).isAfter(Instant.now());
        var restarted=new ToolCallGateRepository(jdbc(),context.getBean(TransactionTemplate.class));
        assertThat(restarted.control("TC","fixture-credential",List.of(probe(ticket,claim,true))).getFirst()).isEqualTo(started);
        assertThat(control(probe(ticket,UUID.randomUUID(),true)).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        assertThat(cancel(job)).isTrue();assertThat(metadataCount()).isZero();assertThat(control(probe(ticket,claim,false)).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        gate().close(ticket);assertThat(metadataCount()).isZero();
    }
    @Test void bodyTicketCredentialSystemAttemptAndSiblingCallsRemainIsolated(){
        String job=job();var one=register(job);var two=register(job);UUID claim=UUID.randomUUID();
        assertThat(gate().control("OTHER","fixture-credential",List.of(probe(one,claim,true))).getFirst().state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        assertThat(gate().control("TC","other-credential",List.of(probe(one,claim,true))).getFirst().state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        assertThat(control(new ToolCallGate.Probe(one.id(),"x".repeat(43),"a".repeat(64),claim,true,ends.get(one.id()))).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        assertThat(control(new ToolCallGate.Probe(one.id(),one.secret(),"b".repeat(64),claim,true,ends.get(one.id()))).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        var result=gate().control("TC","fixture-credential",List.of(probe(two,claim,true),probe(one,claim,true)));
        assertThat(result).extracting(ToolCallGate.Decision::state).containsOnly(ToolCallGate.State.STARTED);
        loseOwner(job);assertThat(control(probe(one,claim,false)).state()).isEqualTo(ToolCallGate.State.TIMEOUT);
        assertThat(cancel(job)).isTrue();assertThat(metadataCount()).isZero();
        assertThat(control(probe(one,claim,true)).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
    }
    @Test void removingActiveSystemDoesNotInvalidateFrozenRunningScope(){
        String job=job();var repo=context.getBean(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.class);
        String old=repo.snapshot().revision();var document=SchemaContracts.JSON.readTree(repo.revisionDocument(old));
        ((tools.jackson.databind.node.ObjectNode)document).set("systems",SchemaContracts.JSON.createObjectNode());
        String id="removed-"+UUID.randomUUID(),text=SchemaContracts.canonicalize(document.toString()),hash=com.nori.ai.gateway.core.result.AnswerSnapshot.sha(text);
        repo.prepare(new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.Revision(id,hash,text,"fixture","pipeline","job","commit",hash,"c".repeat(64),hash,hash,"fixture-v2",100,220,60,180,Map.of()));
        assertThat(repo.begin(id,id,repo.snapshot().version(),id,null)).isTrue();assertThat(repo.activateTarget(id,0,new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.Ack(id,0,id,"c".repeat(64),"a".repeat(64)))).isTrue();
        var ticket=register(job);assertThat(control(probe(ticket,UUID.randomUUID(),true)).state()).isEqualTo(ToolCallGate.State.STARTED);
    }
    @Test void oneHeldJobLockReturnsWaitingWhileOtherJobStartsInTheSameBatch()throws Exception{
        String busy=job(),free=job();var first=register(busy);var second=register(free);
        var held=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var locker=workers.submit(()->context.getBean(TransactionTemplate.class).executeWithoutResult(tx->{jdbc().sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",busy).query(String.class).single();held.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}));
            assertThat(held.await(5,TimeUnit.SECONDS)).isTrue();
            try{
                var response=workers.submit(()->gate().control("TC","fixture-credential",List.of(probe(first,UUID.randomUUID(),true),probe(second,UUID.randomUUID(),true)))).get(5,TimeUnit.SECONDS);
                assertThat(release.getCount()).isOne();assertThat(response).extracting(ToolCallGate.Decision::state).containsExactly(ToolCallGate.State.WAITING,ToolCallGate.State.STARTED);
            }finally{release.countDown();locker.get(5,TimeUnit.SECONDS);}
        }
    }
    @Test void closedAndExpiredCallerCannotBeStartedLater(){
        String first=job();var closed=register(first);gate().close(closed);
        assertThat(control(probe(closed,UUID.randomUUID(),true)).state()).isEqualTo(ToolCallGate.State.TIMEOUT);
        String second=job();var expired=register(second);Instant past=Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS);ends.put(expired.id(),past);jdbc().sql("UPDATE gw.system_query_call SET deadline=:past WHERE call_id=:id").param("id",expired.id()).param("past",java.sql.Timestamp.from(past)).update();
        assertThat(control(probe(expired,UUID.randomUUID(),true)).state()).isEqualTo(ToolCallGate.State.TIMEOUT);
        cancel(first);cancel(second);gate().close(expired);assertThat(metadataCount()).isZero();
    }
    @Test void verifiedConsumerEndOnlyShortensGrantAndCannotBeExtendedByReconfirmation(){
        String job=job();var ticket=register(job);UUID claim=UUID.randomUUID();Instant end=Instant.now().plusSeconds(5).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var first=control(new ToolCallGate.Probe(ticket.id(),ticket.secret(),"a".repeat(64),claim,true,end));
        assertThat(first.state()).isEqualTo(ToolCallGate.State.STARTED);assertThat(first.validUntil()).isEqualTo(end);
        var later=control(new ToolCallGate.Probe(ticket.id(),ticket.secret(),"a".repeat(64),claim,true,end.plusSeconds(1)));
        assertThat(later.validUntil()).isEqualTo(first.validUntil());
        assertThat(control(new ToolCallGate.Probe(ticket.id(),ticket.secret(),"a".repeat(64),claim,true,ends.get(ticket.id()).plusSeconds(1))).state()).isEqualTo(ToolCallGate.State.SOURCE_UNAVAILABLE);
        var fresh=register(job);assertThat(control(new ToolCallGate.Probe(fresh.id(),fresh.secret(),"a".repeat(64),UUID.randomUUID(),true,Instant.now().minusSeconds(1))).state()).isEqualTo(ToolCallGate.State.TIMEOUT);
        assertThat(jdbc().sql("SELECT started_claim IS NULL FROM gw.system_query_call WHERE call_id=:id").param("id",fresh.id()).query(Boolean.class).single()).isTrue();
    }
    @Test void sameJobParallelRegistrationsAreDistinctAndCancellationPredicateStopsRetry()throws Exception{
        String job=job();var tickets=new ArrayList<ToolCallGate.Ticket>();
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var pending=new ArrayList<Future<ToolCallGate.Ticket>>();for(int i=0;i<20;i++)pending.add(workers.submit(()->register(job)));
            for(var result:pending)tickets.add(result.get(5,TimeUnit.SECONDS));
        }
        assertThat(tickets.stream().map(ToolCallGate.Ticket::id).distinct()).hasSize(20);
        assertThatThrownBy(()->gate().register(savedScope(job),Instant.now().plusSeconds(10),"a".repeat(64),delegation(job),ToolCallGateRepository.hash("fixture-credential"),()->true)).isInstanceOf(IllegalStateException.class);
    }
    @Test void registrationWaitReturnsConnectionBetweenAttemptsAndOriginalDeadlineEndsIt()throws Exception{
        String job=job();var held=new CountDownLatch(1);var release=new CountDownLatch(1);
        var boundary=new CountDownLatch(1);var proceed=new CountDownLatch(1);var checks=new java.util.concurrent.atomic.AtomicInteger();
        var caller=new java.util.concurrent.atomic.AtomicReference<Thread>();var transactionStates=new CopyOnWriteArrayList<Boolean>();
        var source=new GateDataSource(context.getBean(javax.sql.DataSource.class));
        var tracked=new ToolCallGateRepository(org.springframework.jdbc.core.simple.JdbcClient.create(source),new TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(source)));
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var locker=workers.submit(()->context.getBean(TransactionTemplate.class).executeWithoutResult(tx->{jdbc().sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",job).query(String.class).single();held.countDown();AiGateLatch.await(release);}));
            assertThat(held.await(5,TimeUnit.SECONDS)).isTrue();
            try{
                var result=workers.submit(()->tracked.register(savedScope(job),Instant.now().plusMillis(400),"a".repeat(64),delegation(job),ToolCallGateRepository.hash("fixture-credential"),()->{
                    transactionStates.add(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                    if(checks.incrementAndGet()==2){boundary.countDown();AiGateLatch.await(proceed);}return false;
                }));
                assertThat(boundary.await(5,TimeUnit.SECONDS)).isTrue();
                // 같은 앱의 maintenance 사용량과 분리하여 해당 gate가 빌린 실제 Connection만 셉니다.
                assertThat(source.borrowed.get()).isPositive();assertThat(source.active.get()).isZero();assertThat(source.returned.get()).isEqualTo(source.borrowed.get());
                assertThat(transactionStates).hasSizeGreaterThan(1).containsOnly(false);proceed.countDown();
                assertThatThrownBy(()->result.get(2,TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
                var cancelled=new java.util.concurrent.atomic.AtomicBoolean();final int beforeCancel=source.borrowed.get();
                var stopped=workers.submit(()->tracked.register(savedScope(job),Instant.now().plusSeconds(5),"a".repeat(64),delegation(job),ToolCallGateRepository.hash("fixture-credential"),cancelled::get));
                await(()->source.borrowed.get()>beforeCancel);cancelled.set(true);assertThatThrownBy(()->stopped.get(2,TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
                final int previous=source.borrowed.get();
                var interrupted=workers.submit(()->{caller.set(Thread.currentThread());return tracked.register(savedScope(job),Instant.now().plusSeconds(5),"a".repeat(64),delegation(job),ToolCallGateRepository.hash("fixture-credential"),()->false);});
                await(()->source.borrowed.get()>previous);interrupted.cancel(true);await(()->caller.get()!=null&&!caller.get().isAlive());
                assertThat(source.active.get()).isZero();assertThat(source.returned.get()).isEqualTo(source.borrowed.get());assertThat(metadataCount()).isZero();
            }finally{proceed.countDown();release.countDown();locker.get(5,TimeUnit.SECONDS);}
        }
    }
    private static final class GateDataSource extends org.springframework.jdbc.datasource.DelegatingDataSource {
        final java.util.concurrent.atomic.AtomicInteger borrowed=new java.util.concurrent.atomic.AtomicInteger(),returned=new java.util.concurrent.atomic.AtomicInteger(),active=new java.util.concurrent.atomic.AtomicInteger();
        GateDataSource(javax.sql.DataSource source){super(source);}
        @Override public java.sql.Connection getConnection()throws java.sql.SQLException{return track(super.getConnection());}
        @Override public java.sql.Connection getConnection(String user,String password)throws java.sql.SQLException{return track(super.getConnection(user,password));}
        private java.sql.Connection track(java.sql.Connection connection){
            borrowed.incrementAndGet();active.incrementAndGet();var closing=new java.util.concurrent.atomic.AtomicBoolean();
            return (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(java.sql.Connection.class.getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args)->{
                if(method.getName().equals("equals"))return proxy==args[0];if(method.getName().equals("hashCode"))return System.identityHashCode(proxy);if(method.getName().equals("toString"))return "GateTestConnection";
                if(method.getName().equals("close")&&!closing.compareAndSet(false,true))return null;
                try{Object value=method.invoke(connection,args);if(method.getName().equals("close")){active.decrementAndGet();returned.incrementAndGet();}return value;}
                catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
            });
        }
    }
    private static final class AiGateLatch {static void await(CountDownLatch latch){try{latch.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}}
    @Test void oneHundredCallsUseBoundedBatchAndIndependentShortTransactions(){
        var probes=new ArrayList<ToolCallGate.Probe>();
        for(int i=0;i<100;i++){var job=job();probes.add(probe(register(job),UUID.randomUUID(),true));}
        long start=System.nanoTime();var decisions=gate().control("TC","fixture-credential",probes);
        assertThat(decisions).hasSize(100).extracting(ToolCallGate.Decision::state).containsOnly(ToolCallGate.State.STARTED);
        System.out.println("P07_CONTROL_BATCH calls=100 perCallJobTransactions=100 elapsedMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
    }
}
