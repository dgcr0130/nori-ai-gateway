package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.port.InferencePermitPort;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** N개 대기자의 DB poll을 합칩니다. 로컬 반납은 즉시 깨우며 다른 replica/유실 알림은 보완 poll로 수렴합니다. */
final class InferenceWaitCoordinator implements AutoCloseable {
    private final InferencePermitPort port;
    private final ConcurrentHashMap<UUID,Ticket> tickets=new ConcurrentHashMap<>();
    private record Ticket(InferencePermitPort.Request request,CompletableFuture<InferencePermitPort.Permit> result) {}
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("inference-wait-coordinator").factory());
    private final AtomicBoolean requested=new AtomicBoolean();
    private volatile boolean closed;
    InferenceWaitCoordinator(InferencePermitPort port){this.port=port;executor.scheduleWithFixedDelay(this::drain,100,100,TimeUnit.MILLISECONDS);}
    synchronized CompletableFuture<InferencePermitPort.Permit> register(InferencePermitPort.Request request){
        var result=new CompletableFuture<InferencePermitPort.Permit>();if(closed){result.completeExceptionally(new IllegalStateException("추론 대기가 종료되었습니다"));return result;}
        tickets.put(request.id(),new Ticket(request,result));wake();return result;
    }
    void remove(UUID id){var ticket=tickets.remove(id);if(ticket!=null)ticket.result().cancel(false);}
    void wake(){if(!closed&&requested.compareAndSet(false,true))executor.execute(()->{requested.set(false);drain();});}
    private void drain(){
        if(closed||tickets.isEmpty())return;
        // 한 wake는 현재 사용 가능한 C만큼 진행하고 포화 시 한 번 조회 뒤 반환합니다.
        for(int batch=0;batch<100&&!closed&&!tickets.isEmpty();batch++){
            try{
                var next=port.nextWaiting(List.copyOf(tickets.keySet()));if(next.isEmpty())return;
                var ticket=tickets.get(next.get());if(ticket==null)continue;
                Optional<InferencePermitPort.Permit> permit;
                try{permit=port.tryAcquire(ticket.request());}
                catch(RuntimeException failed){tickets.remove(next.get(),ticket);try{port.abandon(ticket.request());}finally{ticket.result().completeExceptionally(failed);}return;}
                if(permit.isEmpty())return;
                tickets.remove(next.get(),ticket);
                if(!ticket.result().complete(permit.get()))port.finish(permit.get(),true,false,true);
            }catch(RuntimeException failure){
                // DB 장애는 대기 예약을 성공으로 바꾸지 않습니다. 호출자의 원래 기한/취소가 여전히 수명을 닫습니다.
                com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.WARNING,"INFERENCE_WAIT_RECHECK_FAILED","errorClass",failure.getClass().getName());return;
            }
        }
    }
    @Override public synchronized void close(){closed=true;tickets.forEach((id,ticket)->ticket.result().completeExceptionally(new IllegalStateException("추론 대기가 종료되었습니다")));tickets.clear();executor.shutdownNow();}
}
