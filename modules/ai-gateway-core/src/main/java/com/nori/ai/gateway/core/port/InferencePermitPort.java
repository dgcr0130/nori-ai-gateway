package com.nori.ai.gateway.core.port;

import com.nori.ai.gateway.core.job.InferenceCallContext;
import java.time.Duration;
import java.util.*;

/** DB 트랜잭션은 예약·상태 변경만 소유하며 호출 대기나 네트워크를 감싸지 않습니다. */
public interface InferencePermitPort {
    record Endpoint(String id, String group, String physicalResource, String address, long capacity, long groupCapacity) {
        public Endpoint {
            for (String value : List.of(id, group, physicalResource, address)) if (value.isBlank()) throw new IllegalArgumentException("추론 자원 참조가 비었습니다");
            if (capacity < 1 || groupCapacity < 1) throw new IllegalArgumentException("추론 정원이 잘못되었습니다");
        }
    }
    record Request(UUID id, String instance, String revision, String modelRevision, InferenceCallContext context,
            List<Endpoint> endpoints, Duration remaining,String routingKey) {
        public Request(UUID id,String instance,String revision,String modelRevision,InferenceCallContext context,List<Endpoint> endpoints,Duration remaining){this(id,instance,revision,modelRevision,context,endpoints,remaining,modelRevision+":"+(Set.of(InferenceCallContext.Purpose.QUERY_EMBEDDING,InferenceCallContext.Purpose.INDEX_EMBEDDING,InferenceCallContext.Purpose.REVIEW_EMBEDDING).contains(context.purpose())?"EMBEDDING":"GENERATION"));}
        public Request { endpoints = List.copyOf(endpoints); if (endpoints.isEmpty() || remaining.isZero() || remaining.isNegative()) throw new IllegalArgumentException("추론 예약 입력이 잘못되었습니다"); }
    }
    record Permit(UUID id, String instance, long attempt, String revision, Endpoint endpoint) {}
    /** 준비된 불변 문서와 정확히 일치할 때만 부트 클라이언트의 revision을 결속합니다. */
    String bindRevision(String preferred, String inferenceDocument);
    void enqueue(Request request);
    Optional<Permit> tryAcquire(Request request);
    /** 프로세스의 여러 대기자를 합쳐 한 번 조회합니다. 반환 ID의 예약은 별도 짧은 TX가 재확인합니다. */
    default Optional<UUID> nextWaiting(Collection<UUID> local) { return local.stream().findFirst(); }
    boolean arm(Permit permit);
    /** 두 독립 근거의 AND를 저장소에서도 확인하며 다른 소유/중복 반환을 거절합니다. */
    boolean finish(Permit permit, boolean senderClosed, boolean remoteEnded, boolean provenUnsent);
    void abandon(UUID request, String instance);
    /** 호출자에게 handle을 넘기지 못한 예약도 미송신 gate 소유자가 함께 종결합니다. */
    default void abandon(Request request) { abandon(request.id(),request.instance()); }
}
