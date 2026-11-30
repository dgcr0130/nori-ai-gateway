package com.nori.ai.gateway.core.port;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;

/** 접수 트랜잭션의 영속 정원 결속. 네트워크 대기는 이 경계 밖에서 수행합니다. */
public interface RuntimeReservationPort {
    record Reservation(String revision, String kind, long epoch,boolean revisionReadinessRequired) {
        public Reservation(String revision,String kind,long epoch){this(revision,kind,epoch,false);}
    }
    final class Unavailable extends RuntimeException {
        private final boolean full;
        public Unavailable(boolean full) { super("실행 정원을 예약할 수 없습니다"); this.full=full; }
        public boolean full() { return full; }
    }
    Reservation reserve(VerifiedSystemScope scope, String jobId);
}
