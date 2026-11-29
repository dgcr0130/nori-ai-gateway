package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.integration.system.*;
import com.nori.ai.gateway.persistence.queue.*;
import java.net.URI;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.springframework.transaction.support.TransactionTemplate;

/** I의 격리 classloader 시험이 실제 G 생산자·DB·제어 HTTP를 연결하는 재사용 회귀 fixture입니다. */
public class ToolCallGateFixture extends P09QueueSupport {
    public static final Set<String> PERMISSIONS=Set.of("EQP_READ","MODEL_READ","AI_LOG_READ","AI_TRACE_READ");
    private final Map<String,JobScopeRecord> assigned=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String,String> delegations=new java.util.concurrent.ConcurrentHashMap<>();
    @Override protected long runtimeJobs(){return 100;}
    @Override protected long runtimeQueued(){return 120;}
    @Override protected Map<String,Object> extraApplicationProperties(){var values=new HashMap<>(super.extraApplicationProperties());values.put("ai.gateway.test-hooks.clock.mode","SYSTEM");return values;}
    @Override protected VerifiedSystemScope scope(String actor){
        var now=clock().instant();String pdg=ToolCallGateRepository.hash(String.join("\n",new TreeSet<>(PERMISSIONS)));
        return new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef(actor),actor,PERMISSIONS,pdg,now,now.plusSeconds(60),UUID.randomUUID().toString());
    }
    public void open(Path directory){securityDirectory=directory;setupQueue();pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");}
    public String baseUrl(){return uri("").toString();}
    public String create(String actor,String delegation){
        var accepted=accept(actor,UUID.randomUUID().toString(),"질문",null,delegation);
        var row=context.getBean(TransactionTemplate.class).execute(tx->context.getBean(QueueJobRepository.class).claimBatch("paired-gateway",Duration.ofSeconds(120),clock().instant(),1)).getFirst();
        if(!row.jobId().equals(accepted.jobId()))throw new IllegalStateException("수동 claim의 호출이 다릅니다");
        assigned.put(row.jobId(),row);delegations.put(row.jobId(),delegation);return row.jobId();
    }
    public VerifiedSystemScope savedScope(String job){var row=assigned.get(job);return new VerifiedSystemScope(row.ownerSystem(),"fixture",new ActorRef(row.actorRef()),row.actorRef(),row.requestPerm(),row.requestPdg(),row.createdAt(),row.createdAt().plusSeconds(180),job,row.execution());}
    public ToolCallGate gate(){return context.getBean(ToolCallGate.class);}
    public String invoke(String job,String target,String credentialFile,long timeout){
        var settings=new SystemQuerySettings(Map.of(OwnerSystem.TC,new SystemQuerySettings.Endpoint(URI.create(target),Path.of(credentialFile))));
        var adapter=new HttpSystemQueryAdapter(settings,Clock.systemUTC(),new ContentSanitizer(),gate());
        var tool=ConfiguredTool.create(OwnerSystem.TC,"example.read","업무 조회",ToolKind.BUSINESS,SchemaContracts.parse("{\"type\":\"object\",\"additionalProperties\":false}"),SchemaContracts.parse("{\"type\":\"object\"}"),List.of("EQP_READ"),timeout);
        var token=new CancellationToken();token.deadline(assigned.get(job).jobDeadline(),Clock.systemUTC());
        var response=adapter.query(new SystemQueryPort.Request(savedScope(job),tool,SchemaContracts.parse("{}"),List.of(),delegations.get(job),ZoneOffset.UTC,token));
        return response.status().name()+":"+response.errorCode();
    }
    public boolean cancel(String job){return context.getBean(JobCancellationService.class).cancel(scope(savedScope(job).actorRef().value()),job);}
    public long metadataCount(){return jdbc().sql("SELECT count(*) FROM gw.system_query_call").query(Long.class).single();}
    public String callDeadline(String job){return jdbc().sql("SELECT deadline FROM gw.system_query_call WHERE job_id=:id ORDER BY created_at DESC LIMIT 1").param("id",job).query((rs,index)->rs.getTimestamp(1).toInstant()).single().toString();}
    public String startDeadline(String job){return jdbc().sql("SELECT start_valid_until FROM gw.system_query_call WHERE job_id=:id ORDER BY created_at DESC LIMIT 1").param("id",job).query(java.time.Instant.class).single().toString();}
    public void loseOwner(String job){jdbc().sql("UPDATE gw.job_runtime SET owner_instance='replacement',attempt=attempt+1 WHERE job_id=:id").param("id",job).update();}
    @Override @org.junit.jupiter.api.AfterEach public void close(){
        if(context!=null)for(var job:assigned.keySet())context.getBean(JobTerminalCommitter.class).commit(job,TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED));
        super.close();
    }
}
