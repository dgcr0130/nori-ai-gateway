package com.nori.ai.gateway.app.config;

import static com.nori.ai.gateway.app.config.RuntimeConfigDocument.*;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

/** 검증된 산술과 같은 정본에서 배포 후보를 생성하며 이 명령 자체는 설정을 활성화하지 않습니다. */
public final class RuntimeConfigGenerator {
    public record Allocation(int hikariMaximum, int hikariMinimumIdle, int toolsPerPod, int queuedToolsPerPod,
            int sseConnectionsPerPod, int rpcConnectionsPerPod, long bufferBytesPerPod) {}
    public record Generated(String revision, String normalizedSha256, String relayPayloadSha256,
            Allocation allocation, Map<String, Object> gateway, Map<String, Object> relay, Map<String, Object> helm) {}

    private RuntimeConfigGenerator() {}

    public static Allocation allocate(RuntimeConfigDocument input) {
        if(input.derivationVersion()==3)return new Allocation(0,0,0,0,0,0,0);
        var deployment = input.tcDeployment(); var database = input.tcDatabase(); var tools = input.tcTool();
        int peak = deployment.peak();
        long pool = database.budget() / peak;
        if (pool <= database.reserve() || pool > Integer.MAX_VALUE) throw invalid("TC 기존 업무 보장분 또는 풀 예산 부족");
        long concurrent = Math.min((long) tools.concurrentTotal() / peak, (pool - database.reserve()) / database.connectionsPerTool());
        if (concurrent < 1 || database.minimumIdle() > pool) throw invalid("TC 업무 정원 또는 idle 예산 부족");
        int queued = tools.queuedTotal() / peak;
        if (Math.addExact(concurrent, queued) < input.capacity().running()) throw invalid("TC 편중 시 정상 업무 질문을 수용할 수 없습니다");
        long existing = Math.multiplyExact((long) peak, database.reserve());
        long ai = Math.multiplyExact(Math.multiplyExact((long) peak, concurrent), database.connectionsPerTool());
        if (Math.multiplyExact((long) peak, pool) > database.budget()
                || Math.multiplyExact((long) peak, concurrent) > tools.concurrentTotal()
                || ai > Math.subtractExact(database.budget(), existing)) throw invalid("TC 합산 예산 초과");
        int sse = Math.addExact(Math.addExact(input.capacity().running(), input.capacity().queued()), input.relay().reconnectMargin());
        var relayInput = child(input.gateway(), "relay");
        int rpcReserve = relayInput.containsKey("rpcConnectionReservePerPod") ? integer(relayInput.get("rpcConnectionReservePerPod"), 0) : 0;
        int rpc = Math.addExact(Math.addExact(input.capacity().running(), input.capacity().queued()), rpcReserve);
        long controlBuffer=Math.max(512,Math.min(65536,input.relay().bufferBytes()));
        long buffers=Math.addExact(Math.multiplyExact(Math.addExact((long)sse,rpc),input.relay().bufferBytes()),Math.addExact(Math.multiplyExact(controlBuffer,3),16384));
        buffers=Math.addExact(buffers,Math.multiplyExact(Math.addExact(concurrent,queued),65536L+4096L));
        buffers=Math.addExact(buffers,Math.multiplyExact(concurrent,2097152L));
        if(input.derivationVersion()==1)buffers=Math.multiplyExact(Math.addExact(Math.addExact((long)sse,rpc),queued),input.relay().bufferBytes());
        if (buffers > input.relay().memoryBudget()
                || Math.addExact(input.relay().memoryBudget(), input.relay().existingMemoryReserve()) > input.relay().containerMemory())
            throw invalid("TC 연결·대기 버퍼 메모리 예산 부족");
        var gateway = input.gatewayDatabase();
        if (gateway.minimumIdle() > gateway.maximumPoolSize()
                || Math.multiplyExact((long) gateway.peakInstances(), gateway.maximumPoolSize()) > gateway.budget())
            throw invalid("Gateway DB 풀 합산 예산 초과");
        return new Allocation(Math.toIntExact(pool), database.minimumIdle(), Math.toIntExact(concurrent), queued, sse, rpc, buffers);
    }

