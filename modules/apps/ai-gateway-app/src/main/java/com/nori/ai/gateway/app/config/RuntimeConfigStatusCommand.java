package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 앱/worker/DDL을 시작하지 않고 PostgreSQL의 한 read-only snapshot만 내보냅니다. */
public final class RuntimeConfigStatusCommand {
    public enum Mode { CURRENT, OPERATION, CURRENT_TC_DEPLOYMENT, TC_DEPLOYMENT_GUARD }
    public record Request(Mode mode, String activationRequestId, String statusRequestId, String expectedStage,
            String expectedImageDigest, String deploymentRequestId, Long expectedGuardVersion, Path output,Path networkOutput) {
        public Request(Mode mode,String activation,String query,String stage,String image,String deployment,Long guard,Path output){this(mode,activation,query,stage,image,deployment,guard,output,null);}
    }
    @FunctionalInterface public interface Reader { Map<String,Object> read(Request request); }
    private static final Set<String> KEYS=Set.of("runtimeConfigStatusMode","activationRequestId","runtimeConfigStatusRequestId",
            "runtimeConfigExpectedStage","runtimeConfigExpectedImageDigest","runtimeConfigDeploymentRequestId","runtimeConfigExpectedGuardVersion","runtimeConfigStatusOutput","runtimeConfigNetworkOutput");
    private RuntimeConfigStatusCommand() {}
    public static Request parse(String[] arguments) {
        var values=new LinkedHashMap<String,String>();
        for(String argument:arguments){int separator=argument.indexOf('=');if(!argument.startsWith("--")||separator<3)throw invalid();
            String key=argument.substring(2,separator),value=argument.substring(separator+1);
            if(!KEYS.contains(key)||value.isBlank()||values.putIfAbsent(key,value)!=null)throw invalid();}
        Mode mode;try{mode=Mode.valueOf(values.getOrDefault("runtimeConfigStatusMode",values.containsKey("activationRequestId")?"OPERATION":"CURRENT"));}catch(IllegalArgumentException failure){throw invalid();}
        Path output=Path.of(required(values,"runtimeConfigStatusOutput"));
        String activation=values.get("activationRequestId"),query=values.get("runtimeConfigStatusRequestId"),image=values.get("runtimeConfigExpectedImageDigest");
        String deployment=values.get("runtimeConfigDeploymentRequestId"),stage=values.get("runtimeConfigExpectedStage");Long guard=null;
        if(mode==Mode.OPERATION){identifier(activation);if(stage!=null&&!Set.of("PREPARE_REQUESTED","LIMIT_REQUESTED","LIMIT_ACTIVE_DRAINING","GATEWAY_DRAINED","TC_APPLY_PENDING","COMPLETED").contains(stage))throw invalid();}
        else if(mode!=Mode.CURRENT){identifier(query);if(image==null||!image.matches("sha256:[0-9a-f]{64}"))throw invalid();}
        if(mode==Mode.TC_DEPLOYMENT_GUARD){identifier(deployment);try{guard=Long.valueOf(required(values,"runtimeConfigExpectedGuardVersion"));}catch(NumberFormatException failure){throw invalid();}if(guard<1)throw invalid();}
        Path network=values.containsKey("runtimeConfigNetworkOutput")?Path.of(values.get("runtimeConfigNetworkOutput")):null;
        if(network!=null&&network.toAbsolutePath().normalize().equals(output.toAbsolutePath().normalize()))throw invalid();
        return new Request(mode,activation,query,stage,image,deployment,guard,output,network);
    }
    public static int run(String[] arguments, Reader reader) {
        final Request request;try{request=parse(arguments);}catch(IllegalArgumentException failure){return 2;}
        try {
            var result=reader.read(request);
            if(!Set.of("READY","WAIT","BOOTSTRAP_REQUIRED").contains(result.get("decision")))return 4;
            Path target=request.output().toAbsolutePath().normalize();Files.createDirectories(target.getParent());
            var options=new org.yaml.snakeyaml.DumperOptions();options.setDefaultFlowStyle(org.yaml.snakeyaml.DumperOptions.FlowStyle.BLOCK);
            Files.writeString(target,new org.yaml.snakeyaml.Yaml(options).dump(result),StandardCharsets.UTF_8);
            if(request.networkOutput()!=null){Path network=request.networkOutput().toAbsolutePath().normalize();Files.createDirectories(network.getParent());Files.writeString(network,new org.yaml.snakeyaml.Yaml(options).dump(result.get("networkRetention")),StandardCharsets.UTF_8);}
            return 0;
        } catch(Exception failure) { return 4; }
    }
    public static Map<String,Object> read(Request request, RuntimeConfigRepository repository) {
        var snapshot=repository.snapshot();var result=new LinkedHashMap<String,Object>();
        result.put("schemaVersion",1);result.put("mode",request.mode().name());
        result.put("statusRequestId",request.statusRequestId());result.put("activationRequestId",request.activationRequestId());
        result.put("observedAt",Instant.now().toString());result.put("activeRevision",snapshot.revision());
        result.put("activeVersion",snapshot.version());result.put("operationId",snapshot.operation());
        result.put("operationVersion",snapshot.operationVersion());result.put("stage",snapshot.stage());
        result.put("admissionOpen",snapshot.admissionOpen());result.put("limitEpoch",snapshot.epoch());
        result.put("normalizationPending",snapshot.normalizationPending());result.put("guardRequestId",snapshot.guard());
        result.put("runtimeReady",snapshot.revision()!=null&&snapshot.admissionOpen()&&!snapshot.normalizationPending());
        result.put("drain",repository.drainSnapshot());
        result.put("networkRetention",Map.of("netpol",Map.of("retainedRuntimeUrls",repository.referencedRuntimeUrls(),"retainedSystemBackends",repository.referencedSystemBackends())));
        if(snapshot.revision()==null){result.put("decision",request.mode()==Mode.OPERATION?"WAIT":"BOOTSTRAP_REQUIRED");return seal(result);}
        if(snapshot.operation()!=null)result.put("operation",repository.operationDetails(snapshot.operation()));
        if(request.mode()==Mode.CURRENT){result.put("decision",Boolean.TRUE.equals(result.get("runtimeReady"))?"READY":"WAIT");}
        else if(request.mode()==Mode.OPERATION){
            if(snapshot.operation()==null||!request.activationRequestId().equals(repository.operationDetails(snapshot.operation()).get("request_id")))throw new IllegalStateException("설정 요청이 현재 operation과 다릅니다.");
            if("FAILED".equals(snapshot.stage()))throw new IllegalStateException("설정 operation이 실패했습니다.");
            if("COMPLETED".equals(snapshot.stage())&&request.expectedStage()!=null&&!"COMPLETED".equals(request.expectedStage()))throw new IllegalStateException("설정 operation의 요구 단계가 이미 끝났습니다.");
            result.put("decision",(request.expectedStage()==null?"COMPLETED".equals(snapshot.stage())&&!snapshot.normalizationPending():request.expectedStage().equals(snapshot.stage()))?"READY":"WAIT");
        }else if(request.mode()==Mode.CURRENT_TC_DEPLOYMENT){
            result.put("expectedImageDigest",request.expectedImageDigest());
            result.put("decision",snapshot.admissionOpen()&&"COMPLETED".equals(snapshot.stage())&&snapshot.guard()==null?"READY":"WAIT");
        }else{
            var guard=repository.guardDetails(request.deploymentRequestId());
            if(((Number)guard.get("version")).longValue()!=request.expectedGuardVersion()
                    ||!request.expectedImageDigest().equals(guard.get("image_digest"))
                    ||!snapshot.revision().equals(guard.get("active_revision"))
                    ||!Set.of("APPLYING","COMPLETED").contains(guard.get("state"))
                    ||"APPLYING".equals(guard.get("state"))&&!request.deploymentRequestId().equals(snapshot.guard()))throw new IllegalStateException("배포 guard 식별자가 다릅니다.");
            result.put("guard",guard);result.put("decision","READY");
        }
        if("READY".equals(result.get("decision")))result.put("artifact",repository.artifactDetails(snapshot.revision()));
        return seal(result);
    }
    private static Map<String,Object> seal(LinkedHashMap<String,Object> result){result.put("snapshotSha256",RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(result)));return result;}
    private static Map<String,Object> databaseRead(Request request) {
        var environment=System.getenv();String url=required(environment,"AI_GATEWAY_DB_URL");
        var source=new DriverManagerDataSource(url,required(environment,"AI_GATEWAY_DB_USER"),required(environment,"AI_GATEWAY_DB_PASSWORD"));
        var options=new java.util.Properties();options.setProperty("connectTimeout","5");options.setProperty("socketTimeout","10");options.setProperty("readOnly","true");source.setConnectionProperties(options);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return tx.execute(status->read(request,new RuntimeConfigRepository(JdbcClient.create(source),tx)));
    }
    public static void main(String[] arguments) {
        int code=run(arguments,RuntimeConfigStatusCommand::databaseRead);
        if(code!=0)System.err.println(code==2?"설정 상태 조회 인자가 잘못되었습니다.":"설정 상태를 안전하게 조회할 수 없습니다.");
        System.exit(code);
    }
    private static String required(Map<String,String> values,String name){String value=values.get(name);if(value==null||value.isBlank())throw invalid();return value;}
    private static void identifier(String value){if(value==null||!value.matches("[A-Za-z0-9_.:-]{1,256}"))throw invalid();}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("설정 상태 조회 인자 오류");}
}
