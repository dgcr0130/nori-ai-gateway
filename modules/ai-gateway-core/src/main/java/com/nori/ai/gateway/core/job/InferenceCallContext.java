package com.nori.ai.gateway.core.job;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.util.Objects;
import java.util.UUID;

/** 호출의 신원은 명시적 값으로 전달하며 스레드나 현재 활성 설정에서 복원하지 않습니다. */
public record InferenceCallContext(String system, OwnerKind ownerKind, String ownerKey,
        JobExecution execution, CancellationToken cancellation, Purpose purpose) {
    public enum OwnerKind { JOB, REVIEW, INDEX, READINESS }
    public enum Purpose { CLASSIFY, COMPOSER, QUERY_EMBEDDING, INDEX_EMBEDDING, REVIEW_EMBEDDING, READINESS, PREPARE }
    public InferenceCallContext {
        Objects.requireNonNull(system); Objects.requireNonNull(ownerKind); Objects.requireNonNull(ownerKey);
        Objects.requireNonNull(cancellation); Objects.requireNonNull(purpose);
        if (system.isBlank() || ownerKey.isBlank() || (ownerKind == OwnerKind.JOB) != (execution != null)
                || execution != null && !execution.jobId().equals(ownerKey)) throw new IllegalArgumentException("추론 호출 소유가 잘못되었습니다");
    }
    public static InferenceCallContext job(VerifiedSystemScope scope, CancellationToken cancellation, Purpose purpose) {
        if (scope.execution() == null) return operation(scope.boundSystem().name(), OwnerKind.READINESS, cancellation, purpose);
        return new InferenceCallContext(scope.boundSystem().name(), OwnerKind.JOB, scope.execution().jobId(), scope.execution(), cancellation, purpose);
    }
    public static InferenceCallContext operation(String system, OwnerKind kind, CancellationToken cancellation, Purpose purpose) {
        if (kind == OwnerKind.JOB) throw new IllegalArgumentException("작업 실행 결속이 필요합니다");
        return new InferenceCallContext(system, kind, UUID.randomUUID().toString(), null, cancellation, purpose);
    }
}
