package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.workflow.EvidenceUnit;

/** 서버가 결속한 사건 근거인지 판정합니다. 근거 선택에만 쓰며 답변 문장은 만들지 않습니다. */
public final class IncidentReport {
    private IncidentReport() {}
    public static boolean bound(EvidenceUnit unit) {
        return unit.values()!=null&&unit.values().path("incidentId").asString("").matches("incident-[0-9a-f]{20}")
            &&unit.values().path("incidentId").equals(unit.location().path("incidentId"))
            &&unit.location().path("ownerSystem").asString("").matches("[A-Z][A-Z0-9_]*")&&!unit.location().path("originStep").asString("").isBlank()&&unit.stepId()!=null;
    }
}
