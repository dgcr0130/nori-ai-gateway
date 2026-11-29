package com.nori.ai.gateway.core.job;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.time.Instant;
import java.util.Map;

public record JobContext(String jobId, String conversationId, VerifiedSystemScope scope, String delegation,
        CancellationToken cancellation, InferenceMode inferenceMode,
        Map<String,Object> classification, JobRequestInput requestInput) {
    public JobContext { classification = Map.copyOf(classification); java.util.Objects.requireNonNull(requestInput);
        if(scope.execution()!=null&&(!jobId.equals(scope.execution().jobId())||requestInput.jobSeq()!=scope.execution().jobSeq()))throw new IllegalArgumentException("작업 실행 입력 순번이 다릅니다");
    }
    public JobExecution execution(){return scope.execution();}
    @Override public String toString() { return "JobContext[jobId=" + jobId + "]"; }
}
