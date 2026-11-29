package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.job.TerminalSpec;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import com.nori.ai.gateway.persistence.queue.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class SystemRegistrationIT extends P09QueueSupport {
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    private String originalDocument,originalRevision;
    private RuntimeConfigRepository configs(){return context.getBean(RuntimeConfigRepository.class);}
    private QueueJobRepository queue(){return context.getBean(QueueJobRepository.class);}
    @BeforeEach void rememberRegistration(){originalRevision=configs().snapshot().revision();originalDocument=configs().revisionDocument(originalRevision);pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");pauses().hold(PausePointRegistry.Point.SWEEPER_HOLD,"*");}
    private String prepare(boolean registered){
        var document=json.readTree(originalDocument);if(!registered)((tools.jackson.databind.node.ObjectNode)document.path("systems")).remove("TC");
        String encoded=com.nori.ai.gateway.core.registry.SchemaContracts.canonicalize(document.toString()),hash=com.nori.ai.gateway.core.result.AnswerSnapshot.sha(encoded),id="registration-"+UUID.randomUUID();
        configs().prepare(new RuntimeConfigRepository.Revision(id,hash,encoded,"fixture","pipeline","job","commit",hash,"c".repeat(64),hash,hash,"fixture-v2",5,25,60,180));context.getBean(com.nori.ai.gateway.app.config.RuntimeConfigRegistry.class).prepare(id);return id;
    }
    private void begin(String id){assertThat(configs().begin(id,id,configs().snapshot().version(),id,null)).isTrue();}
    private void activate(String id){assertThat(configs().activateTarget(id,0,new RuntimeConfigRepository.Ack(id,0,id,"c".repeat(64),"a".repeat(64)))).isTrue();}
    private List<JobScopeRecord> claim(String owner){return context.getBean(TransactionTemplate.class).execute(tx->queue().claimBatch(owner,Duration.ofSeconds(30),clock().instant(),5));}
    private TerminalSpec success(){return TerminalSpec.outcome(JobStatus.SUCCEEDED,ResultStatus.SUCCESS,null,Map.of());}
    @Test void preparedRemovalDoesNotChangeTheCurrentRegistrationOrTheJobsStoredRevision()throws Exception{
        var accepted=admit("actor","prepared",Set.of());prepare(false);assertThat(queue().registered(OwnerSystem.TC)).isTrue();var job=claim("replica-old").getFirst();assertThat(job.jobId()).isEqualTo(accepted.jobId());assertThat(job.execution().configRevision()).isEqualTo(originalRevision);assertThat(context.getBean(JobTerminalCommitter.class).commit(job.execution(),success())).isTrue();
    }
    @Test void activatedRemovalDeniesQueuedJobWithTheOriginalCombinationAndNoSend()throws Exception{
        var accepted=admit("actor","removed",Set.of());String id=prepare(false);begin(id);activate(id);assertThat(queue().registered(OwnerSystem.TC)).isFalse();assertThat(claim("replica-old")).isEmpty();pauses().release(PausePointRegistry.Point.SWEEPER_HOLD,"*");context.getBean(JobTimeoutSweeper.class).sweepNow();
        assertThat(context.getBean(JobTerminalCommitter.class).commit(accepted.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.START_GATE_DENIED))).isFalse();
        assertThat(state(accepted.jobId())).isEqualTo("FAILED");assertThat(jdbc().sql("SELECT status,error_code FROM gw.result WHERE job_id=:job").param("job",accepted.jobId()).query().singleRow()).containsEntry("status","DENIED").containsEntry("error_code",null);
        assertThat(jdbc().sql("SELECT count(*) FROM gw.job_event WHERE job_id=:job AND type='job.started'").param("job",accepted.jobId()).query(Integer.class).single()).isZero();assertThat(calls().requests).isEmpty();
    }
    @Test void activeSwitchAndReplicaClaimHaveOneRegistrationLinearization()throws Exception{
        var accepted=admit("actor","race",Set.of());String id=prepare(false);begin(id);var barrier=new CyclicBarrier(2);List<JobScopeRecord> claimed;
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()){var claim=workers.submit(()->{barrier.await();return claim("replica-old");});var change=workers.submit(()->{barrier.await();activate(id);return true;});claimed=claim.get();assertThat(change.get()).isTrue();}
        assertThat(queue().registered(OwnerSystem.TC)).isFalse();assertThat(claim("replica-new")).isEmpty();
        if(claimed.isEmpty())assertThat(context.getBean(JobTerminalCommitter.class).commit(accepted.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.START_GATE_DENIED))).isTrue();
        else{assertThat(claimed).hasSize(1);assertThat(context.getBean(JobTerminalCommitter.class).commit(claimed.getFirst().execution(),success())).isTrue();}
        long jobs=count("job");assertThatThrownBy(()->admit("new","after-removal",Set.of())).isInstanceOf(JobAdmissionService.Rejected.class);assertThat(count("job")).isEqualTo(jobs);assertThat(count("result")).isOne();
    }
    @Test void staleRemovalObservationCannotDenyAJobAfterTheSystemIsRegisteredAgain()throws Exception{
        var accepted=admit("actor","restore",Set.of());String removed=prepare(false);begin(removed);activate(removed);assertThat(queue().registered(OwnerSystem.TC)).isFalse();String restored=prepare(true);begin(restored);activate(restored);
        assertThat(context.getBean(JobTerminalCommitter.class).commit(accepted.jobId(),TerminalSpec.forCause(TerminalSpec.Cause.START_GATE_DENIED))).isFalse();var job=claim("replica-new").getFirst();assertThat(job.execution().configRevision()).isEqualTo(originalRevision);assertThat(context.getBean(JobTerminalCommitter.class).commit(job.execution(),success())).isTrue();
    }
}
