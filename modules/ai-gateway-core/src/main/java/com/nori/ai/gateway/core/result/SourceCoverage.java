package com.nori.ai.gateway.core.result;

import com.nori.ai.gateway.core.retention.TimeWindow;
import java.util.List;

/** 스캔 시도와 무손실 수집을 구분하며 서비스별 미확인 범위를 유지합니다. */
public record SourceCoverage(String source, String namespace, TimeWindow requestedRange,
        List<TimeWindow> scannedRanges, List<TimeWindow> missingRanges,
        List<TimeWindow> unverifiedRanges, List<String> limitations, List<RangeIssue> issues) {
    public record RangeIssue(String reason,TimeWindow range) {}
    public SourceCoverage {
        scannedRanges=List.copyOf(scannedRanges);missingRanges=List.copyOf(missingRanges);
        unverifiedRanges=List.copyOf(unverifiedRanges);limitations=List.copyOf(limitations);issues=List.copyOf(issues);
    }
}
