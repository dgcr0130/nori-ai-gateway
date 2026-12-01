package com.nori.ai.gateway.app.golden;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 대량 분류 평가 세트(JSONL)를 운영 분류 경로로 실행하고 질문별 최종 결과와 실제 LLM 요청·응답을 기록합니다.
 * 정답 대조는 기록을 읽는 쪽에서 하며, 세트 경로를 지정한 실행에서만 동작합니다.
 */
@Tag("llm-golden")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class LlmClassificationEvaluationTest {
    private static final String REFERENCE_TIME = "2026-12-01T10:00:00+09:00";
    private static final String TIMEZONE = "Asia/Seoul";
    private static final tools.jackson.core.type.TypeReference<List<Map<String,String>>> REFS = new tools.jackson.core.type.TypeReference<>() {};

    @Test
    void recordEvaluationSet() throws Exception {
        String set = System.getProperty("aigw.classificationEvalSet", "");
        Assumptions.assumeFalse(set.isBlank(), "평가 세트 경로 aigw.classificationEvalSet 를 지정한 실행에서만 동작합니다");
        Path root = Path.of(Objects.requireNonNull(System.getProperty("aigw.rootDir"), "aigw.rootDir 가 필요합니다")).toAbsolutePath().normalize();
        Path source = Path.of(set).toAbsolutePath().normalize();
        String name = source.getFileName().toString().replaceFirst("\\.jsonl$", "");
        String reportPath = System.getProperty("aigw.classificationEvalReport", "");
        Path report = reportPath.isBlank() ? root.resolve("build/llm-golden/classification-eval-" + name + ".json") : Path.of(reportPath);
        String onlyValue = System.getProperty("aigw.classificationEvalOnly", "");
        Set<String> only = onlyValue.isBlank() ? Set.of() : Set.of(onlyValue.split(","));
        byte[] bytes = Files.readAllBytes(source);
        var cases = new ArrayList<JsonNode>();
        for (String line : new String(bytes, StandardCharsets.UTF_8).split("\n")) if (!line.isBlank()) cases.add(SchemaContracts.JSON.readTree(line));
        assertEquals(cases.size(), cases.stream().map(value -> value.path("id").asString()).distinct().count(), "평가 세트 id 가 중복됩니다");
        // 평가 질문 자신과 같은 뜻 묶음(groupId)의 질문은 운영 선례에 있어도 빼고 분류합니다. 처음 보는 질문으로 재기 위해서입니다.
        var groups = new HashMap<String,Set<String>>();
        for (var value : cases) if (value.hasNonNull("groupId")) groups.computeIfAbsent(value.path("groupId").asString(), key -> new HashSet<>()).add(value.path("question").asString());
        var records = new ArrayList<Map<String,Object>>();
        try (var adapter = new GoldenClassificationAdapter(root)) {
            for (var value : cases) {
                String id = value.path("id").asString();
                if (!only.isEmpty() && !only.contains(id)) continue;
                long started = System.nanoTime();
                var golden = new LlmGoldenClassificationTest.GoldenCase(id, value.path("question").asString(),
                    value.path("referenceTime").asString(REFERENCE_TIME), value.path("timezone").asString(TIMEZONE),
                    history(value.path("historyPairs")), value.get("expected"), refs(value.path("selectedResourceRefs")));
                var excluded = new HashSet<>(value.hasNonNull("groupId") ? groups.get(value.path("groupId").asString()) : Set.<String>of());
                excluded.add(golden.question());
                JsonNode actual;
                try { actual = adapter.classify(golden, excluded); }
                catch (Exception failure) { actual = GoldenClassificationAdapter.rejected(failure.getClass().getName() + ": " + failure.getMessage()); }
                var entry = new LinkedHashMap<String,Object>();
                entry.put("id", id);
                entry.put("question", golden.question());
                entry.put("expected", value.get("expected"));
                entry.put("acceptable", value.get("acceptable"));
                entry.put("historyPairs", golden.historyPairs());
                entry.put("selectedResourceRefs", golden.selectedResourceRefs());
                entry.put("excludedExampleQuestions", excluded.size());
                entry.put("actual", actual);
                entry.put("llmResponses", adapter.responses());
                entry.put("llmCalls", adapter.calls());
                entry.put("elapsedMillis", Duration.ofNanos(System.nanoTime() - started).toMillis());
                records.add(entry);
                // 장시간 실행 중 중단돼도 그때까지의 기록을 보존합니다.
                if (records.size() % 10 == 0) write(report, source, bytes, records);
            }
        }
        write(report, source, bytes, records);
        assertFalse(records.isEmpty(), "평가 세트에서 실행한 질문이 없습니다");
    }

    private static List<LlmGoldenClassificationTest.History> history(JsonNode node) {
        var result = new ArrayList<LlmGoldenClassificationTest.History>();
        for (var pair : node) result.add(new LlmGoldenClassificationTest.History(pair.path("question").asString(),
            pair.path("answer").asString(), refs(pair.path("resourceRefs"))));
        return List.copyOf(result);
    }

    private static List<Map<String,String>> refs(JsonNode node) {
        return node.isArray() ? List.copyOf(SchemaContracts.JSON.convertValue(node, REFS)) : List.of();
    }

    private static void write(Path report, Path source, byte[] bytes, List<Map<String,Object>> records) throws Exception {
        Files.createDirectories(report.toAbsolutePath().getParent());
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        Files.writeString(report, SchemaContracts.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
            "recordedAt", Instant.now().toString(), "source", source.toString(), "sourceSha256", digest, "cases", records)) + "\n");
    }
}
