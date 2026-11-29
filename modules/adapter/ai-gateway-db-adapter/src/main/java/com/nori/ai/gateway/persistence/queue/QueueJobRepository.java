package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.scope.OwnerSystem;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class QueueJobRepository {
    private final JdbcClient jdbc;
    private static final String COLUMNS = "j.owner_system,j.actor_ref,j.request_perm,j.request_pdg,j.id,j.created_at,j.conversation_id,j.status,r.queue_deadline,r.job_deadline";
    public QueueJobRepository(JdbcClient jdbc) { this.jdbc = jdbc; }
    public int normalize(int batch){return new RuntimeReservationRepository(jdbc).normalizeUnused(batch);}
    public void notifyReady(){jdbc.sql("SELECT pg_notify('aigw_jobs','')").query(Object.class).single();}
    public boolean cancellationRequested(String id){return jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job WHERE id=:id AND cancel_requested_at IS NOT NULL)").param("id",id).query(Boolean.class).single();}
    public boolean registered(OwnerSystem system){return RuntimeRegistration.current(jdbc,system.name(),false);}
    public int count(String status) {
        if (!Set.of("QUEUED","RUNNING").contains(status)) throw new IllegalArgumentException("큐 상태가 잘못되었습니다");
        return jdbc.sql("SELECT count(*) FROM gw.job WHERE status=:status").param("status",status).query(Integer.class).single();
    }
    public List<JobScopeRecord> nonterminal() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM gw.job j JOIN gw.conversation c ON c.id=j.conversation_id AND c.owner_system=j.owner_system LEFT JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.status IN ('QUEUED','RUNNING') ORDER BY j.seq")
            .query(QueueJobRepository::map).list();
    }
    public Optional<JobScopeRecord> nextQueued() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("디스패치 트랜잭션이 필요합니다");
        new RuntimeReservationRepository(jdbc).normalizeUnused(64);
        return jdbc.sql("SELECT " + COLUMNS + " FROM gw.job j JOIN gw.conversation c ON c.id=j.conversation_id AND c.owner_system=j.owner_system JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.status='QUEUED' AND j.cancel_requested_at IS NULL AND r.admission_held AND NOT EXISTS(SELECT 1 FROM gw.conversation_execution e WHERE e.conversation_id=j.conversation_id) AND NOT EXISTS(SELECT 1 FROM gw.job older WHERE older.conversation_id=j.conversation_id AND older.seq<j.seq AND older.status IN ('QUEUED','RUNNING')) ORDER BY j.seq LIMIT 1 FOR UPDATE OF j SKIP LOCKED")
            .query(QueueJobRepository::map).optional();
    }
    public List<JobScopeRecord> claimBatch(String instance,java.time.Duration lease,Instant now,int batch) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("디스패치 트랜잭션이 필요합니다");
        if(batch<1||batch>256)throw new IllegalArgumentException("디스패치 묶음이 잘못되었습니다");
        // dispatcher끼리만 후보/미사용 예약의 선택 순서를 공유합니다. 잠금은 이 짧은 TX가 끝나면 해제됩니다.
        if(!jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended('gw.job.dispatch',0))").query(Boolean.class).single())return List.of();
        var selected=jdbc.sql("""
            WITH executable AS (
                SELECT j.id,j.seq,j.owner_system,j.actor_ref,
                    row_number() OVER(PARTITION BY j.owner_system,j.actor_ref ORDER BY j.seq) AS actor_rank,
                    coalesce(a.last_dispatch_seq,0) AS last_dispatch
                FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id
                LEFT JOIN gw.dispatch_actor a ON a.owner_system=j.owner_system AND a.actor_ref=j.actor_ref
                WHERE j.status='QUEUED' AND j.cancel_requested_at IS NULL AND r.admission_held
                  AND r.queue_deadline>=:now AND r.job_deadline>=:now
                  AND NOT EXISTS(SELECT 1 FROM gw.conversation_execution e WHERE e.conversation_id=j.conversation_id)
                  AND NOT EXISTS(SELECT 1 FROM gw.job older WHERE older.conversation_id=j.conversation_id AND older.seq<j.seq AND older.status IN ('QUEUED','RUNNING'))
            ) SELECT %s
            FROM executable x JOIN gw.job j ON j.id=x.id JOIN gw.job_runtime r ON r.job_id=j.id
            ORDER BY x.actor_rank,x.last_dispatch,x.seq
            LIMIT :batch FOR UPDATE OF j SKIP LOCKED
            """.formatted(COLUMNS)).param("now",Timestamp.from(now)).param("batch",batch).query(QueueJobRepository::map).list();
        if(selected.isEmpty())return List.of();
        var ids=new ArrayList<>(selected.stream().map(JobScopeRecord::jobId).toList());
        ids.addAll(jdbc.sql("SELECT j.id FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.status='QUEUED' AND r.admission_held AND r.job_held AND r.owner_instance IS NULL AND j.id NOT IN (:selected) ORDER BY j.seq LIMIT :batch FOR UPDATE OF j SKIP LOCKED").param("selected",ids).param("batch",batch).query(String.class).list());
        jdbc.sql("SELECT job_id FROM gw.job_runtime WHERE job_id IN (:ids) ORDER BY job_id FOR UPDATE").param("ids",ids).query(String.class).list();
        jdbc.sql("SELECT c.id FROM gw.conversation c WHERE c.id IN (SELECT conversation_id FROM gw.job WHERE id IN (:ids)) ORDER BY c.id FOR UPDATE OF c").param("ids",ids).query(String.class).list();
        var claimed=new ArrayList<JobScopeRecord>();var leases=new WorkerLeaseRepository(jdbc);
        for(var job:selected){
            if(!new RuntimeReservationRepository(jdbc).claim(job.jobId(),now,ids))continue;
            var execution=leases.assign(job.jobId(),instance,lease);
            if(!markStarted(job.jobId(),now))throw new IllegalStateException("담당자와 시작 상태를 확정할 수 없습니다");
            // 가장 오래된 실행 가능 요청은 해당 사용자의 첫 후보입니다. 정원 1에서도 배분 순번을 순환해야 기아가 없습니다.
            jdbc.sql("INSERT INTO gw.dispatch_actor(owner_system,actor_ref,last_dispatch_seq) SELECT :owner,:actor,coalesce(max(last_dispatch_seq),0)+1 FROM gw.dispatch_actor ON CONFLICT(owner_system,actor_ref) DO UPDATE SET last_dispatch_seq=excluded.last_dispatch_seq")
                .param("owner",job.ownerSystem().name()).param("actor",job.actorRef()).update();
            claimed.add(job.assigned(execution));
        }
        return List.copyOf(claimed);
    }
    public List<JobScopeRecord> maintenanceCandidates(Instant now,int batch) {
        // 정확 경계의 미만료 행이 bounded batch를 독점하지 않게 하며 직후 1ns는 올림 후 Java에서 다시 판정합니다.
        var cutoff=now.truncatedTo(java.time.temporal.ChronoUnit.MICROS);if(!cutoff.equals(now))cutoff=cutoff.plusNanos(1000);
        return jdbc.sql("SELECT "+COLUMNS+" FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.status IN ('QUEUED','RUNNING') AND (j.cancel_requested_at IS NOT NULL OR (j.status='QUEUED' AND (r.queue_deadline<:now OR NOT EXISTS(SELECT 1 FROM gw.runtime_active a JOIN gw.config_revision c ON c.revision=a.revision WHERE a.id=1 AND jsonb_exists(c.document->'systems',j.owner_system)))) OR (j.status='RUNNING' AND r.job_deadline<:now)) ORDER BY j.seq LIMIT :batch")
            .param("now",Timestamp.from(cutoff)).param("batch",batch).query(QueueJobRepository::map).list();
    }
    public boolean start(String jobId, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("디스패치 트랜잭션이 필요합니다");
        if(!new RuntimeReservationRepository(jdbc).claim(jobId,now))return false;
        return markStarted(jobId,now);
    }
    private boolean markStarted(String jobId,Instant now){return jdbc.sql("""
            WITH started AS (
                UPDATE gw.job SET status='RUNNING',started_at=:now WHERE id=:id AND status='QUEUED'
                RETURNING id,owner_system
            )
            INSERT INTO gw.job_event(job_id,owner_system,type,payload,created_at,external_suppressed)
            SELECT id,owner_system,'job.started',jsonb_build_object('jobId',id),:now,false FROM started RETURNING id
            """).param("id",jobId).param("now",Timestamp.from(now)).query(Long.class).optional().isPresent();
    }
    private static JobScopeRecord map(ResultSet rs, int row) throws SQLException {
        return new JobScopeRecord(OwnerSystem.valueOf(rs.getString(1)),rs.getString(2),
            Set.copyOf(Arrays.asList((String[])rs.getArray(3).getArray())),rs.getString(4),rs.getString(5),rs.getTimestamp(6).toInstant(),
            rs.getString(7),rs.getString(8),rs.getTimestamp(9)==null?null:rs.getTimestamp(9).toInstant(),rs.getTimestamp(10)==null?null:rs.getTimestamp(10).toInstant());
    }
}
