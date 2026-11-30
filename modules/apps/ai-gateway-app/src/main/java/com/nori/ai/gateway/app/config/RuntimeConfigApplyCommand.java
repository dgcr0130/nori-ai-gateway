package com.nori.ai.gateway.app.config;

import java.nio.file.Path;
import java.util.*;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** 명시된 정본의 새 적용 의도만 게시합니다. worker·HTTP 서버·DDL은 실행하지 않습니다. */
public final class RuntimeConfigApplyCommand {
    public record Request(Path source,String requestId,Long expectedVersion) {}
    @FunctionalInterface public interface Writer {String publish(Request request) throws Exception;}
    private RuntimeConfigApplyCommand() {}
    public static Request parse(String[] arguments){
        var values=new LinkedHashMap<String,String>();
        for(String arg:arguments){int i=arg.indexOf('=');if(!arg.startsWith("--")||i<3)throw new IllegalArgumentException();String key=arg.substring(2,i),value=arg.substring(i+1);
            if(!Set.of("runtimeConfigSource","runtimeConfigRequestId","runtimeConfigExpectedVersion").contains(key)||value.isBlank()||values.putIfAbsent(key,value)!=null)throw new IllegalArgumentException();}
        String path=values.get("runtimeConfigSource"),id=values.getOrDefault("runtimeConfigRequestId",UUID.randomUUID().toString());
        if(path==null||!id.matches("[A-Za-z0-9_.:-]{1,128}"))throw new IllegalArgumentException();
        Long version=values.containsKey("runtimeConfigExpectedVersion")?Long.valueOf(values.get("runtimeConfigExpectedVersion")):null;
        if(version!=null&&version<0)throw new IllegalArgumentException();return new Request(Path.of(path),id,version);
    }
    public static int run(String[] args,Writer writer){
        final Request request;try{request=parse(args);}catch(IllegalArgumentException invalid){return 2;}
        // 응답 유실 시 같은 ID로 안전하게 재조회/재시도할 수 있도록 mutation 전에 표시합니다.
        System.out.println("requestId: "+request.requestId());
        try{String revision=writer.publish(request);System.out.println("configRevision: "+revision+"\ndecision: ACCEPTED");return 0;}catch(Exception failed){return 4;}
    }
    private static String publish(Request request) throws Exception {
        var env=System.getenv();String url=required(env,"AI_GATEWAY_DB_URL");
        var source=new DriverManagerDataSource(url,required(env,"AI_GATEWAY_DB_USER"),required(env,"AI_GATEWAY_DB_PASSWORD"));
        var options=new Properties();options.setProperty("connectTimeout","5");options.setProperty("socketTimeout","10");source.setConnectionProperties(options);
        var repository=new RuntimeConfigRepository(JdbcClient.create(source),new TransactionTemplate(new DataSourceTransactionManager(source)));
        long expected=request.expectedVersion()==null?repository.snapshot().version():request.expectedVersion();
        return RuntimeConfigCoordinator.stage(RuntimeConfigDocument.readActivation(request.source()),new RuntimeConfigCoordinator.Source(request.requestId(),env.getOrDefault("CI_PROJECT_ID","local"),env.getOrDefault("CI_PIPELINE_ID","local"),env.getOrDefault("CI_JOB_ID","local"),env.getOrDefault("CI_COMMIT_SHA","local")),repository,expected);
    }
    public static void main(String[] args){int code=run(args,RuntimeConfigApplyCommand::publish);if(code!=0)System.err.println(code==2?"설정 적용 인자가 잘못되었습니다.":"설정 적용 의도를 게시할 수 없습니다.");System.exit(code);}
    private static String required(Map<String,String> values,String key){String v=values.get(key);if(v==null||v.isBlank())throw new IllegalArgumentException();return v;}
}
