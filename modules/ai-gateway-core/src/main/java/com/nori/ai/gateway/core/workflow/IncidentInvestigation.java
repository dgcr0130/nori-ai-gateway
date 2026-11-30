package com.nori.ai.gateway.core.workflow;

import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;

/** 관측 행에서만 조회를 파생합니다. 같은 문구를 같은 장애 건수로 합치지 않습니다. */
public final class IncidentInvestigation {
    private IncidentInvestigation() {}
    public record Observation(String id,String ownerSystem,String sourceStep,String app,String namespace,String occurredAt,String text,
            String classification,int observedRows,LogSummarizer.Identifiers identifiers,JsonNode window) {
        public Observation {window=window.deepCopy();}
    }
    public static boolean requested(JobContext job) {
        for(var need:SchemaContracts.JSON.valueToTree(job.classification()).path("needs"))if(need.path("intent").asString().equals("incident"))return true;
        return job.classification().get("taskType").equals("INCIDENT_ANALYSIS");
    }
    public static List<Observation> observations(List<WorkflowOutcome.Stage> stages,LogSummarizer summarizer) {
        var rows=new LinkedHashMap<String,Observation>();
        for(var stage:stages)if(stage.request()!=null&&stage.observed()&&stage.result().capabilityId().equals("logs.search"))for(var block:stage.result().blocks())for(var row:block.content().path("items")) {
            String app=row.path("app").asString(""),ns=row.path("namespace").asString(""),at=row.path("occurredAt").asString(""),text=row.path("text").asString("");
            if(app.isEmpty()||ns.isEmpty()||at.isEmpty())continue;
            try{Instant.parse(at);}catch(java.time.DateTimeException invalid){continue;}
            var ids=summarizer.identifiers(text);
            String classification="UNCLASSIFIED";
            if(text.matches("(?s).*(?:\\bERROR\\b|\\bFATAL\\b).*" ))classification="ERROR";
            else if(text.matches("(?s).*(?:\\bINFO\\b|\\bDEBUG\\b|\\bTRACE\\b).*"))continue;
            String owner=stage.result().ownerSystem().name();String id="incident-"+AnswerSnapshot.sha(owner+"\n"+app+"\n"+ns+"\n"+at+"\n"+text).substring(0,20);
            var previous=rows.get(id);JsonNode window=stage.request()==null?SchemaContracts.JSON.createObjectNode():stage.request().arguments();
            if(previous!=null&&!previous.sourceStep().equals(stage.stepId()))continue;
            rows.put(id,new Observation(id,owner,previous==null?stage.stepId():previous.sourceStep(),app,ns,at,text,classification,previous==null?1:previous.observedRows()+1,ids,previous==null?window:previous.window()));
        }
        return List.copyOf(rows.values());
    }
    public static PlanStep lookup(Observation event,String kind,String id,List<String> depends) {
        var args=SchemaContracts.JSON.createObjectNode();
        for(String key:List.of("from","to"))if(event.window().hasNonNull(key))args.set(key,event.window().get(key));
        args.put("service",event.app()).put("namespace",event.namespace());
        if(kind.equals("trace.search"))args.put("traceId",event.identifiers().traces().getFirst());
        else if(kind.equals("logs.search"))args.put("q",!event.identifiers().traces().isEmpty()?event.identifiers().traces().getFirst():event.identifiers().codeQuery());
        else {args.remove("from");args.remove("to");args.put("q",event.identifiers().codeQuery());}
        return new PlanStep(id,kind,depends,List.of(),args);
    }
    public static List<WorkflowOutcome.Stage> related(Observation event,List<WorkflowOutcome.Stage> stages){return stages.stream().filter(s->s.incident()!=null&&s.incident().id().equals(event.id())).toList();}
}
