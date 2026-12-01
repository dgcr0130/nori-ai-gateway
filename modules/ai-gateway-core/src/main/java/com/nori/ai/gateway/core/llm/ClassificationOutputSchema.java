package com.nori.ai.gateway.core.llm;

import java.util.*;
import java.util.function.Predicate;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import tools.jackson.databind.node.ObjectNode;

/**
 * 모델은 원문 구간 → 요구 동작 → 의도 → 서버 대상 후보 순서로 고르며 인자나 시간을 작성하지 않습니다.
 * 의도는 서버 decode 가 허용하는 대상 집합이 같은 것끼리 한 분기로 묶어, 서버가 거절할 대상은 생성할 수 없게 합니다.
 * 동작은 판단 순서만 만들고 의도 선택을 제한하지 않습니다.
 */
final class ClassificationOutputSchema {
    private ClassificationOutputSchema() {}

    /**
     * @param candidates 코드 의도가 고를 수 있는 전체 후보
     * @param equipment 그 밖의 의도가 고를 수 있는 설비 후보
     * @param selfRead 인증된 본인 정보만 읽어 대상을 받지 않는 의도
     */
    static StructuredOutput create(List<ClassificationIntent> visible, List<String> candidates, List<String> equipment,
            Predicate<ClassificationIntent> selfRead) {
        var root = SchemaContracts.JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.putArray("required").add("needs");
        var needs = root.putObject("properties").putObject("needs").put("type", "array").put("minItems", 1).put("maxItems", 4);
        if (visible.isEmpty()) needs.putObject("items").putObject("not");
        else {
            var groups = new LinkedHashMap<List<String>, List<String>>();
            for (var intent : visible) groups.computeIfAbsent(subjects(intent, candidates, equipment, selfRead), ignored -> new ArrayList<>()).add(intent.id());
            var branches = groups.entrySet().stream().map(group -> branch(group.getValue(), group.getKey())).toList();
            if (branches.size() == 1) needs.set("items", branches.getFirst());
            else needs.putObject("items").putArray("anyOf").addAll(branches);
        }
        return StructuredOutput.ordered(SchemaContracts.JSON.writeValueAsString(root));
    }

    /** 모델 전송은 새 필수 계약, 저장된 구 응답의 읽기만 request·act 생략을 허용합니다. */
    static StructuredOutput compatible(StructuredOutput output) {
        var schema = (ObjectNode) SchemaContracts.JSON.readTree(output.wire());
        var items = (ObjectNode) schema.path("properties").path("needs").path("items");
        var branches = items.path("anyOf");
        if (branches.isArray()) for (var branch : branches) ((ObjectNode) branch).set("required", SchemaContracts.JSON.valueToTree(List.of("intent", "subject")));
        else items.set("required", SchemaContracts.JSON.valueToTree(List.of("intent", "subject")));
        return StructuredOutput.ordered(SchemaContracts.JSON.writeValueAsString(schema));
    }

    /** ClassificationService.decode 의 대상 검사와 같은 허용 집합입니다. null 은 분기에서 항상 더합니다. */
    private static List<String> subjects(ClassificationIntent intent, List<String> candidates, List<String> equipment,
            Predicate<ClassificationIntent> selfRead) {
        if (selfRead.test(intent)) return List.of();
        return intent.subjectKind() == ClassificationIntent.SubjectKind.CODE_TERM ? List.copyOf(candidates) : List.copyOf(equipment);
    }

    private static ObjectNode branch(List<String> intents, List<String> subjects) {
        var node = SchemaContracts.JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        node.putArray("required").add("act").add("intent").add("request").add("subject");
        var properties = node.putObject("properties");
        properties.putObject("request").put("type", "string").put("minLength", 1).put("maxLength", 1000);
        var act = properties.putObject("act").put("type", "string").putArray("enum");
        ClassificationIntent.ACTS.forEach(act::add);
        var intent = properties.putObject("intent").put("type", "string").putArray("enum");
        intents.forEach(intent::add);
        var subject = properties.putObject("subject").putArray("enum");
        subjects.forEach(subject::add);
        subject.addNull();
        return node;
    }
}
