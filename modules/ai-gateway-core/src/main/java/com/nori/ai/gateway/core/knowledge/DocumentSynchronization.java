package com.nori.ai.gateway.core.knowledge;

import static com.nori.ai.gateway.core.logging.DiagnosticLog.*;
import static java.lang.System.Logger.Level.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.util.*;
import static com.nori.ai.gateway.core.knowledge.DocumentCorpus.*;

/** 외부 호출 중에는 저장소 트랜잭션을 열지 않고, 완성된 묶음만 마지막에 활성화합니다. */
public final class DocumentSynchronization {
    private final DocumentObjectStore objects;
    private final DocumentExtractor extractor;
    private final DocumentIndexStore store;
    private final DocumentKeywordIndex keywords;
    private final InferenceClient inference;
    public DocumentSynchronization(DocumentObjectStore objects, DocumentExtractor extractor, DocumentIndexStore store, DocumentKeywordIndex keywords, InferenceClient inference) {
        this.objects = objects; this.extractor = extractor; this.store = store; this.keywords = keywords; this.inference = inference;
    }
    public Bundle synchronize(VerifiedSystemScope scope, List<Source> sources, Limits limits, String model, String configSha, int dimension) {
        return synchronize(scope,sources,limits,model,configSha,dimension,null,null);
    }
    public Bundle synchronize(VerifiedSystemScope scope,List<Source> sources,Limits limits,String model,String configSha,int dimension,EmbeddingSpace space,String configRevision) {
        return synchronize(scope,sources,limits,model,configSha,dimension,space,configRevision,true);
    }
    public Bundle prepare(VerifiedSystemScope scope,List<Source> sources,Limits limits,String model,String configSha,EmbeddingSpace space,String revision){return synchronize(scope,sources,limits,model,configSha,space.dimension(),space,revision,false);}
    private Bundle synchronize(VerifiedSystemScope scope,List<Source> sources,Limits limits,String model,String configSha,int dimension,EmbeddingSpace space,String configRevision,boolean activate) {
        String target=EmbeddingSpace.digest(activate+":"+configSha+":"+(space==null?model+":"+dimension:space.toString()));
        try(var lease=store.beginSynchronization(scope,target,configRevision)) {
            if(lease.completed().isPresent()) {
                var complete=store.load(scope,lease.completed().get());
                if(activate)try(var prepared=keywords.prepare(scope,complete)){var identity=store.activeIdentity(scope);if(identity.isPresent()&&identity.get().id().equals(complete.id()))keywords.install(scope,prepared,identity.get());else if(identity.isEmpty())keywords.install(scope,prepared);}
                if(configRevision!=null)store.bindRevision(scope,configRevision,complete.id());return complete;
            }
            var cancellation=new com.nori.ai.gateway.core.job.CancellationToken();cancellation.ownership(lease::assertLive);
            java.util.concurrent.ScheduledExecutorService heartbeat=lease.attempt()==0?null:java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("index-lease").factory());
            if(heartbeat!=null)heartbeat.scheduleWithFixedDelay(()->{try{lease.renew();}catch(RuntimeException lost){cancellation.signal(com.nori.ai.gateway.core.job.CancellationToken.Reason.OWNER_LOST);}},10,10,java.util.concurrent.TimeUnit.SECONDS);
            try{return build(scope,sources,limits,model,configSha,dimension,space,configRevision,lease,cancellation,activate);}
            finally{if(heartbeat!=null){heartbeat.shutdownNow();try{if(!heartbeat.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS))throw new IllegalStateException("색인 실행권 갱신기가 종료되지 않았습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("색인 종료가 중단되었습니다",interrupted);}}}
        }
    }
    private Bundle build(VerifiedSystemScope scope,List<Source> sources,Limits limits,String model,String configSha,int dimension,EmbeddingSpace space,String configRevision,DocumentIndexStore.SynchronizationLease lease,com.nori.ai.gateway.core.job.CancellationToken cancellation,boolean activate) {
        long logStarted=System.nanoTime();event(System.getLogger(getClass().getName()),INFO,"DOCUMENT_SYNC_STARTED","system",scope.boundSystem(),"sources",sources.size(),"model",model);
        store.cleanNonActive(scope);
        var documents = new ArrayList<Document>();
        record Located(Source source,DocumentObjectStore.ObjectKey key) {}
        var listed = new ArrayList<Located>();
        for (var source : sources) {
            for(var key:objects.list(source))listed.add(new Located(source,key));
        }
        listed.sort((a,b)->{
            int key=Arrays.compareUnsigned(a.key().key().getBytes(java.nio.charset.StandardCharsets.UTF_8),b.key().key().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return key!=0?key:Arrays.compareUnsigned(a.source().bucket().getBytes(java.nio.charset.StandardCharsets.UTF_8),b.source().bucket().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        });
        for (var located : listed) {
                long documentStarted=System.nanoTime();var source=located.source();var key=located.key();
                var previous=store.currentRevision(scope,source.bucket(),key.key());
                var parsed = extractor.extract(source, key.key(), objects.download(source, key, limits.maxFileBytes()), limits);
                var parents = new ArrayList<Parent>();
                for (var parent : parsed.parents()) {
                    var children = new ArrayList<Child>();
                    for (var child : parent.children()) children.add(new Child(child.id(), child.ordinal(), child.location(), child.header(), child.bodyMasked(), child.identifiers(), embed(scope,child.header()+"\n"+child.bodyMasked(),dimension,space,cancellation)));
                    parents.add(new Parent(parent.id(), parent.location(), parent.header(), parent.bodyMasked(), parent.bodySha256(), children));
                }
                event(System.getLogger(getClass().getName()),INFO,"DOCUMENT_SYNC_OBJECT","system",scope.boundSystem(),"objectKey",key.key(),"size",key.size(),"revision",parsed.revision(),"operation",previous.isEmpty()?"NEW":previous.get().equals(parsed.revision())?"UNCHANGED":"UPDATED","blocks",parents.size(),"chunks",parents.stream().mapToInt(p->p.children().size()).sum(),"durationMs",(System.nanoTime()-documentStarted)/1_000_000);
                documents.add(new Document(parsed.id(), parsed.bucket(), parsed.objectKey(), parsed.revision(), parsed.title(), parsed.permissions(), parsed.issues(), parents));
        }
        var answers = new ArrayList<Answer>();
        var originalAnswers=store.activeAnswers(scope);
        for (var answer : originalAnswers) {
            boolean current = answer.locations().stream().allMatch(location -> documents.stream().anyMatch(d -> d.issues().isEmpty() && d.bucket().equals(location.bucket())
                && d.objectKey().equals(location.objectKey()) && d.revision().equals(location.revision()) && d.parents().stream().anyMatch(p -> p.location().section().equals(location.section())
                && p.location().lineFrom() <= location.lineFrom() && p.location().lineTo() >= location.lineTo())));
            if (current && !answer.locations().isEmpty()) {
                var permissions=new HashSet<String>();
                for(var location:answer.locations())for(var document:documents)if(document.bucket().equals(location.bucket()) && document.objectKey().equals(location.objectKey()))permissions.addAll(document.permissions());
                answers.add(new Answer(answer.id(), answer.questionMasked(), answer.locations(), permissions, embed(scope,answer.questionMasked(),dimension,space,cancellation)));
            }
        }
        var bundle = new Bundle(UUID.randomUUID(), model, dimension, configSha, documents, answers,space);
        store.saveBuilding(scope,bundle,lease);
        // Lucene도 DB에 실제 저장된 청크로 구성합니다. 준비 실패 시 이전 ACTIVE를 건드리지 않습니다.
        var stored = store.load(scope, bundle.id());
        var preparedBundle = new Bundle(stored.id(), stored.embeddingModel(), stored.dimension(), stored.configSha256(), stored.documents(), answers,stored.space());
        try (var prepared = keywords.prepare(scope, preparedBundle)) {
            store.finish(scope,bundle,originalAnswers.stream().map(Answer::id).collect(java.util.stream.Collectors.toSet()),lease,configRevision,activate);
            if(activate){var identity=store.activeIdentity(scope);if(identity.isPresent()&&identity.get().id().equals(bundle.id()))keywords.install(scope,prepared,identity.get());else if(identity.isEmpty())keywords.install(scope,prepared);}
        }
        store.collectUnused(scope);
        event(System.getLogger(getClass().getName()),INFO,"DOCUMENT_SYNC_COMPLETED","system",scope.boundSystem(),"documents",documents.size(),"answers",answers.size(),"durationMs",(System.nanoTime()-logStarted)/1_000_000);
        return bundle;
    }
    private float[] embed(VerifiedSystemScope scope,String text,int dimension,EmbeddingSpace space,com.nori.ai.gateway.core.job.CancellationToken cancellation) {
        cancellation.assertLive();
        if(space!=null){var reused=store.reusableVector(scope,space,text);if(reused.isPresent())return reused.get();}
        var values = inference.embed(List.of(text),com.nori.ai.gateway.core.job.InferenceCallContext.operation(scope.boundSystem().name(),com.nori.ai.gateway.core.job.InferenceCallContext.OwnerKind.INDEX,cancellation,com.nori.ai.gateway.core.job.InferenceCallContext.Purpose.INDEX_EMBEDDING));
        if (values == null || values.size() != 1 || values.getFirst() == null || values.getFirst().length != dimension || dimension < 1) throw invalidEmbedding();
        for (float value : values.getFirst()) if (!Float.isFinite(value)) throw invalidEmbedding();
        cancellation.assertLive();if(space!=null)store.rememberVector(scope,space,text,values.getFirst());
        return values.getFirst();
    }
    private static InferenceClient.EmbeddingFailed invalidEmbedding() { return new InferenceClient.EmbeddingFailed(InferenceClient.FailureReason.EMPTY_RESPONSE, null); }
}
