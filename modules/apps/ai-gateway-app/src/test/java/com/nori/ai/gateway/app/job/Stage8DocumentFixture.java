package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.CoreBeansConfiguration;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.integration.storage.MarkdownDocumentExtractor;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.DocumentIndexRepository;
import java.nio.file.*;
import java.util.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 객체저장소·DB 저장/조회 경계와 임베딩은 대역이며 파싱·동기화·Lucene·검색 조립은 제품 코드를 사용합니다. */
final class Stage8DocumentFixture implements AutoCloseable {
    static final List<String> NAMES=List.of("model-registration-and-branching","model-details-and-flow-editing","deployment-workflow",
            "demo-execution","demo-troubleshooting","tc-supported-scope","model-flow-troubleshooting","permission-code-reference","equipment-registration-and-settings","plc-troubleshooting","common-faq","state-reference");
    final MemoryDocumentKeywordIndex index=new MemoryDocumentKeywordIndex();
    final Map<String,byte[]> objects=new TreeMap<>();
    final DocumentIndexRepository repository=mock(DocumentIndexRepository.class);
    final DocumentSearch search;
    DocumentCorpus.Bundle bundle;
    private DocumentCorpus.Bundle building;
    private final DocumentSynchronization sync;
    private final VerifiedSystemScope scope;
    private final String embeddingModel;
    private final String embeddingConfigSha;
    private final int dimension;

    Stage8DocumentFixture(Path root,VerifiedSystemScope scope) throws java.io.IOException {
        this(root,scope,null,"contract-fixture","a".repeat(64),2);
    }
    Stage8DocumentFixture(Path root,VerifiedSystemScope scope,InferenceClient actualEmbedding,String model,String configSha,int actualDimension) throws java.io.IOException {
        this.scope=scope;
        this.embeddingModel=model;this.embeddingConfigSha=configSha;this.dimension=actualDimension;
        for(String name:NAMES)objects.put("00.rag/user/"+name+".md",Files.readAllBytes(root.resolve("rag-documents/nori-tc/00.rag/user/"+name+".md")));
        var objectStore=new DocumentObjectStore(){
            public List<ObjectKey> list(DocumentCorpus.Source source){return objects.entrySet().stream().map(row->new ObjectKey(row.getKey(),row.getValue().length)).toList();}
            public Content download(DocumentCorpus.Source source,ObjectKey key,int max){var bytes=objects.get(key.key());return new Content(AnswerSnapshot.sha(new String(bytes,java.nio.charset.StandardCharsets.UTF_8)),bytes,bytes.length>max);}
        };
        var store=new DocumentIndexStore(){
            public boolean hasActiveIndex(VerifiedSystemScope s){return bundle!=null;}
            public void cleanNonActive(VerifiedSystemScope s){}
            public List<DocumentCorpus.Answer> activeAnswers(VerifiedSystemScope s){return List.of();}
            public void saveBuilding(VerifiedSystemScope s,DocumentCorpus.Bundle b){building=b;}
            public DocumentCorpus.Bundle load(VerifiedSystemScope s,UUID id){if(!building.id().equals(id))throw new IllegalStateException();return building;}
            public void activate(VerifiedSystemScope s,DocumentCorpus.Bundle b){bundle=b;}
            public Optional<String> currentRevision(VerifiedSystemScope s,String bucket,String key){return bundle==null?Optional.empty():bundle.documents().stream().filter(d->d.bucket().equals(bucket)&&d.objectKey().equals(key)).map(DocumentCorpus.Document::revision).findFirst();}
        };
        var embedding=actualEmbedding;
        if(embedding==null){embedding=mock(InferenceClient.class);when(embedding.embed(any())).thenAnswer(invocation->{List<String> values=invocation.getArgument(0);return values.stream().map(value->new float[]{0,1}).toList();});}
        sync=new DocumentSynchronization(objectStore,new MarkdownDocumentExtractor(new ContentSanitizer()),store,index,embedding);
        synchronize();
        when(repository.searchState(any())).thenAnswer(invocation->Optional.of(bundle));
        // 의미 경로의 고정 벡터는 양의 cosine을 만들지 않아 키워드/식별자 순위를 관측합니다.
        var queryEmbedding=actualEmbedding;
        if(queryEmbedding==null){queryEmbedding=mock(InferenceClient.class);when(queryEmbedding.embed(any())).thenAnswer(invocation->{List<String> values=invocation.getArgument(0);return values.stream().map(value->new float[]{1,0}).toList();});}
        search=org.springframework.test.util.ReflectionTestUtils.invokeMethod(new CoreBeansConfiguration(),"documentSearch",repository,index,queryEmbedding);
    }
    void synchronize(){bundle=sync.synchronize(scope,List.of(new DocumentCorpus.Source("nori-tc","00.rag/user/",Set.of("AI_DOC_READ"))),new DocumentCorpus.Limits(1048576,200,450,60),embeddingModel,embeddingConfigSha,dimension);}
    static List<String> embeddingInputs(Path root) throws java.io.IOException {
        var extractor=new MarkdownDocumentExtractor(new ContentSanitizer());var values=new LinkedHashSet<String>();
        var source=new DocumentCorpus.Source("nori-tc","00.rag/user/",Set.of("AI_DOC_READ"));
        for(String name:NAMES){var bytes=Files.readAllBytes(root.resolve("rag-documents/nori-tc/00.rag/user/"+name+".md"));
            var parsed=extractor.extract(source,"00.rag/user/"+name+".md",new DocumentObjectStore.Content(AnswerSnapshot.sha(new String(bytes,java.nio.charset.StandardCharsets.UTF_8)),bytes,false),new DocumentCorpus.Limits(1048576,200,450,60));
            for(var parent:parsed.parents())for(var child:parent.children())values.add(child.header()+"\n"+child.bodyMasked());
        }
        return List.copyOf(values);
    }
    static Stage8DocumentFixture actual(Path root,VerifiedSystemScope scope,Stage8EmbeddingCache cache) throws java.io.IOException {
        cache.phase="sync:"+scope.requestId();
        return new Stage8DocumentFixture(root,scope,cache,cache.model,cache.identitySha,cache.dimension);
    }
    public void close(){index.close();}
}
