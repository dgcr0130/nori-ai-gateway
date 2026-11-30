package com.nori.ai.gateway.app;

import com.nori.ai.gateway.app.job.recovery.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ReadinessPreconditionTest {
    @Test void unavailableInferencePreparationKeepsApiReadyWithoutOpeningAdmissionOrStartingWorkers(){
        var events=new ArrayList<Object>();var gate=new ReadinessGate(List.of(new ReadinessPrecondition(){public int order(){return 0;}public void run(){throw new ReadinessPrecondition.PreparationFailed();}}),events::add);
        gate.run(null);assertThat(gate.apiReady()).isTrue();assertThat(gate.ready()).isFalse();assertThat(gate.admissionReady()).isFalse();assertThat(events).isEmpty();gate.down();assertThat(gate.apiReady()).isFalse();
    }
    @Test void executesInOrderStopsAtFirstFailureAndPublishesOnlyAfterAllSuccess(){
        var calls=new ArrayList<Integer>();var events=new ArrayList<Object>();
        var gate=new ReadinessGate(List.of(condition(3,false,calls),condition(1,false,calls),condition(2,true,calls)),events::add);
        assertThatThrownBy(()->gate.run(null)).isInstanceOf(IllegalStateException.class);assertThat(calls).containsExactly(1,2);assertThat(events).isEmpty();assertThat(gate.ready()).isFalse();
        calls.clear();new ReadinessGate(List.of(condition(2,false,calls),condition(1,false,calls)),events::add).run(null);
        assertThat(calls).containsExactly(1,2);assertThat(events).singleElement().isInstanceOf(ReadinessGate.RecoveryCompleted.class);
    }
    private ReadinessPrecondition condition(int order,boolean fail,List<Integer> calls){return new ReadinessPrecondition(){public int order(){return order;}public void run(){calls.add(order);if(fail)throw new IllegalStateException("시험 실패");}};}
    @Test void delayedPreparationResumesRemainingConditionsAndPublishesOnce(){
        var calls=new ArrayList<Integer>();var events=new ArrayList<Object>();var available=new java.util.concurrent.atomic.AtomicBoolean();
        var gate=new ReadinessGate(List.of(condition(-1,false,calls),new ReadinessPrecondition(){public int order(){return 0;}public void run(){calls.add(0);if(!available.get())throw new PreparationFailed();}},condition(1,false,calls)),events::add);
        gate.resumePreparation();assertThat(calls).isEmpty();gate.run(null);assertThat(calls).containsExactly(-1,0);assertThat(gate.admissionReady()).isFalse();
        gate.resumePreparation();assertThat(gate.admissionReady()).isFalse();assertThat(events).isEmpty();available.set(true);gate.resumePreparation();gate.resumePreparation();gate.run(null);assertThat(calls).containsExactly(-1,0,0,0,1);assertThat(gate.admissionReady()).isTrue();assertThat(events).hasSize(1);
    }
    @Test void runtimeFailureCannotBeReopenedByPreparationRetry(){
        var available=new java.util.concurrent.atomic.AtomicBoolean();var events=new ArrayList<Object>();
        var gate=new ReadinessGate(List.of(new ReadinessPrecondition(){public int order(){return 0;}public void run(){if(!available.get())throw new PreparationFailed();}}),events::add);
        gate.run(null);gate.down();available.set(true);gate.resumePreparation();assertThat(gate.apiReady()).isFalse();assertThat(gate.ready()).isFalse();assertThat(events).isEmpty();
    }
    @Test void laterInitializationFailureStaysClosedAndRetriesOnlyTheUnfinishedCondition(){
        var calls=new ArrayList<Integer>();var events=new ArrayList<Object>();var available=new java.util.concurrent.atomic.AtomicBoolean();var later=new java.util.concurrent.atomic.AtomicBoolean();
        var gate=new ReadinessGate(List.of(condition(-1,false,calls),new ReadinessPrecondition(){public int order(){return 0;}public void run(){calls.add(0);if(!available.get())throw new PreparationFailed();}},new ReadinessPrecondition(){public int order(){return 1;}public void run(){calls.add(1);if(!later.get())throw new IllegalStateException("후속 초기화 실패");}}),events::add);
        gate.run(null);available.set(true);assertThatThrownBy(gate::resumePreparation).isInstanceOf(IllegalStateException.class);assertThat(gate.admissionReady()).isFalse();assertThat(events).isEmpty();later.set(true);gate.resumePreparation();assertThat(calls).containsExactly(-1,0,0,1,1);assertThat(gate.admissionReady()).isTrue();assertThat(events).hasSize(1);
    }
    @Test void concurrentRunResumeAndDownCannotRepublishOrReopen()throws Exception{
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);var events=new java.util.concurrent.CopyOnWriteArrayList<Object>();
        var gate=new ReadinessGate(List.of(new ReadinessPrecondition(){public int order(){return 0;}public void run(){entered.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}}),events::add);
        try(var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
            var boot=workers.submit(()->gate.run(null));try{assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();var resume=workers.submit(gate::resumePreparation);workers.submit(gate::down).get(5,java.util.concurrent.TimeUnit.SECONDS);release.countDown();boot.get(5,java.util.concurrent.TimeUnit.SECONDS);resume.get(5,java.util.concurrent.TimeUnit.SECONDS);}finally{release.countDown();}
        }
        gate.run(null);gate.resumePreparation();assertThat(events).isEmpty();assertThat(gate.admissionReady()).isFalse();
        var stopped=new ReadinessGate(List.of(),events::add);stopped.down();stopped.run(null);assertThat(stopped.ready()).isFalse();assertThat(events).isEmpty();
    }
    @Test void publicationFailureKeepsAdmissionClosedAndCannotPublishAgain(){
        var publications=new java.util.concurrent.atomic.AtomicInteger();
        var gate=new ReadinessGate(List.of(),event->{publications.incrementAndGet();throw new IllegalStateException("이벤트 소비자 실패");});
        assertThatThrownBy(()->gate.run(null)).isInstanceOf(IllegalStateException.class);gate.run(null);gate.resumePreparation();
        assertThat(gate.ready()).isFalse();assertThat(gate.apiReady()).isFalse();assertThat(publications.get()).isOne();
    }
    @Test void actualContextCloseHaltsBeforeStoppingAnInFlightPreparationConsumer()throws Exception{
        var entered=new java.util.concurrent.CountDownLatch(1);var calls=new java.util.concurrent.atomic.AtomicInteger();var events=new java.util.concurrent.CopyOnWriteArrayList<Object>();
        var condition=new ReadinessPrecondition(){public int order(){return 0;}public void run(){if(calls.incrementAndGet()==1)throw new PreparationFailed();entered.countDown();try{new java.util.concurrent.CountDownLatch(1).await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new PreparationFailed();}}};
        try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()){
            var gate=new ReadinessGate(List.of(condition),events::add);gate.run(null);
            var reload=new com.nori.ai.gateway.app.config.RuntimeConfigReloadService(org.mockito.Mockito.mock(com.nori.ai.gateway.app.config.RuntimeConfigCoordinator.class),()->{},gate::resumePreparation);
            context.registerBean("gate",ReadinessGate.class,()->gate);context.registerBean("reload",com.nori.ai.gateway.app.config.RuntimeConfigReloadService.class,()->reload);context.refresh();
            assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();context.close();
            assertThat(reload.isRunning()).isFalse();assertThat(gate.apiReady()).isFalse();assertThat(gate.ready()).isFalse();assertThat(events).isEmpty();gate.resumePreparation();assertThat(events).isEmpty();
        }
    }
}
