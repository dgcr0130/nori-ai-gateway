package com.nori.ai.gateway.core;

import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.workflow.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 추가 의미 진단이 원천 집계와 이미 검증한 공개 답변을 다시 작성하지 못하게 합니다. */
class CoverageOutcomeSeparationTest {
    private final EvidenceCoverageEvaluator evaluator=new EvidenceCoverageEvaluator();
    private final EvidenceCoverage coverage=new EvidenceCoverage(EvidenceNeed.S,EvidenceCoverage.Status.COLLECTED,false,List.of(),List.of("연결 상태"),List.of(),
        new EvidenceCoverage.Requirement("r1","연결 상태","connection","ETC_001",List.of("call-1"),false,List.of(),null,null,List.of("SEMANTIC_UNVERIFIED")));

    @Test void unverifiedMeaningPreservesNormalPartialAndZeroAnswerBytesAndProcessingStatus() {
        for(String kind:List.of("ANSWER","PARTIAL","NO_EVIDENCE")) {
            var answer=new GroundedAnswer(kind,kind.equals("NO_EVIDENCE")?"근거 없음":"검증 후 남은 연결 상태 문장",List.of(),List.of());
            var status=kind.equals("NO_EVIDENCE")?ResultStatus.EMPTY:ResultStatus.SUCCESS;
            var spec=TerminalSpec.outcome(JobStatus.SUCCEEDED,status,null,Map.of("answer",answer,"status",status.name()));
            var result=evaluator.complete(spec,List.of(coverage),List.of());
            assertThat(result.jobStatus()).isEqualTo(spec.jobStatus());assertThat(result.resultStatus()).isEqualTo(status);
            assertThat(result.eventType()).isEqualTo(spec.eventType());assertThat(result.errorCode()).isNull();
            assertThat(result.resultPayload().get("answer")).isEqualTo(answer);
            assertThat(result.resultPayload().get("status")).isEqualTo(status.name());
            @SuppressWarnings("unchecked") var diagnostic=(List<EvidenceCoverage>)result.resultPayload().get("coverage");
            // 서버가 계산하지 않은 완료 상태와 답변 문장 번호를 채우지 않습니다.
            assertThat(diagnostic.getFirst().requirement().completion()).isNull();assertThat(diagnostic.getFirst().requirement().sentenceIndexes()).isNull();
            assertThat(diagnostic.getFirst().requirement().reasons()).contains("SEMANTIC_UNVERIFIED");
        }
    }

    @Test void partialFailureCancellationAndTimeoutAreNeverPromotedOrRewritten() {
        for(var status:List.of(ResultStatus.PARTIAL,ResultStatus.DENIED,ResultStatus.SOURCE_UNAVAILABLE,ResultStatus.FAILED,ResultStatus.TIMEOUT,ResultStatus.STALE,ResultStatus.CONFLICT)) {
            var state=status==ResultStatus.PARTIAL?JobStatus.PARTIAL:Set.of(ResultStatus.STALE,ResultStatus.CONFLICT).contains(status)?JobStatus.SUCCEEDED:status==ResultStatus.TIMEOUT?JobStatus.TIMED_OUT:JobStatus.FAILED;
            var spec=status==ResultStatus.TIMEOUT?TerminalSpec.forCause(TerminalSpec.Cause.JOB_TIMEOUT):TerminalSpec.outcome(state,status,status==ResultStatus.FAILED?ErrorCode.CONTRACT_INVALID:null,Map.of("status",status.name()));
            var result=evaluator.complete(spec,List.of(coverage),List.of());
            assertThat(result.jobStatus()).isEqualTo(state);assertThat(result.resultStatus()).isEqualTo(status);
            assertThat(result.errorCode()).isEqualTo(spec.errorCode());assertThat(result.eventType()).isEqualTo(spec.eventType());
            assertThat(result.resultPayload()).doesNotContainKey("answer");
        }
        var cancelled=TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED);
        assertThat(evaluator.complete(cancelled,List.of(coverage),List.of())).isSameAs(cancelled);
    }
}
