package com.nori.ai.gateway.app.job;

import static com.nori.ai.gateway.core.logging.DiagnosticLog.*;
import static java.lang.System.Logger.Level.*;
import com.nori.ai.gateway.core.job.CancellationToken;
import java.util.*;

public final class SlotLedger {
    private final Map<String,CancellationToken> active=new HashMap<>();
    private final Set<String> terminated=new HashSet<>();
    private long releaseCount;
    public synchronized CancellationToken claim(String jobId){
        if(active.containsKey(jobId))throw new IllegalStateException("실행 슬롯을 중복 확보할 수 없습니다");
        var token=new CancellationToken();active.put(jobId,token);event(System.getLogger(getClass().getName()),INFO,"JOB_SLOT_CLAIMED","jobId",jobId,"running",active.size());return token;
    }
    public synchronized Optional<CancellationToken> token(String jobId){return Optional.ofNullable(active.get(jobId));}
    public synchronized void signalIfActive(String jobId,CancellationToken.Reason reason){
        // 종료 표지와 신호 전달을 직렬화하여 늦은 interrupt가 종결 tx를 중단하지 않게 합니다.
        if(!terminated.contains(jobId)){
            var token=active.get(jobId);if(token!=null){event(System.getLogger(getClass().getName()),WARNING,"JOB_INTERRUPTED","jobId",jobId,"reason",reason);token.signal(reason);}
        }
    }
    public synchronized void markTerminated(String jobId){
        if(active.containsKey(jobId))terminated.add(jobId);
    }
    public synchronized boolean terminated(String jobId){return terminated.contains(jobId);}
    public synchronized void release(String jobId){
        if(active.remove(jobId)!=null){terminated.remove(jobId);releaseCount++;event(System.getLogger(getClass().getName()),INFO,"JOB_SLOT_RELEASED","jobId",jobId,"running",active.size());}
    }
    public synchronized int activeCount(){return active.size();}
    public synchronized long releaseCount(){return releaseCount;}
    public synchronized List<String> jobIds(){return active.keySet().stream().sorted().toList();}
}
