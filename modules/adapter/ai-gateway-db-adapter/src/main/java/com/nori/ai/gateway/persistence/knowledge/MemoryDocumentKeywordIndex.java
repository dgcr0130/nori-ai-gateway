package com.nori.ai.gateway.persistence.knowledge;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import org.apache.lucene.analysis.ko.KoreanAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.*;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.ko.tokenattributes.PartOfSpeechAttribute;
import org.apache.lucene.analysis.ko.KoreanTokenizer;
import org.apache.lucene.analysis.ko.dict.UserDictionary;
import org.apache.lucene.store.ByteBuffersDirectory;
import java.io.IOException;
import java.util.*;

/** DB 정본에서 준비한 메모리 색인을 접수 전에 교체하며 디스크 파일을 만들지 않습니다. */
public final class MemoryDocumentKeywordIndex implements DocumentKeywordIndex, SearchLanguage, AutoCloseable {
    private final Map<String,MemorySet> active=new HashMap<>();
    private final Map<String,MemorySet> snapshots=new HashMap<>();
    private final java.util.function.Consumer<UUID> searchObservation;
    private final SearchExecution preparation;private final boolean ownPreparation;
    private final Map<String,Load> loading=new HashMap<>();
    private final Set<Thread> loaders=java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicLong preparations=new java.util.concurrent.atomic.AtomicLong();
    private static final class Load {final java.util.concurrent.CompletableFuture<MemorySet> future=new java.util.concurrent.CompletableFuture<>();final com.nori.ai.gateway.core.job.CancellationToken cancellation=new com.nori.ai.gateway.core.job.CancellationToken();int waiters;MemorySet memory;}
    public MemoryDocumentKeywordIndex(){this(id->{},new SearchExecution(Runtime.getRuntime().availableProcessors(),Runtime.getRuntime().availableProcessors()),true);}
    public static MemoryDocumentKeywordIndex observed(java.util.function.Consumer<UUID> observation){return new MemoryDocumentKeywordIndex(observation,new SearchExecution(Runtime.getRuntime().availableProcessors(),Runtime.getRuntime().availableProcessors()),true);}
    public static MemoryDocumentKeywordIndex withExecutor(SearchExecution executor){return new MemoryDocumentKeywordIndex(id->{},executor,false);}
    private MemoryDocumentKeywordIndex(java.util.function.Consumer<UUID> observation,SearchExecution executor,boolean own){searchObservation=Objects.requireNonNull(observation);preparation=Objects.requireNonNull(executor);ownPreparation=own;}
    private boolean closed;
    private static String key(String system,UUID id){return system+":"+id;}
    private static final class MemorySet implements Prepared {
        final String system; final UUID bundleId; final ByteBuffersDirectory directory;
        final DirectoryReader reader; final KoreanAnalyzer analyzer; boolean installed; int references; boolean retired,disposed;long activationEpoch;
        final DocumentCorpus.Bundle bundle;
        final Map<UUID,DocumentSearch.Hit> hits=new HashMap<>();
        MemorySet(String system,DocumentCorpus.Bundle bundle,ByteBuffersDirectory directory,DirectoryReader reader,KoreanAnalyzer analyzer) {
            this.system=system;this.bundleId=bundle.id();this.bundle=bundle;this.directory=directory;this.reader=reader;this.analyzer=analyzer;
            for(var doc:bundle.documents())if(doc.issues().isEmpty())for(var parent:doc.parents())for(var child:parent.children())
                if(child.location().bucket().equals(doc.bucket())&&child.location().objectKey().equals(doc.objectKey())&&child.location().revision().equals(doc.revision()))
                    hits.put(child.id(),new DocumentSearch.Hit(parent,child,doc.permissions()));
        }
        @Override public void close() { if(!installed)dispose(); }
        void dispose() { if(disposed)return;disposed=true;try(var ownedAnalyzer=analyzer;var ownedDirectory=directory;var ownedReader=reader) { } catch(IOException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(MemoryDocumentKeywordIndex.class.getName()),"MEMORY_DOCUMENT_KEYWORD_INDEX_FAILED",failure); throw new IllegalStateException("메모리 색인을 정리할 수 없습니다"); } }
    }
    @Override public Prepared prepare(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle) {return prepareBounded(scope,bundle,new com.nori.ai.gateway.core.job.CancellationToken());}
    private MemorySet prepareBounded(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle,com.nori.ai.gateway.core.job.CancellationToken cancellation){
        // 취소와 결과 생성이 겹쳐도 생성된 reader의 소유권을 잃지 않습니다.
        class Handoff {MemorySet result;boolean abandoned;synchronized void offer(MemorySet value){if(abandoned)value.close();else result=value;}synchronized MemorySet take(){var value=result;result=null;return value;}synchronized void abandon(){abandoned=true;if(result!=null){result.close();result=null;}}}
        var handoff=new Handoff();
        try{preparation.executeAdmitted(scope,cancellation,()->{handoff.offer(prepareDirect(scope,bundle));return true;});return handoff.take();}
        catch(RuntimeException|Error failure){handoff.abandon();throw failure;}
    }
    private MemorySet prepareDirect(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle) {
        preparations.incrementAndGet();
        var directory=new ByteBuffersDirectory();var analyzer=new KoreanAnalyzer();
        try {
            try(var writer=new IndexWriter(directory,new IndexWriterConfig(analyzer))) {
                for(var document:bundle.documents()) if(document.issues().isEmpty()) for(var parent:document.parents()) for(var child:parent.children()) {
                    var row=row(scope,bundle.id(),child.id(),document.permissions(),child.header()+"\n"+child.bodyMasked(),"DOCUMENT");
                    row.add(new StringField("bucket",document.bucket(),Field.Store.YES));row.add(new StringField("objectKey",document.objectKey(),Field.Store.YES));
                    row.add(new StringField("revision",document.revision(),Field.Store.YES));writer.addDocument(row);
                }
                for(var answer:bundle.answers())writer.addDocument(row(scope,bundle.id(),answer.id(),answer.permissions(),answer.questionMasked(),"VERIFIED_ANSWER"));
            }
            return new MemorySet(scope.boundSystem().name(),bundle,directory,DirectoryReader.open(directory),analyzer);
        } catch(IOException|RuntimeException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(MemoryDocumentKeywordIndex.class.getName()),"MEMORY_DOCUMENT_KEYWORD_INDEX_FAILED",failure);
            try { directory.close(); } catch(IOException cleanup) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(MemoryDocumentKeywordIndex.class.getName()),"MEMORY_DOCUMENT_KEYWORD_INDEX_FAILED",cleanup); throw new IllegalStateException("문서 색인 정리에 실패했습니다"); }
            finally { analyzer.close(); }
            throw new IllegalStateException("문서 색인 구성에 실패했습니다");
        }
    }
    private static Document row(VerifiedSystemScope scope,UUID bundle,UUID id,Set<String> permissions,String body,String kind) {
        var row=new Document();row.add(new StringField("system",scope.boundSystem().name(),Field.Store.YES));row.add(new StringField("bundle",bundle.toString(),Field.Store.YES));
        row.add(new StringField("id",id.toString(),Field.Store.YES));row.add(new StringField("kind",kind,Field.Store.YES));
        for(var permission:permissions)row.add(new StringField("permission",permission,Field.Store.YES));row.add(new TextField("body",body,Field.Store.NO));return row;
    }
    @Override public void install(VerifiedSystemScope scope,Prepared prepared) {
        MemorySet dispose=null;
        synchronized(this) {
            if(closed||!(prepared instanceof MemorySet memory)||!memory.system.equals(scope.boundSystem().name())||memory.installed)throw new IllegalArgumentException("색인 시스템이 일치하지 않습니다");
            var current=active.get(memory.system);if(current!=null&&current.activationEpoch>memory.activationEpoch)return;
            var existing=snapshots.get(key(memory.system,memory.bundleId));
            if(existing!=null){existing.activationEpoch=Math.max(existing.activationEpoch,memory.activationEpoch);memory.dispose();memory.installed=true;var previous=active.put(memory.system,existing);existing.retired=false;if(previous!=null&&previous!=existing){previous.retired=true;if(previous.references==0){snapshots.remove(key(previous.system,previous.bundleId));dispose=previous;}}}
            else {var previous=active.put(memory.system,memory);memory.installed=true;snapshots.put(key(memory.system,memory.bundleId),memory);if(previous!=null){previous.retired=true;if(previous.references==0){snapshots.remove(key(previous.system,previous.bundleId));dispose=previous;}}}
        }
        if(dispose!=null)dispose.dispose();
    }
    @Override public void install(VerifiedSystemScope scope,Prepared prepared,Active identity){
        if(!(prepared instanceof MemorySet memory)||!memory.bundleId.equals(identity.id()))throw new IllegalArgumentException("활성 묶음 관측이 다릅니다");memory.activationEpoch=identity.epoch();install(scope,prepared);
    }
    @Override public void observeActive(VerifiedSystemScope scope,Active identity){activateCached(scope,identity);}
    public boolean activateCached(VerifiedSystemScope scope,Active identity){
        MemorySet dispose=null;synchronized(this){var memory=snapshots.get(key(scope.boundSystem().name(),identity.id()));if(memory==null)return false;var previous=active.get(memory.system);
            if(previous!=null&&previous.activationEpoch>identity.epoch())return true;
            memory.activationEpoch=identity.epoch();memory.retired=false;active.put(memory.system,memory);
            if(previous!=null&&previous!=memory){previous.retired=true;if(previous.references==0){snapshots.remove(key(previous.system,previous.bundleId));dispose=previous;}}
        }if(dispose!=null)dispose.dispose();return true;
    }
    public synchronized long activationEpoch(VerifiedSystemScope scope){var memory=active.get(scope.boundSystem().name());return memory==null?0:memory.activationEpoch;}
    /** 명시한 불변 묶음을 참조합니다. 설치/참조 증감 외에는 전역 모니터를 잡지 않습니다. */
    @Override public Snapshot acquire(VerifiedSystemScope scope,UUID id) {
        final MemorySet memory;
        synchronized(this){memory=snapshots.get(key(scope.boundSystem().name(),id));if(closed||memory==null||memory.disposed)throw new IllegalStateException("검색 snapshot이 준비되지 않았습니다");memory.references++;}
        return new Snapshot(){private boolean released;public DocumentCorpus.Bundle bundle(){if(released)throw new IllegalStateException("검색 참조가 종료되었습니다");return memory.bundle;}
            public void close(){boolean dispose=false;synchronized(MemoryDocumentKeywordIndex.this){if(released)return;released=true;memory.references--;if(memory.references==0&&memory.retired){snapshots.remove(key(memory.system,memory.bundleId));dispose=true;}}if(dispose)memory.dispose();}};
    }
    /** 옛 Job의 로컬 준비는 현재 가용성 포인터를 되돌리지 않습니다. */
    public Snapshot retain(VerifiedSystemScope scope,UUID id,java.util.function.Supplier<DocumentCorpus.Bundle> loader){return retain(scope,id,loader,new com.nori.ai.gateway.core.job.CancellationToken());}
    public Snapshot retain(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle){return retain(scope,bundle.id(),()->bundle);}
    /** 같은 cold 묶음의 DB load/CPU 준비는 한 주체만 수행하고 각 Job은 자기 기한·취소로 기다립니다. */
    @Override public Snapshot retain(VerifiedSystemScope scope,UUID id,java.util.function.Supplier<DocumentCorpus.Bundle> loader,com.nori.ai.gateway.core.job.CancellationToken cancellation){
        final Load entry;boolean start=false;String key=key(scope.boundSystem().name(),id);
        synchronized(this){if(closed)throw new IllegalStateException("색인이 종료되었습니다");if(snapshots.containsKey(key))return acquire(scope,id);var current=loading.get(key);if(current==null){current=new Load();loading.put(key,current);start=true;}entry=current;entry.waiters++;}
        if(start){var worker=Thread.ofVirtual().name("rag-snapshot-load").unstarted(()->load(scope,id,loader,key,entry));loaders.add(worker);worker.start();}
        try{for(;;){if(cancellation.localRemaining(java.time.Duration.ofDays(1)).isZero())throw new IllegalStateException("색인 준비 대기가 취소·만료되었습니다");try{entry.future.get(Math.max(1,cancellation.localRemaining(java.time.Duration.ofMillis(100)).toMillis()),java.util.concurrent.TimeUnit.MILLISECONDS);return acquire(scope,id);}catch(java.util.concurrent.TimeoutException waiting){/* 다른 대기자의 준비 소유는 취소하지 않습니다. */}}}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("색인 준비 대기가 중단되었습니다",interrupted);}
        catch(java.util.concurrent.ExecutionException failed){if(failed.getCause() instanceof RuntimeException runtime)throw runtime;if(failed.getCause() instanceof Error error)throw error;throw new IllegalStateException("색인 준비에 실패했습니다",failed.getCause());}
        finally{MemorySet dispose=null;synchronized(this){entry.waiters--;if(entry.waiters==0){loading.remove(key,entry);if(!entry.future.isDone())entry.cancellation.signal(com.nori.ai.gateway.core.job.CancellationToken.Reason.CANCELLED);if(entry.memory!=null){entry.memory.references--;if(entry.memory.references==0&&entry.memory.retired){snapshots.remove(key,entry.memory);dispose=entry.memory;}}}}if(dispose!=null)dispose.dispose();}
    }
    private void load(VerifiedSystemScope scope,UUID id,java.util.function.Supplier<DocumentCorpus.Bundle> loader,String key,Load entry){
        MemorySet prepared=null;
        try{entry.cancellation.attachWorker(Thread.currentThread());entry.cancellation.deadline(java.time.Instant.now().plusSeconds(600),java.time.Clock.systemUTC());entry.cancellation.assertLive();var bundle=loader.get();entry.cancellation.assertLive();if(!id.equals(bundle.id()))throw new IllegalStateException("요청한 색인 묶음이 다릅니다");prepared=prepareBounded(scope,bundle,entry.cancellation);
            synchronized(this){if(closed||entry.waiters==0)throw new IllegalStateException("색인 준비 참조가 종료되었습니다");var memory=snapshots.get(key);if(memory==null){memory=prepared;prepared.installed=true;prepared.retired=true;snapshots.put(key,prepared);}memory.references++;entry.memory=memory;entry.future.complete(memory);}
        }catch(RuntimeException|Error failed){entry.future.completeExceptionally(failed);}
        finally{if(prepared!=null)prepared.close();loaders.remove(Thread.currentThread());}
    }
    public synchronized int pendingSnapshotWaiters(VerifiedSystemScope scope,UUID id){var load=loading.get(key(scope.boundSystem().name(),id));return load==null?0:load.waiters;}
    public long preparationCount(){return preparations.get();}
    public int loaderCount(){return loaders.size();}
    public synchronized int snapshotCount(){return snapshots.size();}
    public synchronized int references(VerifiedSystemScope scope,UUID id){var memory=snapshots.get(key(scope.boundSystem().name(),id));return memory==null?0:memory.references;}
    /** DB의 현재 활성 묶음과 메모리 묶음이 다르면 오래된 자료로 검색하지 않습니다. */
    public DocumentSearch.Round search(VerifiedSystemScope scope,String query,List<String> targets,float[] vector,SearchSettings settings,DocumentCorpus.Bundle current) {
        return search(scope,query,query,targets,vector,vector,settings,current);
    }
    public DocumentSearch.Round search(VerifiedSystemScope scope,String query,String question,List<String> targets,float[] vector,float[] questionVector,SearchSettings settings,DocumentCorpus.Bundle current) {
        return search(scope,query,question,targets,vector,questionVector,settings,current,Set.of());
    }
    public DocumentSearch.Round search(VerifiedSystemScope scope,String query,String question,List<String> targets,float[] vector,float[] questionVector,SearchSettings settings,DocumentCorpus.Bundle current,Set<String> objectKeys) {
        try(var snapshot=acquire(scope,current.id())) {
            return searchSnapshot(scope,query,question,targets,vector,questionVector,settings,current,objectKeys,snapshot);
        }
    }
    private DocumentSearch.Round searchSnapshot(VerifiedSystemScope scope,String query,String question,List<String> targets,float[] vector,float[] questionVector,SearchSettings settings,DocumentCorpus.Bundle current,Set<String> objectKeys,Snapshot snapshot) {
        final MemorySet memory;
        synchronized(this){memory=snapshots.get(key(scope.boundSystem().name(),snapshot.bundle().id()));}
        if(!Objects.equals(memory.bundle.space(),current.space())||memory.bundle.dimension()!=current.dimension())throw new IllegalStateException("검색 벡터 공간이 일치하지 않습니다");
        searchObservation.accept(memory.bundleId);
        validateVector(vector,current.dimension());
        validateVector(questionVector,current.dimension());
        var available=current.documents().stream().filter(d->d.issues().isEmpty()&&scope.perm().containsAll(d.permissions())).map(d->d.bucket()+"\u0000"+d.objectKey()+"\u0000"+d.revision()).collect(java.util.stream.Collectors.toSet());
        var allowed=memory.hits.values().stream().filter(h->scope.perm().containsAll(h.permissions()))
            .filter(h->current.space()==null||available.contains(h.child().location().bucket()+"\u0000"+h.child().location().objectKey()+"\u0000"+h.child().location().revision()))
            .filter(h->objectKeys.isEmpty()||objectKeys.contains(h.child().location().objectKey())).sorted(RankFusion.ORDER).toList();
        var cosine=new HashMap<UUID,Double>();for(var hit:allowed){if(Thread.currentThread().isInterrupted())throw new IllegalStateException("검색이 취소되었습니다");cosine.put(hit.child().id(),cosine(vector,hit.child().embedding()));}
        var semantic=allowed.stream().filter(h->cosine.get(h.child().id())>=settings.minSemanticCosine())
            .sorted(Comparator.<DocumentSearch.Hit>comparingDouble(h->cosine.get(h.child().id())).reversed().thenComparing(RankFusion.ORDER)).limit(settings.semanticCandidates()).toList();
        var identifiers=SearchText.identifiers(query,targets);
        var identifier=allowed.stream().filter(h->identifiers.stream().anyMatch(id->SearchText.containsExact(h.child().header()+"\n"+h.child().bodyMasked(),id)))
            .limit(settings.identifierCandidates()).toList();
        var keyword=new ArrayList<DocumentSearch.Hit>();
        try {
            var words=new LinkedHashSet<String>();
            try(var stream=memory.analyzer.tokenStream("body",SearchText.normalize(query))) {
                var term=stream.addAttribute(CharTermAttribute.class);stream.reset();while(stream.incrementToken()){if(Thread.currentThread().isInterrupted())throw new IllegalStateException("검색이 취소되었습니다");words.add(term.toString());}stream.end();
            }
            if(!words.isEmpty()&&!allowed.isEmpty()) {
                // 사용자 검색 문법은 파싱하지 않습니다. 분석한 토큰만 SHOULD 절로 사용합니다.
                var terms=new BooleanQuery.Builder();for(String word:words)terms.add(new TermQuery(new org.apache.lucene.index.Term("body",word)),BooleanClause.Occur.SHOULD);
                terms.setMinimumNumberShouldMatch(1);
                var filter=new TermInSetQuery("id",allowed.stream().map(h->new org.apache.lucene.util.BytesRef(h.child().id().toString())).toList());
                var search=new BooleanQuery.Builder().add(terms.build(),BooleanClause.Occur.MUST).add(filter,BooleanClause.Occur.FILTER).build();
                var scores=new HashMap<UUID,Float>();var searcher=new IndexSearcher(memory.reader);
                for(var hit:searcher.search(search,allowed.size()).scoreDocs) {
                    UUID id=UUID.fromString(searcher.storedFields().document(hit.doc).get("id"));scores.put(id,hit.score);
                }
                allowed.stream().filter(h->scores.containsKey(h.child().id()))
                    .sorted(Comparator.<DocumentSearch.Hit>comparingDouble(h->scores.get(h.child().id())).reversed().thenComparing(RankFusion.ORDER))
                    .limit(settings.keywordCandidates()).forEach(keyword::add);
            }
        } catch(IOException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(MemoryDocumentKeywordIndex.class.getName()),"MEMORY_DOCUMENT_KEYWORD_INDEX_FAILED",failure); throw new IllegalStateException("문서 키워드 검색에 실패했습니다"); }
        record Candidate(DocumentCorpus.Answer answer,boolean exact,double cosine,List<DocumentSearch.Hit> parents) {}
        var verified=new ArrayList<Candidate>();
        for(var answer:current.answers()) {
            if(!scope.perm().containsAll(answer.permissions())||answer.locations().isEmpty())continue;
            var parents=new LinkedHashMap<UUID,DocumentSearch.Hit>();boolean valid=true;
            for(var location:answer.locations()) {
                var found=allowed.stream().filter(h->contains(h.parent().location(),location)).findFirst();
                if(found.isEmpty()){valid=false;break;}parents.putIfAbsent(found.get().parent().id(),found.get());
            }
            if(!valid)continue;
            double score=cosine(questionVector,answer.embedding());boolean exact=SearchText.normalize(question).equals(SearchText.normalize(answer.questionMasked()));
            if(score>=settings.verifiedMinCosine())verified.add(new Candidate(answer,exact,score,List.copyOf(parents.values())));
        }
        var answers=verified.stream().sorted(Comparator.comparing(Candidate::exact).reversed().thenComparing(Comparator.comparingDouble(Candidate::cosine).reversed()).thenComparing(c->c.answer().id().toString()))
            .limit(settings.verifiedCandidates()).map(c->new DocumentSearch.Verified(c.answer().id(),c.parents(),c.answer().locations())).toList();
        return new DocumentSearch.Round(semantic,keyword,identifier,answers);
    }
    private static boolean contains(DocumentLocation parent,DocumentLocation child) {
        return parent.bucket().equals(child.bucket())&&parent.objectKey().equals(child.objectKey())&&parent.revision().equals(child.revision())
            &&parent.section().equals(child.section())&&parent.lineFrom()<=child.lineFrom()&&parent.lineTo()>=child.lineTo();
    }
    private static void validateVector(float[] vector,int dimension) {
        if(vector==null||vector.length!=dimension)throw new IllegalArgumentException("질문 벡터 차원이 다릅니다");
        for(float value:vector)if(!Float.isFinite(value))throw new IllegalArgumentException("질문 벡터가 유효하지 않습니다");
    }
    private static double cosine(float[] a,float[] b) {
        validateVector(b,a.length);double dot=0,aa=0,bb=0;for(int i=0;i<a.length;i++){dot+=(double)a[i]*b[i];aa+=(double)a[i]*a[i];bb+=(double)b[i]*b[i];}
        return aa==0||bb==0?0:Math.max(-1,Math.min(1,dot/Math.sqrt(aa*bb)));
    }
    @Override public List<SearchLanguage.Term> analyze(String text) {
        var terms=new ArrayList<SearchLanguage.Term>();
        try(var tokenizer=new KoreanTokenizer(org.apache.lucene.util.AttributeFactory.DEFAULT_ATTRIBUTE_FACTORY,(UserDictionary)null,KoreanTokenizer.DecompoundMode.DISCARD,false)) {
            tokenizer.setReader(new java.io.StringReader(SearchText.normalize(text)));
            var term=tokenizer.addAttribute(CharTermAttribute.class);var pos=tokenizer.addAttribute(PartOfSpeechAttribute.class);
            tokenizer.reset();while(tokenizer.incrementToken())terms.add(new SearchLanguage.Term(term.toString(),pos.getLeftPOS().name()));tokenizer.end();
        }catch(IOException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(MemoryDocumentKeywordIndex.class.getName()),"MEMORY_DOCUMENT_KEYWORD_INDEX_FAILED",failure);throw new IllegalStateException("질문 형태소 분석에 실패했습니다");}
        return List.copyOf(terms);
    }
    public synchronized Optional<UUID> activeBundle(VerifiedSystemScope scope) { return Optional.ofNullable(active.get(scope.boundSystem().name())).map(value->value.bundleId); }
    public synchronized Map<com.nori.ai.gateway.core.result.ResultSourceDeps.DocKey,com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.State> states(Set<String> permissions,Set<com.nori.ai.gateway.core.result.ResultSourceDeps.DocKey> keys) {
        var states=new HashMap<com.nori.ai.gateway.core.result.ResultSourceDeps.DocKey,com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.State>();
        for(var key:keys) {
            var memory=active.get(key.ownerSystem());var state=com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.State.UNAVAILABLE;
            if(memory==null)state=com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.State.UNKNOWN;
            else for(var hit:memory.hits.values())if(permissions.containsAll(hit.permissions())&&DocumentReferences.key(com.nori.ai.gateway.core.scope.OwnerSystem.valueOf(key.ownerSystem()),hit.parent().location()).equals(key)) {
                state=com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.State.AVAILABLE;break;
            }
            states.put(key,state);
        }
        return states;
    }
    @Override public void close() {
        var dispose=new ArrayList<MemorySet>();synchronized(this){closed=true;active.clear();for(var entry:loading.values()){entry.cancellation.signal(com.nori.ai.gateway.core.job.CancellationToken.Reason.CANCELLED);entry.future.completeExceptionally(new IllegalStateException("색인이 종료되었습니다"));}for(var value:List.copyOf(snapshots.values())){value.retired=true;if(value.references==0){snapshots.remove(key(value.system,value.bundleId));dispose.add(value);}}}
        dispose.forEach(MemorySet::dispose);for(var worker:List.copyOf(loaders)){worker.interrupt();try{if(!worker.join(java.time.Duration.ofSeconds(5)))throw new IllegalStateException("색인 준비가 종료되지 않았습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("색인 종료가 중단되었습니다",interrupted);}}
        if(ownPreparation)preparation.close();
    }
}
