package com.nori.ai.gateway.core.knowledge;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.util.*;

public interface DocumentIndexStore {
    boolean hasActiveIndex(VerifiedSystemScope scope);
    /** 단일 인스턴스 기동에서 이전 INACTIVE·BUILDING 묶음만 정리합니다. */
    void cleanNonActive(VerifiedSystemScope scope);
    List<DocumentCorpus.Answer> activeAnswers(VerifiedSystemScope scope);
    void saveBuilding(VerifiedSystemScope scope, DocumentCorpus.Bundle bundle);
    DocumentCorpus.Bundle load(VerifiedSystemScope scope, UUID bundleId);
    void activate(VerifiedSystemScope scope, DocumentCorpus.Bundle bundle);
    default void activate(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle,Set<UUID> preparedAnswerIds){activate(scope,bundle);}
    Optional<String> currentRevision(VerifiedSystemScope scope, String bucket, String objectKey);
    interface SynchronizationLease extends AutoCloseable {
        default Optional<UUID> completed(){return Optional.empty();}
        default void assertLive(){}
        default void renew(){}
        default long attempt(){return 0;}
        default void complete(UUID id){}
        @Override default void close(){}
    }
    default SynchronizationLease beginSynchronization(VerifiedSystemScope scope,String target){return new SynchronizationLease(){};}
    default SynchronizationLease beginSynchronization(VerifiedSystemScope scope,String target,String revision){return beginSynchronization(scope,target);}
    default Optional<float[]> reusableVector(VerifiedSystemScope scope,EmbeddingSpace space,String text){return Optional.empty();}
    default void rememberVector(VerifiedSystemScope scope,EmbeddingSpace space,String text,float[] vector){}
    default void saveBuilding(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle,SynchronizationLease lease){lease.assertLive();saveBuilding(scope,bundle);}
    default void activate(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle,Set<UUID> answers,SynchronizationLease lease){lease.assertLive();activate(scope,bundle,answers);lease.complete(bundle.id());}
    default void finish(VerifiedSystemScope scope,DocumentCorpus.Bundle bundle,Set<UUID> answers,SynchronizationLease lease,String revision,boolean activate){if(!activate)throw new UnsupportedOperationException("색인 준비 분리를 지원하지 않습니다");activate(scope,bundle,answers,lease);if(revision!=null)bindRevision(scope,revision,bundle.id());}
    default void collectUnused(VerifiedSystemScope scope){}
    default Optional<DocumentKeywordIndex.Active> activeIdentity(VerifiedSystemScope scope){return Optional.empty();}
    default void bindRevision(VerifiedSystemScope scope,String revision,UUID id){}
}
