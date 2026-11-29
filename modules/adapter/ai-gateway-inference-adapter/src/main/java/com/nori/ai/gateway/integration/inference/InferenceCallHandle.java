package com.nori.ai.gateway.integration.inference;

import com.nori.ai.gateway.core.job.CancellationToken;
import com.nori.ai.gateway.core.port.InferencePermitPort;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 일회성 sender gate와 DB 점유는 별개입니다. ARMED 이후 멈춘 sender를 DB fencing만으로 닫았다고 하지 않습니다. */
final class InferenceCallHandle implements AutoCloseable, CancellationToken.InFlightCall {
    private final InferencePermitPort port;
    final InferencePermitPort.Permit permit;
    private final CountDownLatch terminated=new CountDownLatch(1);
    private final Runnable closedCallback;
    private boolean gateClosed,submitted,writerStarted,executeEnded,remoteEnded,finished,httpPossible;
    private int writers;
    private volatile CancellationToken token;
    private Runnable abort=()->{};
    InferenceCallHandle(InferencePermitPort port,InferencePermitPort.Permit permit){this(port,permit,()->{});}
    InferenceCallHandle(InferencePermitPort port,InferencePermitPort.Permit permit,Runnable closedCallback){this.port=port;this.permit=permit;this.closedCallback=closedCallback;}
    void arm(CancellationToken cancellation){token=cancellation;cancellation.assertLive();if(!port.arm(permit))throw new IllegalStateException("추론 송신 소유가 유효하지 않습니다");}
    Duration remaining(Duration proposed){var bound=token;if(bound==null)throw new IllegalStateException("추론 송신이 준비되지 않았습니다");var left=bound.remaining(proposed);if(left.isZero())throw new IllegalStateException("추론 호출 기한이 만료되었습니다");return left;}
    void enterExecute(){remaining(Duration.ofDays(36500));synchronized(this){if(gateClosed||submitted)throw new IllegalStateException("추론 송신 gate가 닫혔습니다");submitted=true;}}
    void httpPossible(){remaining(Duration.ofDays(36500));synchronized(this){if(gateClosed)throw new IllegalStateException("추론 송신 gate가 닫혔습니다");httpPossible=true;}}
    void writer(){remaining(Duration.ofDays(36500));synchronized(this){if(gateClosed||writerStarted)throw new IllegalStateException("추론 본문의 재송신을 거절했습니다");httpPossible=true;writerStarted=true;writers++;}}
    void writerDone(){boolean finalize;synchronized(this){writers--;finalize=gateClosed&&executeEnded&&!finished;}if(finalize)close();}
    synchronized void abortWith(Runnable value){abort=value;if(gateClosed)value.run();}
    synchronized void executeEnded(){executeEnded=true;}
    synchronized void responseEnded(){remoteEnded=true;}
    synchronized boolean submitted(){return submitted;}
    synchronized boolean mayHaveSent(){return httpPossible;}
    @Override public void abort(){Runnable action;synchronized(this){gateClosed=true;action=abort;}action.run();}
    @Override public boolean awaitTermination(Duration timeout)throws InterruptedException{return terminated.await(timeout.toNanos(),TimeUnit.NANOSECONDS);}
    @Override public void close(){
        boolean closed,ended,unsent;
        synchronized(this){if(finished)return;gateClosed=true;closed=(!submitted||executeEnded)&&writers==0;ended=remoteEnded;unsent=!submitted||executeEnded&&!httpPossible;}
        try{port.finish(permit,closed,ended,unsent);synchronized(this){finished=closed;if(closed)token=null;}}finally{if(closed)terminated.countDown();closedCallback.run();}
    }
}
