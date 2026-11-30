package com.nori.ai.gateway.app.config;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class GatewayConfigPipelineTest {
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value){return (Map<String,Object>)value;}
    @Test void explicitApplyPreparesOnlyGatewayNetworkBeforePublishingTheSameSource()throws Exception{
        var root=Path.of(System.getProperty("aigw.rootDir"));
        var pipeline=map(new org.yaml.snakeyaml.Yaml().load(Files.readString(root.resolve(".gitlab-ci.yml"))));
        for(String job:List.of("test","helm-validate","package","build","scan","migrate","deploy")){
            if(!pipeline.containsKey(job))continue;
            var rule=map(((List<?>)map(pipeline.get(job)).get("rules")).getFirst());assertThat(rule).containsEntry("if","$AI_RUNTIME_CONFIG_ACTION").containsEntry("when","never");
        }
        var apply=map(pipeline.get("runtime-config-apply"));assertThat(apply).containsEntry("resource_group","gateway-runtime-config");
        var deploy=map(pipeline.get("deploy"));assertThat(deploy).containsEntry("resource_group","gateway-runtime-config");assertThat(deploy.get("script").toString()).contains("runtimeConfigStatus","deploy-network-values.yaml");
        String commands=apply.get("script").toString();assertThat(commands).contains("--show-only templates/networkpolicy.yaml","kubectl apply","retained-network-values.yaml","appConfig=config/ai-gateway.yaml","sha256sum -c","helm-v3.19.0","v1.32.2").doesNotContain("helm upgrade","rollout","flyway","trigger");
        assertThat(commands.indexOf("-PruntimeConfigStatusMode=CURRENT")).isLessThan(commands.indexOf("kubectl apply"));assertThat(commands.indexOf("kubectl apply")).isLessThan(commands.indexOf("runtimeConfigApply"));
        assertThat(commands).contains("runtimeConfigSource=config/ai-gateway.yaml","runtimeConfigExpectedVersion=$expected","runtimeConfigStatus").doesNotContain("flyway","deploy-ui","publish");
        assertThat(map(pipeline.get("runtime-config-status")).get("script").toString()).doesNotContain("runtimeConfigApply","kubectl");
    }
}
