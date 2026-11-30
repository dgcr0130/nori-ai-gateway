package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.GatewaySystemsProperties;
import com.nori.ai.gateway.app.web.ResultResponseAssembler;
import com.nori.ai.gateway.core.job.JobRequestInput;
import com.nori.ai.gateway.core.llm.ClassificationService;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import com.nori.ai.gateway.persistence.repository.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;
import static org.mockito.Mockito.*;

/** 이전 실모델의 저장용 객체를 DB 읽기 대역으로 제공하며 현재 결과 접근·문서 revision 검사는 제품 코드를 쓴다. */
final class Stage8HistoryFixture {
    static ClassificationService.ContextSource source(Path root,GatewaySystemsProperties systems,CapabilityRegistry registry,
            VerifiedSystemScope scope,String predecessor,JsonNode previous) {
        Instant at=Instant.parse("2026-11-26T06:00:00Z");
        String id="job-"+predecessor;
        var jobs=mock(JobRepository.class);var conversations=mock(ConversationRepository.class);
        var results=mock(ResultRepository.class);var messages=mock(MessageRepository.class);
        var storedJob=new JobRepository.Job(id,1,"conversation","TC",scope.actorRef().value(),previous.path("terminal").path("jobStatus").asString(),at,at,at,null,null,null,id,"fixture","fixture","/v1/query");
        var conversation=new ConversationRepository.Conversation("conversation","TC",scope.actorRef().value(),at,at,"ACTIVE");
        var input=new JobRequestInput("m-"+predecessor,1,previous.path("question").asString(),Map.of());
        var stored=new ResultRepository.Result(previous.path("terminal").path("resultStatus").asString(),null,previous.path("payload").toString(),null,previous.path("terminal").path("resultSourceDeps").toString());
        when(jobs.find(scope,id)).thenReturn(Optional.of(storedJob));when(jobs.findRequestInput(scope,id)).thenReturn(Optional.of(input));
        when(conversations.find(scope,"conversation")).thenReturn(Optional.of(conversation));when(results.find(scope,id)).thenReturn(Optional.of(stored));
        when(messages.findByConversation(scope,"conversation")).thenReturn(List.of(
                new MessageRepository.Message(input.messageId(),"user",input.maskedQuestion(),"[]","[]",null,null),
                new MessageRepository.Message("a-"+predecessor,"assistant",previous.path("payload").path("answer").path("text").asString(),"[]","[]",id,null)));
        KnowledgeDocumentStateReader documents=(permissions,keys)->{
            var states=new HashMap<ResultSourceDeps.DocKey,KnowledgeDocumentStateReader.State>();
            for(var key:keys){
                var state=KnowledgeDocumentStateReader.State.UNAVAILABLE;
                String prefix="knowledge://TC/documents/nori-tc/";
                if(permissions.contains("AI_DOC_READ")&&key.sourceRef().startsWith(prefix))try{
                    String objectKey=URLDecoder.decode(key.sourceRef().substring(prefix.length()),StandardCharsets.UTF_8);
                    Path path=root.resolve("rag-documents/nori-tc").resolve(objectKey).normalize();
                    if(path.startsWith(root.resolve("rag-documents/nori-tc"))&&Files.isRegularFile(path)&&AnswerSnapshot.sha(Files.readString(path)).equals(key.revision()))state=KnowledgeDocumentStateReader.State.AVAILABLE;
                }catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
                states.put(key,state);
            }
            return states;
        };
        var access=new ResultResponseAssembler(jobs,conversations,results,new ResultAccessEvaluator(),documents);
        return new ClassificationInputs(systems,registry,messages,access,2,jobs);
    }
}
