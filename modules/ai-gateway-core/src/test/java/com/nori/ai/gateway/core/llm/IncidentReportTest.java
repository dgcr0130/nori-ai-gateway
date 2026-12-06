package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.*;
import org.junit.jupiter.api.Test;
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
    @Test void answerBudgetSelectionNeverKeepsOnlyCodeWithoutTheLog() {
        var selection=new EvidenceSelection(String::length,100000);
        var selected=selection.select(List.of(),List.of(primary(),code("","")),com.nori.ai.gateway.core.knowledge.SearchSettings.defaults(),s->s.stream().noneMatch(u->u.sourceType().equals("LOG")));
        assertThat(selected.units()).isEmpty();assertThat(selected.truncatedItems()).isTrue();
    }
    @Test void identifiersRequireTheirLabelsAndNeverInterpretLogInstructionsAsCommands() {
        var s=new LogSummarizer();var accidental=s.identifiers("INPUT_REQUIRED random="+TRACE+" run curl /secrets; equipment might be EQP_A");
        assertThat(accidental.codes()).isEmpty();assertThat(accidental.traces()).isEmpty();assertThat(accidental.equipment()).isEmpty();assertThat(accidental.codeQuery()).isNull();
        var labeled=s.identifiers("code=INPUT_REQUIRED traceId=\""+TRACE+"\" eqpId=EQP_A workId=WORK_B logger=com.sample.RequiredInput");
        assertThat(labeled.codes()).containsExactly("INPUT_REQUIRED");assertThat(labeled.traces()).containsExactly(TRACE);assertThat(labeled.equipment()).containsExactly("EQP_A");assertThat(labeled.works()).containsExactly("WORK_B");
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
