package com.nori.ai.gateway.app.job;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SystemRemovalRecoveryIT extends WorkerRestartProcessSupport {
    @Test void removedSystemKeepsHistoryRecoversRunningAndDeniesQueuedWithoutExecution() throws Exception {
        haltWithRunningAndQueued();
        var restart=properties(NOW.plusSeconds(1));
        restart.keySet().removeIf(key->key.startsWith("ai.gateway.systems"));
        var source=new org.springframework.jdbc.datasource.DriverManagerDataSource(database.jdbcUrl(),database.user(),database.passwordFor(database.user()));var repo=new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository(jdbc,new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(source)));
        var document=json.readTree(repo.revisionDocument(repo.snapshot().revision()));((tools.jackson.databind.node.ObjectNode)document.path("systems")).remove("TC");String encoded=com.nori.ai.gateway.core.registry.SchemaContracts.canonicalize(document.toString()),hash=com.nori.ai.gateway.core.result.AnswerSnapshot.sha(encoded),id="removed-system";
        repo.prepare(new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.Revision(id,hash,encoded,"fixture","pipeline","job","commit",hash,"c".repeat(64),hash,hash,"fixture-v2",1,5,60,180));assertThat(repo.begin(id,id,repo.snapshot().version(),id,null)).isTrue();assertThat(repo.activateTarget(id,0,new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository.Ack(id,0,id,"c".repeat(64),hash))).isTrue();
        expireStoppedOwner();harness.launch(state,restart,null); harness.awaitReady(state);
        assertThat(jdbc.sql("SELECT status FROM gw.job ORDER BY seq").query(String.class).list()).containsExactly("FAILED","FAILED");
        assertThat(jdbc.sql("SELECT decision FROM gw.audit_event WHERE event_type='JOB_TERMINAL' ORDER BY job_id").query(String.class).list())
            .containsExactlyInAnyOrder("WORKER_INTERRUPTED","START_GATE_DENIED");
        assertThat(jdbc.sql("SELECT status FROM gw.result ORDER BY job_id").query(String.class).list()).containsExactlyInAnyOrder("FAILED","DENIED");
        assertThat(jdbc.sql("SELECT count(*) FROM gw.conversation").query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM gw.cache_entry").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM gw.job_event WHERE type='job.failed' AND NOT external_suppressed").query(Integer.class).single()).isEqualTo(2);
        assertThat(started(job("queued"))).isZero();assertThat(jdbc.sql("SELECT error_code FROM gw.result WHERE job_id=:job").param("job",job("queued")).query().singleRow()).containsEntry("error_code",null);
        for(String jobId:jdbc.sql("SELECT id FROM gw.job").query(String.class).list()) JobAuditLineage.assertLineage(jdbc,jobId,true);
        assertThat(json.readTree(send("/__test/harness-observations","GET",null,null,null,false).body()).get("backendQueries").asInt()).isZero();
    }
}
