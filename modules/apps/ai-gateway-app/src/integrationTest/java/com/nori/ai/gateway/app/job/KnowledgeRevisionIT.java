package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.inference.OllamaEndpointStub;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.security.ScopeAssembler;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.port.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.workflow.WorkflowGrounding;
import com.nori.ai.gateway.integration.inference.*;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.repository.DocumentIndexRepository;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

/** 저장 묶음의 실제 factory/claim/index binding/HTTP embedding/CPU 검색을 연결합니다. 실제 서버 성능 시험은 아닙니다. */
class KnowledgeRevisionIT extends P09QueueSupport {
    private final OllamaEndpointStub a=new OllamaEndpointStub();
    private final OllamaEndpointStub b=new OllamaEndpointStub(request->request.path().equals("/v1/embeddings")?new OllamaEndpointStub.Json(200,OllamaEndpointStub.embeddingResponse(2)):OllamaEndpointStub.healthy(request));
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    @Override protected Map<String,Object> extraApplicationProperties(){
        var values=new HashMap<String,Object>(super.extraApplicationProperties());
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("modern",new org.springframework.core.io.FileSystemResource(Path.of(System.getProperty("aigw.rootDir"),"config/ai-gateway.yaml"))))for(String key:((org.springframework.core.env.EnumerablePropertySource<?>)source).getPropertyNames())if(key.startsWith("ai.gateway.inference."))values.put(key,source.getProperty(key));}catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        values.put("ai.gateway.inference.profiles.generation.tc-chat-current.serverModel","qwen3:4b");values.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.serverModel","bge-m3");values.put("ai.gateway.inference.profiles.embedding.tc-embedding-current.dimensions",3);
        values.put("ai.gateway.inference.generation.endpoints[0].baseUrl",a.baseUrl()+"/v1");values.put("ai.gateway.inference.embedding.endpoints[0].baseUrl",a.baseUrl()+"/v1");return values;
    }
    @BeforeEach void ready(){
        a.respond(request->{if(!request.path().equals("/v1/chat/completions"))return OllamaEndpointStub.healthy(request);var body=json.readTree(request.body());var messages=new ArrayList<com.nori.ai.gateway.core.budget.ChatMessage>();for(var message:body.path("messages"))messages.add(new com.nori.ai.gateway.core.budget.ChatMessage(com.nori.ai.gateway.core.budget.ChatMessage.Role.valueOf(message.path("role").asString().toUpperCase(Locale.ROOT)),message.path("content").asString()));String answer="답변";int prompt=context.getBean(com.nori.ai.gateway.core.budget.PromptTokenCounting.class).count(messages),completion=context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class).countText(answer);var response=json.createObjectNode().put("id","fixture").put("object","chat.completion").put("created",1).put("model","qwen3:4b");response.putArray("choices").addObject().put("index",0).put("finish_reason","stop").putObject("message").put("role","assistant").put("content",answer);response.putObject("usage").put("prompt_tokens",prompt).put("completion_tokens",completion).put("total_tokens",prompt+completion);return new OllamaEndpointStub.Json(200,response.toString());});
        var readiness=context.getBean(InferenceReadinessService.class);readiness.refresh();assertThat(readiness.ready()).as("로컬 HTTP 요청=%s",a.received().stream().map(OllamaEndpointStub.Received::path).toList()).isTrue();readiness.stop();pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");a.clear();}
    @AfterEach void closeServers(){a.close();b.close();}
    private VerifiedSystemScope maintenance(){return new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("actor"),"actor",Set.of("EQP_READ"),"pdg",Instant.MIN,Instant.MAX,UUID.randomUUID().toString());}
    private VerifiedSystemScope user(JobScopeRecord job){var scope=context.getBean(ScopeAssembler.class).forWorker(job);assertThat(scope.perm()).isEqualTo(job.requestPerm());assertThat(scope.pdg()).isEqualTo(job.requestPdg());return scope;}
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value){return (Map<String,Object>)value;}
    private String prepareB(String base){
        var repo=context.getBean(RuntimeConfigRepository.class);var gateway=SchemaContracts.JSON.readValue(repo.executionRevision(base).document(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        var inference=map(gateway.get("inference"));var embedding=map(inference.get("embedding"));String endpointId=(String)map(((List<?>)embedding.get("endpoints")).getFirst()).get("id");String profile=(String)embedding.get("modelProfile");var configured=map(map(map(inference.get("profiles")).get("embedding")).get(profile));
        configured.put("embeddingSpaceId","modern-space-b");configured.put("dimensions",2);configured.put("revision","b".repeat(64));
        map(inference.get("resourceGroups")).put("local-b",Map.of("maxConcurrentRequests",1,"physicalResourceId","fixture-local-b"));embedding.put("endpoints",List.of(Map.of("id",endpointId,"baseUrl",b.baseUrl()+"/v1","resourceGroup","local-b","maxConcurrentRequests",1)));
        var env=RuntimeWorkflowFactory.environment(gateway);var doc=ModelProfileSettings.document(env);var limits=new TreeMap<String,Long>();doc.resourceGroups().forEach((id,group)->limits.put("GROUP:"+id,group.maxConcurrentRequests().longValue()));for(var role:List.of(doc.generation(),doc.embedding()))for(var endpoint:role.endpoints())limits.put("ENDPOINT:"+endpoint.id(),endpoint.maxConcurrentRequests().longValue());
        String text=SchemaContracts.canonicalize(SchemaContracts.JSON.writeValueAsString(gateway)),hash=AnswerSnapshot.sha(text),id="modern-b";
        repo.prepare(new RuntimeConfigRepository.Revision(id,hash,text,"fixture","pipeline","job","commit",hash,"c".repeat(64),hash,hash,"fixture-v2",5,25,60,180,limits));context.getBean(RuntimeConfigRegistry.class).prepare(id);return id;
    }
    private DocumentSynchronization synchronization(RuntimeConfigRegistry.Handle handle,boolean fail){
        var source=new DocumentObjectStore(){public List<ObjectKey> list(DocumentCorpus.Source source){return List.of(new ObjectKey("a.md",1));}public Content download(DocumentCorpus.Source source,ObjectKey key,int max){return new Content("a".repeat(64),new byte[0],false);}};
        DocumentExtractor extractor=(sources,key,content,limits)->{if(fail)throw new IllegalStateException("고정 준비 실패");var location=new DocumentLocation("bucket","a.md",content.revision(),"절",1,1);var child=new DocumentCorpus.Child(UUID.randomUUID(),0,location,"설정","T3 고정 본문",List.of("T3"),new float[0]);return new DocumentCorpus.Document(UUID.randomUUID(),"bucket","a.md",content.revision(),"설정",Set.of("EQP_READ"),List.of(),List.of(new DocumentCorpus.Parent(UUID.randomUUID(),location,"설정",child.bodyMasked(),EmbeddingSpace.digest(child.bodyMasked()),List.of(child))));};
        return new DocumentSynchronization(source,extractor,context.getBean(DocumentIndexRepository.class),context.getBean(MemoryDocumentKeywordIndex.class),handle.bundle().inference().orElseThrow());
    }
    @SuppressWarnings("unchecked") private DocumentSearch search(RuntimeConfigRegistry.Bundle bundle){
        Object workflow=org.springframework.test.util.AopTestUtils.getUltimateTargetObject(bundle.workflow());var grounding=(Optional<WorkflowGrounding>)org.springframework.test.util.ReflectionTestUtils.getField(workflow,"grounding");return (DocumentSearch)org.springframework.test.util.ReflectionTestUtils.getField(grounding.orElseThrow(),"search");
    }
    @Test void cancelledExpiredAndForeignOwnerCannotBindOrLoadAReader(){
        pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");
        var tx=context.getBean(TransactionTemplate.class);var queue=context.getBean(QueueJobRepository.class);var configs=context.getBean(RuntimeConfigRegistry.class);var index=context.getBean(MemoryDocumentKeywordIndex.class);
        for(String actor:List.of("cancelled","expired","foreign"))accept(actor,"fence-"+actor,"T3",null,dlg());
        var jobs=tx.execute(status->queue.claimBatch("fence-worker",Duration.ofMinutes(5),clock().instant(),5));assertThat(jobs).hasSize(3);long before=index.preparationCount();
        var cancel=jobs.stream().filter(job->job.actorRef().equals("cancelled")).findFirst().orElseThrow();
        assertThat(context.getBean(com.nori.ai.gateway.persistence.repository.JobRepository.class).requestCancel(scope("cancelled"),cancel.jobId(),"CANCELLED")).isTrue();
        try(var handle=configs.acquire(cancel.execution())){assertThatThrownBy(()->handle.bundle().bindKnowledge(user(cancel))).hasMessageContaining("실행권");}
        var foreign=jobs.stream().filter(job->job.actorRef().equals("foreign")).findFirst().orElseThrow();var original=user(foreign);var e=foreign.execution();var stale=new JobExecution(e.jobId(),"another-owner",e.attempt(),e.configRevision(),e.jobSeq());var foreignScope=new VerifiedSystemScope(original.boundSystem(),original.authenticatedServiceRef(),original.actorRef(),original.sub(),original.perm(),original.pdg(),original.issuedAt(),original.expiresAt(),original.requestId(),stale);
        try(var handle=configs.acquire(e)){assertThatThrownBy(()->handle.bundle().bindKnowledge(foreignScope)).hasMessageContaining("실행권");}
        clock().advance(181);var expired=jobs.stream().filter(job->job.actorRef().equals("expired")).findFirst().orElseThrow();assertThat(state(expired.jobId())).isEqualTo("RUNNING");assertThat(clock().instant()).isAfter(expired.jobDeadline());try(var handle=configs.acquire(expired.execution())){assertThatThrownBy(()->handle.bundle().bindKnowledge(user(expired))).hasMessageContaining("실행권");}
        assertThat(index.preparationCount()).isEqualTo(before);assertThat(index.loaderCount()).isZero();assertThat(jdbc().sql("SELECT count(*) FROM gw.job_runtime WHERE index_reference IS NOT NULL").query(Integer.class).single()).isZero();
        for(var job:jobs){assertThat(context.getBean(com.nori.ai.gateway.persistence.repository.JobRepository.class).requestCancel(scope(job.actorRef()),job.jobId(),"CANCELLED")).isTrue();assertThat(context.getBean(JobTerminalCommitter.class).commit(job.execution(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED))).isTrue();assertThat(state(job.jobId())).isEqualTo("CANCELLED");}assertThat(jdbc().sql("SELECT count(*) FROM gw.job_runtime WHERE admission_held OR job_held").query(Integer.class).single()).isZero();
    }
    @Test void modernStoredBundleKeepsOldSpaceAndCurrentAccessWhilePreparationAndGcRespectLiveReferences()throws Exception{
        var repo=context.getBean(RuntimeConfigRepository.class);var configs=context.getBean(RuntimeConfigRegistry.class);var store=context.getBean(DocumentIndexRepository.class);var index=context.getBean(MemoryDocumentKeywordIndex.class);var tx=context.getBean(TransactionTemplate.class);String oldRevision=repo.snapshot().revision();
        var sources=List.of(new DocumentCorpus.Source("bucket","",Set.of("EQP_READ")));var limits=new DocumentCorpus.Limits(1048576,200,450,60);DocumentCorpus.Bundle old;
        try(var handle=configs.acquireRevision(oldRevision)){var space=handle.bundle().embeddingSpace().orElseThrow();old=synchronization(handle,false).synchronize(maintenance(),sources,limits,"bge-m3","d".repeat(64),3,space,oldRevision);}
        var accepted=accept("actor","old-search","T3",null,dlg());var jobs=tx.execute(status->context.getBean(QueueJobRepository.class).claimBatch("snapshot-worker",Duration.ofMinutes(5),clock().instant(),5));assertThat(jobs).hasSize(1);var job=jobs.getFirst();assertThat(job.jobId()).isEqualTo(accepted.jobId());var scope=user(job);
        String next=prepareB(oldRevision);DocumentCorpus.Bundle prepared;var before=store.activeIdentity(maintenance()).orElseThrow();
        try(var handle=configs.acquireRevision(next)){
            var values=org.springframework.boot.context.properties.bind.Binder.get(handle.bundle().environment()).bind("ai.gateway.inference",org.springframework.boot.context.properties.bind.Bindable.mapOf(String.class,Object.class)).orElseThrow(()->new IllegalStateException("프로필 누락"));assertThat(SchemaContracts.JSON.readTree(SchemaContracts.JSON.writeValueAsString(values)).path("embedding").path("endpoints").isObject()).isTrue();assertThat(SchemaContracts.JSON.readTree(repo.revisionDocument(next)).path("inference").path("embedding").path("endpoints").isArray()).isTrue();
            var space=handle.bundle().embeddingSpace().orElseThrow();assertThatThrownBy(()->synchronization(handle,true).prepare(maintenance(),sources,limits,"bge-m3","e".repeat(64),space,next)).hasMessageContaining("고정 준비 실패");assertThat(store.activeIdentity(maintenance())).contains(before);
            try{prepared=synchronization(handle,false).prepare(maintenance(),sources,limits,"bge-m3","e".repeat(64),space,next);}catch(InferenceClient.EmbeddingFailed failure){throw new AssertionError("B 준비: "+failure.reason()+"/"+failure.errorClass()+"/HTTP="+b.received().stream().map(OllamaEndpointStub.Received::path).toList(),failure);}assertThat(store.activeIdentity(maintenance())).contains(before);
        }
        try(var oldHandle=configs.acquire(job.execution());var heldReader=oldHandle.bundle().bindKnowledge(scope)){
            var propertyReads=new java.util.concurrent.atomic.AtomicInteger();((org.springframework.core.env.ConfigurableEnvironment)oldHandle.bundle().environment()).getPropertySources().addFirst(new org.springframework.core.env.PropertySource<Object>("profile-read-counter"){public Object getProperty(String name){if(name.startsWith("ai.gateway.inference"))propertyReads.incrementAndGet();return null;}});
            for(int attempt=0;attempt<5;attempt++){assertThat(oldHandle.bundle().embeddingSpace()).isPresent();try(var reference=oldHandle.bundle().bindKnowledge(scope)){assertThat(reference).isNotNull();}}assertThat(propertyReads).hasValue(0);
            assertThat(jdbc().sql("SELECT index_reference->>'id' FROM gw.job_runtime WHERE job_id=:id").param("id",job.jobId()).query(String.class).single()).isEqualTo(old.id().toString());
            tx.executeWithoutResult(status->{assertThat(repo.begin(next,next,repo.snapshot().version(),next,null)).isTrue();assertThat(repo.activateTarget(next,0,new RuntimeConfigRepository.Ack(next,0,next,"c".repeat(64),"a".repeat(64)))).isTrue();store.activatePrepared(maintenance(),next);});
            a.clear();b.clear();var oldSearch=search(oldHandle.bundle());var found=oldSearch.search(scope,"T3",List.of("T3"),SearchSettings.defaults());assertThat(found.semantic()).singleElement().satisfies(hit->{assertThat(hit.child().embedding()).hasSize(3);assertThat(hit.child().bodyMasked()).isEqualTo("T3 고정 본문");});assertThat(a.count("/v1/embeddings")).isOne();assertThat(b.count("/v1/embeddings")).isZero();
            store.collectUnused(maintenance());assertThat(jdbc().sql("SELECT count(*) FROM kn.index_set WHERE id=:id").param("id",old.id()).query(Integer.class).single()).isOne();
            jdbc().sql("UPDATE kn.document SET permissions='[\"SECRET\"]'::jsonb WHERE index_set_id=:id").param("id",prepared.id()).update();assertThat(oldSearch.search(scope,"T3",List.of("T3"),SearchSettings.defaults()).semantic()).isEmpty();
            jdbc().sql("UPDATE kn.document SET permissions='[\"EQP_READ\"]'::jsonb WHERE index_set_id=:id").param("id",prepared.id()).update();a.clear();
            tx.executeWithoutResult(status->{jdbc().sql("DELETE FROM kn.document WHERE index_set_id=:id").param("id",prepared.id()).update();assertThat(store.currentRevision(maintenance(),"bucket","a.md")).isEmpty();assertThat(oldSearch.search(scope,"T3",List.of("T3"),SearchSettings.defaults()).semantic()).isEmpty();assertThat(a.count("/v1/embeddings")).isZero();status.setRollbackOnly();});
jdbc().sql("UPDATE kn.index_set SET state='INACTIVE' WHERE id=:id").param("id",prepared.id()).update();assertThat(oldSearch.search(scope,"T3",List.of("T3"),SearchSettings.defaults()).semantic()).isEmpty();jdbc().sql("UPDATE kn.index_set SET state='ACTIVE' WHERE id=:id").param("id",prepared.id()).update();
        }
        var profile=ModelProfileSettings.document(context.getEnvironment());var endpoint=profile.embedding().endpoints().getFirst();var group=profile.resourceGroups().get(endpoint.resourceGroup());var ref=new InferencePermitPort.Endpoint(endpoint.id(),endpoint.resourceGroup(),group.physicalResourceId(),endpoint.baseUrl(),endpoint.maxConcurrentRequests(),group.maxConcurrentRequests());var permit=context.getBean(InferencePermitRepository.class);
        var request=new InferencePermitPort.Request(UUID.randomUUID(),job.execution().instanceId(),oldRevision,"a".repeat(64),InferenceCallContext.job(scope,new CancellationToken(),InferenceCallContext.Purpose.QUERY_EMBEDDING),List.of(ref),Duration.ofSeconds(30));permit.enqueue(request);var held=permit.tryAcquire(request).orElseThrow();assertThat(permit.arm(held)).isTrue();assertThat(permit.finish(held,true,false,false)).isFalse();assertThat(context.getBean(com.nori.ai.gateway.persistence.repository.JobRepository.class).requestCancel(scope("actor"),job.jobId(),"CANCELLED")).isTrue();assertThat(context.getBean(JobTerminalCommitter.class).commit(job.execution(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED))).isTrue();assertThat(state(job.jobId())).isEqualTo("CANCELLED");assertThat(jdbc().sql("SELECT admission_held OR job_held FROM gw.job_runtime WHERE job_id=:id").param("id",job.jobId()).query(Boolean.class).single()).isFalse();store.collectUnused(maintenance());assertThat(jdbc().sql("SELECT count(*) FROM kn.index_set WHERE id=:id").param("id",old.id()).query(Integer.class).single()).isOne();
        assertThat(permit.finish(held,false,true,false)).isTrue();configs.evictUnused();store.collectUnused(maintenance());assertThat(jdbc().sql("SELECT count(*) FROM kn.index_set WHERE id=:id").param("id",old.id()).query(Integer.class).single()).as("ri=%s calls=%s jobs=%s active=%s lease=%s operations=%s",jdbc().sql("SELECT * FROM kn.revision_index").query().listOfRows(),jdbc().sql("SELECT config_revision,state,held_count FROM gw.inference_call").query().listOfRows(),jdbc().sql("SELECT j.id,j.status,r.config_revision FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id").query().listOfRows(),repo.snapshot(),jdbc().sql("SELECT completed_index,owner_token,lease_until FROM kn.synchronization_lease").query().listOfRows(),jdbc().sql("SELECT stage,base_revision,target_revision FROM gw.runtime_operation").query().listOfRows()).isZero();assertThat(jdbc().sql("SELECT count(*) FROM kn.vector_cache").query(Integer.class).single()).isOne();assertThat(index.references(maintenance(),old.id())).isZero();
        var newer=accept("actor","new-search","T3",null,dlg());var current=tx.execute(status->context.getBean(QueueJobRepository.class).claimBatch("snapshot-worker",Duration.ofMinutes(5),clock().instant(),5)).getFirst();assertThat(current.jobId()).isEqualTo(newer.jobId());var currentScope=user(current);
        try(var handle=configs.acquire(current.execution());var reference=handle.bundle().bindKnowledge(currentScope)) {a.clear();b.clear();assertThat(search(handle.bundle()).search(currentScope,"T3",List.of("T3"),SearchSettings.defaults()).semantic()).singleElement().satisfies(hit->assertThat(hit.child().embedding()).hasSize(2));assertThat(a.count("/v1/embeddings")).isZero();assertThat(b.count("/v1/embeddings")).isOne();}
        assertThat(index.activeBundle(maintenance())).contains(prepared.id());assertThat(index.snapshotCount()).isOne();
        assertThat(context.getBean(com.nori.ai.gateway.persistence.repository.JobRepository.class).requestCancel(scope("actor"),current.jobId(),"CANCELLED")).isTrue();assertThat(context.getBean(JobTerminalCommitter.class).commit(current.execution(),TerminalSpec.forCause(TerminalSpec.Cause.CANCELLED))).isTrue();assertThat(state(current.jobId())).isEqualTo("CANCELLED");assertThat(jdbc().sql("SELECT count(*) FROM gw.job_runtime WHERE admission_held OR job_held").query(Integer.class).single()).isZero();
    }
}
