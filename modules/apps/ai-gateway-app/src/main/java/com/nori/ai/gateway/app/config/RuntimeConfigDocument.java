package com.nori.ai.gateway.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 단일 정본의 용량 입력을 읽습니다. 운영 환경의 실제 강제·수용성 판정은 활성화 준비와 구별합니다. */
public record RuntimeConfigDocument(Map<String, Object> gateway, Capacity capacity, TcDeployment tcDeployment,
        TcDatabase tcDatabase, TcTool tcTool, Relay relay, GatewayDatabase gatewayDatabase, int gatewayReplicas, int derivationVersion, int tcRuntimeContractVersion) {
    public record Capacity(int running, int queued, Duration queueWait, Duration lifetime) {}
    public record TcDeployment(int replicas, boolean autoscaling, int minimum, int maximum, int cpuTarget,
            int maxSurge, int maxUnavailable, int peak, Path evidenceFile, String evidenceSha256, String evidenceContentBase64) {}
    public record TcDatabase(long budget, int reserve, int connectionsPerTool, int minimumIdle) {}
    public record TcTool(int concurrentTotal, int queuedTotal, Duration queueWait) {}
    public record Relay(int reconnectMargin, int bufferBytes, long memoryBudget, long containerMemory,
            long existingMemoryReserve) {}
    public record GatewayDatabase(long budget, int peakInstances, int maximumPoolSize, int minimumIdle) {}

    public RuntimeConfigDocument { gateway = immutable(gateway); }

    public static RuntimeConfigDocument read(Path source) throws IOException { return read(source, false); }

    /** 생성물 지문은 입력 정합성만 나타내며 실제 환경의 활성화 권한을 부여하지 않습니다. */
    public static RuntimeConfigDocument readCandidate(Path source) throws IOException { return read(source, true); }
    public static RuntimeConfigDocument readActivation(Path source) throws IOException {return read(source,null);}

    private static RuntimeConfigDocument read(Path source, Boolean candidate) throws IOException {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setCodePointLimit(4 * 1024 * 1024);
        final Object parsed;
        try (var reader = Files.newBufferedReader(source, java.nio.charset.StandardCharsets.UTF_8)) {
            parsed = new Yaml(new SafeConstructor(options)).load(reader);
        } catch(org.yaml.snakeyaml.error.YAMLException malformed) { throw invalid("YAML 문법 또는 중복키 오류"); }
        var root=object(parsed);boolean generated=candidate==null?child(child(root,"ai"),"gateway").containsKey("runtime"):candidate;
        return decode(root,source,generated,generated);
    }
    static RuntimeConfigDocument fromGateway(Map<String,Object> gateway) throws IOException { return decode(Map.of("ai",Map.of("gateway",gateway)),Path.of(".").toAbsolutePath(),false,true); }
    private static RuntimeConfigDocument decode(Map<String,Object> root,Path source,boolean candidate,boolean stored) throws IOException {
        fields(root, "ai");
        var ai = child(root, "ai"); fields(ai, "gateway");
        var gateway = child(ai, "gateway");
        if (candidate) {
            var metadata = child(gateway, "runtime");
            fields(metadata, "configRevision", "normalizedSha256", "relayPayloadSha256", "peakEvidenceSha256", "activationRequiresFreshRuntimeVerification", "limit");
            gateway.remove("runtime");
            String actual = RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(gateway));
            String expectedRevision=actual;
            if(metadata.containsKey("limit")) {
                var limit=child(metadata,"limit");fields(limit,"baseRevision","targetRevision","formatVersion","desiredPools","baseSnapshot","targetSnapshot");
                if(integer(limit.get("formatVersion"),1)!=1)throw invalid("제한 전환 형식 불일치");
                expectedRevision=RuntimeConfigGenerator.limitRevision(digest(limit.get("baseRevision")),digest(limit.get("targetRevision")));
                object(limit.get("desiredPools")).values().forEach(value->number(value,0));
                RuntimeConfigGenerator.validateLimit(gateway,limit);
            }
            if (!actual.equals(digest(metadata.get("normalizedSha256"))) || !expectedRevision.equals(digest(metadata.get("configRevision")))
                    || !Boolean.TRUE.equals(metadata.get("activationRequiresFreshRuntimeVerification"))) throw invalid("생성 후보 지문·준비 상태 불일치");
            if(metadata.containsKey("relayPayloadSha256"))digest(metadata.get("relayPayloadSha256"));
            if(metadata.containsKey("peakEvidenceSha256"))digest(metadata.get("peakEvidenceSha256"));
        }
        fields(gateway, "systems", "documents", "classification", "search", "llm", "inference", "capacity",
                "deployment", "tcDeployment", "tcDatabase", "tcTool", "relay", "gatewayDatabase", "systemQuery", "derivationContractVersion", "tcRuntimeContractVersion");
        int derivation=gateway.containsKey("derivationContractVersion")?integer(gateway.get("derivationContractVersion"),1):stored?1:3;
        if(derivation>3||!stored&&derivation!=3)throw invalid("파생 계약 버전 불일치");
        int tcRuntimeVersion=gateway.containsKey("tcRuntimeContractVersion")?integer(gateway.get("tcRuntimeContractVersion"),1):stored?0:1;
        if(tcRuntimeVersion>1)throw invalid("TC 적용 계약 버전 불일치");
        validateExistingSettings(gateway);
        var cap = child(gateway, "capacity");
        fields(cap, "maxRunningJobs", "maxQueuedJobs", "queuedDepth", "generationConcurrency", "queueWaitLimit", "jobLifetimeLimit");
        Object queued = cap.containsKey("maxQueuedJobs") ? cap.get("maxQueuedJobs") : cap.get("queuedDepth");
        if (cap.containsKey("maxQueuedJobs") && cap.containsKey("queuedDepth")
                && number(cap.get("maxQueuedJobs"), 0) != number(cap.get("queuedDepth"), 0)) throw invalid("대기 정원 구·신 키 충돌");
        int running = integer(cap.get("maxRunningJobs"), 1);
        int waiting = integer(queued, 0);
        Math.addExact(running, waiting);
        Duration queueWait = duration(cap.get("queueWaitLimit"));
        Duration lifetime = duration(cap.get("jobLifetimeLimit"));
        if (cap.containsKey("generationConcurrency")) {
            int legacyGeneration = integer(cap.get("generationConcurrency"), 1);
            if (gateway.get("llm") instanceof Map<?, ?>) {
                var llm = child(gateway, "llm");
                if (llm.containsKey("generationConcurrency") && legacyGeneration != integer(llm.get("generationConcurrency"), 1))
                    throw invalid("생성 정원 구·신 키 충돌");
            } else if(gateway.containsKey("inference")) {
                var inference=child(gateway,"inference");var endpoints=list(child(inference,"generation").get("endpoints"));
                if(endpoints.size()!=1)throw invalid("복수 endpoint와 구 생성 정원의 의미 충돌");
                var endpoint=object(endpoints.getFirst());var group=child(child(inference,"resourceGroups"),text(endpoint.get("resourceGroup")));
                if(legacyGeneration!=Math.min(integer(endpoint.get("maxConcurrentRequests"),1),integer(group.get("maxConcurrentRequests"),1)))throw invalid("생성 정원 구·신 키 충돌");
            }
        }
        var deployment = child(gateway, "deployment"); fields(deployment, "replicas");
        int gatewayReplicas = integer(deployment.get("replicas"), 1);
        if(derivation==3){
            for(String key:List.of("tcDeployment","tcDatabase","tcTool","relay","tcRuntimeContractVersion"))
                if(gateway.containsKey(key))throw invalid("Gateway 설정에는 TC 배포·DB·중계 적용 조건을 넣을 수 없습니다");
            return new RuntimeConfigDocument(gateway,new Capacity(running,waiting,queueWait,lifetime),null,null,null,null,null,gatewayReplicas,3,0);
        }
        var tc = child(gateway, "tcDeployment");
        fields(tc, "replicas", "autoscaling", "rollout", "peakConcurrentPods", "peakBoundEvidence");
        var autoscaling = child(tc, "autoscaling");
        fields(autoscaling, "enabled", "minReplicas", "maxReplicas", "targetCPUUtilizationPercentage");
        boolean enabled = bool(autoscaling.get("enabled"));
        int replicas = integer(tc.get("replicas"), 1);
        int minimum = integer(autoscaling.get("minReplicas"), 1);
        int maximum = integer(autoscaling.get("maxReplicas"), 1);
        int cpu = integer(autoscaling.get("targetCPUUtilizationPercentage"), 1);
        if (minimum > maximum || cpu > 100 || enabled && (replicas < minimum || replicas > maximum)) throw invalid("TC HPA 범위 오류");
        var rollout = child(tc, "rollout"); fields(rollout, "maxSurge", "maxUnavailable");
        int surge = integer(rollout.get("maxSurge"), 0);
        int unavailable = integer(rollout.get("maxUnavailable"), 0);
        if (surge == 0 && unavailable == 0) throw invalid("교체가 진행될 수 없는 rollout");
        int peak = integer(tc.get("peakConcurrentPods"), 1);
        if (peak < Math.addExact(enabled ? maximum : replicas, surge)) throw invalid("선언한 peak가 배치 범위보다 작습니다");
        var evidence = child(tc, "peakBoundEvidence"); fields(evidence, "file", "sha256", "contentBase64");
        Path evidencePath=null; String evidenceContent=null;
        if(evidence.containsKey("contentBase64")) {
            if(!stored||tcRuntimeVersion!=1||evidence.containsKey("file"))throw invalid("peak 근거 본문은 생성 후보에만 허용합니다");
            evidenceContent=text(evidence.get("contentBase64"));
            if(evidenceContent.length()>1398104)throw invalid("peak 근거 본문 상한 초과");
            try {byte[] content=java.util.Base64.getDecoder().decode(evidenceContent);if(content.length>1048576||!java.util.Base64.getEncoder().encodeToString(content).equals(evidenceContent))throw invalid("peak 근거 본문 형식 오류");}
            catch(IllegalArgumentException malformed){throw invalid("peak 근거 본문 형식 오류");}
        } else evidencePath=source.toAbsolutePath().getParent().resolve(text(evidence.get("file"))).normalize();
        String evidenceSha = digest(evidence.get("sha256"));
        var database = child(gateway, "tcDatabase");
        fields(database, "connectionBudget", "existingWorkloadReservePerPod", "maxConnectionsPerTool", "minimumIdle");
        var tcDatabase = new TcDatabase(number(database.get("connectionBudget"), 1),
                integer(database.get("existingWorkloadReservePerPod"), 0), integer(database.get("maxConnectionsPerTool"), 1),
                integer(database.get("minimumIdle"), 0));
        var tool = child(gateway, "tcTool"); fields(tool, "maxConcurrentTotal", "maxQueuedTotal", "queueWaitLimit");
        var tcTool = new TcTool(integer(tool.get("maxConcurrentTotal"), 1), integer(tool.get("maxQueuedTotal"), 0),
                duration(tool.get("queueWaitLimit")));
        var relay = child(gateway, "relay");
        fields(relay, "reconnectMarginPerPod", "bufferBytesPerConnection", "memoryBudgetBytesPerPod",
                "containerMemoryBytesPerPod", "existingWorkloadReserveBytesPerPod", "rpcConnectionReservePerPod");
        var relayBudget = new Relay(integer(relay.get("reconnectMarginPerPod"), 0),
                integer(relay.get("bufferBytesPerConnection"), 1), number(relay.get("memoryBudgetBytesPerPod"), 1),
                number(relay.get("containerMemoryBytesPerPod"), 1), number(relay.get("existingWorkloadReserveBytesPerPod"), 0));
        var gwDatabase = child(gateway, "gatewayDatabase");
        fields(gwDatabase, "connectionBudget", "peakConcurrentInstances", "maximumPoolSize", "minimumIdle");
        var gatewayDatabase = new GatewayDatabase(number(gwDatabase.get("connectionBudget"), 1),
                integer(gwDatabase.get("peakConcurrentInstances"), 1), integer(gwDatabase.get("maximumPoolSize"), 1),
                integer(gwDatabase.get("minimumIdle"), 0));
        if (gatewayDatabase.peakInstances() < gatewayReplicas) throw invalid("Gateway peak가 replica보다 작습니다");
        return new RuntimeConfigDocument(gateway, new Capacity(running, waiting, queueWait, lifetime),
                new TcDeployment(replicas, enabled, minimum, maximum, cpu, surge, unavailable, peak, evidencePath, evidenceSha,evidenceContent),
                tcDatabase, tcTool, relayBudget, gatewayDatabase, gatewayReplicas,derivation,tcRuntimeVersion);
    }

    static Map<String, Object> child(Map<String, Object> source, String key) { return object(source.get(key)); }
    static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(key -> !(key instanceof String))) throw invalid("필수 설정 객체 누락·형식 오류");
        var copy = new LinkedHashMap<String, Object>();
        map.forEach((key, item) -> copy.put((String) key, item));
        return copy;
    }
    static void fields(Map<String, Object> source, String... names) {
        if (!Set.of(names).containsAll(source.keySet())) throw invalid("알 수 없는 설정 키");
    }
    static long number(Object value, long minimum) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)) throw invalid("정수 설정 형식 오류");
        long result = ((Number) value).longValue();
        if (result < minimum) throw invalid("정수 설정 범위 오류");
        return result;
    }
    static int integer(Object value, int minimum) { return Math.toIntExact(number(value, minimum)); }
    static boolean bool(Object value) { if (value instanceof Boolean flag) return flag; throw invalid("논리 설정 형식 오류"); }
    static String text(Object value) { if (value instanceof String text && !text.isBlank()) return text; throw invalid("필수 문자열 누락"); }
    static String digest(Object value) {
        String result = text(value);
        if (!result.matches("[a-fA-F0-9]{64}")) throw invalid("SHA-256 형식 오류");
        return result.toLowerCase(java.util.Locale.ROOT);
    }
    static Duration duration(Object value) {
        String text = text(value);
        final Duration result;
        try { result = text.matches("[0-9]+s") ? Duration.ofSeconds(Long.parseLong(text.substring(0, text.length() - 1))) : Duration.parse(text); }
        catch (RuntimeException failure) { throw invalid("기간 설정 형식 오류"); }
        if (result.isNegative() || result.isZero() || result.getNano() != 0) throw invalid("양의 정수 초가 필요합니다");
        result.toNanos();
        return result;
    }

    /** 시스템 ID·용어 키·JSON Schema 내부는 동적 데이터이며 그 바깥 설정 필드만 엄격히 검사합니다. */
    private static void validateExistingSettings(Map<String, Object> gateway) {
        if (gateway.containsKey("llm")) {
            var llm = child(gateway, "llm");
            fields(llm, "baseUrl", "generationModel", "embeddingModel", "temperature", "contextTokens", "requestTimeout",
                    "apiKeyFile", "tokenCounting", "budgets", "evidenceTokens", "generationConcurrency");
            if (llm.containsKey("baseUrl")) endpoint(llm.get("baseUrl"));
            if (llm.containsKey("tokenCounting")) {
                var counting = child(llm, "tokenCounting"); fields(counting, "mode", "tokenizerFile", "sha256", "template");
                if (counting.containsKey("template")) fields(child(counting, "template"), "systemPrefix", "userPrefix", "assistantPrefix",
                        "messageSuffix", "sameRoleSeparator", "mergeSameRole", "generationPrefix", "systemContentSuffix", "contentSuffix");
            }
            if (llm.containsKey("budgets")) validateBudgets(child(llm, "budgets"));
        }
        if (gateway.containsKey("inference")) {
            var inference = child(gateway, "inference"); fields(inference, "mode", "resourceGroups", "generation", "embedding", "profiles");
            if(!("disabled".equals(inference.get("mode"))&&inference.size()==1)){
            if (gateway.containsKey("llm")) throw invalid("구·신 추론 설정의 동시 사용은 명시 전환이 필요합니다");
            var groups = child(inference, "resourceGroups");
            var physical = new java.util.HashSet<String>();
            for (var group : groups.entrySet()) {
                var value = object(group.getValue()); fields(value, "maxConcurrentRequests", "physicalResourceId");
                integer(value.get("maxConcurrentRequests"), 1);
                if (!physical.add(text(value.get("physicalResourceId")))) throw invalid("같은 물리 자원의 잘못된 자원 그룹 분리");
            }
            var profiles = child(inference, "profiles"); fields(profiles, "generation", "embedding");
            var destinations=new java.util.HashMap<String,String>();
            for (String role : List.of("generation", "embedding")) {
                var roleProfiles = child(profiles, role);
                for (var profile : roleProfiles.entrySet()) validateProfile(role, profile.getKey(), object(profile.getValue()));
                var settings = child(inference, role); fields(settings, "modelProfile", "endpoints");
                if (!roleProfiles.containsKey(text(settings.get("modelProfile")))) throw invalid("등록되지 않은 모델 프로필 참조");
                var ids = new java.util.HashSet<String>();
                for (Object endpoint : list(settings.get("endpoints"))) {
                    var value = object(endpoint);
                    fields(value, "id", "baseUrl", "resourceGroup", "maxConcurrentRequests", "apiKeyFile", "trustStoreFile", "trustStorePasswordFile");
                    if (!ids.add(text(value.get("id"))) || !groups.containsKey(text(value.get("resourceGroup")))) throw invalid("중복 endpoint 또는 미등록 자원 그룹");
                    endpoint(value.get("baseUrl")); integer(value.get("maxConcurrentRequests"), 1);
                    var uri=java.net.URI.create(text(value.get("baseUrl")));String destination=uri.getScheme()+"://"+uri.getHost().toLowerCase(java.util.Locale.ROOT)+":"+(uri.getPort()<0?(uri.getScheme().equals("https")?443:80):uri.getPort());
                    String group=text(value.get("resourceGroup"));String previous=destinations.putIfAbsent(destination,group);
                    if(previous!=null&&!previous.equals(group))throw invalid("동일 물리 목적지의 자원 그룹 분리");
                    for(String reference:List.of("apiKeyFile","trustStoreFile","trustStorePasswordFile"))if(value.containsKey(reference))text(value.get(reference));
                }
            }
        }
            }
        if (gateway.containsKey("documents")) fields(child(gateway, "documents"), "s3Endpoint", "accessKeyFile", "secretKeyFile", "maxFileBytes", "childMaxChars", "parentMaxChars", "headingMaxChars");
        if (gateway.containsKey("classification")) fields(child(gateway, "classification"), "historyPairs");
        if (gateway.containsKey("search")) fields(child(gateway, "search"), "semanticCandidates", "keywordCandidates", "identifierCandidates", "rrfK", "evidenceLimit", "verifiedCandidates", "verifiedMinCosine", "minSemanticCosine", "coreTermLimit", "retryCount", "cpuParallelism", "maxQueuedSearches");
        if(gateway.containsKey("search")){var search=child(gateway,"search");if(search.containsKey("cpuParallelism"))integer(search.get("cpuParallelism"),1);if(search.containsKey("maxQueuedSearches"))integer(search.get("maxQueuedSearches"),0);}
        if (!gateway.containsKey("systems")) return;
        for (Object entry : child(gateway, "systems").values()) {
            var system = object(entry);
            fields(system, "issuer", "serviceTokenSha256File", "actorJwksFile", "reviewPermission", "backendUrl", "gatewayTokenFile",
                    "intents", "tools", "documents", "apps", "traces", "repositories", "glossary", "classificationExamples");
            for (var section : Map.of(
                    "intents", List.of("id", "description", "toolIds", "subjectRequired", "subjectKind", "periodRequirement", "taskType", "documentSearch", "answerTable", "documentKeys", "documentQuery", "documentQuoteOverview"),
                    "classificationExamples", List.of("question", "needs"),
                    "tools", List.of("id", "description", "inputSchema", "outputSchema", "requiredPermissions", "timeoutMs", "authenticatedSelf"),
                    "documents", List.of("bucket", "prefix", "requiredPermissions"), "apps", List.of("name", "namespace", "requiredPermissions"),
                    "traces", List.of("service", "namespace", "requiredPermissions"), "repositories", List.of("projectId", "ref", "pathPrefix", "requiredPermissions")).entrySet())
                if (system.containsKey(section.getKey())) for (Object item : list(system.get(section.getKey()))) fields(object(item), section.getValue().toArray(String[]::new));
        }
    }

    private static void validateProfile(String role, String id, Map<String, Object> profile) {
        if (role.equals("generation")) {
            fields(profile, "revision", "serverModel", "transport", "responseFormat", "contextTokens", "evidenceTokens", "budgets", "temperature", "requestTimeout", "tokenizer", "chatTemplate", "usage");
            validateBudgets(child(profile, "budgets"));
            asset(child(profile, "tokenizer")); asset(child(profile, "chatTemplate"));
            var usage = child(profile, "usage"); fields(usage, "promptTokensOffset", "verificationCases"); asset(child(usage, "verificationCases"));
            generationProfile(id, profile);
        } else {
            fields(profile, "revision", "serverModel", "embeddingSpaceId", "dimensions", "preprocessingVersion", "maxBatchSize", "maxInputBytes", "requestTimeout");
            integer(profile.get("dimensions"), 1); integer(profile.get("maxBatchSize"), 1); integer(profile.get("maxInputBytes"), 1);
            embeddingProfile(id, profile);
        }
        digest(profile.get("revision")); text(profile.get("serverModel")); duration(profile.get("requestTimeout"));
    }
    private static void validateBudgets(Map<String, Object> budgets) {
        fields(budgets, "classify", "compose");
        for (Object value : budgets.values()) fields(object(value), "inputTokens", "answerTokens", "thinkingTokens", "reserveTokens");
    }
    private static void asset(Map<String, Object> asset) { fields(asset, "file", "sha256"); text(asset.get("file")); digest(asset.get("sha256")); }

    public Map<String, com.nori.ai.gateway.core.llm.ModelProfile> generationProfiles() {
        if (!gateway.containsKey("inference")) return Map.of();
        var result = new LinkedHashMap<String, com.nori.ai.gateway.core.llm.ModelProfile>();
        child(child(child(gateway, "inference"), "profiles"), "generation").forEach((id, value) -> result.put(id, generationProfile(id, object(value))));
        return Map.copyOf(result);
    }
    public Map<String, com.nori.ai.gateway.core.llm.EmbeddingProfile> embeddingProfiles() {
        if (!gateway.containsKey("inference")) return Map.of();
        var result = new LinkedHashMap<String, com.nori.ai.gateway.core.llm.EmbeddingProfile>();
        child(child(child(gateway, "inference"), "profiles"), "embedding").forEach((id, value) -> result.put(id, embeddingProfile(id, object(value))));
        return Map.copyOf(result);
    }
    private static com.nori.ai.gateway.core.llm.ModelProfile generationProfile(String id, Map<String, Object> profile) {
        return com.nori.ai.gateway.core.llm.ModelProfileDocument.generation(id, profile);
    }
    private static com.nori.ai.gateway.core.llm.EmbeddingProfile embeddingProfile(String id, Map<String, Object> profile) {
        return com.nori.ai.gateway.core.llm.ModelProfileDocument.embedding(id, profile);
    }
    private static List<?> list(Object value) { if (value instanceof List<?> list) return list; throw invalid("설정 목록 형식 오류"); }
    private static void endpoint(Object value) {
        final java.net.URI uri;
        try { uri = java.net.URI.create(text(value)); } catch (RuntimeException failure) { throw invalid("endpoint 주소 형식 오류"); }
        if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawPath().isBlank()
                || uri.getRawPath().endsWith("/") || uri.getRawPath().contains("..") || uri.getPort() > 65535)
            throw invalid("endpoint 주소 계약 오류");
    }
    private static Map<String, Object> immutable(Map<String, Object> source) {
        var result = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> result.put(key, freeze(value)));
        return java.util.Collections.unmodifiableMap(result);
    }
    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?>) return immutable(object(value));
        if (value instanceof List<?> list) return list.stream().map(RuntimeConfigDocument::freeze).toList();
        return value;
    }
    static IllegalArgumentException invalid(String reason) { return new IllegalArgumentException("런타임 설정 오류: " + reason); }
}
