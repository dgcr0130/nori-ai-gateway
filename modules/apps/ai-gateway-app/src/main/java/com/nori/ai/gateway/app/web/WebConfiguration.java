package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.persistence.repository.*;
import com.nori.ai.gateway.persistence.result.JobAuditReader;
import java.time.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods=false)
@Import({QueryController.class,ConversationController.class,AnalysisController.class,JobEventStreamController.class,
    EvidenceSourceController.class,BlockExportController.class,AuditQueryController.class,ApiExceptionHandler.class,
    ToolCallControlController.class,FeedbackController.class,ReviewController.class,FeedbackExceptionHandler.class})
public class WebConfiguration {
    @Bean ConversationCursor conversationCursor() {return new ConversationCursor();}
    @Bean ReviewCursor reviewCursor(){return new ReviewCursor();}
    @Bean ResultResponseAssembler resultResponseAssembler(JobRepository jobs,ConversationRepository conversations,ResultRepository results,ResultAccessEvaluator evaluator,KnowledgeDocumentStateReader documents) {return new ResultResponseAssembler(jobs,conversations,results,evaluator,documents);}
    @Bean JobAuditReader jobAuditReader(JdbcClient jdbc,Clock clock) {return new JobAuditReader(jdbc,clock);}
    @Bean EventReplayService eventReplayService(JobEventRepository events,JobRepository jobs,Clock clock) {return new EventReplayService(events,jobs,clock);}
    @Bean SseHub sseHub(EventReplayService replay,Environment env,Clock clock,com.nori.ai.gateway.app.config.CapacityProfile capacity,com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository runtime) {
        return new SseHub(replay,clock,env.getProperty("ai.gateway.sse.heartbeat",Duration.class,Duration.ofSeconds(15)),()->{
            int admission=Math.addExact(capacity.maxRunningJobs(),capacity.queuedDepth());
            int margin=env.getProperty("ai.gateway.relay.reconnectMarginPerPod",Integer.class,0);
            int bytes=env.getProperty("ai.gateway.relay.bufferBytesPerConnection",Integer.class,16384);
            Duration lifetime=capacity.jobLifetimeLimit();
            var active=runtime.snapshot();
            if(active.revision()!=null){
                var document=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(runtime.revisionDocument(active.revision()));
                if(document.has("capacity")){
                    var cap=document.path("capacity");admission=Math.addExact(cap.path("maxRunningJobs").asInt(),cap.path("maxQueuedJobs").asInt(cap.path("queuedDepth").asInt()));
                    lifetime=org.springframework.boot.convert.DurationStyle.detectAndParse(cap.path("jobLifetimeLimit").asString());
                }
                if(document.has("relay")){margin=document.path("relay").path("reconnectMarginPerPod").asInt();bytes=document.path("relay").path("bufferBytesPerConnection").asInt();}
            }
            if(margin<0)throw new IllegalArgumentException("SSE 재연결 예산이 잘못되었습니다");
            return new SseHub.Limits(Math.addExact(admission,margin),bytes,lifetime);
        });
    }
}
