package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** 작성기에 전송한 관측시각 전체만 허용하고 그 숫자를 다른 사실로 빌리지 못하게 합니다. */
class ObservedFactTimeTest {
    private final FactCheck check=new FactCheck(text->List.of());
    private static final String FIRST="2026-11-06 09:12:34 (KST)";
    private static final String SECOND="2026-11-07 15:46:58 (KST)";

    @Test void sameCitedMetadataLiteralIsAcceptedAlongsideExistingBodyAndValuesFacts() {
        var units=List.of(unit("2026-11-06T00:12:34Z"));
        String text="CLN_001 연결 상태는 "+FIRST+" 기준 OFFLINE이며 포트는 6100입니다.";
        assertThat(check.check(output(text,"e1"),units,List.of("CLN_001")).sentences()).hasSize(1);
        assertThat(GroundedFacts.data("상태",units,java.util.Optional.empty())).contains(FIRST);
    }

    @Test void wrongUncitedAndCrossCombinedTimesAreRejectedWithoutLendingNumbers() {
        var units=List.of(unit("2026-11-06T00:12:34Z"),unit("2026-11-07T06:46:58Z"));
        for(String text:List.of(
                "CLN_001 상태는 2026-11-06 10:12:34 (KST) 기준 OFFLINE입니다.",
                "CLN_001 상태는 "+SECOND+" 기준 OFFLINE입니다.",
                "CLN_001 상태는 2026-11-06 15:46:58 (KST) 기준 OFFLINE입니다.",
                "CLN_001 상태는 2026-11-07 09:12:34 (KST) 기준 OFFLINE입니다.",
                "수량 09", "수량 12건", "식별자 T34", "식별자 prefix2026-11-06 09:12:34 (KST)",
                "CLN_001 상태는 "+FIRST+" 기준 OFFLINE이며 수량은 34입니다.")) {
            String[] ids=text.contains("2026-11-06 15")||text.contains("2026-11-07 09")?new String[]{"e1","e2"}:new String[]{"e1"};
            assertThat(check.check(output(text,ids),units,List.of()).sentences()).as(text).isEmpty();
        }
        assertThat(check.check(output("CLN_001 상태는 "+SECOND+" 기준 OFFLINE입니다.","e2"),units,List.of()).sentences()).hasSize(1);
    }

    private static EvidenceUnit unit(String observedAt) {
        return new EvidenceUnit("SYSTEM",null,SchemaContracts.JSON.createObjectNode().put("toolId","tc.eqp.getConnectionState").put("ref","CLN_001"),
            "","CLN_001 OFFLINE",List.of("READ"),"SUCCESS",observedAt,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of())
            .withValues(SchemaContracts.JSON.createObjectNode().put("port",6100));
    }
    private static String output(String text,String... ids) {
        return SchemaContracts.JSON.writeValueAsString(java.util.Map.of("sentences",List.of(java.util.Map.of("text",text,"factIds",List.of(ids)))));
    }
}
