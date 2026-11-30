package com.nori.ai.gateway.core.workflow;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import tools.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 선택·충분성·작성 소비자가 공유하는 전체 단위입니다. 같은 단위를 문장 대조와 영구 스냅샷에도 사용합니다. */
public record EvidenceUnit(String sourceType,String parentKey,JsonNode location,String header,String body,
        List<String> permissions,String status,String observedAt,List<String> missingFields,JsonNode retentionMeta,
        List<String> warnings,List<DocumentLocation> childLocations,JsonNode values,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String stepId) {
    public EvidenceUnit(String sourceType,String parentKey,JsonNode location,String header,String body,List<String> permissions,String status,String observedAt,List<String> missingFields,JsonNode retentionMeta,List<String> warnings,List<DocumentLocation> childLocations,JsonNode values) {
        this(sourceType,parentKey,location,header,body,permissions,status,observedAt,missingFields,retentionMeta,warnings,childLocations,values,null);
    }
    public EvidenceUnit(String sourceType,String parentKey,JsonNode location,String header,String body,List<String> permissions,String status,String observedAt,List<String> missingFields,JsonNode retentionMeta,List<String> warnings,List<DocumentLocation> childLocations) {
        this(sourceType,parentKey,location,header,body,permissions,status,observedAt,missingFields,retentionMeta,warnings,childLocations,null);
    }
    public EvidenceUnit { permissions=List.copyOf(permissions);missingFields=List.copyOf(missingFields);warnings=List.copyOf(warnings);childLocations=List.copyOf(childLocations); }
    public static EvidenceUnit document(DocumentSearch.Hit hit,List<DocumentLocation> children) {
        return new EvidenceUnit("DOCUMENT",hit.parent().id().toString(),SchemaContracts.JSON.valueToTree(hit.parent().location()),hit.parent().header(),hit.parent().bodyMasked(),
            hit.permissions().stream().sorted((a,b)->Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8))).toList(),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),children);
    }
    public EvidenceUnit withValues(JsonNode value){return new EvidenceUnit(sourceType,parentKey,location,header,body,permissions,status,observedAt,missingFields,retentionMeta,warnings,childLocations,value,stepId);}
    public EvidenceUnit withStepId(String value){return new EvidenceUnit(sourceType,parentKey,location,header,body,permissions,status,observedAt,missingFields,retentionMeta,warnings,childLocations,values,value);}
    /** 서버가 계획의 대상·조회 인자·원천 식별자를 함께 대조한 업무 하위 근거입니다. */
    public boolean boundToBusinessTarget(String subject) {
        if(subject==null||!"SYSTEM".equals(sourceType)||values==null||observedAt==null||stepId==null)return false;
        String ref=location.path("ref").asString("");
        return location.path("boundSubjectKind").asString().equals("EQP")&&location.path("boundSubject").asString().equals(subject)
            &&values.path("eqpId").asString("").equals(subject)&&observedAt.equals(location.path("observedAt").asString())
            &&(ref.equals(subject)||ref.startsWith(subject+":"));
    }
    @Override public String toString(){return "EvidenceUnit[보호됨]";}
}
