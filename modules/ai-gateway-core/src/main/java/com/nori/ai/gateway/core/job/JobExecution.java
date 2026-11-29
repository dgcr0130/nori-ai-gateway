package com.nori.ai.gateway.core.job;

/** 저장소의 현재 담당 시도와 설정을 결속한 값이며 로그 문맥을 신원으로 사용하지 않습니다. */
public record JobExecution(String jobId, String instanceId, long attempt, String configRevision, long jobSeq) {
    public JobExecution {
        if (jobId == null || jobId.isBlank() || instanceId == null || instanceId.isBlank()
                || attempt < 1 || configRevision == null || configRevision.isBlank() || jobSeq < 1)
            throw new IllegalArgumentException("작업 실행 결속이 잘못되었습니다");
    }
}
