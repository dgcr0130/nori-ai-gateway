package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.core.scope.OwnerSystem;
import com.nori.ai.gateway.integration.system.SystemAdapterModuleConfiguration;
import com.nori.ai.gateway.integration.system.SystemQuerySettings;
import com.nori.ai.gateway.integration.system.HttpOutboundLimiter;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(SystemAdapterModuleConfiguration.class)
public class SystemQueryConfiguration {
    @Bean HttpOutboundLimiter httpOutboundLimiter(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository repository){
        return new HttpOutboundLimiter(system->repository.outboundSettings(system.name()).map(value->new HttpOutboundLimiter.Limits(((Number)value.get("maxConcurrentRequestsPerInstance")).intValue(),((Number)value.get("maxQueuedRequestsPerInstance")).intValue(),java.time.Duration.parse((String)value.get("queueWaitLimit")))));
    }
    @Bean SystemQuerySettings systemQuerySettings(GatewaySystemsProperties properties,org.springframework.core.env.Environment environment) {
        return systemQuerySettings(properties,environment,1);
    }
    SystemQuerySettings systemQuerySettings(GatewaySystemsProperties properties,org.springframework.core.env.Environment environment,int defaultProtocol) {
        var endpoints = new LinkedHashMap<OwnerSystem,SystemQuerySettings.Endpoint>();
        properties.systems().forEach((id,system) -> {
            if (!system.tools().isEmpty()) endpoints.put(OwnerSystem.valueOf(id),
                new SystemQuerySettings.Endpoint(URI.create(system.backendUrl()),Path.of(system.gatewayTokenFile()),
                    environment.getProperty("ai.gateway.systemQuery."+id+".protocolVersion",Integer.class,defaultProtocol),
                    environment.getProperty("ai.gateway.systemQuery."+id+".maxConcurrentRequestsPerInstance",Integer.class,8),
                    environment.getProperty("ai.gateway.systemQuery."+id+".maxQueuedRequestsPerInstance",Integer.class,Math.multiplyExact(Math.addExact(environment.getProperty("ai.gateway.capacity.maxRunningJobs",Integer.class,5),environment.getProperty("ai.gateway.capacity.maxQueuedJobs",Integer.class,environment.getProperty("ai.gateway.capacity.queuedDepth",Integer.class,20))),com.nori.ai.gateway.core.workflow.ToolCallBudget.TOTAL)),
                    org.springframework.boot.convert.DurationStyle.detectAndParse(environment.getProperty("ai.gateway.systemQuery."+id+".queueWaitLimit","PT60S"))));
        });
        return new SystemQuerySettings(endpoints);
    }
    SystemQuerySettings systemQuerySettings(GatewaySystemsProperties properties){return systemQuerySettings(properties,new org.springframework.core.env.StandardEnvironment());}
}
