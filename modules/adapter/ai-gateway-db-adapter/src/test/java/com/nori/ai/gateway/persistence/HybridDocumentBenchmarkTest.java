package com.nori.ai.gateway.persistence;

import com.nori.ai.gateway.core.knowledge.DocumentCorpus;
import com.nori.ai.gateway.core.knowledge.DocumentLocation;
import com.nori.ai.gateway.core.knowledge.RankFusion;
import com.nori.ai.gateway.core.knowledge.SearchSettings;
import com.nori.ai.gateway.core.knowledge.SearchText;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class HybridDocumentBenchmarkTest {
    private record Query(String id, String text, Set<String> permissions, List<String> targets,
                         Set<String> expected, Set<String> excluded, float[] vector) {}
    private record Ranking(String id, List<String> parents, int firstExpected, boolean allowed) {}

    @Test
    void comparesApprovedFixtureThroughExistingIndexAndRankFusion() throws Exception {
        var source = System.getenv("NORI_RAG_BENCH_FIXTURE");
        assumeTrue(source != null && !source.isBlank(), "공통 CPU 비교 입력이 필요합니다");
        var mapper = JsonMapper.builder().build();
        var input = mapper.readTree(Path.of(source).toFile());
        var queries = queries(input.get("queries"));
        int topK = input.path("topK").asInt();
        int parents = input.path("parents").asInt();
        int rrf = input.path("rrf").asInt();
        double minCosine = input.path("minCosine").asDouble();
        assertEquals(20, topK);
        assertEquals(6, parents);
        assertEquals(60, rrf);
        assertEquals(.35, minCosine);
        assertTrue(!queries.isEmpty() && input.path("space").isTextual());
        var settings = new SearchSettings(topK, topK, topK, rrf, parents, 3, .90, minCosine, 4, 1);
        var owner = HybridDocumentSearchTest.scope("TC", Set.of("AI_DOC_READ", "AI_ADMIN_DOC_READ"));
        var bundle = documents(input, queries.getFirst().vector.length);
        assertFalse(bundle.documents().isEmpty());

        try (var index = new MemoryDocumentKeywordIndex()) {
            long heapStart = usedHeap();
            long before = System.nanoTime();
            HybridDocumentSearchTest.install(index, owner, bundle);
            long installed = System.nanoTime() - before;
            for (int i = 0; i < input.path("warmup").asInt(); i++) {
                assess(index, bundle, queries.get(i % queries.size()), settings);
            }
            var durations = new ArrayList<Long>();
            List<Ranking> rankings = List.of();
            long observedHeap = usedHeap();
            for (int i = 0; i < input.path("repeats").asInt(); i++) {
                var run = new ArrayList<Ranking>();
                for (var query : queries) {
                    long started = System.nanoTime();
                    run.add(assess(index, bundle, query, settings));
                    durations.add(System.nanoTime() - started);
                    observedHeap = Math.max(observedHeap, usedHeap());
                }
                if (!rankings.isEmpty()) {
                    assertEquals(rankings, run);
                }
                rankings = List.copyOf(run);
            }
            assertTrue(rankings.stream().allMatch(Ranking::allowed));
            long updateStart = System.nanoTime();
            // 동일 벡터를 공유하는 새 immutable 묶음의 기존 색인 설치 비용을 측정합니다.
            HybridDocumentSearchTest.install(index, owner, new DocumentCorpus.Bundle(UUID.randomUUID(),
                    bundle.embeddingModel(), bundle.dimension(), bundle.configSha256(), bundle.documents(), List.of()));
            long updated = System.nanoTime() - updateStart;
            observedHeap = Math.max(observedHeap, usedHeap());
            durations.sort(Long::compareTo);
            int p95 = (95 * durations.size() + 99) / 100 - 1;
            var metrics = Map.of("space", input.get("space").asText(), "samples", durations.size(),
                    "p95Ms", durations.get(p95) / 1_000_000.0, "heapBeforeBytes", heapStart,
                    "heapObservedBytes", observedHeap, "peakResidentBytes", peakResidentBytes().orElse(0),
                    "installMs", installed / 1_000_000.0,
                    "refreshMs", updated / 1_000_000.0, "rankings", rankings);
            var output = System.getenv("NORI_RAG_BENCH_GATEWAY_EVIDENCE");
            if (output != null) {
                Files.write(Path.of(output), mapper.writeValueAsBytes(metrics));
            }
            System.out.println(mapper.writeValueAsString(metrics));
        }
    }

    private static Ranking assess(MemoryDocumentKeywordIndex index, DocumentCorpus.Bundle bundle,
                                  Query query, SearchSettings settings) {
        var scope = HybridDocumentSearchTest.scope("TC", query.permissions);
        var round = index.search(scope, SearchText.normalize(query.text), query.targets, query.vector, settings, bundle);
        Set<String> retrieved = new LinkedHashSet<>();
        boolean allowed = true;
        for (var path : List.of(round.semantic(), round.keyword(), round.identifier())) {
            for (var hit : path) {
                allowed &= query.permissions.containsAll(hit.permissions())
                        && !query.excluded.contains(hit.parent().location().objectKey());
            }
        }
        for (var child : RankFusion.fuse(List.of(round), settings.rrfK())) {
            var parent = child.hit().parent().location();
            retrieved.add(parent.objectKey() + "\t" + parent.section());
            if (retrieved.size() == settings.evidenceLimit()) {
                break;
            }
        }
        var ordered = List.copyOf(retrieved);
        int rank = 0;
        for (int i = 0; i < ordered.size(); i++) {
            if (query.expected.contains(ordered.get(i))) {
                rank = i + 1;
                break;
            }
        }
        return new Ranking(query.id, ordered, rank, allowed);
    }

    private static DocumentCorpus.Bundle documents(JsonNode input, int dimension) {
        var documents = new ArrayList<DocumentCorpus.Document>();
        for (var doc : input.get("documents")) {
            String bucket = doc.get("bucket").asText();
            String key = doc.get("objectKey").asText();
            String revision = doc.get("revision").asText();
            var parents = new ArrayList<DocumentCorpus.Parent>();
            for (var parent : doc.get("parents")) {
                String section = parent.get("section").asText();
                String title = doc.get("title").asText() + " > " + section;
                var location = location(bucket, key, revision, section, parent);
                var children = new ArrayList<DocumentCorpus.Child>();
                for (var child : parent.get("children")) {
                    int ordinal = children.size();
                    String body = child.get("body").asText();
                    children.add(new DocumentCorpus.Child(id(key + "/" + section + "/" + ordinal), ordinal,
                            location(bucket, key, revision, section, child), title, body,
                            SearchText.identifiers(title + "\n" + body, List.of()), vector(child.get("vector"))));
                }
                parents.add(new DocumentCorpus.Parent(id(key + "/" + section), location, title,
                        parent.get("body").asText(), HybridDocumentSearchTest.SHA, children));
            }
            documents.add(new DocumentCorpus.Document(id(key), bucket, key, revision, doc.get("title").asText(),
                    Set.copyOf(strings(doc.get("permissions"))), List.of(), parents));
        }
        return new DocumentCorpus.Bundle(id(input.get("space").asText()), input.get("space").asText(),
                dimension, HybridDocumentSearchTest.SHA, documents, List.of());
    }

    private static List<Query> queries(JsonNode nodes) {
        var result = new ArrayList<Query>();
        for (var row : nodes) {
            Set<String> expected = new LinkedHashSet<>();
            for (var node : row.get("expected")) {
                expected.add(node.get("objectKey").asText() + "\t" + node.get("section").asText());
            }
            result.add(new Query(row.get("id").asText(), row.get("text").asText(), Set.copyOf(strings(row.get("permissions"))),
                    strings(row.get("targets")), Set.copyOf(expected), Set.copyOf(strings(row.get("excludedKeys"))),
                    vector(row.get("vector"))));
        }
        return result;
    }

    private static float[] vector(JsonNode nodes) {
        var result = new float[nodes.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = (float) nodes.get(i).asDouble();
        }
        return result;
    }

    private static List<String> strings(JsonNode nodes) {
        var result = new ArrayList<String>();
        nodes.forEach(node -> result.add(node.asText()));
        return result;
    }

    private static DocumentLocation location(String bucket, String key, String revision, String section, JsonNode node) {
        return new DocumentLocation(bucket, key, revision, section, node.get("lineFrom").asInt(), node.get("lineTo").asInt());
    }

    private static UUID id(String input) {
        return UUID.nameUUIDFromBytes(input.getBytes(StandardCharsets.UTF_8));
    }

    private static OptionalLong peakResidentBytes() throws Exception {
        var status = Path.of("/proc/self/status");
        if (Files.isReadable(status)) {
            for (var line : Files.readAllLines(status)) {
                if (line.startsWith("VmHWM:")) {
                    return OptionalLong.of(Long.parseLong(line.split("\\s+")[1]) * 1024);
                }
            }
        }
        if (System.getProperty("os.name").startsWith("Windows")) {
            long processId = ProcessHandle.current().pid();
            var counter = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "(Get-Process -Id " + processId + ").PeakWorkingSet64").redirectErrorStream(true).start();
            String value = new String(counter.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (counter.waitFor() == 0 && value.matches("[0-9]+")) {
                return OptionalLong.of(Long.parseLong(value));
            }
        }
        return OptionalLong.empty();
    }

    private static long usedHeap() {
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
    }
}
