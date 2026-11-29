package com.nori.ai.gateway.persistence.queue;

import com.nori.ai.gateway.core.port.ToolCallGate;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** batch 조회는 한 snapshot, START는 개별 Job→call TX이며 대기와 네트워크를 포함하지 않습니다. */
public final class ToolCallGateRepository implements ToolCallGate {
    private static final long INITIAL_BACKOFF_NANOS=1_000_000,MAX_BACKOFF_NANOS=25_000_000;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SecureRandom random=new SecureRandom();
    public ToolCallGateRepository(JdbcClient jdbc,TransactionTemplate tx){this.jdbc=jdbc;this.tx=tx;}
    public static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
    @Override public Ticket register(VerifiedSystemScope scope,Instant deadline,String bodySha,String delegation,String credentialSha,BooleanSupplier cancelled){
        Instant persistedDeadline=deadline.truncatedTo(ChronoUnit.MICROS);
        var execution=scope.execution();if(execution==null)throw new IllegalStateException("업무 호출 담당 시도가 없습니다");
        byte[] secret=new byte[32];random.nextBytes(secret);
        var ticket=new Ticket(UUID.randomUUID(),Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
        long backoff=INITIAL_BACKOFF_NANOS;
        for(;;){
            if(Thread.currentThread().isInterrupted()||cancelled.getAsBoolean()||!Instant.now().isBefore(persistedDeadline))throw new IllegalStateException("업무 호출 등록이 취소되거나 만료되었습니다");
            try{
                tx.executeWithoutResult(status->{
                    jdbc.sql("SELECT id FROM gw.job WHERE id=:job FOR UPDATE NOWAIT").param("job",execution.jobId()).query(String.class).optional();
                    int inserted=jdbc.sql("""
                        INSERT INTO gw.system_query_call(call_id,job_id,owner_system,actor_ref,owner_instance,attempt,ticket_sha256,credential_sha256,body_sha256,deadline)
                        SELECT :id,j.id,j.owner_system,j.actor_ref,r.owner_instance,r.attempt,:ticket,:credential,:body,:deadline
                        FROM gw.job j JOIN gw.job_runtime r ON r.job_id=j.id WHERE j.id=:job AND j.owner_system=:system AND j.actor_ref=:actor
                        AND j.request_pdg=:pdg AND j.delegation_id=:delegation AND j.status='RUNNING' AND j.cancel_requested_at IS NULL
                        AND r.owner_instance=:instance AND r.attempt=:attempt AND r.config_revision=:revision AND r.lease_until>clock_timestamp()
                        AND r.job_held AND r.admission_held AND :deadline>clock_timestamp() AND :deadline<=r.job_deadline AND :deadline<=:delegationEnd
                        """).param("id",ticket.id()).param("job",execution.jobId()).param("system",scope.boundSystem().name()).param("actor",scope.actorRef().value())
                        .param("pdg",scope.pdg()).param("delegation",delegation).param("instance",execution.instanceId()).param("attempt",execution.attempt()).param("revision",execution.configRevision())
                        .param("ticket",hash(ticket.secret())).param("credential",credentialSha).param("body",bodySha).param("deadline",Timestamp.from(persistedDeadline)).param("delegationEnd",Timestamp.from(scope.issuedAt().plusSeconds(180))).update();
                    if(inserted!=1)throw new IllegalStateException("업무 호출의 소유·취소·기한이 유효하지 않습니다");
                });return ticket;
            }catch(DataAccessException busy){if(!lockUnavailable(busy))throw busy;}
            // 같은 Job의 정상 형제 호출만 재시도하며 TX/연결은 park 전에 이미 반환됐습니다.
            long remaining=Duration.between(Instant.now(),persistedDeadline).toNanos();
            if(remaining>0)LockSupport.parkNanos(Math.min(backoff,remaining));
            backoff=Math.min(MAX_BACKOFF_NANOS,backoff*2);
        }
    }
    @Override public void close(Ticket ticket){
        jdbc.sql("UPDATE gw.system_query_call SET caller_closed_at=coalesce(caller_closed_at,clock_timestamp()) WHERE call_id=:id AND ticket_sha256=:ticket").param("id",ticket.id()).param("ticket",hash(ticket.secret())).update();
        jdbc.sql("DELETE FROM gw.system_query_call c USING gw.job j WHERE c.call_id=:id AND c.ticket_sha256=:ticket AND j.id=c.job_id AND j.status NOT IN ('QUEUED','RUNNING')").param("id",ticket.id()).param("ticket",hash(ticket.secret())).update();
    }
    private record Row(UUID id,String job,String system,String ticket,String credential,String body,UUID claim,boolean live,Instant validUntil,Instant deadline,Instant now){}
    private static final String SELECT="""
        SELECT c.call_id,c.job_id,c.owner_system,c.ticket_sha256,c.credential_sha256,c.body_sha256,c.started_claim,
          (c.caller_closed_at IS NULL AND c.deadline>clock_timestamp() AND j.status='RUNNING' AND j.cancel_requested_at IS NULL
           AND r.owner_instance=c.owner_instance AND r.attempt=c.attempt AND r.lease_until>clock_timestamp() AND r.job_held AND r.admission_held) AS live,
          least(c.deadline,r.lease_until,coalesce(c.start_valid_until,c.deadline)) AS valid_until,c.deadline,clock_timestamp()
        FROM gw.system_query_call c JOIN gw.job j ON j.id=c.job_id JOIN gw.job_runtime r ON r.job_id=j.id
        """;
    private List<Row> rows(Collection<UUID> ids){return jdbc.sql(SELECT+" WHERE c.call_id IN (:ids)").param("ids",ids).query((rs,n)->new Row(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getObject(7,UUID.class),rs.getBoolean(8),rs.getTimestamp(9).toInstant(),rs.getTimestamp(10).toInstant(),rs.getTimestamp(11).toInstant())).list();}
    @Override public List<Decision> control(String system,String credential,List<Probe> probes){
        if(probes.isEmpty())return List.of();
        var snapshot=new HashMap<UUID,Row>();rows(probes.stream().map(Probe::id).toList()).forEach(row->snapshot.put(row.id(),row));
        var decisions=new ArrayList<Decision>();String credentialSha=hash(credential);
        for(var probe:probes){
            var row=snapshot.get(probe.id());
            if(!authorized(row,system,credentialSha,probe))decisions.add(decision(row,probe,State.SOURCE_UNAVAILABLE));
            else if(probe.start())decisions.add(start(row,system,credentialSha,probe));
            else decisions.add(decision(row,probe,state(row,probe)));
        }
        return List.copyOf(decisions);
    }
    private Decision start(Row snapshot,String system,String credential,Probe probe){
        try{return tx.execute(status->{
            jdbc.sql("SELECT id FROM gw.job WHERE id=:id FOR UPDATE NOWAIT").param("id",snapshot.job()).query(String.class).optional();
            jdbc.sql("SELECT call_id FROM gw.system_query_call WHERE call_id=:id FOR UPDATE NOWAIT").param("id",probe.id()).query(UUID.class).optional();
            var current=rows(List.of(probe.id())).stream().findFirst().orElse(null);
            if(!authorized(current,system,credential,probe))return decision(current,probe,State.SOURCE_UNAVAILABLE);
            if(!current.live()||!current.now().isBefore(probe.deadline()))return decision(current,probe,State.TIMEOUT);
            if(current.claim()!=null)return decision(current,probe,current.claim().equals(probe.claim())?State.STARTED:State.SOURCE_UNAVAILABLE);
            Instant valid=minimum(current.validUntil(),probe.deadline()).truncatedTo(ChronoUnit.MICROS);
            int updated=jdbc.sql("UPDATE gw.system_query_call SET started_claim=:claim,started_at=clock_timestamp(),start_valid_until=:valid WHERE call_id=:id AND started_claim IS NULL AND :valid>clock_timestamp()")
                .param("claim",probe.claim()).param("valid",Timestamp.from(valid)).param("id",probe.id()).update();
            return new Decision(probe.id(),updated==1?State.STARTED:State.TIMEOUT,updated==1?valid:null);
        });}catch(DataAccessException failure){if(lockUnavailable(failure))return decision(snapshot,probe,State.WAITING);throw failure;}
    }
    private static boolean lockUnavailable(Throwable failure){for(Throwable cause=failure;cause!=null;cause=cause.getCause())if(cause instanceof java.sql.SQLException sql&&"55P03".equals(sql.getSQLState()))return true;return false;}
    private static Instant minimum(Instant first,Instant second){return first.isBefore(second)?first:second;}
    private static Decision decision(Row row,Probe probe,State state){return new Decision(probe.id(),state,state==State.STARTED?minimum(row.validUntil(),probe.deadline()).truncatedTo(ChronoUnit.MICROS):null);}
    private static State state(Row row,Probe probe){if(!row.live()||!row.now().isBefore(probe.deadline()))return State.TIMEOUT;if(row.claim()==null)return State.WAITING;return row.claim().equals(probe.claim())?State.STARTED:State.SOURCE_UNAVAILABLE;}
    private static boolean authorized(Row row,String system,String credential,Probe probe){return row!=null&&probe.deadline()!=null&&!probe.deadline().isAfter(row.deadline())&&row.system().equals(system)&&equal(row.credential(),credential)&&equal(row.ticket(),hash(probe.secret()))&&equal(row.body(),probe.bodySha256());}
    private static boolean equal(String a,String b){return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII),b.getBytes(StandardCharsets.US_ASCII));}
}
