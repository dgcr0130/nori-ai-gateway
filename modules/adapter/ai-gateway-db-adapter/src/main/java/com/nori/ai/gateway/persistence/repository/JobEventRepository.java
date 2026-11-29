package com.nori.ai.gateway.persistence.repository;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

public final class JobEventRepository extends ScopedJdbc {
    private final org.springframework.context.ApplicationEventPublisher publisher;
    public JobEventRepository(JdbcClient jdbc,TransactionTemplate transactions,Clock clock){this(jdbc,transactions,clock,null);}
    @org.springframework.beans.factory.annotation.Autowired
    public JobEventRepository(JdbcClient jdbc, TransactionTemplate transactions, Clock clock,org.springframework.context.ApplicationEventPublisher publisher) { super(jdbc, transactions, clock);this.publisher=publisher; }

    public record Event(long id, String type, String payload, boolean externalSuppressed) {}
    public boolean insert(VerifiedSystemScope scope, String jobId, String type, String payload, boolean externalSuppressed) {
        return transaction(() -> {
            // nextval은 BEFORE trigger보다 먼저입니다. 공개 ID 발급 전에도 같은 Job을 순서화합니다.
            if(scoped(scope,"SELECT j.id FROM gw.job j WHERE j.id=:job AND EXISTS ("+JOB+") FOR UPDATE OF j")
                    .param("job",jobId).query(String.class).optional().isEmpty())return false;
            boolean inserted=scoped(scope, """
            INSERT INTO gw.job_event(job_id, owner_system, type, payload, created_at, external_suppressed)
            SELECT :job, :bound, :type, CAST(:payload AS jsonb), :now, :suppressed WHERE EXISTS (
            """ + JOB + ")").param("job", jobId).param("type", type).param("payload", payload).param("suppressed", externalSuppressed).update() == 1;
            if(inserted&&publisher!=null)org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){@Override public void afterCommit(){publisher.publishEvent(new com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener.Committed("aigw_events",jobId));}});
            return inserted;
        });
    }
    public List<Event> findAfter(VerifiedSystemScope scope, String jobId, long afterId) {
        return findAfter(scope,jobId,afterId,Integer.MAX_VALUE);
    }
    public List<Event> findAfter(VerifiedSystemScope scope,String jobId,long afterId,int limit) {
        return findAfter(scope,jobId,afterId,limit,Integer.MAX_VALUE);
    }
    public List<Event> findAfter(VerifiedSystemScope scope,String jobId,long afterId,int limit,int maximumBytes) {
        if(limit<1)throw new IllegalArgumentException("이벤트 조회 한도가 잘못되었습니다");
        return transaction(() -> scoped(scope, """
            SELECT e.id, e.type, CASE WHEN octet_length(e.payload::text)<=:bytes THEN e.payload::text END, e.external_suppressed FROM gw.job_event e
            WHERE e.job_id = :job AND e.owner_system = :bound AND e.event_seq >
              CASE WHEN :after=0 THEN 0 ELSE (SELECT cursor.event_seq FROM gw.job_event cursor
                WHERE cursor.id=:after AND cursor.job_id=:job AND cursor.owner_system=:bound AND NOT cursor.external_suppressed) END
            AND NOT e.external_suppressed AND EXISTS (
            """ + JOB + ") ORDER BY e.event_seq LIMIT :limit").param("job", jobId).param("after", afterId).param("limit",limit).param("bytes",maximumBytes)
            .query((rs, row) -> new Event(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4))).list());
    }
    public boolean contains(VerifiedSystemScope scope,String jobId,long eventId) {
        return transaction(()->scoped(scope,"SELECT EXISTS(SELECT 1 FROM gw.job_event e WHERE e.id=:event AND e.job_id=:job AND e.owner_system=:bound AND NOT e.external_suppressed AND EXISTS ("+JOB+"))")
            .param("job",jobId).param("event",eventId).query(Boolean.class).single());
    }
}
