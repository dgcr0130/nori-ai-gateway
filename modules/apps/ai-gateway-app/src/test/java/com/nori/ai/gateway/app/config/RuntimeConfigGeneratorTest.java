package com.nori.ai.gateway.app.config;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeConfigGeneratorTest {
    @TempDir Path directory;
    @org.junit.jupiter.api.BeforeEach void recordOwnedTemporaryDirectory(){System.out.println("P08_TEMP_DIRECTORY="+directory.toAbsolutePath());}

    @Test void generatedProofTravelsWithTheCandidateAndDoesNotUseTheRenderHostPath() throws Exception {
        String text=source(5,20);var generated=RuntimeConfigGenerator.generate(read(text));
        Path elsewhere=Files.createDirectory(directory.resolve("other-host"));
        Files.writeString(elsewhere.resolve("proof.json"),peakEvidence());
        Path source=elsewhere.resolve("source.yaml");Files.writeString(source,text.replace("file: peak.json","file: proof.json"));
        assertThat(RuntimeConfigGenerator.generate(readStored(source))).isEqualTo(generated);
        Path output=elsewhere.resolve("artifact");RuntimeConfigGenerator.write(generated,output);
        Files.delete(directory.resolve("peak.json"));Files.delete(elsewhere.resolve("proof.json"));
        assertThat(RuntimeConfigGenerator.generate(RuntimeConfigDocument.readCandidate(output.resolve("gateway.yaml")))).isEqualTo(generated);
        String candidate=Files.readString(output.resolve("gateway.yaml"));
        assertThat(candidate).doesNotContain(directory.resolve("peak.json").toString()).contains("contentBase64:","tcRuntimeContractVersion: 1");
        assertThat(generated.relay().toString()).contains("connectionBudget=160","peakConcurrentPods=8");
        Files.writeString(output.resolve("gateway.yaml"),candidate.replace(java.util.Base64.getEncoder().encodeToString(peakEvidence().getBytes(java.nio.charset.StandardCharsets.UTF_8)),"e30="));
        assertThatThrownBy(()->RuntimeConfigDocument.readCandidate(output.resolve("gateway.yaml"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void proofSizeAndEncodingAreRejectedBeforeADeployableCandidateCanBeProduced() throws Exception {
        String text=source(5,20);
        byte[] oversized=new byte[1048577];java.util.Arrays.fill(oversized,(byte)' ');
        Files.write(directory.resolve("peak.json"),oversized);
        var huge=read(text.replace(sha(peakEvidence()),RuntimeConfigGenerator.hash(oversized)));
        assertThatThrownBy(()->RuntimeConfigGenerator.generate(huge)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("상한");
        byte[] invalidUtf8={(byte)0xff};Files.write(directory.resolve("peak.json"),invalidUtf8);
        var malformed=read(text.replace(sha(peakEvidence()),RuntimeConfigGenerator.hash(invalidUtf8)));
        assertThatThrownBy(()->RuntimeConfigGenerator.generate(malformed)).isInstanceOf(RuntimeException.class);
        var good=RuntimeConfigGenerator.generate(read(source(5,20)));
        var gateway=new java.util.LinkedHashMap<>(RuntimeConfigDocument.child(RuntimeConfigDocument.child(good.gateway(),"ai"),"gateway"));gateway.remove("runtime");
        var deployment=new java.util.LinkedHashMap<>(RuntimeConfigDocument.child(gateway,"tcDeployment"));
        deployment.put("peakBoundEvidence",Map.of("contentBase64","!!!!","sha256",sha(peakEvidence())));gateway.put("tcDeployment",deployment);
        assertThatThrownBy(()->RuntimeConfigDocument.fromGateway(gateway)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void fiveTenAndHundredUseTheSameConservativePeakAllocationAndKeepActivationUnverified() throws Exception {
        for (int running : new int[]{5, 10, 100}) {
            var input = read(source(running, 20));
            var output = RuntimeConfigGenerator.generate(input);
            assertThat(output.allocation().hikariMaximum()).isEqualTo(20);
            assertThat(output.allocation().toolsPerPod()).isEqualTo(10);
            assertThat(output.allocation().sseConnectionsPerPod()).isEqualTo(running + 25);
            assertThat(output.allocation().rpcConnectionsPerPod()).isEqualTo(running + 20);
            long expected=(2L*running+45)*1024+3*1024+16384+135L*(65536+4096)+10L*2097152;
            assertThat(output.allocation().bufferBytesPerPod()).isEqualTo(expected);
            var integration=RuntimeConfigDocument.child(RuntimeConfigDocument.child(RuntimeConfigDocument.child(output.relay(),"nori"),"ai"),"integration");
            assertThat(((Map<?,?>)integration.get("control")).get("maxConnections")).isEqualTo(1);
            assertThat(output.revision()).matches("[0-9a-f]{64}");
            assertThat(output.helm().toString()).doesNotContain("replicaCount");
            assertThat(((Map<?, ?>) output.helm().get("aiRuntime")).get("activationRequiresFreshRuntimeVerification")).isEqualTo(true);
            Path target = directory.resolve("generated-" + running);
            RuntimeConfigGenerator.write(output, target);
            try (var files = Files.list(target)) {
                assertThat(files.map(path -> path.getFileName().toString()).toList())
                        .containsExactlyInAnyOrder("gateway.yaml", "relay.yaml", "helm-values.yaml", "revision.txt");
            }
            assertThat(Files.readString(target.resolve("revision.txt"))).isEqualTo(output.revision() + "\n");
            var reread = RuntimeConfigDocument.readCandidate(target.resolve("gateway.yaml"));
            assertThat(RuntimeConfigGenerator.generate(reread).revision()).isEqualTo(output.revision());
            assertThatThrownBy(() -> RuntimeConfigDocument.read(target.resolve("gateway.yaml"))).isInstanceOf(IllegalArgumentException.class);
            RuntimeConfigGenerator.write(output, target);
        }
    }

    @Test void zeroQueueAndLegacyAliasNormalizeToOneRevisionWhileConflictsAndOverflowFail() throws Exception {
        String normal = source(5, 0);
        var first = RuntimeConfigGenerator.generate(read(normal));
        var legacy = RuntimeConfigGenerator.generate(read(normal.replace("maxQueuedJobs: 0", "queuedDepth: 0")));
        assertThat(first.revision()).isEqualTo(legacy.revision());
        assertThatThrownBy(() -> read(normal.replace("maxQueuedJobs: 0", "maxQueuedJobs: 0, queuedDepth: 1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read(source(Integer.MAX_VALUE, 1))).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> read(normal.replace("maxRunningJobs: 5", "maxRunningJobs: 2147483648")))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test void unknownAndDuplicateKeysAndWrongTypesAreRejected() throws Exception {
        String marker="ai: {gateway: nonsensitive-marker}\nai: {}\n";
        var options=new org.yaml.snakeyaml.LoaderOptions();options.setAllowDuplicateKeys(false);
        assertThatThrownBy(()->new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(marker)).hasMessageContaining("nonsensitive-marker");
        assertThatThrownBy(()->read(marker)).isInstanceOf(IllegalArgumentException.class).hasNoCause().hasMessageNotContaining("nonsensitive-marker");
        String normal = source(5, 20);
        assertThatThrownBy(() -> read(normal.replace("maxRunningJobs: 5", "maxRunningJobs: 5, maxRunningJobs: 10"))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> read(normal.replace("maxRunningJobs: 5", "maxRunningJobs: 5, manualTCReplicas: 2"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read(normal.replace("connectionBudget: 160", "connectionBudget: 160.0"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read(normal.replace("    deployment:", "    llm: {apiKey: literal-forbidden}\n    deployment:"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void observedOrTamperedPeakEvidenceDoesNotBecomeAnEnforcedBound() throws Exception {
        String normal = source(5, 20);
        var input = read(normal);
        Files.writeString(input.tcDeployment().evidenceFile(), "{}");
        assertThatThrownBy(() -> RuntimeConfigGenerator.generate(input)).isInstanceOf(IllegalArgumentException.class);
        String evidence = peakEvidence().replace("ENFORCED_WITH_OLD_EXECUTOR_FENCING", "OBSERVATION_ONLY");
        Files.writeString(directory.resolve("peak.json"), evidence);
        String substituted = normal.replace(sha(peakEvidence()), sha(evidence));
        assertThatThrownBy(() -> RuntimeConfigGenerator.generate(read(substituted))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> read(normal.replace("peakConcurrentPods: 8", "peakConcurrentPods: 6"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void currentReplicaCountNeverReplacesPeakAndInsufficientDatabaseOrMemoryIsRejected() throws Exception {
        String normal = source(100, 20);
        assertThatThrownBy(() -> RuntimeConfigGenerator.allocate(read(normal.replace("connectionBudget: 160", "connectionBudget: 8"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuntimeConfigGenerator.allocate(read(normal.replace("minimumIdle: 2", "minimumIdle: 21"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuntimeConfigGenerator.allocate(read(normal.replace("memoryBudgetBytesPerPod: 67108864", "memoryBudgetBytesPerPod: 16"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuntimeConfigGenerator.allocate(read(normal.replace("maxQueuedTotal: 1000", "maxQueuedTotal: 0"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void regeneratedBundleReplacesOnlyOwnedOutputAndPreservesUnknownUserFiles() throws Exception {
        Path target = directory.resolve("output");
        RuntimeConfigGenerator.write(RuntimeConfigGenerator.generate(read(source(5, 20))), target);
        var next = RuntimeConfigGenerator.generate(read(source(10, 20)));
        RuntimeConfigGenerator.write(next, target);
        assertThat(Files.readString(target.resolve("revision.txt"))).isEqualTo(next.revision() + "\n");
        Files.writeString(target.resolve("user.txt"), "사용자 자료");
        assertThatThrownBy(() -> RuntimeConfigGenerator.write(next, target)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(target.resolve("user.txt"))).isEqualTo("사용자 자료");
        try (var entries = Files.list(directory)) {
            assertThat(entries.map(path -> path.getFileName().toString()).filter(name -> name.startsWith(".aigw-runtime-")).toList()).isEmpty();
        }
    }

    @Test void initialLifetimeIsNotAnUnconditionalPermanentMaximum() throws Exception {
        var input = read(source(5, 20).replace("jobLifetimeLimit: 180s", "jobLifetimeLimit: 240s"));
        assertThat(input.capacity().lifetime()).isEqualTo(java.time.Duration.ofSeconds(240));
        assertThat(((Map<?, ?>) RuntimeConfigGenerator.generate(input).helm().get("aiRuntime"))
                .get("activationRequiresFreshRuntimeVerification")).isEqualTo(true);
    }

    @Test void workflowAndInferenceLimitsAreIndependentAndLimitedRevisionKeepsTheBaseRelay() throws Exception {
        Path root=Path.of(System.getProperty("aigw.rootDir"));String canonical=Files.readString(root.resolve("config/ai-gateway.yaml"));
        String inference=canonical.substring(canonical.indexOf("    inference:"));
        assertThatThrownBy(()->read(source(5,20).replace("maxRunningJobs: 5","maxRunningJobs: 5, generationConcurrency: 2")+inference)).isInstanceOf(IllegalArgumentException.class);
        for(int n:new int[]{5,10,100})for(int c:new int[]{1,5,10}) {
            var input=read(source(n,20)+inference.replace("maxConcurrentRequests: 1","maxConcurrentRequests: "+c));
            var output=RuntimeConfigGenerator.generate(input);
            assertThat(output.gateway().toString()).contains("maxRunningJobs="+n,"maxConcurrentRequests="+c);
        }
        var base=RuntimeConfigGenerator.generate(read(source(100,20)+inference));
        var target=RuntimeConfigGenerator.generate(read(source(5,0)+inference));
        var limited=RuntimeConfigGenerator.limit(base,target);
        assertThat(limited.revision()).isEqualTo(RuntimeConfigGenerator.limit(base,target).revision()).isNotEqualTo(base.revision()).isNotEqualTo(target.revision());
        assertThat(limited.allocation()).isEqualTo(base.allocation());assertThat(limited.relayPayloadSha256()).isEqualTo(base.relayPayloadSha256());
        var runtime=(Map<?,?>)((Map<?,?>)limited.helm().get("aiRuntime")).get("limit");
        assertThat((Map<String,Long>)runtime.get("desiredPools")).containsEntry("JOB",5L).containsEntry("ADMISSION",5L).containsEntry("GROUP:gpu-77",1L);
        Path output=directory.resolve("limit");RuntimeConfigGenerator.write(limited,output);RuntimeConfigDocument.readCandidate(output.resolve("gateway.yaml"));
        RuntimeConfigGenerator.write(limited,output);
        String original=Files.readString(output.resolve("gateway.yaml"));assertThat(original).contains("JOB: 5");Files.writeString(output.resolve("gateway.yaml"),original.replace("JOB: 5","JOB: 4"));
        assertThatThrownBy(()->RuntimeConfigDocument.readCandidate(output.resolve("gateway.yaml"))).isInstanceOf(IllegalArgumentException.class);
        Files.writeString(output.resolve("gateway.yaml"),original);RuntimeConfigGenerator.write(target,output);
        assertThat(Files.readString(output.resolve("revision.txt"))).isEqualTo(target.revision()+"\n");
    }

    @Test void metadataRetainedUserEditsAreNotOverwritten() throws Exception {
        Path target=directory.resolve("edited");RuntimeConfigGenerator.write(RuntimeConfigGenerator.generate(read(source(5,20))),target);
        Path relay=target.resolve("relay.yaml");String before=Files.readString(relay).replace("maximum-pool-size: 20","maximum-pool-size: 19");Files.writeString(relay,before);
        assertThatThrownBy(()->RuntimeConfigGenerator.write(RuntimeConfigGenerator.generate(read(source(10,20))),target)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(relay)).isEqualTo(before);
    }

    @Test void directoryAliasNeverMovesOrDeletesItsResolvedTargetBundle() throws Exception {
        Path outside=directory.resolve("preserved-target"),link=directory.resolve("output-link");
        var first=RuntimeConfigGenerator.generate(read(source(5,20)));RuntimeConfigGenerator.write(first,outside);
        var original=new java.util.HashMap<String,byte[]>();try(var files=Files.list(outside)){for(Path file:files.toList())original.put(file.getFileName().toString(),Files.readAllBytes(file));}
        boolean windows=System.getProperty("os.name").startsWith("Windows");
        if(windows) {
            var builder=new ProcessBuilder("powershell.exe","-NoProfile","-NonInteractive","-Command","New-Item -ItemType Junction -Path $env:AIGW_JUNCTION_LINK -Target $env:AIGW_JUNCTION_TARGET -ErrorAction Stop | Out-Null");
            builder.environment().put("AIGW_JUNCTION_LINK",link.toString());builder.environment().put("AIGW_JUNCTION_TARGET",outside.toString());
            assertThat(builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT).start().waitFor()).isZero();
        } else Files.createSymbolicLink(link,outside);
        try {
            if(windows)assertThat(Files.isSymbolicLink(link)).isFalse();
            assertThat(link.toRealPath()).isEqualTo(outside.toRealPath());
            assertThatThrownBy(()->RuntimeConfigGenerator.write(first,link)).isInstanceOf(IllegalArgumentException.class);
            var next=RuntimeConfigGenerator.generate(read(source(10,20)));
            assertThatThrownBy(()->RuntimeConfigGenerator.write(next,link)).isInstanceOf(IllegalArgumentException.class);
            for(var file:original.entrySet())assertThat(Files.readAllBytes(outside.resolve(file.getKey()))).isEqualTo(file.getValue());
        } finally {Files.deleteIfExists(link);}
        assertThat(Files.exists(link,java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test void derivationVersionSeparatesNewCandidatesAndReproducesStoredLegacyAndLimits()throws Exception{
        var input=read(source(100,20));var current=RuntimeConfigGenerator.generate(input);
        var oldInput=new java.util.LinkedHashMap<>(RuntimeConfigDocument.child(RuntimeConfigDocument.child(current.gateway(),"ai"),"gateway"));oldInput.remove("runtime");oldInput.remove("derivationContractVersion");oldInput.remove("tcRuntimeContractVersion");
        var oldDeployment=new java.util.LinkedHashMap<>(RuntimeConfigDocument.child(oldInput,"tcDeployment"));oldDeployment.put("peakBoundEvidence",Map.of("file",input.tcDeployment().evidenceFile().toString(),"sha256",input.tcDeployment().evidenceSha256()));oldInput.put("tcDeployment",oldDeployment);
        var legacy=RuntimeConfigGenerator.generate(RuntimeConfigDocument.fromGateway(oldInput));
        assertThat(current.revision()).isNotEqualTo(legacy.revision());assertThat(current.relayPayloadSha256()).isNotEqualTo(legacy.relayPayloadSha256());
        assertThat(current.gateway().toString()).contains("derivationContractVersion=2");assertThat(legacy.gateway().toString()).doesNotContain("derivationContractVersion","control=");
        Path old=directory.resolve("legacy");RuntimeConfigGenerator.write(legacy,old);
        assertThat(RuntimeConfigGenerator.generate(RuntimeConfigDocument.readCandidate(old.resolve("gateway.yaml")))).isEqualTo(legacy);
        var target=RuntimeConfigGenerator.generate(read(source(5,0)));var limit=RuntimeConfigGenerator.limit(legacy,target);
        assertThat(limit.relayPayloadSha256()).isEqualTo(legacy.relayPayloadSha256());
        Path limited=directory.resolve("legacy-limit");RuntimeConfigGenerator.write(limit,limited);RuntimeConfigDocument.readCandidate(limited.resolve("gateway.yaml"));
        RuntimeConfigGenerator.write(current,old);assertThat(RuntimeConfigGenerator.generate(RuntimeConfigDocument.readCandidate(old.resolve("gateway.yaml")))).isEqualTo(current);
        assertThatThrownBy(()->read(source(5,20).replace("    deployment:","    derivationContractVersion: 1\n    deployment:"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->read(source(5,20).replace("queueWaitLimit: 60s","queueWaitLimit: PT0.000000001S"))).isInstanceOf(IllegalArgumentException.class);
    }

    private RuntimeConfigDocument read(String text) throws Exception {
        Path file = directory.resolve("ai-gateway.yaml"); Files.writeString(file, text);
        if(text.contains("derivationContractVersion:"))return RuntimeConfigDocument.read(file);
        return readStored(file);
    }
    /** 철회된 TC 산술은 기존 저장 후보의 bytes 재현 계약으로만 유지합니다. */
    private RuntimeConfigDocument readStored(Path file) throws Exception {
        var options=new org.yaml.snakeyaml.LoaderOptions();options.setAllowDuplicateKeys(false);
        final Map<String,Object> root;
        try{root=RuntimeConfigDocument.object(new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(Files.readString(file)));}
        catch(org.yaml.snakeyaml.error.YAMLException invalid){throw new IllegalArgumentException("기존 저장 fixture YAML 오류");}
        var gateway=RuntimeConfigDocument.child(RuntimeConfigDocument.child(root,"ai"),"gateway");gateway.put("derivationContractVersion",2);gateway.put("tcRuntimeContractVersion",1);
        var deployment=RuntimeConfigDocument.child(gateway,"tcDeployment");var evidence=RuntimeConfigDocument.child(deployment,"peakBoundEvidence");
        evidence.put("file",file.toAbsolutePath().getParent().resolve((String)evidence.get("file")).normalize().toString());deployment.put("peakBoundEvidence",evidence);gateway.put("tcDeployment",deployment);
        return RuntimeConfigDocument.fromGateway(gateway);
    }

    private String source(int running, int queued) throws Exception {
        Files.writeString(directory.resolve("peak.json"), peakEvidence());
        return """
                ai:
                  gateway:
                    capacity: {maxRunningJobs: %d, maxQueuedJobs: %d, queueWaitLimit: 60s, jobLifetimeLimit: 180s}
                    deployment: {replicas: 1}
                    tcDeployment:
                      replicas: 2
                      autoscaling: {enabled: true, minReplicas: 2, maxReplicas: 6, targetCPUUtilizationPercentage: 70}
                      rollout: {maxSurge: 1, maxUnavailable: 0}
                      peakConcurrentPods: 8
                      peakBoundEvidence: {file: peak.json, sha256: %s}
                    tcDatabase: {connectionBudget: 160, existingWorkloadReservePerPod: 10, maxConnectionsPerTool: 1, minimumIdle: 2}
                    tcTool: {maxConcurrentTotal: 80, maxQueuedTotal: 1000, queueWaitLimit: 60s}
                    relay: {reconnectMarginPerPod: 5, bufferBytesPerConnection: 1024, memoryBudgetBytesPerPod: 67108864, containerMemoryBytesPerPod: 1073741824, existingWorkloadReserveBytesPerPod: 268435456}
                    gatewayDatabase: {connectionBudget: 20, peakConcurrentInstances: 2, maximumPoolSize: 10, minimumIdle: 2}
                """.formatted(running, queued, sha(peakEvidence()));
    }
    private String peakEvidence() {
        // 이 자료는 산출기 회귀 fixture이며 실제 운영의 강제 상한을 승인하는 근거가 아닙니다.
        return """
                {"schemaVersion":1,"peakConcurrentPods":8,"namespace":"tc","deployment":"tc-ui-backend",
                 "scopeSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "assurance":"ENFORCED_WITH_OLD_EXECUTOR_FENCING"}
                """;
    }
    private String sha(String text) { return RuntimeConfigGenerator.hash(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
}
