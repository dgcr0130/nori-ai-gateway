package com.nori.ai.gateway.app.config;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class GatewayRuntimeConfigTest {
    @TempDir Path directory;
    @BeforeEach void directory(){System.out.println("P08C_TEMP_DIRECTORY="+directory.toAbsolutePath());}
    private RuntimeConfigDocument input(int n)throws Exception{
        String yaml="ai:\n  gateway:\n    systems: {}\n    capacity: {maxRunningJobs: "+n+", maxQueuedJobs: 20, queueWaitLimit: 60s, jobLifetimeLimit: 180s}\n    deployment: {replicas: 1}\n";
        Path file=directory.resolve("source.yaml");Files.writeString(file,yaml);return RuntimeConfigDocument.read(file);
    }
    @Test void fiveTenHundredAndReturnUseOnlyGatewayInputAndReproduceWithoutTcProof()throws Exception{
        var revisions=new HashMap<Integer,String>();
        for(int n:new int[]{5,10,100,10,5}){
            var generated=RuntimeConfigGenerator.generate(input(n));
            assertThat(generated.relay()).isEmpty();assertThat(generated.helm().toString()).doesNotContain("hikari","tc","autoscaling");
            Path output=directory.resolve("output");RuntimeConfigGenerator.write(generated,output);
            assertThat(RuntimeConfigGenerator.generate(RuntimeConfigDocument.readCandidate(output.resolve("gateway.yaml")))).isEqualTo(generated);
            String previous=revisions.putIfAbsent(n,generated.revision());if(previous!=null)assertThat(generated.revision()).isEqualTo(previous);
        }
        assertThat(revisions.values()).doesNotHaveDuplicates();
        assertThatThrownBy(()->{Path p=directory.resolve("invalid.yaml");Files.writeString(p,"ai: {gateway: {systems: {}, capacity: {maxRunningJobs: 5, maxQueuedJobs: 20, queueWaitLimit: 60s, jobLifetimeLimit: 180s}, deployment: {replicas: 1}, tcDatabase: {connectionBudget: 20}}}");RuntimeConfigDocument.read(p);}).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void applyArgumentsAreExplicitAndDoNotRunAWriterOnInvalidInput(){
        var writes=new java.util.concurrent.atomic.AtomicInteger();
        assertThat(RuntimeConfigApplyCommand.run(new String[]{"--runtimeConfigSource=x","--runtimeConfigExpectedVersion=-1"},r->{writes.incrementAndGet();return "x";})).isEqualTo(2);
        assertThat(writes).hasValue(0);
        assertThat(RuntimeConfigApplyCommand.run(new String[]{"--runtimeConfigSource=x","--runtimeConfigRequestId=operation-a","--runtimeConfigExpectedVersion=3"},r->{assertThat(r.expectedVersion()).isEqualTo(3);writes.incrementAndGet();return "a".repeat(64);})).isZero();
        assertThat(writes).hasValue(1);
        assertThat(RuntimeConfigApplyCommand.run(new String[]{"--runtimeConfigSource=x"},r->{throw new IllegalStateException();})).isEqualTo(4);
    }
    @Test void outboundQueueDefaultFollowsGatewayCapacityAndExplicitSmallQueueRemainsAnOverride()throws Exception{
        var parsed=input(100);var gateway=new LinkedHashMap<>(parsed.gateway());gateway.put("systems",Map.of("TC",Map.of("tools",List.of(Map.of("id","example.read")))));
        Path source=directory.resolve("queue-source.yaml");Files.writeString(source,new org.yaml.snakeyaml.Yaml().dump(Map.of("ai",Map.of("gateway",gateway))));
        var generated=RuntimeConfigGenerator.generate(RuntimeConfigDocument.read(source));var normalized=RuntimeConfigDocument.child(RuntimeConfigDocument.child(generated.gateway(),"ai"),"gateway");
        var tc=RuntimeConfigDocument.child(RuntimeConfigDocument.child(normalized,"systemQuery"),"TC");assertThat(tc.get("maxConcurrentRequestsPerInstance")).isEqualTo(8);assertThat(tc.get("maxQueuedRequestsPerInstance")).isEqualTo(120*com.nori.ai.gateway.core.workflow.ToolCallBudget.TOTAL);
        gateway.put("systemQuery",Map.of("TC",Map.of("maxQueuedRequestsPerInstance",1)));Files.writeString(source,new org.yaml.snakeyaml.Yaml().dump(Map.of("ai",Map.of("gateway",gateway))));
        var overridden=RuntimeConfigGenerator.generate(RuntimeConfigDocument.read(source));assertThat(RuntimeConfigDocument.child(RuntimeConfigDocument.child(RuntimeConfigDocument.child(RuntimeConfigDocument.child(overridden.gateway(),"ai"),"gateway"),"systemQuery"),"TC").get("maxQueuedRequestsPerInstance")).isEqualTo(1);
    }
}
