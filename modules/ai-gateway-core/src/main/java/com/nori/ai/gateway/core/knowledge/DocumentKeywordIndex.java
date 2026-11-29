package com.nori.ai.gateway.core.knowledge;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;

/** 활성 문서 메모리 색인의 준비·교체 수명 계약입니다. 조회는 DocumentSearch가 담당합니다. */
public interface DocumentKeywordIndex {
    record Active(java.util.UUID id,long epoch){public Active{if(id==null||epoch<0)throw new IllegalArgumentException("색인 활성 관측이 잘못되었습니다");}}
    interface Prepared extends AutoCloseable { @Override void close(); }
    interface Snapshot extends AutoCloseable {
        DocumentCorpus.Bundle bundle();
        @Override void close();
    }
    default Snapshot acquire(VerifiedSystemScope scope,java.util.UUID bundleId){throw new UnsupportedOperationException("색인 참조를 지원하지 않습니다");}
    default Snapshot retain(VerifiedSystemScope scope,java.util.UUID bundleId,java.util.function.Supplier<DocumentCorpus.Bundle> loader,com.nori.ai.gateway.core.job.CancellationToken cancellation){
        cancellation.assertLive();var bundle=loader.get();try(var prepared=prepare(scope,bundle)){install(scope,prepared);}return new Snapshot(){public DocumentCorpus.Bundle bundle(){return bundle;}public void close(){}};
    }
    default void observeActive(VerifiedSystemScope scope,Active identity){}
    Prepared prepare(VerifiedSystemScope scope, DocumentCorpus.Bundle bundle);
    void install(VerifiedSystemScope scope, Prepared prepared);
    default void install(VerifiedSystemScope scope,Prepared prepared,Active active){install(scope,prepared);}
}
