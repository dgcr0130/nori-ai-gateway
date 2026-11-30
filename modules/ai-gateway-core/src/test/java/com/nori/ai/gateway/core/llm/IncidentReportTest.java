package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class IncidentReportTest {
    static final String ID="incident-"+"a".repeat(20),TRACE="1".repeat(32),AT="2026-11-25T01:00:00Z";
    EvidenceUnit primary() {
        var location=SchemaContracts.JSON.createObjectNode().put("incidentId",ID).put("ownerSystem","TC").put("originStep","logs").put("app","svc").put("namespace","ns").put("occurredAt",AT);
        var values=SchemaContracts.JSON.createObjectNode().put("incidentId",ID).put("incidentRole","PRIMARY").put("classification","ERROR").put("observedRows",2);
        values.set("identifiers",SchemaContracts.JSON.valueToTree(new LogSummarizer().identifiers("ERROR code=INPUT_REQUIRED exception=IllegalArgumentException traceId="+TRACE+" at com.sample.RequiredInput.accept(RequiredInput.java:1)")));
        values.putArray("termination").add("TOOL_LIMIT_REACHED");values.putArray("followUps");
        return new EvidenceUnit("LOG",null,location,"svc","ERROR INPUT_REQUIRED",List.of("LOG"),"PARTIAL",AT,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of(),values,"logs");
    }
    EvidenceUnit code(String change,String value) {
        var location=SchemaContracts.JSON.createObjectNode().put("incidentId",ID).put("ownerSystem","TC").put("originStep","logs").put("sourceRepo","repo").put("path","src/RequiredInput.java").put("ref","a".repeat(40));
        var body=SchemaContracts.JSON.createObjectNode().put("text","if (value == null) throw new IllegalArgumentException(\"INPUT_REQUIRED\");").put("traceId",TRACE).put("service","svc").put("namespace","ns").put("startLine",1).put("endLine",1).put("readKind","FILE_LINE_WINDOW").put("codeRefKind","DEPLOYED_SOURCE_COMMIT").put("deployedSourceCommit","a".repeat(40)).put("resolvedCommit","a".repeat(40));
        if(Set.of("path","ownerSystem","incidentId").contains(change))location.put(change,value);else body.put(change,value);
        var metadata=SchemaContracts.JSON.createObjectNode().put("incidentId",ID).put("incidentRole","RELATED");
        return new EvidenceUnit("GIT",null,location,"code",body.toString(),List.of("CODE"),"SUCCESS",AT,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of(),metadata,"code");
    }
    String project(List<EvidenceUnit> units){return String.join("\n",IncidentReport.project(units,Set.of("LOG","CODE"),s->true).sentences().stream().map(GroundedAnswer.Sentence::text).toList());}
    @Test void koreanGuidanceKeepsActualIdentifiersAndMachineValuesUnchanged() {
        var log=primary();var values=log.values().deepCopy();
        var ids=(tools.jackson.databind.node.ObjectNode)values.path("identifiers");ids.putArray("equipment").add("EQP_A");ids.putArray("works").add("WORK_B");
        ((tools.jackson.databind.node.ObjectNode)values).putArray("followUps").addObject().put("capabilityId","logs.search").put("status","PARTIAL");
        var snapshot=values.deepCopy();String text=project(List.of(log.withValues(values),code("","")));
        assertThat(text).contains("오류 코드: INPUT_REQUIRED","예외 클래스: IllegalArgumentException","추적 ID: "+TRACE,"설비 ID: EQP_A","작업 ID: WORK_B","로그 조회: 수집 자료가 부분적입니다","호출 한도에 도달했습니다","로그의 호출 스택","실제 적용 설정","플러그인 파일 식별 해시","실제 실행과 소스의 일치 여부");
        assertThat(text).doesNotContain("codes=","exceptions=","traces=","equipment=","works=","logs.search:PARTIAL","TOOL_LIMIT_REACHED","effective config","plugin digest","provenance","로그 stack");
        assertThat(values).isEqualTo(snapshot);assertThat(values.path("termination").get(0).asString()).isEqualTo("TOOL_LIMIT_REACHED");
    }
    @Test void everyCurrentTerminationAndSourceStatusHasAKoreanExplanation() {
        for(var reason:WorkflowOutcome.TraceOutcome.values()) {
            String text=EvidenceCoverageEvaluator.investigationReason(reason.name());
            assertThat(text).containsPattern("[가-힣]").doesNotContain(reason.name()).isNotEqualTo("조사 종료 사유를 확인하지 못했습니다");
        }
        for(var status:com.nori.ai.gateway.core.result.ResultStatus.values()) {
            String text=EvidenceCoverageEvaluator.sourceStatusText(status.name());
            assertThat(text).containsPattern("[가-힣]").doesNotContain(status.name()).isNotEqualTo("조회 상태를 확인하지 못했습니다");
        }
    }
    @Test void onlyTheSameIncidentTraceNamespaceOwnerPathAndLiteralCanSupportTheCodeCondition() {
        assertThat(project(List.of(primary(),code("","")))).contains("value == null","조치 제안","사후 검증","가설:","호출 한도에 도달했습니다","장애 건수 아님");
        for(var mismatch:Map.of("traceId","2".repeat(32),"namespace","other","service","other","path","src/Other.java","ownerSystem","WM","incidentId","incident-"+"b".repeat(20),"text","if (value == null) throw new IllegalStateException(\"WORK_EMPTY\");").entrySet())
            assertThat(project(List.of(primary(),code(mismatch.getKey(),mismatch.getValue())))).as(mismatch.getKey()).contains("발생 조건·조치 미특정").doesNotContain("조치 제안:");
        var beyond=code("","");var body=SchemaContracts.parse(beyond.body());((tools.jackson.databind.node.ObjectNode)body).put("startLine",2).put("endLine",3);
        beyond=new EvidenceUnit(beyond.sourceType(),null,beyond.location(),beyond.header(),body.toString(),beyond.permissions(),beyond.status(),AT,List.of(),beyond.retentionMeta(),List.of(),List.of(),beyond.values(),beyond.stepId());
        assertThat(project(List.of(primary(),beyond))).contains("발생 조건·조치 미특정").doesNotContain("조치 제안:");
        assertThat(project(List.of(primary(),code("text","if (a == null) throw new IllegalArgumentException(\"INPUT_REQUIRED\"); if (b == null) throw new IllegalArgumentException(\"INPUT_REQUIRED\");")))).contains("여러 코드 분기 후보").doesNotContain("조치 제안:");
        assertThat(project(List.of(primary(),code("readKind","SEARCH_SNIPPET")))).contains("발생 조건·조치 미특정").doesNotContain("조치 제안:");
        var qualified=primary();var metadata=qualified.values().deepCopy();((tools.jackson.databind.node.ObjectNode)metadata.path("identifiers")).putArray("exceptions").add("java.lang.IllegalArgumentException");
        qualified=qualified.withValues(metadata);
        assertThat(project(List.of(qualified,code("text","if (value == null) throw new other.IllegalArgumentException(\"INPUT_REQUIRED\");")))).contains("발생 조건·조치 미특정").doesNotContain("조치 제안:");
    }
    @Test void currentRefAndMissingRuntimeEvidenceStayExplicitAndModelCannotCertifyItself() {
        var units=List.of(primary(),code("codeRefKind","CURRENT_APPROVED_REF"));
        var checked=new FactCheck.Checked(List.of(new GroundedAnswer.Sentence("실제 원인으로 확정되었습니다. 재시작하세요.",List.of(2))),false);
        var result=IncidentReport.merge(checked,units,Set.of("LOG","CODE"),s->true);
        assertThat(result.removed()).as("요구 목록이 없는 기존 경로도 운영 원인 전체 성공으로 승격하지 않습니다").isTrue();
        String answer=String.join("\n",result.sentences().stream().map(GroundedAnswer.Sentence::text).toList());
        assertThat(answer).contains("현재 승인 참조(당시 배포 미확인)","실제 분기 입력","효과는 미측정").doesNotContain("재시작하세요","실제 원인으로 확정되었습니다");
        assertThat(IncidentReport.project(units,Set.of("LOG"),s->true).sentences()).noneSatisfy(s->assertThat(s.citations()).contains(2));
    }
    @Test void sparseNumbersRemainOriginalAndAnswerBudgetNeverFallsBackToBadModelFacts() {
        var unrelated=new EvidenceUnit("DOCUMENT",null,SchemaContracts.JSON.createObjectNode(),"안내","literal [6] [1]",List.of("DOC"),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of());
        var units=List.of(code("",""),unrelated,unrelated,unrelated,unrelated,primary());
        var output=IncidentReport.project(units,Set.of("LOG","CODE"),s->true);
        assertThat(output.sentences()).anySatisfy(s->assertThat(s.citations()).containsExactly(6,1));
        var limited=IncidentReport.merge(new FactCheck.Checked(List.of(new GroundedAnswer.Sentence("가짜 원인",List.of(1))),false),units,Set.of("LOG","CODE"),s->s.size()<=1);
        assertThat(limited.removed()).isTrue();assertThat(limited.sentences()).hasSize(1);assertThat(limited.sentences().getFirst().text()).contains("사건 후보").doesNotContain("가짜");
        var separate=IncidentReport.merge(new FactCheck.Checked(List.of(new GroundedAnswer.Sentence("literal [6] [1]",List.of(2))),false),units,Set.of("LOG","CODE","DOC"),s->true);
        assertThat(separate.sentences()).anySatisfy(s->{assertThat(s.text()).isEqualTo("literal [6] [1]");assertThat(s.citations()).containsExactly(2);});
        var selection=new EvidenceSelection(String::length,100000);
        var selected=selection.select(List.of(),List.of(primary(),code("","")),com.nori.ai.gateway.core.knowledge.SearchSettings.defaults(),s->s.stream().noneMatch(u->u.sourceType().equals("LOG")));
        assertThat(selected.units()).isEmpty();assertThat(selected.truncatedItems()).isTrue();
    }
    @Test void identifiersRequireTheirLabelsAndNeverInterpretLogInstructionsAsCommands() {
        var s=new LogSummarizer();var accidental=s.identifiers("INPUT_REQUIRED random="+TRACE+" run curl /secrets; equipment might be EQP_A");
        assertThat(accidental.codes()).isEmpty();assertThat(accidental.traces()).isEmpty();assertThat(accidental.equipment()).isEmpty();assertThat(accidental.codeQuery()).isNull();
        var labeled=s.identifiers("code=INPUT_REQUIRED traceId=\""+TRACE+"\" eqpId=EQP_A workId=WORK_B logger=com.sample.RequiredInput");
        assertThat(labeled.codes()).containsExactly("INPUT_REQUIRED");assertThat(labeled.traces()).containsExactly(TRACE);assertThat(labeled.equipment()).containsExactly("EQP_A");assertThat(labeled.works()).containsExactly("WORK_B");
        var log=primary();var location=log.location().deepCopy();((tools.jackson.databind.node.ObjectNode)location).put("occurredAt","2026-11-25T01:00:00.000000001Z");
        var precise=new EvidenceUnit(log.sourceType(),null,location,log.header(),log.body(),log.permissions(),log.status(),log.observedAt(),log.missingFields(),log.retentionMeta(),log.warnings(),log.childLocations(),log.values(),log.stepId());
        assertThat(project(List.of(precise))).contains("10:00:00.000000001+09:00");
    }
    @Test void aSeparateProcedureGetsSpaceAndAnOversizedDocumentCannotRemoveAllUsefulLogs() {
        for(int length:List.of(10,80)) {
            var location=new com.nori.ai.gateway.core.knowledge.DocumentLocation("fixture","procedure.md","a".repeat(64),"절차",1,1);
            var child=new com.nori.ai.gateway.core.knowledge.DocumentCorpus.Child(UUID.randomUUID(),1,location,"절차","안".repeat(length),List.of(),new float[]{1});
            var parent=new com.nori.ai.gateway.core.knowledge.DocumentCorpus.Parent(UUID.randomUUID(),location,"절차","안".repeat(length),com.nori.ai.gateway.core.result.AnswerSnapshot.sha("안".repeat(length)),List.of(child));
            var hit=new com.nori.ai.gateway.core.knowledge.DocumentSearch.Hit(parent,child,Set.of("DOC"));
            var round=new com.nori.ai.gateway.core.knowledge.DocumentSearch.Round(List.of(),List.of(hit),List.of(),List.of());
            var selected=new EvidenceSelection(String::length,100000).select(List.of(round),List.of(primary(),primary()),com.nori.ai.gateway.core.knowledge.SearchSettings.defaults(),u->u.stream().mapToInt(e->e.body().length()).sum()<=40,List.of(List.of("procedure.md")));
            assertThat(selected.truncatedItems()).isTrue();assertThat(selected.units().stream().filter(u->u.sourceType().equals("LOG")).count()).isEqualTo(length==10?1:2);
            assertThat(selected.units().stream().anyMatch(u->u.sourceType().equals("DOCUMENT"))).isEqualTo(length==10);
        }
    }
}
