package com.nori.ai.gateway.core;

import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import com.nori.ai.gateway.core.workflow.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class IncidentInvestigationTest {
    static final String AT="2026-11-25T01:00:00Z";
    Map<String,Object> row(String ns,String time,String text){return Map.of("app","svc","namespace",ns,"occurredAt",time,"text",text);}
    WorkflowOutcome.Stage stage(String id,List<Map<String,Object>> rows) {
        var args=SchemaContracts.JSON.createObjectNode().put("from",AT).put("to","2026-11-26T01:00:00Z");
        var result=new ToolResultEnvelope(null,"logs.search",null,null,OwnerSystem.TC,ResultStatus.SUCCESS,null,List.of(),Instant.parse(AT),null,List.of(),List.of(),null,null,null,null,List.of(new ResultBlock("table",null,SchemaContracts.JSON.valueToTree(Map.of("items",rows)))),List.of(),List.of(),List.of(),List.of());
        return new WorkflowOutcome.Stage(id,result,true,rows.size(),new PlanStep(id,"logs.search",List.of(),List.of(),args),null);
    }
    @Test void normalLabeledCodesAreNotErrorsAndReplayedRowsCannotIncreaseAnIncidentCount() {
        var error=row("ns",AT,"ERROR code=INPUT_REQUIRED");var unknown=row("ns",AT,"INPUT_REQUIRED is an unlabeled token");
        var initial=stage("initial",List.of(row("ns",AT,"INFO code=OK"),error,error,unknown,row("other",AT,"ERROR code=INPUT_REQUIRED")));
        var replay=stage("follow",List.of(error,row("ns","2026-11-25T01:00:01Z","ERROR code=INPUT_REQUIRED")));
        var events=IncidentInvestigation.observations(List.of(initial,replay),new LogSummarizer());
        assertThat(events).hasSize(4);assertThat(events).noneSatisfy(e->assertThat(e.text()).contains("INFO"));
        assertThat(events).anySatisfy(e->{assertThat(e.text()).isEqualTo(error.get("text"));assertThat(e.namespace()).isEqualTo("ns");assertThat(e.occurredAt()).isEqualTo(AT);assertThat(e.observedRows()).isEqualTo(2);assertThat(e.sourceStep()).isEqualTo("initial");});
        assertThat(events).anySatisfy(e->{assertThat(e.text()).isEqualTo(unknown.get("text"));assertThat(e.classification()).isEqualTo("UNCLASSIFIED");assertThat(e.identifiers().codes()).isEmpty();});
        assertThat(events.stream().map(IncidentInvestigation.Observation::id).distinct()).hasSize(4);
    }
}