    public static Generated generate(RuntimeConfigDocument input) throws IOException {
        if(input.derivationVersion()==3)return gatewayOnly(input);
        Allocation allocation = allocate(input);
        final byte[] evidence;
        if(input.tcDeployment().evidenceFile()==null)evidence=java.util.Base64.getDecoder().decode(input.tcDeployment().evidenceContentBase64());
        else try(var stream=Files.newInputStream(input.tcDeployment().evidenceFile())){evidence=stream.readNBytes(1048577);}
        if(evidence.length>1048576)throw invalid("peak 근거 본문 상한 초과");
        if (!hash(evidence).equals(input.tcDeployment().evidenceSha256())) throw invalid("peak 근거 자료 해시 불일치");
        var peakEvidence = object(SchemaContracts.JSON.readValue(evidence, Map.class));
        fields(peakEvidence, "schemaVersion", "peakConcurrentPods", "namespace", "deployment", "scopeSha256", "assurance");
        if (integer(peakEvidence.get("schemaVersion"), 1) != 1
                || integer(peakEvidence.get("peakConcurrentPods"), 1) != input.tcDeployment().peak()
                || !"tc".equals(peakEvidence.get("namespace")) || !"tc-ui-backend".equals(peakEvidence.get("deployment"))
                || !"ENFORCED_WITH_OLD_EXECUTOR_FENCING".equals(peakEvidence.get("assurance")))
            throw invalid("강제 peak 근거의 범위·종류 불일치");
        digest(peakEvidence.get("scopeSha256"));
        var normalized = new LinkedHashMap<>(input.gateway());
        if(input.derivationVersion()==2)normalized.put("derivationContractVersion",2);
        if(input.tcRuntimeContractVersion()==1)normalized.put("tcRuntimeContractVersion",1);
        var normalizedDeployment = new LinkedHashMap<>(child(normalized, "tcDeployment"));
        normalizedDeployment.put("peakBoundEvidence", input.tcRuntimeContractVersion()==1
                ?Map.of("contentBase64",java.util.Base64.getEncoder().encodeToString(evidence),"sha256",input.tcDeployment().evidenceSha256())
                :Map.of("file",input.tcDeployment().evidenceFile().toString(),"sha256",input.tcDeployment().evidenceSha256()));
        normalized.put("tcDeployment", normalizedDeployment);
        normalized.put("capacity", Map.of("maxRunningJobs", input.capacity().running(), "maxQueuedJobs", input.capacity().queued(),
                "queueWaitLimit", input.capacity().queueWait().toString(), "jobLifetimeLimit", input.capacity().lifetime().toString()));
        String contentSha = hash(bytes(normalized));
        String revision = contentSha;
        var relayPayload = new LinkedHashMap<>(Map.<String, Object>of(
                "sse", Map.of("maxConnections", allocation.sseConnectionsPerPod(), "bufferBytesPerConnection", input.relay().bufferBytes(),
                        "lifetime", input.capacity().lifetime().toString()),
                "rpc", Map.of("maxConnections", allocation.rpcConnectionsPerPod(), "bufferBytesPerConnection", input.relay().bufferBytes()),
                "tool", Map.of("maxConcurrent", allocation.toolsPerPod(), "maxQueued", allocation.queuedToolsPerPod(),
                        "queueWaitLimit", input.tcTool().queueWait().toString(),"requestBytesPerConnection",65536,"responseBytesPerExecution",1048576),
                "control",Map.of("protocolVersion",1,"queryProtocolVersion",2,"maxConnections",1,"reservedBytesPerConnection",3*Math.max(512,Math.min(65536,input.relay().bufferBytes()))+16384,"bufferBytesPerConnection",Math.max(512,Math.min(65536,input.relay().bufferBytes())),"metadataBytesPerCall",4096,"requestTimeoutMillis",Math.max(1,Math.min(2000,input.tcTool().queueWait().toMillis()))),
                "database", Map.of("maximumPoolSize", allocation.hikariMaximum(), "minimumIdle", allocation.hikariMinimumIdle())));
        if(input.derivationVersion()==1){
            relayPayload.remove("control");relayPayload.put("tool",Map.of("maxConcurrent",allocation.toolsPerPod(),"maxQueued",allocation.queuedToolsPerPod(),"queueWaitLimit",input.tcTool().queueWait().toString()));
        }
        String relaySha = hash(bytes(relayPayload));
        var metadata = Map.<String, Object>of("configRevision", revision, "normalizedSha256", contentSha, "relayPayloadSha256", relaySha,
                "peakEvidenceSha256", input.tcDeployment().evidenceSha256(), "activationRequiresFreshRuntimeVerification", true);
        normalized.put("runtime", metadata);
        var integration = new LinkedHashMap<>(relayPayload); integration.put("runtime", metadata);
        var tcRuntime = Map.<String,Object>of("schemaVersion",1,"peakConcurrentPods",input.tcDeployment().peak(),
                "connectionBudget",input.tcDatabase().budget(),"existingWorkloadReservePerPod",input.tcDatabase().reserve(),
                "maxConnectionsPerTool",input.tcDatabase().connectionsPerTool(),"maxConcurrentToolsTotal",input.tcTool().concurrentTotal(),
                "toolConcurrentPerPod",allocation.toolsPerPod(),"relayPayloadSha256",relaySha,"peakEvidenceSha256",input.tcDeployment().evidenceSha256());
        var relay = new LinkedHashMap<String,Object>(Map.of("nori", Map.of("ai", Map.of("integration", integration)),
                "spring", Map.of("datasource", Map.of("hikari", Map.of("maximum-pool-size", allocation.hikariMaximum(), "minimum-idle", allocation.hikariMinimumIdle())))));
        if(input.tcRuntimeContractVersion()==1)relay.put("tc",Map.of("ai",Map.of("runtime",tcRuntime)));
        var tcDeployment = input.tcDeployment();
        var tcValues = new LinkedHashMap<String, Object>();
        if (!tcDeployment.autoscaling()) tcValues.put("replicaCount", tcDeployment.replicas());
        tcValues.put("strategy", Map.of("type", "RollingUpdate", "rollingUpdate", Map.of("maxSurge", tcDeployment.maxSurge(), "maxUnavailable", tcDeployment.maxUnavailable())));
        var helm = Map.<String, Object>of("app", tcValues,
                "autoscaling", Map.of("enabled", tcDeployment.autoscaling(), "minReplicas", tcDeployment.minimum(),
                        "maxReplicas", tcDeployment.maximum(), "targetCPUUtilizationPercentage", tcDeployment.cpuTarget()),
                "datasource", Map.of("hikari", Map.of("maximumPoolSize", allocation.hikariMaximum(), "minimumIdle", allocation.hikariMinimumIdle())),
                "aiRuntime", metadata);
        return new Generated(revision, contentSha, relaySha, allocation, Map.of("ai", Map.of("gateway", normalized)), relay, helm);
    }

