package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.job.JobExecution;
import java.time.Duration;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** lease의 시계는 DB뿐이며 저장 직전 검사는 같은 Job 잠금을 종결과 공유합니다. */
public final class WorkerLeaseRepository {
    private final JdbcClient jdbc;
    public WorkerLeaseRepository(JdbcClient jdbc){this.jdbc=jdbc;}
    public JobExecution assign(String jobId,String instance,Duration lease){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("담당자 확보 트랜잭션이 필요합니다");
        var execution=jdbc.sql("""
            UPDATE gw.job_runtime r SET owner_instance=:owner,attempt=attempt+1,lease_until=clock_timestamp()+:seconds*interval '1 second'
            FROM gw.job j WHERE j.id=r.job_id AND r.job_id=:id AND j.status='QUEUED' AND r.owner_instance IS NULL AND r.job_held
            RETURNING r.job_id,r.owner_instance,r.attempt,r.config_revision,j.seq
            """).param("owner",instance).param("seconds",lease.toSeconds()).param("id",jobId)
            .query((rs,n)->new JobExecution(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getString(4),rs.getLong(5))).single();
        jdbc.sql("UPDATE gw.conversation_execution SET attempt=:attempt WHERE job_id=:id").param("attempt",execution.attempt()).param("id",jobId).update();
        return execution;
    }
    public boolean current(JobExecution e,java.time.Instant now){return readCurrent(e,now);}
    public boolean cancelled(JobExecution e){return jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.id=:id AND j.status='RUNNING' AND j.cancel_requested_at IS NOT NULL AND r.owner_instance=:owner AND r.attempt=:attempt)").param("id",e.jobId()).param("owner",e.instanceId()).param("attempt",e.attempt()).query(Boolean.class).single();}
    public void assertCurrent(JobExecution e,java.time.Clock clock){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("저장 fencing 트랜잭션이 필요합니다");
        jdbc.sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE").param("id",e.jobId()).query(String.class).optional();
        if(!readCurrent(e,clock.instant()))throw new IllegalStateException("작업 담당 실행권이 유효하지 않습니다");
    }
    private boolean readCurrent(JobExecution e,java.time.Instant now){
        return jdbc.sql("""
            SELECT r.job_deadline FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id
            WHERE j.id=:id AND j.seq=:seq AND j.status='RUNNING' AND j.cancel_requested_at IS NULL
              AND r.owner_instance=:owner AND r.attempt=:attempt AND r.config_revision=:revision
              AND r.lease_until>clock_timestamp() AND r.admission_held AND r.job_held
            """).param("id",e.jobId()).param("seq",e.jobSeq()).param("owner",e.instanceId())
            .param("attempt",e.attempt()).param("revision",e.configRevision()).query(java.sql.Timestamp.class).optional().filter(deadline->!now.isAfter(deadline.toInstant())).isPresent();
    }
    public Set<String> renew(String instance,Collection<JobExecution> executions,Duration lease){
        if(executions.isEmpty())return Set.of();
        String bindings=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(executions.stream().map(e->Map.of("job_id",e.jobId(),"attempt",e.attempt())).toList());
        // Job을 먼저 잠가 종결/취소와 같은 순서를 따릅니다. 만료된 lease를 부활시키지 않습니다.
        return Set.copyOf(jdbc.sql("""
            WITH expected AS (SELECT job_id,attempt FROM jsonb_to_recordset(CAST(:bindings AS jsonb)) AS x(job_id text,attempt bigint)),
            owned AS (SELECT j.id,r.attempt FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id JOIN expected e ON e.job_id=j.id AND e.attempt=r.attempt
                WHERE j.status='RUNNING' AND j.cancel_requested_at IS NULL
                  AND r.owner_instance=:owner AND r.lease_until>clock_timestamp() ORDER BY j.seq FOR UPDATE OF j)
            UPDATE gw.job_runtime r SET lease_until=clock_timestamp()+:seconds*interval '1 second'
            FROM owned WHERE owned.id=r.job_id AND owned.attempt=r.attempt AND r.owner_instance=:owner AND r.lease_until>clock_timestamp() RETURNING r.job_id
            """).param("bindings",bindings).param("owner",instance).param("seconds",lease.toSeconds()).query(String.class).list());
    }
    public List<String> expired(int batch){
        return jdbc.sql("SELECT j.id FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.status='RUNNING' AND r.owner_instance IS NOT NULL AND r.lease_until<=clock_timestamp() ORDER BY r.lease_until,j.seq LIMIT :batch")
            .param("batch",batch).query(String.class).list();
    }
}
