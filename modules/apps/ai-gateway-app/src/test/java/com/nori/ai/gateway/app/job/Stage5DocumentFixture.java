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
final class Stage5DocumentFixture implements AutoCloseable {
    static final List<String> NAMES=List.of("model-registration-and-branching","model-details-and-flow-editing","deployment-workflow",
            "demo-execution","demo-troubleshooting","tc-supported-scope","model-flow-troubleshooting","permission-code-reference");
    final MemoryDocumentKeywordIndex index=new MemoryDocumentKeywordIndex();
    final com.nori.ai.gateway.core.knowledge.SearchExecution searches=new com.nori.ai.gateway.core.knowledge.SearchExecution(2,4);
    final Map<String,byte[]> objects=new TreeMap<>();
    final DocumentIndexRepository repository=mock(DocumentIndexRepository.class);
    final DocumentSearch search;
    DocumentCorpus.Bundle bundle;
    private DocumentCorpus.Bundle building;
    private final DocumentSynchronization sync;
    private final VerifiedSystemScope scope;

    Stage5DocumentFixture(Path root,VerifiedSystemScope scope) throws java.io.IOException {
        this.scope=scope;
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
        var embedding=mock(InferenceClient.class);
        when(embedding.embed(any())).thenAnswer(invocation->{List<String> values=invocation.getArgument(0);return values.stream().map(value->new float[]{0,1}).toList();});
        when(embedding.embed(anyList(),any(com.nori.ai.gateway.core.job.InferenceCallContext.class))).thenAnswer(invocation->{List<String> values=invocation.getArgument(0);return values.stream().map(value->new float[]{0,1}).toList();});
        sync=new DocumentSynchronization(objectStore,new MarkdownDocumentExtractor(new ContentSanitizer()),store,index,embedding);
        synchronize();
        when(repository.searchState(any())).thenAnswer(invocation->Optional.of(bundle));
        // 의미 경로의 고정 벡터는 양의 cosine을 만들지 않아 키워드/식별자 순위를 관측합니다.
        var queryEmbedding=mock(InferenceClient.class);
        when(queryEmbedding.embed(any())).thenAnswer(invocation->{List<String> values=invocation.getArgument(0);return values.stream().map(value->new float[]{1,0}).toList();});
        when(queryEmbedding.embed(anyList(),any(com.nori.ai.gateway.core.job.InferenceCallContext.class))).thenAnswer(invocation->{List<String> values=invocation.getArgument(0);return values.stream().map(value->new float[]{1,0}).toList();});
        search=org.springframework.test.util.ReflectionTestUtils.invokeMethod(new CoreBeansConfiguration(),"documentSearch",repository,index,queryEmbedding,searches);
    }
    void synchronize(){bundle=sync.synchronize(scope,List.of(new DocumentCorpus.Source("nori-tc","00.rag/user/",Set.of("AI_DOC_READ"))),new DocumentCorpus.Limits(1048576,200,450,60),"contract-fixture", "a".repeat(64),2);}
    public void close(){try{searches.close();if(searches.running()!=0||searches.queued()!=0)throw new IllegalStateException("문서 시험 실행기가 남았습니다");}finally{index.close();}}
}