    /** Gateway 정원은 하류의 배포·풀 변경과 독립입니다. 하류 송신만 별도 유한 정원으로 제한합니다. */
    private static Generated gatewayOnly(RuntimeConfigDocument input) {
        var normalized=new LinkedHashMap<>(input.gateway());normalized.put("derivationContractVersion",3);
        normalized.put("capacity",Map.of("maxRunningJobs",input.capacity().running(),"maxQueuedJobs",input.capacity().queued(),
            "queueWaitLimit",input.capacity().queueWait().toString(),"jobLifetimeLimit",input.capacity().lifetime().toString()));
        var systems=child(normalized,"systems");var declared=normalized.containsKey("systemQuery")?child(normalized,"systemQuery"):Map.<String,Object>of();
        if(!systems.keySet().containsAll(declared.keySet()))throw invalid("등록되지 않은 업무 송신 설정입니다");
        var queries=new TreeMap<String,Object>();
        systems.forEach((id,config)->{var system=object(config);if(system.get("tools") instanceof List<?> tools&&!tools.isEmpty()){
            var query=declared.containsKey(id)?object(declared.get(id)):Map.<String,Object>of();fields(query,"protocolVersion","maxConcurrentRequestsPerInstance","maxQueuedRequestsPerInstance","queueWaitLimit");
            int protocol=query.containsKey("protocolVersion")?integer(query.get("protocolVersion"),1):1;
            if(protocol>2)throw invalid("지원하지 않는 업무 protocol입니다");
            int concurrent=query.containsKey("maxConcurrentRequestsPerInstance")?integer(query.get("maxConcurrentRequestsPerInstance"),1):8;
            int queued=query.containsKey("maxQueuedRequestsPerInstance")?integer(query.get("maxQueuedRequestsPerInstance"),0):Math.multiplyExact(Math.addExact(input.capacity().running(),input.capacity().queued()),com.nori.ai.gateway.core.workflow.ToolCallBudget.TOTAL);
            Math.addExact(concurrent,queued);
            var wait=query.containsKey("queueWaitLimit")?duration(query.get("queueWaitLimit")):java.time.Duration.ofSeconds(60);
            queries.put(id,Map.of("protocolVersion",protocol,"maxConcurrentRequestsPerInstance",concurrent,"maxQueuedRequestsPerInstance",queued,"queueWaitLimit",wait.toString()));
        }});
        normalized.put("systemQuery",queries);
        String hash=hash(bytes(normalized)),empty=hash(bytes(Map.of()));
        normalized.put("runtime",Map.of("configRevision",hash,"normalizedSha256",hash,"activationRequiresFreshRuntimeVerification",true));
        return new Generated(hash,hash,empty,allocate(input),Map.of("ai",Map.of("gateway",normalized)),Map.of(),Map.of("app",Map.of("replicaCount",input.gatewayReplicas())));
    }

