package com.nori.ai.gateway.integration.fixtures;

import com.nori.ai.gateway.core.port.ToolCallGate;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.time.Instant;
import java.util.*;

/** 순수 전송 시험의 명시 대역이며 영속 START/취소 보장의 근거로 사용하지 않습니다. */
public final class TransportOnlyToolCallGate implements ToolCallGate {
    public Ticket register(VerifiedSystemScope scope,Instant deadline,String body,String delegation,String credential,java.util.function.BooleanSupplier cancelled){return new Ticket(UUID.randomUUID(),"t".repeat(43));}
    public void close(Ticket ticket){}
    public List<Decision> control(String system,String credential,List<Probe> probes){throw new UnsupportedOperationException();}
}
