package com.nori.ai.gateway.core.llm;

import java.util.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;

/** 모델은 공개된 의도와 서버 대상 후보만 고르며 인자나 시간을 작성하지 않습니다. */
final class ClassificationOutputSchema {
    private ClassificationOutputSchema() {}

    static StructuredOutput create(List<ClassificationIntent> visible, List<String> candidates) {
        var subjects = new ArrayList<Object>(candidates); subjects.add(null);
        var intentSchema = visible.isEmpty() ? Map.<String,Object>of("not", Map.of())
            : Map.<String,Object>of("type", "string", "enum", visible.stream().map(ClassificationIntent::id).toList());
        var need = object(Map.of("intent", intentSchema, "subject", Map.of("enum", subjects),
            "request",Map.of("type","string","minLength",1,"maxLength",1000)));
        return new StructuredOutput(SchemaContracts.JSON.writeValueAsString(object(Map.of("needs",
            Map.of("type", "array", "minItems", 1, "maxItems", 4, "items", need)))));
    }
    /** 모델 전송은 새 필수 계약, 저장된 구 응답의 읽기만 request 생략을 허용합니다. */
    static StructuredOutput compatible(StructuredOutput output) {
        var schema=(tools.jackson.databind.node.ObjectNode)SchemaContracts.JSON.readTree(output.schema());
        var item=(tools.jackson.databind.node.ObjectNode)schema.path("properties").path("needs").path("items");
        item.set("required",SchemaContracts.JSON.valueToTree(List.of("intent","subject")));
        return new StructuredOutput(SchemaContracts.JSON.writeValueAsString(schema));
    }

    private static Map<String,Object> object(Map<String,?> properties) {
        return Map.of("type", "object", "properties", properties, "required", properties.keySet().stream().sorted().toList(), "additionalProperties", false);
    }
}
