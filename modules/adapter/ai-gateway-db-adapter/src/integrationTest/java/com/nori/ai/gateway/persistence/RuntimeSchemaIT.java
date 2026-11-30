package com.nori.ai.gateway.persistence;

import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.testing.PgTestDatabase;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class RuntimeSchemaIT extends PgIntegrationSupport {
    private static final Instant NOW=Instant.parse("2026-11-06T00:00:00Z");
    private static final String HASH="a".repeat(64),RELAY="b".repeat(64),IMAGE="sha256:"+"c".repeat(64);
    private static VerifiedSystemScope scope(){return new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("actor"),"actor",Set.of(),HASH,NOW,NOW.plusSeconds(60),"fixture-request");}
    private static final class Harness {
        final JdbcClient jdbc;final TransactionTemplate tx;final RuntimeConfigRepository config;final RuntimeReservationRepository reservations;final QueueJobRepository queue;
        Harness(PgTestDatabase db){var ds=new DriverManagerDataSource(db.jdbcUrl(),db.user(),db.passwordFor(db.user()));jdbc=JdbcClient.create(ds);tx=new TransactionTemplate(new JdbcTransactionManager(ds));config=new RuntimeConfigRepository(jdbc,tx);reservations=new RuntimeReservationRepository(jdbc);queue=new QueueJobRepository(jdbc);}
        long value(String sql){return jdbc.sql(sql).query(Long.class).single();}
        void prepare(String id,long n,long q){prepare(id,n,q,60,180);}
        void prepare(String id,long n,long q,long wait,long ttl){config.prepare(new RuntimeConfigRepository.Revision(id,HASH,"{\"systems\":{\"TC\":{}}}","project","pipeline","job","commit",HASH,RELAY,HASH,HASH,"fixture-v2",n,n+q,wait,ttl));}
        RuntimeConfigRepository.Ack ack(String request,long version,String revision){return new RuntimeConfigRepository.Ack(request,version,revision,RELAY,HASH);}
        void bootstrap(long n,long q){prepare("base",n,q);assertThat(config.begin("bootstrap","bootstrap-request",0,"base",null)).isTrue();assertThat(config.activateTarget("bootstrap",0,ack("bootstrap-request",0,"base"))).isTrue();}
        void seed(String id,String conversation){
            jdbc.sql("INSERT INTO gw.conversation(id,owner_system,owner_actor_ref,created_at,updated_at,status) VALUES(:id,'TC','actor',:now,:now,'ACTIVE') ON CONFLICT DO NOTHING").param("id",conversation).param("now",java.sql.Timestamp.from(NOW)).update();
            jdbc.sql("INSERT INTO gw.message(id,conversation_id,owner_system,role,created_at,content_masked,resource_refs,tool_execution_refs) VALUES(:id,:conversation,'TC','user',:now,'질문','[]','[]')").param("id","message-"+id).param("conversation",conversation).param("now",java.sql.Timestamp.from(NOW)).update();
            jdbc.sql("""
                INSERT INTO gw.job(id,conversation_id,owner_system,actor_ref,status,created_at,request_digest,expected_path,request_perm,request_pdg,request_message_id,request_input)
                VALUES(:id,:conversation,'TC','actor','QUEUED',:now,'fixture','/v1/query','{}',:hash,:message,'{}')
                """).param("id",id).param("conversation",conversation).param("now",java.sql.Timestamp.from(NOW)).param("hash",HASH).param("message","message-"+id).update();
        }
        void admit(String id){tx.executeWithoutResult(s->{seed(id,"conversation-"+id);reservations.reserve(scope(),id);});}
        void cancel(String id){tx.executeWithoutResult(s->{jdbc.sql("UPDATE gw.job SET status='CANCELLED',delegation_id=NULL WHERE id=:id").param("id",id).update();reservations.release(id);});}
    }
    @Test void migrationPreservesChecksumsHistoryScopeAndHeldCallReferences()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.flywayConfiguration().target("8").load().migrate();var h=new Harness(db);h.seed("legacy","legacy-conversation");
            h.jdbc.sql("INSERT INTO gw.job_event(job_id,owner_system,type,payload,created_at) VALUES('legacy','TC','job.queued','{}',:now)").param("now",java.sql.Timestamp.from(NOW)).update();
            var before=h.jdbc.sql("SELECT version,checksum FROM gw_flyway.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank").query().listOfRows();db.migrate();
            assertThat(h.jdbc.sql("SELECT version,checksum FROM gw_flyway.flyway_schema_history WHERE success AND version NOT IN ('9','10','11','12','13','14') ORDER BY installed_rank").query().listOfRows()).isEqualTo(before);
            assertThat(h.jdbc.sql("SELECT version FROM gw_flyway.flyway_schema_history WHERE success AND version IN ('9','10','11','12','13','14') ORDER BY installed_rank").query(String.class).list()).containsExactly("9","10","11","12","13","14");
            assertThat(h.value("SELECT event_seq FROM gw.job_event WHERE job_id='legacy'")).isOne();
            assertThat(new com.nori.ai.gateway.persistence.schema.SchemaVersionGuard(h.jdbc)).satisfies(guard->assertThatThrownBy(guard::verify).hasMessageContaining("기존 대기 전환"));
            h.prepare("base",5,0);assertThat(h.config.begin("bootstrap","request",0,"base",null)).isTrue();
            var beforeTime=h.jdbc.sql("SELECT created_at,delegation_id,request_input FROM gw.job WHERE id='legacy'").query().singleRow();
            assertThat(h.tx.<Integer>execute(s->h.reservations.bindLegacyWaiting("base",new RuntimeReservationRepository.LegacyPolicy(60,180,HASH),1))).isEqualTo(1);
            assertThat(h.config.activateTarget("bootstrap",0,h.ack("request",0,"base"))).isTrue();
            assertThat(h.jdbc.sql("SELECT created_at,delegation_id,request_input FROM gw.job WHERE id='legacy'").query().singleRow()).isEqualTo(beforeTime);
            assertThat(h.jdbc.sql("SELECT owner_instance,lease_until,attempt FROM gw.job_runtime WHERE job_id='legacy'").query().singleRow()).containsEntry("owner_instance",null).containsEntry("lease_until",null).containsEntry("attempt",0L);
            assertThatThrownBy(()->h.jdbc.sql("UPDATE gw.config_revision SET source_job='different' WHERE revision='base'").update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThatThrownBy(()->h.jdbc.sql("UPDATE gw.job_runtime SET owner_system='WM' WHERE job_id='legacy'").update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
            h.jdbc.sql("INSERT INTO gw.capacity_pool(pool_key,desired,held,revision) VALUES('ENDPOINT:endpoint',1,1,'base'),('GROUP:physical',1,1,'base')").update();
            h.jdbc.sql("""
                INSERT INTO gw.inference_call(call_id,job_id,owner_system,owner_key,owner_kind,instance_id,attempt,endpoint_key,physical_group,config_revision,model_revision,purpose,state,held_count)
                VALUES(:id,'legacy','TC','legacy','JOB','old-instance',1,'endpoint','physical','base','model','CLASSIFY','HELD_UNKNOWN',1)
                """).param("id",UUID.randomUUID()).update();
            h.cancel("legacy");h.jdbc.sql("DELETE FROM gw.conversation WHERE id='legacy-conversation'").update();
            assertThat(h.value("SELECT held_count FROM gw.inference_call")).isOne();assertThat(h.jdbc.sql("SELECT job_id FROM gw.inference_call").query().singleRow()).containsEntry("job_id",null);
            assertThat(h.value("SELECT count(*) FROM gw.job_runtime")).isZero();
        }
    }
    @Test void operationGuardCasHasOneWinnerAndGuardsPreserveCapacityAndRejectStaleAcknowledgements()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);h.bootstrap(5,0);h.prepare("target",10,0);
            var before=h.config.snapshot();var pools=h.jdbc.sql("SELECT pool_key,desired,held,revision FROM gw.capacity_pool ORDER BY pool_key").query().listOfRows();
            var barrier=new CyclicBarrier(2);
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
                var config=executor.submit(()->{barrier.await();return h.config.begin("expand","expand-request",before.version(),"target",null);});
                var guard=executor.submit(()->{barrier.await();return h.config.acquireGuard("deploy",before.version(),before.operationVersion(),"base",RELAY,IMAGE,"exec");});
                assertThat(List.of(config.get(10,TimeUnit.SECONDS),guard.get(10,TimeUnit.SECONDS))).containsExactlyInAnyOrder(true,false);
            }
            // 다른 operation에서 독립적으로 guard의 성공/실패 경계를 확인합니다.
            if(h.config.snapshot().guard()==null)assertThat(h.config.activateTarget("expand",0,h.ack("expand-request",0,"target"))).isTrue();
            else {
                long version=h.config.snapshot().version();
                assertThat(h.config.completeGuard("deploy",version,"exec",IMAGE,h.ack("deploy",before.operationVersion(),"base"),false)).isFalse();
                assertThat(h.config.completeGuard("deploy",version,"stale-exec",IMAGE,h.ack("deploy",before.operationVersion(),"base"),true)).isFalse();
                assertThat(h.config.completeGuard("deploy",version,"exec",IMAGE,h.ack("old-request",before.operationVersion(),"base"),true)).isFalse();
                assertThat(h.config.snapshot().revision()).isEqualTo(before.revision());assertThat(h.config.snapshot().admissionOpen()).isEqualTo(before.admissionOpen());
                assertThat(h.jdbc.sql("SELECT pool_key,desired,held,revision FROM gw.capacity_pool ORDER BY pool_key").query().listOfRows()).isEqualTo(pools);
                assertThat(h.config.completeGuard("deploy",version,"exec",IMAGE,h.ack("deploy",before.operationVersion(),"base"),true)).isTrue();
                assertThat(h.config.completeGuard("deploy",version,"exec",IMAGE,h.ack("deploy",before.operationVersion(),"base"),true)).isFalse();
            }
            assertThat(h.config.acquireGuard("deploy-new",h.config.snapshot().version()-1,h.config.snapshot().operationVersion(),h.config.snapshot().revision(),RELAY,IMAGE,"exec")).isFalse();
            var snapshot=h.config.snapshot();h.tx.executeWithoutResult(s->{assertThat(h.config.acquireGuard("rollback",snapshot.version(),snapshot.operationVersion(),snapshot.revision(),RELAY,IMAGE,"exec")).isTrue();s.setRollbackOnly();});assertThat(h.config.snapshot()).isEqualTo(snapshot);
            assertThat(h.value("SELECT count(*) FROM gw.tc_deployment_guard WHERE request_id='rollback'")).isZero();
            assertThat(h.config.acquireGuard("deterministic",snapshot.version(),snapshot.operationVersion(),snapshot.revision(),RELAY,IMAGE,"exec-final")).isTrue();
            var guarded=h.config.snapshot();
            assertThat(h.config.begin("blocked","blocked-request",guarded.version(),"target",null)).isFalse();
            assertThat(h.config.completeGuard("deterministic",guarded.version(),"wrong-execution",IMAGE,h.ack("deterministic",snapshot.operationVersion(),snapshot.revision()),true)).isFalse();
            assertThat(h.config.completeGuard("deterministic",guarded.version(),"exec-final",IMAGE,h.ack("stale-request",snapshot.operationVersion(),snapshot.revision()),true)).isFalse();
            assertThat(h.config.completeGuard("deterministic",guarded.version(),"exec-final",IMAGE,h.ack("deterministic",snapshot.operationVersion(),snapshot.revision()),false)).isFalse();
            assertThat(h.config.snapshot()).isEqualTo(guarded);
            assertThat(h.config.completeGuard("deterministic",guarded.version(),"exec-final",IMAGE,h.ack("deterministic",snapshot.operationVersion(),snapshot.revision()),true)).isTrue();
            assertThat(h.config.acquireGuard("deterministic",h.config.snapshot().version(),snapshot.operationVersion(),snapshot.revision(),RELAY,IMAGE,"exec-final")).isFalse();
        }
    }
    @Test void reservedHundredShrinkToTenNormalizesInBatchesAndRestartsWithoutChangingDeadlines()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);h.bootstrap(100,0);for(int i=0;i<100;i++)h.admit("j"+i);
            assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'")).isEqualTo(100);
            var deadlines=h.jdbc.sql("SELECT job_id,config_revision,queue_deadline,job_deadline FROM gw.job_runtime ORDER BY job_id").query().listOfRows();
            h.prepare("target",10,0);h.prepare("limit",10,0);assertThat(h.config.begin("shrink","shrink-request",h.config.snapshot().version(),"target","limit")).isTrue();
            assertThat(h.config.activateLimit("shrink",0,h.ack("shrink-request",0,"base"))).isTrue();assertThat(h.config.snapshot().admissionOpen()).isFalse();
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("j0",NOW))).isFalse();
            assertThat(h.tx.<Integer>execute(s->h.reservations.normalizeUnused(32))).isEqualTo(32);
            var restarted=new RuntimeReservationRepository(h.jdbc);for(int i=0;i<3;i++)h.tx.executeWithoutResult(s->restarted.normalizeUnused(32));
            assertThat(h.config.snapshot().normalizationPending()).isFalse();assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'")).isZero();
            assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='ADMISSION'")).isEqualTo(100);
            assertThat(h.jdbc.sql("SELECT job_id,config_revision,queue_deadline,job_deadline FROM gw.job_runtime ORDER BY job_id").query().listOfRows()).isEqualTo(deadlines);
            for(int i=0;i<10;i++){String id="j"+i;assertThat(h.tx.<Boolean>execute(s->h.queue.start(id,NOW))).isTrue();}
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("j10",NOW))).isFalse();h.cancel("j0");assertThat(h.tx.<Boolean>execute(s->h.queue.start("j10",NOW))).isTrue();
            assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'")).isEqualTo(10);
            for(int i=0;i<100;i++)h.cancel("j"+i);
            assertThat(h.value("SELECT sum(held) FROM gw.capacity_pool")).isZero();
            assertThat(h.config.advanceDrain("shrink",1,"LIMIT_ACTIVE_DRAINING",HASH)).isTrue();assertThat(h.config.advanceDrain("shrink",2,"GATEWAY_DRAINED",HASH)).isTrue();
            assertThat(h.config.activateTarget("shrink",3,h.ack("shrink-request",2,"target"))).isFalse();assertThat(h.config.activateTarget("shrink",3,h.ack("shrink-request",3,"target"))).isTrue();
            assertThat(h.config.snapshot().admissionOpen()).isTrue();assertThat(h.value("SELECT count(*) FROM gw.job WHERE status='CANCELLED'")).isEqualTo(100);
        }
    }
    @Test void revisionBoundDeadlinesSurviveExpansionAndExpiredClaimIsRejected()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);h.bootstrap(1,1);h.admit("old");h.prepare("target",5,1,30,90);
            assertThat(h.config.begin("expand","expand-request",h.config.snapshot().version(),"target",null)).isTrue();assertThat(h.config.activateTarget("expand",0,h.ack("expand-request",0,"target"))).isTrue();h.admit("new");
            assertThat(h.jdbc.sql("SELECT extract(epoch from(queue_deadline-j.created_at))::bigint FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.job_id='old'").query(Long.class).single()).isEqualTo(60);
            assertThat(h.jdbc.sql("SELECT extract(epoch from(queue_deadline-j.created_at))::bigint FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.job_id='new'").query(Long.class).single()).isEqualTo(30);
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("old",NOW.plusSeconds(31)))).isTrue();assertThat(h.tx.<Boolean>execute(s->h.queue.start("new",NOW.plusSeconds(31)))).isFalse();
        }
    }
    @Test void unaffectedHeldCallsSurviveJobShrinkButRemovedResourceBlocksDrain()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);var limits=Map.of("ENDPOINT:endpoint",1L,"GROUP:physical",1L);
            h.config.prepare(new RuntimeConfigRepository.Revision("base",HASH,"{}","project","pipeline","job","commit",HASH,RELAY,HASH,HASH,"fixture-v2",100,100,60,180,limits));
            assertThat(h.config.begin("bootstrap","request",0,"base",null)).isTrue();assertThat(h.config.activateTarget("bootstrap",0,h.ack("request",0,"base"))).isTrue();
            h.jdbc.sql("""
                INSERT INTO gw.inference_call(call_id,owner_system,owner_key,owner_kind,instance_id,attempt,endpoint_key,physical_group,config_revision,model_revision,purpose,state,held_count)
                VALUES(:id,'TC','ready','READINESS','old-instance',0,'endpoint','physical','base','model','READINESS','HELD_UNKNOWN',1)
                """).param("id",UUID.randomUUID()).update();h.jdbc.sql("UPDATE gw.capacity_pool SET held=1 WHERE pool_key IN ('ENDPOINT:endpoint','GROUP:physical')").update();
            for(String id:List.of("target","limit"))h.config.prepare(new RuntimeConfigRepository.Revision(id,HASH,"{}","project","pipeline","job","commit",HASH,RELAY,HASH,HASH,"fixture-v2",10,10,60,180,limits));
            assertThat(h.config.begin("shrink","shrink-request",h.config.snapshot().version(),"target","limit")).isTrue();assertThat(h.config.activateLimit("shrink",0,h.ack("shrink-request",0,"base"))).isTrue();h.tx.executeWithoutResult(s->h.reservations.normalizeUnused(1));
            assertThat(h.config.advanceDrain("shrink",1,"LIMIT_ACTIVE_DRAINING",HASH)).isTrue();assertThat(h.config.advanceDrain("shrink",2,"GATEWAY_DRAINED",HASH)).isTrue();assertThat(h.config.activateTarget("shrink",3,h.ack("shrink-request",3,"target"))).isTrue();
            assertThat(h.value("SELECT held_count FROM gw.inference_call")).isOne();assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='GROUP:physical'")).isOne();
            h.prepare("remove",5,0);h.config.prepare(new RuntimeConfigRepository.Revision("remove-limit",HASH,"{}","project","pipeline","job","commit",HASH,RELAY,HASH,HASH,"fixture-v2",5,5,60,180,Map.of("ENDPOINT:endpoint",0L,"GROUP:physical",0L)));
            assertThat(h.config.begin("remove","remove-request",h.config.snapshot().version(),"remove","remove-limit")).isTrue();assertThat(h.config.activateLimit("remove",0,h.ack("remove-request",0,"target"))).isTrue();h.tx.executeWithoutResult(s->h.reservations.normalizeUnused(1));
            assertThat(h.config.advanceDrain("remove",1,"LIMIT_ACTIVE_DRAINING",HASH)).isFalse();assertThat(h.value("SELECT held_count FROM gw.inference_call")).isOne();
            assertThatThrownBy(()->h.jdbc.sql("DELETE FROM gw.config_revision WHERE revision='base'").update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
    }
    @Test void legacyBindingRejectsDeadlineExtensionAndFreshMetadataDoesNotMasqueradeAsBusinessData()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);
            var empty=new com.nori.ai.gateway.persistence.queue.recovery.DatabaseEmptinessProbe(h.jdbc);assertThat(empty.isEmpty()).isTrue();
            h.seed("legacy","legacy-conversation");h.prepare("target",5,0,60,600);assertThat(empty.isEmpty()).isFalse();
            assertThat(h.config.begin("bootstrap","request",0,"target",null)).isTrue();
            var before=h.jdbc.sql("SELECT created_at,request_input,delegation_id FROM gw.job WHERE id='legacy'").query().singleRow();
            assertThatThrownBy(()->h.tx.execute(s->h.reservations.bindLegacyWaiting("target",new RuntimeReservationRepository.LegacyPolicy(60,180,HASH),1))).hasMessageContaining("기존 시간 정책");
            assertThat(h.value("SELECT count(*) FROM gw.job_runtime")).isZero();assertThat(h.jdbc.sql("SELECT created_at,request_input,delegation_id FROM gw.job WHERE id='legacy'").query().singleRow()).isEqualTo(before);
            assertThat(h.config.activateTarget("bootstrap",0,h.ack("request",0,"target"))).isFalse();
        }
    }
    @Test void opposingConversationBatchesNormalizeWithoutDeadlockAndBlockedReservationCanBeExchanged()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);h.bootstrap(4,4);
            for(int i=0;i<4;i++){String id="j"+i;String conversation=i==0||i==3?"X":"Y";h.tx.executeWithoutResult(s->{h.seed(id,conversation);h.reservations.reserve(scope(),id);});}
            h.jdbc.sql("UPDATE gw.job_runtime SET reservation_kind='RUN_RESERVED',job_held=true").update();h.jdbc.sql("UPDATE gw.capacity_pool SET held=4 WHERE pool_key='JOB'").update();
            h.prepare("target",2,4);h.prepare("limit",2,4);assertThat(h.config.begin("shrink","request",h.config.snapshot().version(),"target","limit")).isTrue();assertThat(h.config.activateLimit("shrink",0,h.ack("request",0,"base"))).isTrue();
            var barrier=new CyclicBarrier(2);
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
                var one=executor.submit(()->{barrier.await();return h.tx.execute(s->h.reservations.normalizeUnused(2));});
                var two=executor.submit(()->{barrier.await();return h.tx.execute(s->h.reservations.normalizeUnused(2));});
                assertThat(one.get(15,TimeUnit.SECONDS)+two.get(15,TimeUnit.SECONDS)).isEqualTo(4);
            }
            assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'")).isZero();assertThat(h.config.snapshot().normalizationPending()).isFalse();
            h.jdbc.sql("UPDATE gw.job_runtime SET reservation_kind='RUN_RESERVED',job_held=true WHERE job_id='j3'").update();h.jdbc.sql("UPDATE gw.capacity_pool SET held=1 WHERE pool_key='JOB'").update();
            h.tx.executeWithoutResult(s->{assertThat(h.reservations.normalizeUnused(4)).isOne();assertThat(h.queue.start("j1",NOW)).isTrue();});
            assertThat(h.value("SELECT held FROM gw.capacity_pool WHERE pool_key='JOB'")).isOne();assertThat(h.value("SELECT count(*) FROM gw.conversation_execution")).isOne();
        }
    }
    @Test void claimCancelRaceReleasesOnceAndScopeCannotBindAnotherActorsConversation()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);h.bootstrap(1,2);h.admit("race");var barrier=new CyclicBarrier(2);
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
                var claim=executor.submit(()->{barrier.await();return h.tx.execute(s->h.queue.start("race",NOW));});
                var cancel=executor.submit(()->{barrier.await();h.cancel("race");return true;});
                claim.get(15,TimeUnit.SECONDS);assertThat(cancel.get(15,TimeUnit.SECONDS)).isTrue();
            }
            h.cancel("race");assertThat(h.value("SELECT sum(held) FROM gw.capacity_pool")).isZero();assertThat(h.value("SELECT count(*) FROM gw.conversation_execution")).isZero();
            h.seed("wrong-scope","wrong-conversation");h.jdbc.sql("UPDATE gw.job SET actor_ref='intruder' WHERE id='wrong-scope'").update();
            var intruder=new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("intruder"),"intruder",Set.of(),HASH,NOW,NOW.plusSeconds(60),"intruder-request");
            assertThatThrownBy(()->h.tx.execute(s->h.reservations.reserve(intruder,"wrong-scope"))).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(h.value("SELECT count(*) FROM gw.job_runtime WHERE job_id='wrong-scope'")).isZero();assertThat(h.value("SELECT sum(held) FROM gw.capacity_pool")).isZero();
        }
    }
    @Test void claimAllowsExactDeadlineButRejectsItsNanosecondSuccessorBeforeJdbcRounding()throws Exception{
        try(var db=rawDatabase()){
            db.bootstrap();db.migrate();var h=new Harness(db);h.bootstrap(2,0);h.admit("queue-exact");h.admit("queue-after");
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("queue-exact",NOW.plusSeconds(60)))).isTrue();
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("queue-after",NOW.plusSeconds(60).plusNanos(1)))).isFalse();
            assertThat(h.value("SELECT count(*) FROM gw.job_event WHERE job_id='queue-after'")).isZero();
            h.cancel("queue-exact");h.cancel("queue-after");h.prepare("target",2,0,600,180);
            assertThat(h.config.begin("time-change","request",h.config.snapshot().version(),"target",null)).isTrue();assertThat(h.config.activateTarget("time-change",0,h.ack("request",0,"target"))).isTrue();h.admit("job-exact");h.admit("job-after");
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("job-exact",NOW.plusSeconds(180)))).isTrue();
            assertThat(h.tx.<Boolean>execute(s->h.queue.start("job-after",NOW.plusSeconds(180).plusNanos(1)))).isFalse();
            assertThat(h.value("SELECT count(*) FROM gw.job_event WHERE job_id='job-after'")).isZero();
        }
    }
}
