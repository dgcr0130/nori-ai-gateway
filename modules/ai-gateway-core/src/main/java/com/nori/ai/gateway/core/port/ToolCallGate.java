package com.nori.ai.gateway.core.port;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 업무 호출의 논리 START 확정과 취소를 Job 정본에서 순서화하며 원격 실제 종료를 뜻하지 않습니다. */
public interface ToolCallGate {
    record Ticket(UUID id,String secret){@Override public String toString(){return "ToolCallTicket[보호됨]";}}
    record Probe(UUID id,String secret,String bodySha256,UUID claim,boolean start,Instant deadline){@Override public String toString(){return "ToolCallProbe[보호됨]";}}
    enum State { WAITING, STARTED, TIMEOUT, SOURCE_UNAVAILABLE }
    record Decision(UUID id,State state,Instant validUntil) {@Override public String toString(){return "ToolCallDecision[보호됨]";}}
    Ticket register(VerifiedSystemScope scope,Instant deadline,String bodySha256,String delegation,String credentialSha256,java.util.function.BooleanSupplier cancelled);
    void close(Ticket ticket);
    List<Decision> control(String system,String credential,List<Probe> probes);
    ToolCallGate UNAVAILABLE=new ToolCallGate(){
        public Ticket register(VerifiedSystemScope scope,Instant deadline,String body,String delegation,String credential,java.util.function.BooleanSupplier cancelled){throw new IllegalStateException("업무 실행 제어를 사용할 수 없습니다");}
        public void close(Ticket ticket){}
        public List<Decision> control(String system,String credential,List<Probe> probes){throw new IllegalStateException("업무 실행 제어를 사용할 수 없습니다");}
    };
}
