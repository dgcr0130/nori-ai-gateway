package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.util.*;
import org.springframework.context.ConfigurableApplicationContext;

/** 운영 fallback 없이 시험도 실제 불변 revision/프롬프트 묶음을 준비합니다. */
public final class RuntimeTestSnapshots {
    private RuntimeTestSnapshots(){}
    public static String prepare(ConfigurableApplicationContext context,String id,long n,long q,long wait,long lifetime){
        var repo=context.getBean(RuntimeConfigRepository.class);Map<String,Object> gateway;
        var active=repo.snapshot().revision();
        if(active!=null&&SchemaContracts.JSON.readTree(repo.revisionDocument(active)).has("capacity"))gateway=SchemaContracts.JSON.readValue(repo.revisionDocument(active),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        else{
            gateway=new LinkedHashMap<>();gateway.put("systems",SchemaContracts.JSON.convertValue(context.getBean(GatewaySystemsProperties.class).systems(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            gateway.put("inference",Map.of("mode",context.getEnvironment().getProperty("ai.gateway.inference.mode","disabled")));
            var documents=new LinkedHashMap<String,Object>();
            for(String key:List.of("s3Endpoint","accessKeyFile","secretKeyFile","maxFileBytes","childMaxChars","parentMaxChars","headingMaxChars")) {
                String value=context.getEnvironment().getProperty("ai.gateway.documents."+key);
                if(value!=null)documents.put(key,value);
            }
            if(!documents.isEmpty())gateway.put("documents",documents);
            if("enabled".equals(context.getEnvironment().getProperty("ai.gateway.inference.mode"))){
                var settings=context.getBean(com.nori.ai.gateway.integration.inference.LlmSettings.class);var llm=new LinkedHashMap<String,Object>();
                llm.put("baseUrl",settings.baseUrl());llm.put("generationModel",settings.generationModel());llm.put("embeddingModel",settings.embeddingModel());llm.put("temperature",settings.temperature());llm.put("contextTokens",settings.contextTokens());llm.put("requestTimeout",settings.requestTimeout().toString());
                llm.put("tokenCounting",SchemaContracts.JSON.convertValue(settings.tokenCounting(),Object.class));llm.put("budgets",SchemaContracts.JSON.convertValue(settings.budgets(),Object.class));llm.put("evidenceTokens",settings.evidenceTokens());llm.put("generationConcurrency",settings.generationConcurrency());if(settings.apiKeyFile()!=null)llm.put("apiKeyFile",settings.apiKeyFile());gateway.put("llm",llm);
            }
        }
        gateway.put("capacity",Map.of("maxRunningJobs",n,"maxQueuedJobs",q,"queueWaitLimit",wait+"s","jobLifetimeLimit",lifetime+"s"));
        // 기본 HTTP fixture는 v1만 제공합니다. 저장 형식의 과거 protocol2 기본값으로 추정하지 않습니다.
        if(!gateway.containsKey("systemQuery")){
            var outbound=new LinkedHashMap<String,Object>();
            context.getBean(GatewaySystemsProperties.class).systems().keySet().forEach(system->outbound.put(system,Map.of("protocolVersion",1,"maxConcurrentRequestsPerInstance",8,"maxQueuedRequestsPerInstance",Math.multiplyExact(Math.addExact(n,q),12),"queueWaitLimit","PT60S")));
            gateway.put("systemQuery",outbound);
        }
        var limits=new HashMap<String,Long>();
        if(com.nori.ai.gateway.integration.inference.ModelProfileSettings.selected(context.getEnvironment())!=null){
            gateway.remove("llm");gateway.put("inference",com.nori.ai.gateway.integration.inference.ModelProfileSettings.inferenceIdentity(context.getEnvironment()));
            var profile=com.nori.ai.gateway.integration.inference.ModelProfileSettings.document(context.getEnvironment());profile.resourceGroups().forEach((key,group)->limits.put("GROUP:"+key,group.maxConcurrentRequests().longValue()));
            for(var role:List.of(profile.generation(),profile.embedding()))for(var endpoint:role.endpoints())limits.put("ENDPOINT:"+endpoint.id(),endpoint.maxConcurrentRequests().longValue());
        }
        String document=SchemaContracts.canonicalize(SchemaContracts.JSON.writeValueAsString(gateway));String hash=AnswerSnapshot.sha(document),relay="c".repeat(64);
        repo.prepare(new RuntimeConfigRepository.Revision(id,hash,document,"fixture","pipeline","job","commit",hash,relay,hash,hash,"fixture-v2",n,n+q,wait,lifetime,limits));
        context.getBean(RuntimeConfigRegistry.class).prepare(id);return id;
    }
    public static void activate(ConfigurableApplicationContext context,long n,long q){
        var repo=context.getBean(RuntimeConfigRepository.class);String id=prepare(context,"execution-"+UUID.randomUUID(),n,q,60,180);
        if(!repo.begin(id,id,repo.snapshot().version(),id,null)||!repo.activateTarget(id,0,new RuntimeConfigRepository.Ack(id,0,id,"c".repeat(64),"a".repeat(64))))throw new IllegalStateException("시험 실행 revision 활성화 실패");
    }
}
