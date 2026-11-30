package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.ResultStatus;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import com.nori.ai.gateway.core.workflow.WorkflowOutcome;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 호출자가 명시한 모델 조회 계약의 요청·관측·원래 모델 ref 관계를 서버 내부 근거에 보존합니다. */
public final class ModelQueryBinding {
    private static final Map<String,String> ROW_KEYS=Map.of("model-parameter","modelParamKey","secs-message","secsMsgKey","socket-message","socketMsgKey","mes-message","mesMsgKey");
    private ModelQueryBinding(){}

    public static Optional<JsonNode> derive(JobContext job,PlanStep planned,WorkflowOutcome.Stage stage,List<JsonNode> rows,String expectedCapabilityId,OwnerSystem expectedOwner) {
        var request=stage.request();var result=stage.result();
        if(expectedOwner==null||expectedCapabilityId==null||expectedCapabilityId.isBlank()
                ||!expectedOwner.equals(job.scope().boundSystem())||!expectedOwner.equals(result.ownerSystem())||!expectedCapabilityId.equals(result.capabilityId())
                ||!stage.observed()||result.observedAt()==null||!Set.of(ResultStatus.SUCCESS,ResultStatus.PARTIAL,ResultStatus.STALE,ResultStatus.CONFLICT).contains(result.status())
                ||request==null||!request.equals(planned)||!request.stepId().equals(stage.stepId())||!expectedCapabilityId.equals(request.capabilityId())
                ||request.resources().size()!=1||!request.resources().getFirst().type().equals("EQP")||request.arguments()==null
                ||!request.arguments().path("eqp").isString()||request.arguments().path("eqp").asString().isBlank()
                ||!request.resources().getFirst().ref().equals(request.arguments().path("eqp").asString())
                ||result.evidence().isEmpty()||result.evidence().stream().anyMatch(e->!expectedOwner.equals(e.ownerSystem())
                    ||!job.scope().actorRef().equals(e.actorAccessScope())||!result.observedAt().equals(e.observedAt())))return Optional.empty();
        var bases=rows.stream().filter(row->decimal(row.path("ref").asString(""))).toList();
        if(bases.size()!=1)throw invalid();String modelRef=bases.getFirst().path("ref").asString();
        var refs=new HashSet<String>();
        for(var row:rows)if(!refs.add(row.path("ref").asString())||!matches(row.path("ref").asString(),row.path("values"),modelRef))throw invalid();
        return Optional.of(SchemaContracts.JSON.createObjectNode().put("ownerSystem",expectedOwner.name()).put("capabilityId",expectedCapabilityId).put("subject",request.arguments().path("eqp").asString())
            .put("stepId",request.stepId()).put("toolExecutionId",result.toolExecutionId()).put("observedAt",result.observedAt().toString()).put("modelRef",modelRef));
    }

    /** 단순 대상 표지가 아니라 관측·실행 단계와 해당 행의 구조·모델 ref를 함께 대조합니다. */
    public static boolean bound(EvidenceUnit unit,String subject,OwnerSystem expectedOwner) {
        var binding=unit.location().path("modelQuery");
        return expectedOwner!=null&&"SYSTEM".equals(unit.sourceType())&&binding.isObject()
            &&expectedOwner.name().equals(binding.path("ownerSystem").asString())&&!binding.path("capabilityId").asString().isBlank()
            &&binding.path("capabilityId").asString().equals(unit.location().path("toolId").asString())&&binding.path("subject").asString().equals(subject)
            &&unit.stepId()!=null&&unit.stepId().equals(binding.path("stepId").asString())
            &&!binding.path("toolExecutionId").asString().isBlank()&&unit.observedAt()!=null
            &&unit.observedAt().equals(binding.path("observedAt").asString())&&unit.observedAt().equals(unit.location().path("observedAt").asString())
            &&Set.of("SUCCESS","PARTIAL","STALE","CONFLICT").contains(unit.status())
            &&matches(unit.location().path("ref").asString(),unit.values(),binding.path("modelRef").asString())
            &&(!unit.values().has("eqpId")||unit.values().path("eqpId").asString().equals(subject));
    }
    private static boolean matches(String ref,JsonNode values,String modelRef) {
        if(values==null||!values.isObject()||!decimal(modelRef))return false;
        if(ref.equals(modelRef))return !values.has("detailType")&&optionalKey(values,"modelVersionKey",modelRef);
        String[] parts=ref.split(":",-1);if(parts.length!=3||!parts[0].equals(modelRef)||!ROW_KEYS.containsKey(parts[1])||!decimal(parts[2]))return false;
        var row=values.path("row");return row.isObject()&&values.path("detailType").asString().equals(parts[1])
            &&optionalKey(row,"modelVersionKey",modelRef)&&optionalKey(row,ROW_KEYS.get(parts[1]),parts[2]);
    }
    private static boolean optionalKey(JsonNode values,String key,String expected) {
        return !values.has(key)||values.path(key).isIntegralNumber()&&values.path(key).asString().equals(expected);
    }
    private static boolean decimal(String value) {
        try{return Long.toString(Long.parseLong(value)).equals(value);}catch(NumberFormatException invalid){return false;}
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("모델 조회 응답의 참조 관계가 잘못되었습니다");}
}
