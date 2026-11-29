package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.app.job.*;
import com.nori.ai.gateway.integration.gitlab.*;
import com.nori.ai.gateway.integration.loki.*;
import com.nori.ai.gateway.integration.source.*;
import com.nori.ai.gateway.integration.tempo.TempoTraceConnector;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;

/** 별도 Source 선언의 비민감 주소·자격 파일 참조·조회 한도도 같은 실행 묶음에 고정합니다. */
final class RuntimeSourceSnapshot {
    private RuntimeSourceSnapshot(){}
    static Map<String,Object> capture(SourceConnectorConfiguration.SourceSnapshot snapshot,LokiProperties properties){
        var declaration=new LinkedHashMap<String,Object>();declaration.put("loki",node(snapshot.loki()));declaration.put("tempo",node(snapshot.tempo()));var git=node(snapshot.gitlab());
        git.put("repositories",snapshot.repositories().stream().map(repo->Map.of("projectId",repo.projectId(),"sourceRepo",repo.sourceRepo(),"refs",repo.refs().stream().sorted().toList(),"pathPrefixes",repo.pathPrefixes().stream().sorted().toList(),"approvalRef",repo.approvalRef())).toList());
        git.put("deployLineage",snapshot.deployLineage());declaration.put("gitlab",git);
        return Map.of("declaration",com.nori.ai.gateway.core.registry.SchemaContracts.JSON.convertValue(declaration,Map.class),"lokiProperties",Map.of("splitInterval",properties.splitInterval().toString(),"perQueryLimit",properties.limitPerQuery(),"maxLinesTotal",properties.maxLinesTotal(),"stepDeadline",properties.stepDeadline().toString()));
    }
    private static LinkedHashMap<String,Object> node(SourceConnectorConfiguration.SourceNode node){var result=new LinkedHashMap<String,Object>();result.put("serviceTargetVerified",node.serviceTargetVerified());node.baseUrl().ifPresent(uri->result.put("baseUrl",uri.toString()));node.tokenPath().ifPresent(path->result.put("readTokenFile",path.toString().replace('\\','/')));return result;}
    record Bound(ObjectProvider<LokiLogConnector> logs,ObjectProvider<TempoTraceConnector> traces,ObjectProvider<GitLabCodeConnector> code,ObjectProvider<DirectSourceToolExecutor.GitExecutionScopes> scopes,DeploymentEvidenceResolver deployments,LokiProperties properties){}
    static <T>ObjectProvider<T> provider(Class<T> type,T value){var beans=new org.springframework.beans.factory.support.StaticListableBeanFactory(value==null?Map.of():Map.of("value",value));return beans.getBeanProvider(type);}
    static Bound bind(Object value,GatewaySystemsProperties systems,SourceReadAccess access,SourceObservability observations,com.nori.ai.gateway.core.port.SourceRetentionReader retention,java.time.Clock clock){
        var root=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.valueToTree(value);if(!root.isObject())throw new IllegalStateException("저장 Source 묶음이 없습니다");
        var snapshot=SourceConnectorConfiguration.SourceSnapshot.parse(root.path("declaration").toString());var props=root.path("lokiProperties");
        var properties=new LokiProperties(java.time.Duration.parse(props.path("splitInterval").asString()),props.path("perQueryLimit").asInt(),props.path("maxLinesTotal").asInt(),java.time.Duration.parse(props.path("stepDeadline").asString()));
        var factory=new SourceConnectorConfiguration.FactoryConfiguration();var scopes=factory.gitExecutionScopes(systems,snapshot);
        LokiLogConnector logs=null;TempoTraceConnector traces=null;GitLabCodeConnector code=null;GitLabPipelineLineageReader lineage=null;
        if(ready(snapshot.loki()))logs=factory.lokiLogConnector(factory.sourceHttpClient(snapshot.loki(),observations),access,retention,properties,clock);
        if(ready(snapshot.tempo()))traces=factory.tempoTraceConnector(factory.sourceHttpClient(snapshot.tempo(),observations),access);
        if(ready(snapshot.gitlab())){var http=factory.sourceHttpClient(snapshot.gitlab(),observations);code=factory.gitLabCodeConnector(http,access,snapshot,scopes);lineage=factory.gitLabPipelineLineageReader(http,access,snapshot,scopes);}
        return new Bound(provider(LokiLogConnector.class,logs),provider(TempoTraceConnector.class,traces),provider(GitLabCodeConnector.class,code),provider(DirectSourceToolExecutor.GitExecutionScopes.class,scopes),new DeploymentEvidenceResolver(provider(GitLabPipelineLineageReader.class,lineage)),properties);
    }
    private static boolean ready(SourceConnectorConfiguration.SourceNode node){return node.serviceTargetVerified()&&node.baseUrl().isPresent()&&(!node.tokenRequired()||node.tokenPath().filter(java.nio.file.Files::isRegularFile).isPresent());}
}
