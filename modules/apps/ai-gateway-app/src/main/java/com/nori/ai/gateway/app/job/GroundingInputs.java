package com.nori.ai.gateway.app.job;

import static com.nori.ai.gateway.core.logging.DiagnosticLog.*;
import static java.lang.System.Logger.Level.*;
import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.workflow.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

/** 결과 항목의 경계를 유지하여 선택과 대조가 서로 다른 본문을 보지 않게 합니다. */
public final class GroundingInputs implements WorkflowGrounding.Inputs {
    private final com.nori.ai.gateway.core.llm.ClassificationService.ContextSource history;
    private final com.nori.ai.gateway.core.feedback.ReviewedGlossary glossary;
    private final GatewaySystemsProperties systems;private final CapabilityRegistry registry;private final ContentSanitizer sanitizer;private final Map<String,String> gitProjects;
    public GroundingInputs(GatewaySystemsProperties systems,CapabilityRegistry registry,ContentSanitizer sanitizer){this(systems,registry,sanitizer,Map.of());}
    public GroundingInputs(GatewaySystemsProperties systems,CapabilityRegistry registry,ContentSanitizer sanitizer,Map<String,String> gitProjects){this(systems,registry,sanitizer,gitProjects,(scope,initial)->initial);}
    public GroundingInputs(GatewaySystemsProperties systems,CapabilityRegistry registry,ContentSanitizer sanitizer,Map<String,String> gitProjects,com.nori.ai.gateway.core.feedback.ReviewedGlossary glossary){this(systems,registry,sanitizer,gitProjects,glossary,null);}
    public GroundingInputs(GatewaySystemsProperties systems,CapabilityRegistry registry,ContentSanitizer sanitizer,Map<String,String> gitProjects,com.nori.ai.gateway.core.feedback.ReviewedGlossary glossary,com.nori.ai.gateway.core.llm.ClassificationService.ContextSource history){this.systems=systems;this.registry=registry;this.sanitizer=sanitizer;this.gitProjects=Map.copyOf(gitProjects);this.glossary=glossary;this.history=history;}
    @Override public List<com.nori.ai.gateway.core.llm.CitedHistoryContext.Pair> history(JobContext job) {
        if(history==null||com.nori.ai.gateway.core.llm.CitedHistoryContext.reference(job).isEmpty())return List.of();
        return history.load(new com.nori.ai.gateway.core.llm.ClassificationService.Request(job.scope(),job.conversationId(),job.jobId(),job.cancellation(),job.requestInput())).references();
    }
    @Override public Map<String,String> glossary(JobContext job){return glossary.current(job.scope(),systems.systems().get(job.scope().boundSystem().name()).glossary());}
    @Override public List<String> permissions(JobContext job,String capabilityId) {
        var manifest=registry.find(job.scope(),capabilityId).orElse(null);if(manifest==null)return List.of();
        var system=systems.systems().get(job.scope().boundSystem().name());var result=new LinkedHashSet<String>();
        switch(manifest.toolKind()) {
            case LOG->system.apps().forEach(value->result.addAll(value.requiredPermissions()));
            case TRACE->system.traces().forEach(value->result.addAll(value.requiredPermissions()));
            case GIT->system.repositories().forEach(value->result.addAll(value.requiredPermissions()));
            default->result.addAll(manifest.requiredPermission());
        }
        return List.copyOf(result);
    }
    @Override public WorkflowGrounding.SourceUnits collect(JobContext job,WorkflowExecutionPlan plan,WorkflowOutcome outcome) {
        var units=new ArrayList<EvidenceUnit>();var invalid=new HashSet<String>();var system=systems.systems().get(job.scope().boundSystem().name());
        var businessTargets=new LinkedHashSet<String>();boolean hasBusinessTargets=true;
        var codeTargets=new LinkedHashSet<String>();
        var incidents=IncidentInvestigation.requested(job)?IncidentInvestigation.observations(outcome.stages(),new LogSummarizer()):List.<IncidentInvestigation.Observation>of();
        for(var stage:outcome.stages()) {
            var manifest=registry.find(job.scope(),stage.result().capabilityId()).orElse(null);
            if(manifest==null||manifest.toolKind()==ToolKind.KNOWLEDGE||!stage.observed())continue;
            var step=plan.toolPlan().plan().stream().filter(value->value.stepId().equals(stage.stepId())&&value.capabilityId().equals(manifest.capabilityId())).findFirst().orElse(stage.request());
            if(manifest.toolKind()==ToolKind.BUSINESS) {
                // 관측된 업무 단계만 결속하며 대상 없는 조회를 질문이나 분류 값으로 채우지 않습니다.
                if(step==null||step.resources().isEmpty()){if(!manifest.authenticatedSelfRead())hasBusinessTargets=false;}
                else step.resources().forEach(resource->businessTargets.add(resource.ref()));
            }
            if(manifest.toolKind()==ToolKind.GIT&&step!=null&&step.arguments()!=null) {
                var query=step.arguments().path("q");
                if(query.isString()&&!query.asString().isBlank())codeTargets.add(query.asString());
            }
            var local=new ArrayList<EvidenceUnit>();
            try {
                if(!Set.of("SUCCESS","EMPTY","PARTIAL","STALE","CONFLICT").contains(stage.result().status().name())||stage.result().observedAt()==null)throw invalid();
                var rows=new ArrayList<JsonNode>();for(var block:stage.result().blocks()) {
                    if(block.content()==null||!block.content().path("items").isArray())throw invalid();
                    for(var item:block.content().get("items"))rows.add(item);
                }
                if(rows.isEmpty()&&(manifest.toolKind()==ToolKind.BUSINESS||stage.result().metadata()!=null&&!stage.result().metadata().sourceCoverage().isEmpty())) {
                    if(step==null)throw invalid();
                    local.add(resultSummary(stage,manifest,step));
                }
                // 소유 시스템의 명시 RPC 의미는 app에 두고 core에는 검증할 소유자·계약만 전달합니다.
                var modelQuery=job.scope().boundSystem().equals(com.nori.ai.gateway.core.scope.OwnerSystem.TC)&&manifest.capabilityId().equals("tc.model.read")
                    ?com.nori.ai.gateway.core.llm.ModelQueryBinding.derive(job,step,stage,rows,manifest.capabilityId(),manifest.ownerSystem()):Optional.<JsonNode>empty();
                for(var row:rows) {
                    if(manifest.toolKind()==ToolKind.TRACE) {
                        String trace=string(row,"traceId",false);if(!row.path("spans").isArray())throw invalid();
                        for(var span:row.get("spans")) {
                            String service=string(span,"service",false),namespace=namespace(span,system,service,true);
                            var location=SchemaContracts.JSON.createObjectNode().put("namespace",namespace).put("traceId",trace);
                            var body=SchemaContracts.JSON.createObjectNode();
                            for(String field:List.of("service","spanId","name","startTimeUnixNano","endTimeUnixNano","serviceVersion")) {
                                String value=string(span,field,field.equals("serviceVersion"));body.put(field,field.equals("name")?WorkflowContent.text(value,sanitizer):value);
                                if(!field.equals("name"))location.put(field,value);
                            }
                            if(!body.path("startTimeUnixNano").asString().matches("[0-9]+")||!body.path("endTimeUnixNano").asString().matches("[0-9]+"))throw invalid();
                            var permissions=system.traces().stream().filter(t->t.service().equals(service)&&t.namespace().equals(namespace)).findFirst().orElseThrow(GroundingInputs::invalid).requiredPermissions();
                            local.add(unit(stage,"TRACE",location,canonical(body),permissions));
                        }
                    } else if(manifest.toolKind()==ToolKind.LOG) {
                        String app=string(row,"app",false),namespace=namespace(row,system,app,false),at=string(row,"occurredAt",false);if(!at.endsWith("Z"))throw invalid();Instant.parse(at);
                        var location=SchemaContracts.JSON.createObjectNode().put("app",app).put("namespace",namespace).put("occurredAt",at);
                        var permissions=system.apps().stream().filter(a->a.name().equals(app)&&a.namespace().equals(namespace)).findFirst().orElseThrow(GroundingInputs::invalid).requiredPermissions();
                        String text=string(row,"text",true);
                        // 같은 행을 재조회한 결과는 횟수를 늘리거나 선택 예산을 다시 차지하지 않습니다.
                        if(stage.incident()!=null&&incidents.stream().anyMatch(e->!e.sourceStep().equals(stage.stepId())&&e.app().equals(app)&&e.namespace().equals(namespace)&&e.occurredAt().equals(at)&&e.text().equals(text)))continue;
                        local.add(unit(stage,"LOG",location,text,permissions));
                    } else if(manifest.toolKind()==ToolKind.GIT) {
                        var location=SchemaContracts.JSON.createObjectNode();for(String field:List.of("sourceRepo","path","ref"))location.put(field,string(row,field,false));
                        var body=SchemaContracts.JSON.createObjectNode().put("text",WorkflowContent.text(string(row,"text",true),sanitizer));
                        for(String field:List.of("codeRefKind","deployedSourceCommit","missingEvidence","traceId","spanId","service","namespace","serviceVersion","requestedRef","resolvedCommit","startLine","endLine","startCodepoint","endCodepoint","nextCodepoint","truncated","remainingContext","readKind","deploymentBinding"))if(row.has(field)) {
                            var value=row.get(field);
                            if(Set.of("missingEvidence","remainingContext","deploymentBinding").contains(field)){if(!value.isArray())throw invalid();for(var item:value)if(!item.isString())throw invalid();}
                            else if(Set.of("startLine","endLine","startCodepoint","endCodepoint","nextCodepoint").contains(field)){if(!value.isIntegralNumber())throw invalid();}
                            else if(field.equals("truncated")){if(!value.isBoolean())throw invalid();}
                            else {string(row,field,field.equals("serviceVersion"));if(field.equals("codeRefKind")&&!Set.of("DEPLOYED_SOURCE_COMMIT","CURRENT_APPROVED_REF").contains(value.asString()))throw invalid();}
                            body.set(field,value);
                        }
                        String project=gitProjects.getOrDefault(location.path("sourceRepo").asString(),location.path("sourceRepo").asString());
                        var permissions=new LinkedHashSet<String>();
                        for(var repo:system.repositories())if(repo.projectId().equals(project)&&location.path("path").asString().startsWith(repo.pathPrefix())
                                &&(repo.ref().equals(location.path("ref").asString())||row.path("codeRefKind").asString("").equals("DEPLOYED_SOURCE_COMMIT")))permissions.addAll(repo.requiredPermissions());
                        if(permissions.isEmpty())throw invalid();
                        local.add(unit(stage,"GIT",location,canonical(body),List.copyOf(permissions)));
                    } else if(manifest.toolKind()==ToolKind.BUSINESS) {
                        var location=SchemaContracts.JSON.createObjectNode().put("toolId",manifest.capabilityId()).put("ref",string(row,"ref",false)).put("observedAt",stage.result().observedAt().toString());
                        if(!row.path("values").isObject())throw invalid();
                        String target=step==null||step.arguments()==null?"":step.arguments().path("eqp").asString("");
                        if(!target.isEmpty()&&row.path("values").has("eqpId")&&!row.path("values").path("eqpId").asString("").equals(target))throw invalid();
                        if(!target.isEmpty()&&step.resources().size()==1&&step.resources().getFirst().type().equals("EQP")
                                &&step.resources().getFirst().ref().equals(target)&&row.path("values").path("eqpId").asString("").equals(target)
                                &&(location.path("ref").asString().equals(target)||location.path("ref").asString().startsWith(target+":")))
                            location.put("boundSubject",target).put("boundSubjectKind","EQP");
                        modelQuery.ifPresent(binding->location.set("modelQuery",binding));
                        if(manifest.authenticatedSelfRead()) {
                            if(step==null||!step.resources().isEmpty()||!step.arguments().isEmpty()
                                    ||!(location.path("ref").asString().equals("actor:"+job.scope().sub())||location.path("ref").asString().startsWith("actor:"+job.scope().sub()+":permission:"))
                                    ||!row.path("values").path("subject").asString("").equals(job.scope().sub()))throw invalid();
                            location.put("accessScope","AUTHENTICATED_SELF").put("actorSubject",job.scope().sub());
                        }
                        local.add(unit(stage,"SYSTEM",location,string(row,"text",true),manifest.requiredPermission()).withValues(WorkflowContent.mask(row.get("values"),sanitizer)));
                    }
                }
                if(!local.stream().allMatch(u->job.scope().perm().containsAll(u.permissions())))throw invalid();
                var bound=new ArrayList<EvidenceUnit>();
                for(var unit:local) {
                    var originalUnit=unit;
                    var event=stage.incident();boolean primary=false;
                    if(unit.sourceType().equals("LOG")) {
                        var observed=incidents.stream().filter(e->e.sourceStep().equals(stage.stepId())&&e.app().equals(originalUnit.location().path("app").asString())&&e.namespace().equals(originalUnit.location().path("namespace").asString())&&e.occurredAt().equals(originalUnit.location().path("occurredAt").asString())&&WorkflowContent.text(e.text(),sanitizer).equals(originalUnit.body())).findFirst();
                        if(observed.isPresent()){event=observed.get();primary=true;}
                    }
                    if(event!=null) {
                        var location=(ObjectNode)unit.location().deepCopy();location.put("incidentId",event.id()).put("ownerSystem",event.ownerSystem()).put("originStep",stage.incident()==null?event.sourceStep():stage.incident().sourceStep());
                        var values=SchemaContracts.JSON.createObjectNode().put("incidentId",event.id()).put("incidentRole",primary?"PRIMARY":"RELATED");
                        if(primary) {
                            values.put("classification",event.classification()).put("observedRows",event.observedRows()).set("identifiers",SchemaContracts.JSON.valueToTree(event.identifiers()));
                            values.set("timeWindow",event.window());
                            values.set("followUps",SchemaContracts.JSON.valueToTree(IncidentInvestigation.related(event,outcome.stages()).stream().map(s->Map.of("stepId",s.stepId(),"capabilityId",s.result().capabilityId(),"status",s.result().status(),"count",s.count())).toList()));
                            var eventId=event.id();values.set("termination",SchemaContracts.JSON.valueToTree(outcome.trace().stream().filter(t->t.stepId().startsWith(eventId)).map(WorkflowOutcome.Trace::outcome).distinct().toList()));
                        }
                        unit=new EvidenceUnit(unit.sourceType(),unit.parentKey(),location,unit.header(),unit.body(),unit.permissions(),unit.status(),unit.observedAt(),unit.missingFields(),unit.retentionMeta(),unit.warnings(),unit.childLocations(),WorkflowContent.mask(values,sanitizer),unit.stepId());
                    }
                    var next=unit;if(primary&&bound.stream().anyMatch(u->u.location().path("incidentId").equals(next.location().path("incidentId"))))continue;
                    bound.add(unit);
                }
                bound.sort(GroundingInputs::compare);units.addAll(bound);
            }catch(IllegalArgumentException|java.time.DateTimeException malformed){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(GroundingInputs.class.getName()),"GROUNDING_INPUTS_FAILED",malformed);invalid.add(stage.stepId());}
        }
        body(System.getLogger(getClass().getName()),INFO,"GROUNDING_INPUT",SchemaContracts.JSON.writeValueAsString(units),"jobId",job.jobId(),"invalidSteps",invalid);
        return new WorkflowGrounding.SourceUnits(units,invalid,hasBusinessTargets?List.copyOf(businessTargets):List.of(),List.copyOf(codeTargets));
    }
    private EvidenceUnit resultSummary(WorkflowOutcome.Stage stage,CapabilityManifest manifest,PlanStep step) {
        var result=stage.result();var arguments=step.arguments();if(arguments==null)arguments=SchemaContracts.JSON.createObjectNode();
        var body=new StringBuilder("[조회 결과 요약]\n도구(toolId): ").append(manifest.capabilityId());
        for(String key:new TreeSet<>(arguments.propertyNames())) {
            var value=arguments.get(key);body.append("\n조회 조건 > ").append(key).append(": ").append(value.isString()?value.asString():canonical(value));
        }
        body.append("\n조회 상태(status): ").append(result.status().name()).append("\n결과 건수(count): 0\n누락 항목(missingFields): ")
            .append(result.missingFields().isEmpty()?"없음":String.join(", ",result.missingFields()));
        var location=SchemaContracts.JSON.createObjectNode().put("toolId",manifest.capabilityId()).put("ref",manifest.capabilityId()+":result-summary").put("observedAt",result.observedAt().toString());
        var values=SchemaContracts.JSON.createObjectNode().put("toolId",manifest.capabilityId()).put("status",result.status().name()).put("count",0);
        values.set("arguments",arguments);values.set("missingFields",SchemaContracts.JSON.valueToTree(result.missingFields()));
        return unit(stage,"SYSTEM",location,body.toString(),manifest.requiredPermission()).withValues(WorkflowContent.mask(values,sanitizer));
    }
    private EvidenceUnit unit(WorkflowOutcome.Stage stage,String type,JsonNode location,String body,List<String> permissions) {
        var result=stage.result();var retention=SchemaContracts.JSON.createObjectNode();
        retention.put("truncated",result.metadata()!=null&&result.metadata().truncated());
        retention.set("missingRanges",SchemaContracts.JSON.valueToTree(result.metadata()==null?List.of():result.metadata().missingRanges()));
        retention.set("unverifiedRanges",SchemaContracts.JSON.valueToTree(result.metadata()==null?List.of():result.metadata().unverifiedRanges()));
        if(result.metadata()!=null&&!result.metadata().sourceCoverage().isEmpty())retention.set("sourceCoverage",SchemaContracts.JSON.valueToTree(result.metadata().sourceCoverage()));
        return new EvidenceUnit(type,null,location,canonical(location),Set.of("TRACE","GIT").contains(type)?body:WorkflowContent.text(body,sanitizer),permissions,result.status().name(),result.observedAt().toString(),result.missingFields(),retention,result.warnings().stream().map(Enum::name).toList(),List.of()).withStepId(stage.stepId());
    }
    private static String namespace(JsonNode row,GatewaySystemsProperties.SystemConfig system,String name,boolean trace) {
        var configured=trace?system.traces().stream().filter(t->t.service().equals(name)).map(GatewaySystemsProperties.Trace::namespace).distinct().toList():system.apps().stream().filter(a->a.name().equals(name)).map(GatewaySystemsProperties.App::namespace).distinct().toList();
        String actual=row.path("namespace").asString("");
        if(!actual.isEmpty()){if(!configured.contains(actual))throw invalid();return actual;}
        if(configured.size()!=1)throw invalid();return configured.getFirst();
    }
    private static int compare(EvidenceUnit a,EvidenceUnit b) {
        int c;
        if(a.sourceType().equals("LOG")) {
            c=Instant.parse(b.location().path("occurredAt").asString()).compareTo(Instant.parse(a.location().path("occurredAt").asString()));if(c!=0)return c;
            for(String key:List.of("app","namespace")){c=bytes(a.location().path(key).asString(),b.location().path(key).asString());if(c!=0)return c;}return bytes(a.body(),b.body());
        }
        if(a.sourceType().equals("TRACE")) {
            for(String key:List.of("traceId","service","spanId")){c=field(a,b,key);if(c!=0)return c;}
            c=new BigInteger(a.location().path("startTimeUnixNano").asString()).compareTo(new BigInteger(b.location().path("startTimeUnixNano").asString()));if(c!=0)return c;
            for(String key:List.of("namespace","endTimeUnixNano")){c=field(a,b,key);if(c!=0)return c;}
            c=SchemaContracts.JSON.readTree(a.body()).path("name").asString().compareTo(SchemaContracts.JSON.readTree(b.body()).path("name").asString());
            return c!=0?c:field(a,b,"serviceVersion");
        }
        if(a.sourceType().equals("GIT")){for(String key:List.of("sourceRepo","path","ref")){c=bytes(a.location().path(key).asString(),b.location().path(key).asString());if(c!=0)return c;}return bytes(SchemaContracts.JSON.readTree(a.body()).path("text").asString(),SchemaContracts.JSON.readTree(b.body()).path("text").asString());}
        return 0;
    }
    private static int field(EvidenceUnit a,EvidenceUnit b,String field){return a.location().path(field).asString().compareTo(b.location().path(field).asString());}
    private static int bytes(String a,String b){return Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8));}
    private static String string(JsonNode node,String field,boolean empty){var value=node.get(field);if(value==null||!value.isString()||!empty&&value.asString().isEmpty())throw invalid();return value.asString();}
    private static String canonical(JsonNode node){return com.nori.ai.gateway.core.evidence.EvidenceJson.write(node);}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("근거 항목 계약이 잘못되었습니다");}
}
