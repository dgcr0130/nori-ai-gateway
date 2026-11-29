package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.scope.OwnerSystem;
import java.time.Instant;
import java.util.Set;

public record JobScopeRecord(OwnerSystem ownerSystem, String actorRef, Set<String> requestPerm,
        String requestPdg, String jobId, Instant createdAt, String conversationId, String status,Instant queueDeadline,Instant jobDeadline,
        com.nori.ai.gateway.core.job.JobExecution execution) {
    public JobScopeRecord { requestPerm = Set.copyOf(requestPerm); }
    public JobScopeRecord(OwnerSystem ownerSystem,String actorRef,Set<String> requestPerm,String requestPdg,String jobId,Instant createdAt,String conversationId,String status){
        this(ownerSystem,actorRef,requestPerm,requestPdg,jobId,createdAt,conversationId,status,null,null,null);
    }
    public JobScopeRecord(OwnerSystem owner,String actor,Set<String> perm,String pdg,String id,Instant created,String conversation,String status,Instant queue,Instant deadline){this(owner,actor,perm,pdg,id,created,conversation,status,queue,deadline,null);}
    public JobScopeRecord assigned(com.nori.ai.gateway.core.job.JobExecution value){return new JobScopeRecord(ownerSystem,actorRef,requestPerm,requestPdg,jobId,createdAt,conversationId,"RUNNING",queueDeadline,jobDeadline,value);}
    public Instant queueDeadline(java.time.Duration legacyLimit){return queueDeadline==null?createdAt.plus(legacyLimit):queueDeadline;}
    public Instant jobDeadline(java.time.Duration legacyLimit){return jobDeadline==null?createdAt.plus(legacyLimit):jobDeadline;}
}
