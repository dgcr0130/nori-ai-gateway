package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 작성기에 전송하는 관측시각은 KST 표기 전체로 싣습니다. */
class ObservedFactTimeTest {
    private static final String FIRST="2026-11-06 09:12:34 (KST)";
    private static final String SECOND="2026-11-07 15:46:58 (KST)";

    @Test void observedTimesAreSentInKstNotation() {
        var units=List.of(unit("2026-11-06T00:12:34Z"),unit("2026-11-07T06:46:58Z"));
        assertThat(GroundedFacts.data("상태",units,java.util.Optional.empty())).contains(FIRST).contains(SECOND);
    }

    @Test void logFactIncludesAppAndEventTimeAlongsideObservedTime() {
        var location=SchemaContracts.JSON.createObjectNode().put("app","tc-gateway").put("namespace","tc")
            .put("occurredAt","2026-12-07T06:00:00.500Z");
        var log=sourceUnit("LOG",location,"ERROR 2026-12-07T06:00:00.500Z\n로그 원문");
        var fact=SchemaContracts.JSON.readTree(GroundedFacts.data("상태",List.of(log),Optional.empty())).path("facts").get(0);
        assertThat(fact.path("app").asString()).isEqualTo("tc-gateway");
        assertThat(fact.path("occurredAt").asString()).isEqualTo("2026-12-07 15:00:00 (KST)");
        assertThat(fact.path("observedAt").asString()).isEqualTo("2026-12-07 15:00:02 (KST)");
        assertThat(fact.path("text").asString()).isEqualTo("ERROR 2026-12-07 15:00:00 (KST)\n로그 원문");
    }

    @Test void logFactRequiresNonEmptyStringAppAndEventTime() {
        var valid=SchemaContracts.JSON.createObjectNode().put("app","tc-gateway").put("occurredAt","2026-12-07T06:00:00Z");
        for(String field:List.of("app","occurredAt")) {
            var missing=valid.deepCopy();
            missing.remove(field);
            for(var location:List.of(missing,valid.deepCopy().put(field,""),valid.deepCopy().put(field,1))) {
                var log=sourceUnit("LOG",location,"로그 원문");
                assertThatIllegalStateException().isThrownBy(()->GroundedFacts.data("상태",List.of(log),Optional.empty()))
                    .withMessageContaining(field);
            }
        }
    }

    @Test void traceFactTruncatesFractionalSecondsAndKeepsOriginalNanosInText() {
        String start="1796623200500000000", end="1796623201999999999";
        var location=SchemaContracts.JSON.createObjectNode().put("service","tc-business").put("traceId","trace-1")
            .put("startTimeUnixNano",start).put("endTimeUnixNano",end);
        String body=SchemaContracts.JSON.createObjectNode().put("name","작업 조회")
            .put("startTimeUnixNano",start).put("endTimeUnixNano",end).toString();
        var trace=sourceUnit("TRACE",location,body);
        var fact=SchemaContracts.JSON.readTree(GroundedFacts.data("상태",List.of(trace),Optional.empty())).path("facts").get(0);
        assertThat(fact.path("startedAt").asString()).isEqualTo("2026-12-07 15:00:00 (KST)");
        assertThat(fact.path("endedAt").asString()).isEqualTo("2026-12-07 15:00:01 (KST)");
        assertThat(fact.path("text").asString()).isEqualTo(body);
    }

    @Test void traceFactRequiresBothTimesAsDigitStrings() {
        var valid=SchemaContracts.JSON.createObjectNode().put("startTimeUnixNano","10").put("endTimeUnixNano","11");
        for(String field:List.of("startTimeUnixNano","endTimeUnixNano")) {
            var missing=valid.deepCopy();
            missing.remove(field);
            for(var location:List.of(missing,valid.deepCopy().put(field,"1.5"),valid.deepCopy().put(field,1))) {
                var trace=sourceUnit("TRACE",location,"{}");
                assertThatIllegalStateException().isThrownBy(()->GroundedFacts.data("상태",List.of(trace),Optional.empty()))
                    .withMessageContaining(field);
            }
        }
    }

    @Test void traceFactChecksLongRangeAfterDividingNanosIntoSeconds() {
        String nanos="9223372036854775808";
        var location=SchemaContracts.JSON.createObjectNode().put("startTimeUnixNano",nanos).put("endTimeUnixNano",nanos);
        var trace=sourceUnit("TRACE",location,"{}");
        var fact=SchemaContracts.JSON.readTree(GroundedFacts.data("상태",List.of(trace),Optional.empty())).path("facts").get(0);
        assertThat(fact.path("startedAt").asString()).isEqualTo("2262-04-12 08:47:16 (KST)");

        var overflow=sourceUnit("TRACE",location.deepCopy().put("startTimeUnixNano",nanos+"000000000"),"{}");
        assertThatThrownBy(()->GroundedFacts.data("상태",List.of(overflow),Optional.empty())).isInstanceOf(ArithmeticException.class);
    }

    private static EvidenceUnit sourceUnit(String type,JsonNode location,String body) {
        return new EvidenceUnit(type,null,location,"",body,List.of("READ"),"SUCCESS","2026-12-07T06:00:02Z",
            List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
    }

    private static EvidenceUnit unit(String observedAt) {
        return new EvidenceUnit("SYSTEM",null,SchemaContracts.JSON.createObjectNode().put("toolId","tc.eqp.getConnectionState").put("ref","CLN_001"),
            "","CLN_001 OFFLINE",List.of("READ"),"SUCCESS",observedAt,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of())
            .withValues(SchemaContracts.JSON.createObjectNode().put("port",6100));
    }
}
