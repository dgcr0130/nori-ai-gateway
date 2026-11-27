package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.scope.OwnerSystem;
import java.time.Instant;
import java.util.Set;

public record JobScopeRecord(OwnerSystem ownerSystem, String actorRef, Set<String> requestPerm,
        String requestPdg, String jobId, Instant createdAt, String conversationId, String status,Instant queueDeadline,Instant jobDeadline) {
    public JobScopeRecord { requestPerm = Set.copyOf(requestPerm); }
    public JobScopeRecord(OwnerSystem ownerSystem,String actorRef,Set<String> requestPerm,String requestPdg,String jobId,Instant createdAt,String conversationId,String status){
        this(ownerSystem,actorRef,requestPerm,requestPdg,jobId,createdAt,conversationId,status,null,null);
    }
    public Instant queueDeadline(java.time.Duration legacyLimit){return queueDeadline==null?createdAt.plus(legacyLimit):queueDeadline;}
    public Instant jobDeadline(java.time.Duration legacyLimit){return jobDeadline==null?createdAt.plus(legacyLimit):jobDeadline;}
}
