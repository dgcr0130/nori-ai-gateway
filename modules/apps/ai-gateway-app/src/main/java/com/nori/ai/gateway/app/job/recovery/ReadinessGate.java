package com.nori.ai.gateway.app.job.recovery;

import static com.nori.ai.gateway.core.logging.DiagnosticLog.*;
import static java.lang.System.Logger.Level.*;
import java.util.*;
import org.springframework.boot.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.Ordered;

public final class ReadinessGate implements ApplicationRunner,Ordered {
    public record RecoveryCompleted(){}
    private final List<ReadinessPrecondition> preconditions;private final ApplicationEventPublisher publisher;
    private volatile boolean ready;
    private volatile boolean apiReady;
    private final Object publicationLock=new Object();
    private int nextPrecondition;
    private boolean started,completionPublished;
    private volatile boolean preparationPending,halted;
    private final Set<String> knowledgeFailures=java.util.concurrent.ConcurrentHashMap.newKeySet();
    public ReadinessGate(List<ReadinessPrecondition> preconditions,ApplicationEventPublisher publisher){
        this.preconditions=preconditions.stream().sorted(Comparator.comparingInt(ReadinessPrecondition::order)).toList();this.publisher=publisher;
        var routers=this.preconditions.stream().filter(p->p instanceof RecoveryModeRouter).toList();
        if(!routers.isEmpty()&&(routers.size()!=1||this.preconditions.getFirst()!=routers.getFirst()||this.preconditions.stream().filter(p->!(p instanceof RecoveryModeRouter)).anyMatch(p->p.order()==Integer.MIN_VALUE)))throw new IllegalStateException("복구 판정이 첫 번째 사전조건이어야 합니다");
    }
    @Override public int getOrder(){return Ordered.HIGHEST_PRECEDENCE+1;}
    @Override public synchronized void run(ApplicationArguments args){
        if(started||halted)return;started=true;ready=false;apiReady=false;advanceStartup();
    }
    /** 영속 설정 준비가 끝난 뒤 실패했던 단계부터만 이어가며 이미 끝난 DB 복구는 반복하지 않습니다. */
    public synchronized void resumePreparation(){if(started&&preparationPending&&!halted)advanceStartup();}
    private void advanceStartup(){
        try{while(nextPrecondition<preconditions.size()){if(halted)return;var condition=preconditions.get(nextPrecondition);long started=System.nanoTime();event(System.getLogger(getClass().getName()),INFO,"STARTUP_PRECONDITION_STARTED","condition",condition.getClass().getSimpleName());try{condition.run();}catch(RuntimeException failure){failure(System.getLogger(getClass().getName()),ERROR,"STARTUP_PRECONDITION_FAILED",failure,"condition",condition.getClass().getSimpleName());throw failure;}nextPrecondition++;event(System.getLogger(getClass().getName()),INFO,"STARTUP_PRECONDITION_COMPLETED","condition",condition.getClass().getSimpleName(),"durationMs",(System.nanoTime()-started)/1_000_000);}}
        catch(RecoveryModeRouter.RestorePathRequired pending){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ReadinessGate.class.getName()),"READINESS_GATE_FAILED",pending);System.getLogger(ReadinessGate.class.getName()).log(System.Logger.Level.WARNING,"RESTORE_PATH_REQUIRED");return;}
        catch(ReadinessPrecondition.PreparationFailed failed){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(ReadinessGate.class.getName()),"READINESS_GATE_FAILED",failed);System.getLogger(ReadinessGate.class.getName()).log(System.Logger.Level.WARNING,"DOCUMENT_SYNC_FAILED");synchronized(publicationLock){if(!halted){apiReady=true;preparationPending=true;}}return;}
        synchronized(publicationLock){
            if(halted)return;ready=true;apiReady=true;preparationPending=false;
            try{if(!completionPublished){publisher.publishEvent(new RecoveryCompleted());completionPublished=true;}}
            catch(RuntimeException|Error failed){ready=false;apiReady=false;halted=true;throw failed;}
            event(System.getLogger(getClass().getName()),INFO,"STARTUP_READY","preconditions",preconditions.size());
        }
    }
    public boolean ready(){return ready;}
    /** 모델/문서 준비 실패로 기존 결과·취소·SSE의 API를 Service에서 제거하지 않습니다. */
    public boolean apiReady(){return apiReady;}
    public boolean admissionReady(){return ready&&knowledgeFailures.isEmpty();}
    public boolean admissionReady(String system){return ready&&!knowledgeFailures.contains(system);}
    public boolean startupReady(){return ready;}
    /** 배경 작업 실패·완료 발행 실패·종료로 멈춘 게이트는 다시 열리지 않으므로 liveness가 이 값으로 프로세스 재시작을 요청합니다. */
    public boolean halted(){return halted;}
    public void knowledgeUnavailable(String system){knowledgeFailures.add(system);}
    public void knowledgeRestored(String system){knowledgeFailures.remove(system);}
    /** 준비 I/O의 모니터를 기다리지 않아야 종료가 reload 소비자를 중단할 수 있습니다. */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    @org.springframework.core.annotation.Order(Ordered.HIGHEST_PRECEDENCE)
    public void down(){synchronized(publicationLock){ready=false;apiReady=false;preparationPending=false;halted=true;}}
}
