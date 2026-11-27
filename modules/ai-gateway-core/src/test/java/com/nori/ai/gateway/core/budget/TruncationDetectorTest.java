package com.nori.ai.gateway.core.budget;

import com.nori.ai.gateway.core.budget.TruncationDetector.Result;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class TruncationDetectorTest {
    private final TruncationDetector detector = new TruncationDetector();

    @Test void usageMustEqualTheGatewayCount() {
        // P03 G-USAGE U1 계수 1,056 기준
        assertThat(detector.check(1_056, 1_056)).isEqualTo(Result.OK);
        assertThat(detector.check(1_056, 1_055)).isEqualTo(Result.TRUNCATED);
        assertThat(detector.check(1_056, 0)).isEqualTo(Result.TRUNCATED);
        assertThat(detector.check(1_056, 1_057)).isEqualTo(Result.TRUNCATED);
    }

    @Test void rejectsImpossibleCounts() {
        assertThatThrownBy(() -> detector.check(0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> detector.check(10, -1)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void selectedUsageContractPreservesItsExactOffsetWithoutIntegerWrap() {
        var usage=new com.nori.ai.gateway.core.llm.ModelProfile.UsageContract(2,new com.nori.ai.gateway.core.llm.ModelProfile.Asset("fixture.json","a".repeat(64)));
        var selected=TruncationDetector.fromUsage(usage);
        assertThat(selected.check(100,102)).isEqualTo(Result.OK);
        assertThat(selected.check(100,100)).isEqualTo(Result.TRUNCATED);
        assertThat(selected.check(Integer.MAX_VALUE,1)).isEqualTo(Result.TRUNCATED);
    }
}