    /** 제한 후보는 기존 TC payload·업무/모델 참조를 유지합니다. 활성 CAS·접수 gate·drain은 P08의 책임입니다. */
    public static Generated limit(Generated current,Generated target) {
        var gateway=new LinkedHashMap<>(child(child(current.gateway(),"ai"),"gateway"));gateway.remove("runtime");
        var targetGateway=child(child(target.gateway(),"ai"),"gateway");
        var capacity=new LinkedHashMap<>(child(gateway,"capacity"));var requested=child(targetGateway,"capacity");
        capacity.put("maxRunningJobs",Math.min(integer(capacity.get("maxRunningJobs"),1),integer(requested.get("maxRunningJobs"),1)));
        capacity.put("maxQueuedJobs",Math.min(integer(capacity.get("maxQueuedJobs"),0),integer(requested.get("maxQueuedJobs"),0)));gateway.put("capacity",capacity);
        String revision=limitRevision(current.revision(),target.revision());String normalized=hash(bytes(gateway));
        var desired=pools(gateway);var requestedPools=pools(targetGateway);desired.replaceAll((key,value)->Math.min(value,requestedPools.getOrDefault(key,0L)));
        var metadata=new LinkedHashMap<>(child(child(child(current.gateway(),"ai"),"gateway"),"runtime"));
        metadata.put("configRevision",revision);metadata.put("normalizedSha256",normalized);
        var baseSnapshot=new LinkedHashMap<>(child(child(current.gateway(),"ai"),"gateway"));baseSnapshot.remove("runtime");
        var targetSnapshot=new LinkedHashMap<>(targetGateway);targetSnapshot.remove("runtime");
        if(!hash(bytes(baseSnapshot)).equals(current.revision())||!hash(bytes(targetSnapshot)).equals(target.revision()))throw invalid("제한 후보의 원천은 일반 정본 revision이어야 합니다");
        metadata.put("limit",Map.of("baseRevision",current.revision(),"targetRevision",target.revision(),"formatVersion",1,"desiredPools",desired,"baseSnapshot",baseSnapshot,"targetSnapshot",targetSnapshot));gateway.put("runtime",metadata);
        var integration=new LinkedHashMap<>(child(child(child(current.relay(),"nori"),"ai"),"integration"));integration.put("runtime",metadata);
        var relay=new LinkedHashMap<>(current.relay());relay.put("nori",Map.of("ai",Map.of("integration",integration)));
        var helm=new LinkedHashMap<>(current.helm());helm.put("aiRuntime",metadata);
        return new Generated(revision,normalized,current.relayPayloadSha256(),current.allocation(),Map.of("ai",Map.of("gateway",gateway)),relay,helm);
    }
    static String limitRevision(String base,String target) { digest(base);digest(target);return hash(bytes(Map.of("baseRevision",base,"targetRevision",target,"formatVersion",1))); }
    static Generated limitedFromMetadata(Map<String,Object> limit) throws IOException {
        var base=object(limit.get("baseSnapshot"));var target=object(limit.get("targetSnapshot"));
        if(!hash(bytes(base)).equals(limit.get("baseRevision"))||!hash(bytes(target)).equals(limit.get("targetRevision")))throw invalid("제한 원천 내용 지문 불일치");
        return limit(generate(RuntimeConfigDocument.fromGateway(base)),generate(RuntimeConfigDocument.fromGateway(target)));
    }
    static void validateLimit(Map<String,Object> gateway,Map<String,Object> metadata) throws IOException {
        var expected=limitedFromMetadata(metadata);var expectedGateway=new LinkedHashMap<>(child(child(expected.gateway(),"ai"),"gateway"));
        var expectedLimit=child(child(expectedGateway,"runtime"),"limit");expectedGateway.remove("runtime");
        if(!java.util.Arrays.equals(bytes(expectedGateway),bytes(gateway))||!java.util.Arrays.equals(bytes(expectedLimit),bytes(metadata)))throw invalid("제한 desired·참조·원천 불일치");
    }
    static Map<String,Long> pools(Map<String,Object> gateway) {
        var result=new TreeMap<String,Long>();var capacity=child(gateway,"capacity");long n=number(capacity.get("maxRunningJobs"),1),q=number(capacity.get("maxQueuedJobs"),0);
        result.put("JOB",n);result.put("ADMISSION",Math.addExact(n,q));
        if(gateway.containsKey("inference")) {
            var inference=child(gateway,"inference");child(inference,"resourceGroups").forEach((id,value)->result.put("GROUP:"+id,number(object(value).get("maxConcurrentRequests"),1)));
            for(String role:List.of("generation","embedding"))for(Object endpoint:(List<?>)child(inference,role).get("endpoints")){var value=object(endpoint);result.put("ENDPOINT:"+text(value.get("id")),number(value.get("maxConcurrentRequests"),1));}
        }
        return result;
    }

