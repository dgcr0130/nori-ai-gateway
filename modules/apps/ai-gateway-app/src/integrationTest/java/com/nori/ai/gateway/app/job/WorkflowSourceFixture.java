package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.integration.source.*;
import com.nori.ai.gateway.core.authz.SourceAuthorizationStep;
import com.nori.ai.gateway.core.port.SourceRetentionReader;
import com.nori.ai.gateway.integration.loki.*;
import com.nori.ai.gateway.integration.tempo.TempoTraceConnector;
import com.nori.ai.gateway.integration.gitlab.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.*;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** 실제 P12 전송과 현재 인가를 유지하고 localhost 응답만 소유합니다. */
@TestConfiguration(proxyBeanMethods=false)
public class WorkflowSourceFixture {
    public static final class Server implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
        final SimpleMeterRegistry meters=new SimpleMeterRegistry();
        final AtomicInteger logs=new AtomicInteger(),traces=new AtomicInteger(),stopped=new AtomicInteger();
        final List<String> requestDigests=new CopyOnWriteArrayList<>();
        final List<String> codeRefs=new CopyOnWriteArrayList<>(),pipelines=new CopyOnWriteArrayList<>(),codeSearches=new CopyOnWriteArrayList<>();
        final AtomicInteger lineageTraces=new AtomicInteger(),commits=new AtomicInteger();
        volatile List<String> traceVersions=List.of();
        volatile String tracePrefix="0".repeat(28);
        volatile List<String> spanIds=List.of();
        volatile String logText="EQP-001 정상 관측";
        volatile String spanName="equipment";
        volatile String codeText;
        volatile int commitStatus=200;
        final AtomicBoolean blockNextStop=new AtomicBoolean();
        final AtomicBoolean stallNextBody=new AtomicBoolean();
        volatile CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),ended=new CountDownLatch(1);
        volatile Runnable afterResponse=()->{};
        volatile Runnable afterStop=()->{};
        volatile java.util.function.Consumer<String> afterHttpStop=ignored->{};
        final SourceObservability observations;
        public Server() throws java.io.IOException {this(Optional.empty());}
        public Server(Optional<com.nori.ai.gateway.app.hooks.SourceRequestProbe> probe) throws java.io.IOException {
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/",exchange->{
                String body;
                if(exchange.getRequestURI().getPath().startsWith("/loki/")) {
                    logs.incrementAndGet();var query=query(exchange.getRequestURI());String selector=query.get("query");
                    String app=List.of("tc-gateway","tc-business","tc-ui-backend","tc-ui-front").stream().filter(value->selector.contains("app=\""+value+"\"")).findFirst().orElseThrow();
                    try{requestDigests.add(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((app+"\n"+"tc"+"\n"+query.get("start")+"\n"+query.get("end")).getBytes(java.nio.charset.StandardCharsets.UTF_8))));}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
                    // 실제 전달된 나노초 창의 첫 instant만 응답하므로 서버 fixture가 창을 축소하지 않습니다.
                    // logText 가 null 이면 관측 행 0(빈 로그 이력 fixture).
                    var streams=logText==null?List.of():List.of(Map.of("stream",Map.of("app",app,"namespace","tc"),"values",List.of(List.of(query.get("start"),logText))));
                    body=SchemaContracts.JSON.writeValueAsString(Map.of("status","success","data",Map.of("resultType","streams","result",streams)));
                } else if(exchange.getRequestURI().getPath().equals("/api/search")) {
                    traces.incrementAndGet();boolean selected=query(exchange.getRequestURI()).get("q").contains("tc-gateway");var hits=new ArrayList<Map<String,String>>();if(selected)for(int i=0;i<traceVersions.size();i++)hits.add(Map.of("traceID",traceId(i)));
                    body=SchemaContracts.JSON.writeValueAsString(Map.of("traces",hits));
                } else if(exchange.getRequestURI().getPath().startsWith("/api/traces/")) {
                    String id=exchange.getRequestURI().getPath().substring("/api/traces/".length());int index=Integer.parseInt(id.substring(28),16)-1;
                    var attributes=List.of(Map.of("key","k8s.namespace.name","value",Map.of("stringValue","tc")),Map.of("key","service.name","value",Map.of("stringValue","tc-gateway")),Map.of("key","service.version","value",Map.of("stringValue",traceVersions.get(index))));
                    var spans=List.of(Map.of("spanId",spanIds.isEmpty()?"span-"+index:spanIds.get(index),"name",spanName,"startTimeUnixNano",SourceHttpClient.nanos(P09QueueSupport.NOW.minusSeconds(2700)),"endTimeUnixNano",SourceHttpClient.nanos(P09QueueSupport.NOW.minusSeconds(2699))));
                    body=SchemaContracts.JSON.writeValueAsString(Map.of("batches",List.of(Map.of("resource",Map.of("attributes",attributes),"scopeSpans",List.of(Map.of("spans",spans))))));
                } else if(exchange.getRequestURI().getPath().contains("/pipelines/")) {
                    String version=exchange.getRequestURI().getPath().split("/")[6];pipelines.add(version);body="[{\"id\":"+(Long.parseLong(version)*10+3)+",\"name\":\"package\",\"status\":\"success\"}]";
                } else if(exchange.getRequestURI().getPath().endsWith("/trace")) {
                    lineageTraces.incrementAndGet();long job=Long.parseLong(exchange.getRequestURI().getPath().split("/")[6]);body="sibling nori-tc-gateway @ "+shortSha(Long.toString((job-3)/10))+"\n";
                } else if(exchange.getRequestURI().getPath().contains("/repository/commits/")) {
                    commits.incrementAndGet();String shortSha=exchange.getRequestURI().getPath().substring(exchange.getRequestURI().getPath().lastIndexOf('/')+1);body="{\"id\":\""+(shortSha.equals("main")?"1".repeat(40):shortSha+"2".repeat(33))+"\"}";
                } else if(exchange.getRequestURI().getPath().contains("/repository/files/")) {
                    String path=exchange.getRequestURI().getPath().split("/repository/files/",2)[1];String ref=query(exchange.getRequestURI()).get("ref");
                    byte[] content=(codeText==null?"검증된 코드 "+ref:codeText).getBytes(StandardCharsets.UTF_8);
                    body=SchemaContracts.JSON.writeValueAsString(Map.of("file_path",path,"commit_id",ref,"encoding","base64","size",content.length,"content",Base64.getEncoder().encodeToString(content)));
                } else if(exchange.getRequestURI().getPath().endsWith("/search")) {
                    String ref=query(exchange.getRequestURI()).get("ref");codeRefs.add(ref);codeSearches.add(query(exchange.getRequestURI()).get("search"));body=SchemaContracts.JSON.writeValueAsString(List.of(Map.of("path","src/main/Equipment.java","data",codeText==null?"검증된 코드 "+ref:codeText)));
                } else throw new AssertionError("등록되지 않은 localhost 시험 경로입니다");
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                int status=exchange.getRequestURI().getPath().contains("/repository/commits/")?commitStatus:200;
                try {exchange.getResponseHeaders().set("Content-Type","application/json");
                    if(stallNextBody.compareAndSet(true,false)){exchange.sendResponseHeaders(status,0);exchange.getResponseBody().write('{');exchange.getResponseBody().flush();entered.countDown();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}finally{ended.countDown();}return;}
                    exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);}
                finally {exchange.close();afterResponse.run();}
            });
            server.setExecutor(executor);server.start();
            observations=SourceObservability.create(meters,new ObservationHandler<ClientRequestObservationContext>() {
                @Override public boolean supportsContext(Observation.Context context){return context instanceof ClientRequestObservationContext;}
                @Override public void onStart(ClientRequestObservationContext context){probe.ifPresent(value->value.onStart(context));}
                @Override public void onStop(ClientRequestObservationContext context) {
                    probe.ifPresent(value->value.onStop(context));
                    stopped.incrementAndGet();
                    afterStop.run();
                    afterHttpStop.accept(context.getCarrier().getURI().getPath());
                    if(!blockNextStop.compareAndSet(true,false))return;
                    entered.countDown();boolean interrupted=false;
                    try {
                        long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
                        while(release.getCount()!=0&&System.nanoTime()<deadline)try{release.await(100,TimeUnit.MILLISECONDS);}catch(InterruptedException failure){interrupted=true;}
                        if(release.getCount()!=0)throw new AssertionError("실제 Source 종료 관찰 해제가 누락되었습니다");
                    } finally {ended.countDown();if(interrupted)Thread.currentThread().interrupt();}
                }
            });
        }
        URI base(){return URI.create("http://127.0.0.1:"+server.getAddress().getPort());}
        String traceId(int index){return tracePrefix+String.format("%04x",index+1);}
        static String shortSha(String version){return version.equals("123")?"abcdef1":"fedcba1";}
        private Map<String,String> query(URI uri) {
            var values=new LinkedHashMap<String,String>();for(String part:uri.getRawQuery().split("&")){var pair=part.split("=",2);values.put(URLDecoder.decode(pair[0],StandardCharsets.UTF_8),URLDecoder.decode(pair[1],StandardCharsets.UTF_8));}return values;
        }
        void blockNext(){entered=new CountDownLatch(1);release=new CountDownLatch(1);ended=new CountDownLatch(1);blockNextStop.set(true);}
        void blockNextBody(){entered=new CountDownLatch(1);release=new CountDownLatch(1);ended=new CountDownLatch(1);blockNextStop.set(false);stallNextBody.set(true);}
        @Override public void close(){release.countDown();server.stop(0);executor.close();meters.close();}
    }
    @Bean Server workflowSourceServer(org.springframework.beans.factory.ObjectProvider<com.nori.ai.gateway.app.hooks.SourceRequestProbe> probe) throws java.io.IOException{return new Server(Optional.ofNullable(probe.getIfAvailable()));}
    @Bean @org.springframework.context.annotation.Primary SourceObservability workflowRuntimeObservations(Server server){return server.observations;}
    @Bean @org.springframework.context.annotation.Primary com.nori.ai.gateway.app.config.SourceConnectorConfiguration.SourceSnapshot workflowRuntimeSourceSnapshot(Server server,org.springframework.beans.factory.ObjectProvider<GitSetup> git){
        var setup=git.getIfAvailable();var type=com.nori.ai.gateway.app.config.SourceConnectorConfiguration.class;
        var loki=new com.nori.ai.gateway.app.config.SourceConnectorConfiguration.SourceNode("loki",Optional.of(server.base()),true,false,Optional.empty());var tempo=new com.nori.ai.gateway.app.config.SourceConnectorConfiguration.SourceNode("tempo",Optional.of(server.base()),true,false,Optional.empty());
        var code=new com.nori.ai.gateway.app.config.SourceConnectorConfiguration.SourceNode("gitlab",Optional.of(server.base()),setup!=null,true,setup==null?Optional.empty():Optional.of(setup.file));
        var repositories=setup==null?List.<GitLabSourcePolicy.Repository>of():List.of(setup.repository);var lineage=setup==null?List.<GitLabSourcePolicy.LineageEntry>of():List.of(setup.lineage);
        return new com.nori.ai.gateway.app.config.SourceConnectorConfiguration.SourceSnapshot(loki,tempo,code,new GitLabSourcePolicy(repositories,lineage),repositories,lineage,Optional.empty());
    }
    // P14 실제 보존 reader Bean과 함께 등록되므로 이 fixture의 고정 관측을 명시 우선합니다(Source 조립 경로 시험은 실제 reader를 씁니다).
    @Bean @org.springframework.context.annotation.Primary SourceRetentionReader workflowTestRetention(Clock clock){return source->Optional.of(new SourceRetentionReader.VerifiedOldest(P09QueueSupport.NOW.minus(Duration.ofDays(7)),clock.instant()));}
    @Bean LokiLogConnector workflowLoki(Server server,SourceAuthorizationStep authorization,Clock clock,SourceRetentionReader retention,LokiProperties properties){return new LokiLogConnector(new SourceHttpClient(server.base(),"loki",server.observations),new SourceReadAccess(authorization,clock),retention,properties,clock);}
    @Bean TempoTraceConnector workflowTempo(Server server,SourceAuthorizationStep authorization,Clock clock){return new TempoTraceConnector(new SourceHttpClient(server.base(),"tempo",server.observations),new SourceReadAccess(authorization,clock));}
    public static final class GitSetup implements AutoCloseable {
        final GitLabSourcePolicy.Repository repository=new GitLabSourcePolicy.Repository(22,"nori-tc-gateway",Set.of("main"),Set.of("src/main"),"local-test-approval");
        final GitLabSourcePolicy.LineageEntry lineage=new GitLabSourcePolicy.LineageEntry("tc-gateway",11,"package","nori-tc-gateway",22,"SIBLING_CLONE_LOG","local-test-approval");
        final GitLabSourcePolicy policy=new GitLabSourcePolicy(List.of(repository),List.of(lineage));
        final java.nio.file.Path directory,file;
        final GitLabReadTokenFile token;
        GitSetup() throws java.io.IOException {directory=java.nio.file.Files.createTempDirectory("p13-local-git-");file=directory.resolve("read-token");java.nio.file.Files.writeString(file,UUID.randomUUID().toString());token=new GitLabReadTokenFile(file);}
        @Override public void close() throws java.io.IOException{java.nio.file.Files.deleteIfExists(file);java.nio.file.Files.deleteIfExists(directory);}
    }
    @TestConfiguration(proxyBeanMethods=false) public static class GitConfiguration {
        @Bean GitSetup workflowGitSetup()throws java.io.IOException{return new GitSetup();}
        @Bean DirectSourceToolExecutor.GitExecutionScopes workflowGitScopes(GitSetup setup){return new DirectSourceToolExecutor.GitExecutionScopes(List.of(setup.repository),List.of(setup.lineage));}
        @Bean GitLabCodeConnector workflowGitCode(Server server,GitSetup setup,SourceAuthorizationStep authorization,Clock clock){return new GitLabCodeConnector(new SourceHttpClient(server.base(),"gitlab",server.observations),new SourceReadAccess(authorization,clock),setup.policy,setup.token);}
        @Bean GitLabPipelineLineageReader workflowGitLineage(Server server,GitSetup setup,SourceAuthorizationStep authorization,Clock clock){return new GitLabPipelineLineageReader(new SourceHttpClient(server.base(),"gitlab",server.observations),new SourceReadAccess(authorization,clock),setup.policy,setup.token);}
    }
}
