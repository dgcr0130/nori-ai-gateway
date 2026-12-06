package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** 작성기에 전송하는 관측시각은 KST 표기 전체로 싣습니다. */
class ObservedFactTimeTest {
    private static final String FIRST="2026-11-06 09:12:34 (KST)";
    private static final String SECOND="2026-11-07 15:46:58 (KST)";

    @Test void observedTimesAreSentInKstNotation() {
        var units=List.of(unit("2026-11-06T00:12:34Z"),unit("2026-11-07T06:46:58Z"));
        assertThat(GroundedFacts.data("상태",units,java.util.Optional.empty())).contains(FIRST).contains(SECOND);
    }

    private static EvidenceUnit unit(String observedAt) {
        return new EvidenceUnit("SYSTEM",null,SchemaContracts.JSON.createObjectNode().put("toolId","tc.eqp.getConnectionState").put("ref","CLN_001"),
            "","CLN_001 OFFLINE",List.of("READ"),"SUCCESS",observedAt,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of())
            .withValues(SchemaContracts.JSON.createObjectNode().put("port",6100));
    }
}
