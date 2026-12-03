package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.app.hooks.*;
import com.nori.ai.gateway.app.job.*;
import com.nori.ai.gateway.app.job.recovery.*;
import com.nori.ai.gateway.app.security.ScopeAssembler;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.persistence.maintenance.QueueMaintenanceRepository;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.queue.recovery.*;
import com.nori.ai.gateway.persistence.repository.*;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false)
@EnableConfigurationProperties({CapacityProfile.class,InferenceModeProperties.class,RecoveryProperties.class})
public class JobConfiguration {
    @Bean AdmissionLookupRepository admissionLookupRepository(JdbcClient jdbc){return new AdmissionLookupRepository(jdbc);}
    @Bean QueueJobRepository queueJobRepository(JdbcClient jdbc){return new QueueJobRepository(jdbc);}
    @Bean WorkerLeaseRepository workerLeaseRepository(JdbcClient jdbc){return new WorkerLeaseRepository(jdbc);}
    @Bean RuntimeWorkflowFactory runtimeWorkflowFactory(org.springframework.context.ConfigurableApplicationContext context){return new RuntimeWorkflowFactory(context);}
    @Bean RuntimeConfigRegistry runtimeConfigRegistry(RuntimeConfigRepository repository,RuntimeWorkflowFactory factory){return new RuntimeConfigRegistry(repository,factory);}
    @Bean WorkerLeaseManager workerLeaseManager(WorkerLeaseRepository repository,JobTerminalCommitter terminal,SlotLedger slots,Clock clock,RuntimeConfigRegistry registry){return new WorkerLeaseManager(repository,terminal,slots,clock,registry);}
    @Bean JobDelegationReader jobDelegationReader(JdbcClient jdbc){return new JobDelegationReader(jdbc);}
    @Bean InstanceEpochRepository instanceEpochRepository(JdbcClient jdbc){return new InstanceEpochRepository(jdbc);}
    @Bean CacheInvalidationRepository cacheInvalidationRepository(JdbcClient jdbc){return new CacheInvalidationRepository(jdbc);}
    @Bean DbSystemIdentifierReader dbSystemIdentifierReader(JdbcClient jdbc){return new DbSystemIdentifierReader(jdbc);}
    @Bean DatabaseEmptinessProbe databaseEmptinessProbe(JdbcClient jdbc){return new DatabaseEmptinessProbe(jdbc);}
    @Bean JobEventPublisher jobEventPublisher(JdbcClient jdbc,Clock clock,ApplicationEventPublisher publisher){return new JobEventPublisher(jdbc,clock,publisher);}
    @Bean JobTerminalCommitter jobTerminalCommitter(JdbcClient jdbc,PlatformTransactionManager manager,Clock clock,JobEventPublisher publisher,List<TerminalCommitObserver> observers,CapacityProfile capacity,SlotLedger slots,ConversationRepository conversations,MessageRepository messages,EvidenceRepository evidence,ToolExecutionRepository executions){return new JobTerminalCommitter(jdbc,manager,clock,publisher,observers,capacity.jobLifetimeLimit(),slots::terminated,conversations,messages,evidence,executions);}
    @Bean SlotLedger slotLedger(){return new SlotLedger();}
    @Bean IdempotentAdmissionLookup idempotentAdmissionLookup(AdmissionLookupRepository repository){return new IdempotentAdmissionLookup(repository);}
    @Bean @ConditionalOnProperty(name="ai.gateway.inference.mode",havingValue="disabled")
    DisabledInferenceReadiness disabledInferenceReadiness(Environment env,Optional<StructuredClassificationHook> hook){return new DisabledInferenceReadiness(Arrays.asList(env.getActiveProfiles()).contains("verify"),env.getProperty("ai.gateway.test-hooks.enabled",Boolean.class,false),hook.isPresent());}
    @Bean JobAdmissionService jobAdmissionService(PlatformTransactionManager manager,QueueMaintenanceRepository control,IdempotentAdmissionLookup lookup,InferenceReadiness readiness,Optional<com.nori.ai.gateway.integration.inference.InferenceReadinessService> inferenceStates,CapacityProfile capacity,QueueJobRepository queue,
            ConversationRepository conversations,MessageRepository messages,JobRepository jobs,JobEventRepository events,ContentSanitizer sanitizer,Optional<TestHookRegistry> hooks,Optional<PausePointRegistry> pauses,ApplicationEventPublisher publisher,ReadinessGate recovery,com.nori.ai.gateway.app.observability.AuditRecorder audit,com.nori.ai.gateway.core.port.RuntimeReservationPort reservations,com.nori.ai.gateway.core.feedback.ReviewedGlossary knowledge){return new JobAdmissionService(manager,control,lookup,readiness,inferenceStates,capacity,queue,conversations,messages,jobs,events,sanitizer,hooks,pauses,publisher,recovery,audit,reservations).knowledge(knowledge);}
    @Bean JobWorker jobWorker(JobDelegationReader delegations,ScopeAssembler scopes,GatewaySystemsProperties systems,WorkflowExecutor workflow,JobTerminalCommitter terminal,JobRepository jobs,InferenceModeProperties inference,Optional<StructuredClassificationHook> hook,Optional<PausePointRegistry> pauses,Optional<FaultInjector> faults,SlotLedger slots,com.nori.ai.gateway.core.port.JobRequestInputReader inputs,Optional<com.nori.ai.gateway.core.llm.ClassificationService> classifier,RuntimeConfigRegistry registry){return new JobWorker(delegations,scopes,systems,workflow,terminal,jobs,inference,hook,pauses,faults,slots,inputs,classifier,registry);}
    @Bean ClassificationInputs classificationInputs(GatewaySystemsProperties systems,com.nori.ai.gateway.core.registry.CapabilityRegistry registry,MessageRepository messages,com.nori.ai.gateway.app.web.ResultResponseAssembler access,Environment environment,JobRepository jobs,com.nori.ai.gateway.core.feedback.ReviewedGlossary glossary){return new ClassificationInputs(systems,registry,messages,access,environment.getProperty("ai.gateway.classification.historyPairs",Integer.class,2),jobs,glossary);}
    @Bean com.nori.ai.gateway.app.knowledge.FeedbackKnowledge feedbackKnowledge(FeedbackRepository feedback,DocumentIndexRepository indexes,com.nori.ai.gateway.core.knowledge.DocumentKeywordIndex keywords,GatewaySystemsProperties systems,ScopeAssembler scopes,com.nori.ai.gateway.app.security.SecurityCredentialFiles credentials,org.springframework.beans.factory.ObjectProvider<ReadinessGate> gate){return new com.nori.ai.gateway.app.knowledge.FeedbackKnowledge(feedback,indexes,keywords,systems,scopes,credentials,gate);}
    static final String CLASSIFY_PROMPT="prompts/classify-v4.txt";
    /**
     * LLM 호출 시도 감사(SPEC §14.5·§12.3). 분류·Composer 가 같은 빈을 쓰고, 버전 값은 생성 모델 이름과 각 서비스가 읽는 Prompt 자원 이름이다.
     */
    @Bean @ConditionalOnProperty(name="ai.gateway.inference.mode",havingValue="enabled")
    com.nori.ai.gateway.core.llm.LlmCallAudit llmCallAudit(com.nori.ai.gateway.app.observability.AuditRecorder audit,com.nori.ai.gateway.integration.inference.InferenceEndpointConfig endpoint){
        return new com.nori.ai.gateway.app.job.LlmCallAuditRecorder(audit,endpoint.settings().generationModel(),
            java.util.Map.of(com.nori.ai.gateway.core.budget.CallType.CLASSIFY,version(CLASSIFY_PROMPT),com.nori.ai.gateway.core.budget.CallType.COMPOSER,version(com.nori.ai.gateway.app.job.WorkflowExecutionConfiguration.COMPOSE_PROMPT)));
    }
    /** "prompts/classify-v4.txt" → "classify-v4". */
    static String version(String path){return path.substring(path.lastIndexOf('/')+1,path.lastIndexOf('.'));}
    static String resource(String path){
        try(var input=JobConfiguration.class.getClassLoader().getResourceAsStream(path)){
            if(input==null)throw new IllegalStateException("프롬프트 자원이 없습니다: "+path);
            return new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }catch(java.io.IOException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(JobConfiguration.class.getName()),"JOB_CONFIGURATION_FAILED",failure);throw new IllegalStateException("프롬프트 자원을 읽을 수 없습니다: "+path,failure);}
    }
    @Bean StartupRecoveryRunner startupRecoveryRunner(QueueJobRepository jobs,JobTerminalCommitter terminal,JobEventPublisher events,CacheInvalidationRepository caches,Clock clock,GatewaySystemsProperties systems,CapacityProfile capacity){return new StartupRecoveryRunner(jobs,terminal,events,caches,clock,systems,capacity);}
    @Bean RecoveryModeRouter recoveryModeRouter(InstanceEpochRepository epochs,DbSystemIdentifierReader identifiers,DatabaseEmptinessProbe empty,RecoveryProperties properties,Clock clock,StartupRecoveryRunner normal,Optional<RestoreRecoveryHandler> restore){return new RecoveryModeRouter(epochs,identifiers,empty,properties,clock,normal,restore);}
    @Bean ReadinessGate readinessGate(List<ReadinessPrecondition> preconditions,ApplicationEventPublisher publisher){return new ReadinessGate(preconditions,publisher);}
    @Bean JobDispatcher jobDispatcher(TransactionTemplate tx,QueueMaintenanceRepository control,QueueJobRepository queue,JobWorker worker,InferenceReadiness inference,ReadinessGate gate,CapacityProfile capacity,Clock clock,SlotLedger slots,Optional<PausePointRegistry> pauses,JobEventPublisher publisher,WorkerLeaseManager leases,Environment environment,RuntimeNotificationListener notifications,javax.sql.DataSource source){
        final int poolSize;try{poolSize=source.unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize();}catch(java.sql.SQLException failure){throw new IllegalStateException("실제 DB 연결 예산을 확인할 수 없습니다",failure);}
        return new JobDispatcher(tx,control,queue,worker,inference,gate,capacity,clock,slots,pauses,publisher,leases,poolSize,environment.getProperty("ai.gateway.deployment.replicas",Integer.class,1),notifications);
    }
    @Bean JobTimeoutSweeper jobTimeoutSweeper(QueueJobRepository queue,JobTerminalCommitter terminal,SlotLedger slots,CapacityProfile capacity,Clock clock,Optional<PausePointRegistry> pauses,ReadinessGate gate){return new JobTimeoutSweeper(queue,terminal,slots,capacity,clock,pauses,gate);}
    @Bean JobCancellationService jobCancellationService(JobRepository jobs,JobTerminalCommitter terminal,SlotLedger slots){return new JobCancellationService(jobs,terminal,slots);}
    @Bean HealthIndicator recoveryHealthIndicator(ReadinessGate gate){return ()->gate.apiReady()?Health.up().build():Health.down().build();}
    /** liveness 그룹(halt)은 멈춘 게이트만 내립니다. 기동 준비·문서 준비 실패는 startupProbe가 같은 경로를 쓰므로 내리지 않습니다. */
    @Bean HealthIndicator haltHealthIndicator(ReadinessGate gate){return ()->gate.halted()?Health.down().build():Health.up().build();}
}