    /** 후보 4개를 먼저 완성하고 디렉터리를 교체합니다. 같은 후보는 재사용하고 사용자 파일은 보존합니다. */
    public static void write(Generated output, Path directory) throws IOException {
        var options = new DumperOptions(); options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        var yaml = new Yaml(options);
        Map<String, String> files = Map.of("gateway.yaml", yaml.dump(ordered(output.gateway())),
                "relay.yaml", yaml.dump(ordered(output.relay())), "helm-values.yaml", yaml.dump(ordered(output.helm())),
                "revision.txt", output.revision() + "\n");
        Path target = directory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(target)) throw invalid("산출 경로의 링크는 교체할 수 없습니다");
        boolean exists = Files.exists(target);
        if (exists) {
            if (!Files.isDirectory(target)) throw invalid("산출 경로가 디렉터리가 아닙니다");
            if (!target.toRealPath().equals(target)) throw invalid("기존 산출 경로의 reparse 대상은 교체할 수 없습니다");
            try (var entries = Files.list(target)) {
                if (!entries.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet()).equals(files.keySet()))
                    throw invalid("기존 사용자 파일이 있는 산출 경로");
            }
            boolean same = true;
            for (var file : files.entrySet()) same &= Files.isRegularFile(target.resolve(file.getKey()), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(target.resolve(file.getKey()), StandardCharsets.UTF_8).equals(file.getValue());
            if (same) return;
            requireOwnedBundle(target, yaml);
        }
        Path parent = target.getParent(); Files.createDirectories(parent);
        if (!parent.toRealPath().equals(parent)) throw invalid("산출 부모 경로의 링크는 허용하지 않습니다");
        Path prepared = Files.createTempDirectory(parent, ".aigw-runtime-prepared-");
        Path previous = parent.resolve(".aigw-runtime-previous-" + java.util.UUID.randomUUID());
        boolean movedPrevious = false;
        try {
            for (var file : files.entrySet()) Files.writeString(prepared.resolve(file.getKey()), file.getValue(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            if (exists) { Files.move(target, previous, java.nio.file.StandardCopyOption.ATOMIC_MOVE); movedPrevious = true; }
            try { Files.move(prepared, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (IOException failure) {
                if (movedPrevious) Files.move(previous, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                throw failure;
            }
            if (movedPrevious) removeOwnedFiles(previous, files.keySet());
        } finally {
            if (Files.exists(prepared)) removeOwnedFiles(prepared, files.keySet());
        }
    }

    private static void requireOwnedBundle(Path directory, Yaml yaml) throws IOException {
        // metadata만 남긴 수동 편집도 소유 산출물로 오인하지 않도록 전체 묶음을 재산출해 대조합니다.
        var document=RuntimeConfigDocument.readCandidate(directory.resolve("gateway.yaml"));
        var options=new org.yaml.snakeyaml.LoaderOptions();options.setAllowDuplicateKeys(false);options.setMaxAliasesForCollections(0);
        var persisted=object(new Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(Files.readString(directory.resolve("gateway.yaml"),StandardCharsets.UTF_8)));
        var runtime=child(child(child(persisted,"ai"),"gateway"),"runtime");
        var previous=runtime.containsKey("limit")?limitedFromMetadata(child(runtime,"limit")):generate(document);
        var expected=Map.of("gateway.yaml",yaml.dump(ordered(previous.gateway())),"relay.yaml",yaml.dump(ordered(previous.relay())),
                "helm-values.yaml",yaml.dump(ordered(previous.helm())),"revision.txt",previous.revision()+"\n");
        for(var item:expected.entrySet())if(!Files.isRegularFile(directory.resolve(item.getKey()),java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ||!Files.readString(directory.resolve(item.getKey()),StandardCharsets.UTF_8).equals(item.getValue()))throw invalid("기존 산출 묶음 내용·소유 지문 불일치");
    }
    private static void removeOwnedFiles(Path directory, java.util.Set<String> names) throws IOException {
        for (String name : names) Files.deleteIfExists(directory.resolve(name));
        Files.delete(directory);
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw invalid("정본과 출력 경로 두 개가 필요합니다");
        write(generate(RuntimeConfigDocument.read(Path.of(args[0]))), Path.of(args[1]));
    }

    static byte[] bytes(Object value) { return SchemaContracts.JSON.writeValueAsBytes(ordered(value)); }
    static String hash(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다", impossible); }
    }
    private static Object ordered(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>(); map.forEach((key, item) -> sorted.put(key.toString(), ordered(item))); return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(RuntimeConfigGenerator::ordered).toList();
        return value;
    }
}
