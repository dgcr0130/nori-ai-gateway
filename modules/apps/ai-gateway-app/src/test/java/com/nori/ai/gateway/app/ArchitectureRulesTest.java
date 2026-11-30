package com.nori.ai.gateway.app;

import com.nori.ai.gateway.integration.InferenceAdapterModuleConfiguration;
import com.nori.ai.gateway.persistence.PersistenceModuleConfiguration;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ArchitectureRulesTest {
    @Test void workflowAttemptReceiptCacheAndExactMessageCallsHaveClosedProductionOwners() throws Exception {
        Map<String,Set<String>> rules=new LinkedHashMap<>();
        rules.put("core.authz.StepAttempt.create",Set.of("core.plan.PlanValidator$Prepared"));
        rules.put("core.authz.StepAttempt.belongsTo",Set.of("core.plan.PlanValidator$Prepared"));
        rules.put("core.authz.StepAttempt.claimEvaluation",Set.of("core.authz.SourceAuthorizationStep"));
        rules.put("core.authz.StepAttempt.consume",Set.of("core.authz.SourceAuthorizationStep$StepGrant","core.dispatch.ToolDispatcher"));
        rules.put("core.authz.StepAttempt.close",Set.of("core.authz.SourceAuthorizationStep","core.dispatch.ToolDispatcher"));
        rules.put("core.plan.PlanValidator$Prepared.boundStep",Set.of("core.dispatch.ToolDispatcher"));
        rules.put("core.plan.PlanValidator$Prepared.newAttempt",Set.of("core.workflow.WorkflowExecutor"));
        rules.put("core.authz.SourceAuthorizationStep$StepGrant.consume",Set.of("core.dispatch.ToolDispatcher","core.cache.ToolResultCache"));
        rules.put("core.authz.SourceAuthorizationStep.authorizeStep",Set.of("core.workflow.WorkflowExecutor"));
        rules.put("core.dispatch.ExecutionContext.boundInputs",Set.of("core.dispatch.ToolDispatcher","app.job.DirectSourceToolExecutor"));
        rules.put("core.cache.ToolResultCache$Store.find",Set.of("core.cache.ToolResultCache"));
        rules.put("core.cache.ToolResultCache$Store.put",Set.of("core.cache.ToolResultCache"));
        rules.put("persistence.repository.MessageRepository.findPreviousResolvedTimeWindow",Set.of("app.job.WorkflowExecutionAdapter"));
        rules.put("persistence.repository.MessageRepository.updateResolvedTimeWindow",Set.of("app.job.WorkflowExecutionAdapter"));
        rules.put("persistence.repository.ToolExecutionRepository.insert",Set.of("app.job.WorkflowExecutionRecords"));
        var actual=new HashMap<String,Set<String>>();
        for(var type:mainClasses()) {
            for(var dependency:type.getDirectDependenciesFromSelf())if(type.getPackageName().startsWith(PREFIX+"core.plan"))assertThat(dependency.getTargetClass().getName()).doesNotStartWith(PREFIX+"core.workflow.");
            for(var call:type.getMethodCallsFromSelf()) {
                String owner=call.getTargetOwner().getName();if(!owner.startsWith(PREFIX))continue;
                String target=owner.substring(PREFIX.length())+"."+call.getName(),caller=type.getName().substring(PREFIX.length());
                if(rules.containsKey(target)) {assertThat(rules.get(target)).as("실제 호출자 %s -> %s",caller,target).contains(caller);actual.computeIfAbsent(target,ignored->new HashSet<>()).add(caller);}
                if(owner.equals(PREFIX+"persistence.repository.CacheRepository")&&((call.getName().equals("find")&&call.getTarget().getRawParameterTypes().size()==4)||(call.getName().equals("put")&&call.getTarget().getRawParameterTypes().size()==5)))assertThat(caller).isEqualTo("app.job.WorkflowCacheStore");
            }
            for(var call:type.getConstructorCallsFromSelf())if(call.getTargetOwner().getName().equals(PREFIX+"core.dispatch.ExecutionContext$BoundInputs"))assertThat(type.getName()).isEqualTo(PREFIX+"core.workflow.WorkflowExecutor");
        }
        for(var rule:rules.entrySet())assertThat(actual.getOrDefault(rule.getKey(),Set.of())).as(rule.getKey()).containsExactlyInAnyOrderElementsOf(rule.getValue());
    }
    private static final String PREFIX="com.nori.ai.gateway.";
    private static Map<String,Set<String>> queueBoundaries(){
        var rules=new LinkedHashMap<String,Set<String>>();
        rules.put("queue.AdmissionLookupRepository.find(com.nori.ai.gateway.core.scope.VerifiedSystemScope,java.lang.String)",Set.of("app.job.IdempotentAdmissionLookup"));
        rules.put("queue.QueueJobRepository.count(java.lang.String)",Set.of("app.job.JobAdmissionService","app.hooks.TestHookController"));
        rules.put("queue.QueueJobRepository.nonterminal()",Set.of("app.job.recovery.StartupRecoveryRunner"));
        rules.put("queue.QueueJobRepository.nextQueued()",Set.of());
        rules.put("queue.QueueJobRepository.start(java.lang.String,java.time.Instant)",Set.of());
        rules.put("queue.QueueJobRepository.normalize(int)",Set.of("app.job.JobDispatcher"));
        rules.put("queue.QueueJobRepository.notifyReady()",Set.of("app.job.JobDispatcher"));
        rules.put("queue.QueueJobRepository.cancellationRequested(java.lang.String)",Set.of("app.job.JobTimeoutSweeper"));
        rules.put("queue.QueueJobRepository.registered(com.nori.ai.gateway.core.scope.OwnerSystem)",Set.of("app.job.JobTimeoutSweeper","app.job.recovery.StartupRecoveryRunner"));
        rules.put("queue.RuntimeRegistration.current(org.springframework.jdbc.core.simple.JdbcClient,java.lang.String,boolean)",Set.of("persistence.queue.QueueJobRepository","persistence.queue.RuntimeReservationRepository","persistence.queue.JobTerminalCommitter"));
        rules.put("queue.QueueJobRepository.maintenanceCandidates(java.time.Instant,int)",Set.of("app.job.JobTimeoutSweeper"));
        rules.put("queue.QueueJobRepository.claimBatch(java.lang.String,java.time.Duration,java.time.Instant,int)",Set.of("app.job.JobDispatcher"));
        rules.put("queue.WorkerLeaseRepository.assign(java.lang.String,java.lang.String,java.time.Duration)",Set.of("persistence.queue.QueueJobRepository"));
        rules.put("queue.WorkerLeaseRepository.current(com.nori.ai.gateway.core.job.JobExecution,java.time.Instant)",Set.of("app.job.WorkerLeaseManager"));
        rules.put("queue.WorkerLeaseRepository.cancelled(com.nori.ai.gateway.core.job.JobExecution)",Set.of("app.job.WorkerLeaseManager"));
        rules.put("queue.WorkerLeaseRepository.assertCurrent(com.nori.ai.gateway.core.job.JobExecution,java.time.Clock)",Set.of("persistence.repository.ScopedJdbc","persistence.repository.DocumentIndexRepository"));
        rules.put("queue.WorkerLeaseRepository.renew(java.lang.String,java.util.Collection,java.time.Duration)",Set.of("app.job.WorkerLeaseManager"));
        rules.put("queue.WorkerLeaseRepository.expired(int)",Set.of("app.job.WorkerLeaseManager"));
        rules.put("queue.RuntimeNotificationListener.start(int)",Set.of("app.job.JobDispatcher"));
        rules.put("queue.RuntimeNotificationListener.connected()",Set.of());
        rules.put("queue.RuntimeNotificationListener.committed(com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener$Committed)",Set.of());
        rules.put("queue.RuntimeNotificationListener.close()",Set.of("app.job.JobDispatcher"));
        rules.put("queue.RuntimeReservationRepository.reserve(com.nori.ai.gateway.core.scope.VerifiedSystemScope,java.lang.String)",Set.of("app.job.JobAdmissionService"));
        rules.put("queue.RuntimeReservationRepository.normalizeUnused(int)",Set.of("persistence.queue.QueueJobRepository","app.config.RuntimeConfigConfiguration"));
        rules.put("queue.RuntimeReservationRepository.claim(java.lang.String,java.time.Instant)",Set.of("persistence.queue.QueueJobRepository"));
        rules.put("queue.RuntimeReservationRepository.claim(java.lang.String,java.time.Instant,java.util.List)",Set.of("persistence.queue.QueueJobRepository"));
        rules.put("queue.RuntimeReservationRepository.release(java.lang.String)",Set.of("persistence.queue.JobTerminalCommitter"));
        // P02가 공급한 전환 저장 API는 P08 coordinator/최초 전환의 소유입니다. 현재 생산 호출자는 없어야 합니다.
        rules.put("queue.RuntimeReservationRepository.bindLegacyWaiting(java.lang.String,com.nori.ai.gateway.persistence.queue.RuntimeReservationRepository$LegacyPolicy,int)",Set.of());
        rules.put("queue.RuntimeConfigRepository.prepare(com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository$Revision)",Set.of("app.config.RuntimeConfigCoordinator"));
        rules.put("queue.RuntimeConfigRepository.snapshot()",Set.of("app.config.CoreBeansConfiguration","app.knowledge.DocumentStartupRunner","app.web.WebConfiguration","app.config.RuntimeConfigApplyCommand","app.config.RuntimeConfigCoordinator","app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.RuntimeConfigRepository.executionRevision(java.lang.String)",Set.of("app.config.RuntimeConfigRegistry"));
        rules.put("queue.RuntimeConfigRepository.revisionDocument(java.lang.String)",Set.of("app.config.RuntimeConfigRegistry","app.knowledge.DocumentStartupRunner","app.web.WebConfiguration","app.config.RuntimeConfigCoordinator"));
        rules.put("queue.RuntimeConfigRepository.containsRevision(java.lang.String)",Set.of());
        rules.put("queue.RuntimeConfigRepository.outboundSettings(java.lang.String)",Set.of("app.config.SystemQueryConfiguration"));
        rules.put("queue.RuntimeConfigRepository.preparationFailed(java.lang.String)",Set.of("app.config.RuntimeConfigCoordinator"));
        rules.put("queue.RuntimeConfigRepository.requestGateway(java.lang.String,long,java.lang.String)",Set.of("app.config.RuntimeConfigCoordinator"));
        rules.put("queue.RuntimeConfigRepository.activateGateway(java.lang.String,long,java.lang.String,java.lang.Runnable)",Set.of("app.config.RuntimeConfigCoordinator"));
        rules.put("queue.RuntimeConfigRepository.operationDetails(java.lang.String)",Set.of("app.config.RuntimeConfigCoordinator","app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.RuntimeConfigRepository.artifactDetails(java.lang.String)",Set.of("app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.RuntimeConfigRepository.referencedSystemBackends()",Set.of("app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.RuntimeConfigRepository.referencedRuntimeUrls()",Set.of("app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.RuntimeConfigRepository.guardDetails(java.lang.String)",Set.of("app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.RuntimeConfigRepository.drainSnapshot()",Set.of("app.config.RuntimeConfigStatusCommand"));
        rules.put("queue.ToolCallGateRepository.hash(java.lang.String)",Set.of());
        rules.put("queue.ToolCallGateRepository.register(com.nori.ai.gateway.core.scope.VerifiedSystemScope,java.time.Instant,java.lang.String,java.lang.String,java.lang.String,java.util.function.BooleanSupplier)",Set.of("integration.system.HttpSystemQueryAdapter"));
        rules.put("queue.ToolCallGateRepository.close(com.nori.ai.gateway.core.port.ToolCallGate$Ticket)",Set.of("integration.system.HttpSystemQueryAdapter"));
        rules.put("queue.ToolCallGateRepository.control(java.lang.String,java.lang.String,java.util.List)",Set.of("integration.system.HttpSystemQueryAdapter","app.web.ToolCallControlController"));
        rules.put("queue.RuntimeConfigRepository.executionReferenced(java.lang.String)",Set.of());
        rules.put("queue.RuntimeConfigRepository.executionObjectsReferenced(java.lang.String)",Set.of("app.config.RuntimeConfigRegistry"));
        rules.put("queue.RuntimeConfigRepository.prepareExecutionBundle(java.lang.String,java.lang.String,java.lang.String)",Set.of("app.config.RuntimeConfigRegistry"));
        rules.put("queue.RuntimeConfigRepository.begin(java.lang.String,java.lang.String,long,java.lang.String,java.lang.String)",Set.of());
        rules.put("queue.RuntimeConfigRepository.activateLimit(java.lang.String,long,com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository$Ack)",Set.of());
        rules.put("queue.RuntimeConfigRepository.advanceDrain(java.lang.String,long,java.lang.String,java.lang.String)",Set.of());
        rules.put("queue.RuntimeConfigRepository.activateTarget(java.lang.String,long,com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository$Ack)",Set.of());
        rules.put("queue.RuntimeConfigRepository.acquireGuard(java.lang.String,long,long,java.lang.String,java.lang.String,java.lang.String,java.lang.String)",Set.of());
        rules.put("queue.RuntimeConfigRepository.completeGuard(java.lang.String,long,java.lang.String,java.lang.String,com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository$Ack,boolean)",Set.of());
        rules.put("queue.JobDelegationReader.forWorker(java.lang.String)",Set.of("app.job.JobWorker"));
        rules.put("queue.JobTerminalCommitter.commit(java.lang.String,com.nori.ai.gateway.core.job.TerminalSpec)",Set.of("app.job.JobWorker","app.job.WorkerLeaseManager","app.job.JobTimeoutSweeper","app.job.JobCancellationService","app.job.recovery.StartupRecoveryRunner"));
        rules.put("queue.JobTerminalCommitter.commit(com.nori.ai.gateway.core.job.JobExecution,com.nori.ai.gateway.core.job.TerminalSpec)",Set.of("app.job.JobWorker"));
        rules.put("queue.JobEventPublisher.publish(long)",Set.of("persistence.queue.JobTerminalCommitter"));
        rules.put("queue.JobEventPublisher.publishQueued(java.lang.String)",Set.of("app.job.JobDispatcher"));
        rules.put("queue.JobEventPublisher.publishStarted(java.lang.String)",Set.of("app.job.JobDispatcher"));
        rules.put("queue.JobEventPublisher.terminalCommitted(java.lang.String)",Set.of("persistence.queue.JobTerminalCommitter"));
        rules.put("queue.JobEventPublisher.republishTerminal()",Set.of("app.job.recovery.StartupRecoveryRunner"));
        for(String method:List.of("beforeCommit","afterCommit"))rules.put("queue.TerminalCommitObserver."+method+"(java.lang.String)",Set.of("persistence.queue.JobTerminalCommitter"));
        rules.put("queue.recovery.InstanceEpochRepository.find()",Set.of("app.job.recovery.RecoveryModeRouter"));
        rules.put("queue.recovery.InstanceEpochRepository.insertIfAbsent(java.lang.String,java.time.Instant)",Set.of("app.job.recovery.RecoveryModeRouter"));
        rules.put("queue.recovery.CacheInvalidationRepository.deleteAllCacheEntries()",Set.of());
        rules.put("queue.recovery.DbSystemIdentifierReader.read()",Set.of("app.job.recovery.RecoveryModeRouter"));
        rules.put("queue.recovery.DatabaseEmptinessProbe.isEmpty()",Set.of("app.job.recovery.RecoveryModeRouter"));
        rules.put("queue.InferencePermitRepository.bindRevision(java.lang.String,java.lang.String)",Set.of("integration.inference.DurableInferenceRouting"));
        rules.put("queue.InferencePermitRepository.enqueue(com.nori.ai.gateway.core.port.InferencePermitPort$Request)",Set.of("integration.inference.DurableInferenceRouting"));
        rules.put("queue.InferencePermitRepository.nextWaiting(java.util.Collection)",Set.of("integration.inference.InferenceWaitCoordinator"));
        rules.put("queue.InferencePermitRepository.tryAcquire(com.nori.ai.gateway.core.port.InferencePermitPort$Request)",Set.of("integration.inference.DurableInferenceRouting","integration.inference.InferenceWaitCoordinator"));
        rules.put("queue.InferencePermitRepository.arm(com.nori.ai.gateway.core.port.InferencePermitPort$Permit)",Set.of("integration.inference.InferenceCallHandle"));
        rules.put("queue.InferencePermitRepository.finish(com.nori.ai.gateway.core.port.InferencePermitPort$Permit,boolean,boolean,boolean)",Set.of("integration.inference.InferenceCallHandle","integration.inference.InferenceWaitCoordinator"));
        rules.put("queue.InferencePermitRepository.abandon(java.util.UUID,java.lang.String)",Set.of("core.port.InferencePermitPort"));
        rules.put("queue.InferencePermitRepository.abandon(com.nori.ai.gateway.core.port.InferencePermitPort$Request)",Set.of("integration.inference.DurableInferenceRouting","integration.inference.InferenceWaitCoordinator"));
        rules.put("queue.InferencePermitRepository.retryCompletions()",Set.of());
        rules.put("queue.InferencePermitRepository.pendingCompletions()",Set.of());
        rules.put("queue.InferencePermitRepository.close()",Set.of());
        return rules;
    }
    @Test void everyQueueSqlMethodHasClosedSignatureAndActualProductionCaller()throws Exception{
        var rules=queueBoundaries();var observed=new HashMap<String,Set<String>>();var declared=new HashSet<String>();
        var assertions=new org.assertj.core.api.SoftAssertions();
        for(var type:mainClasses()){
            if(type.getPackageName().startsWith(PREFIX+"persistence.queue")&&!type.reflect().isRecord()&&!type.getName().contains("$")){
                for(var method:type.getMethods())if(method.getOwner().equals(type)&&method.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.PUBLIC))declared.add(method.getFullName().substring((PREFIX+"persistence.").length()).replace(", ",","));
            }
            for(var call:type.getMethodCallsFromSelf()){
                String owner=call.getTargetOwner().getName();
                if(owner.equals(PREFIX+"core.port.RuntimeReservationPort")&&call.getName().equals("reserve"))owner=PREFIX+"persistence.queue.RuntimeReservationRepository";
                if(owner.equals(PREFIX+"core.port.InferencePermitPort"))owner=PREFIX+"persistence.queue.InferencePermitRepository";
                if(owner.equals(PREFIX+"core.port.ToolCallGate"))owner=PREFIX+"persistence.queue.ToolCallGateRepository";
                if(type.getName().startsWith(owner+"$")&&call.getTarget().resolveMember().map(m->m.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.PRIVATE)).orElse(false))continue;
                if(!owner.startsWith(PREFIX+"persistence.queue.")||owner.equals(type.getName())||call.getTargetOwner().reflect().isRecord())continue;
                String signature=owner.substring((PREFIX+"persistence.").length())+"."+call.getName()+"("+String.join(",",call.getTarget().getRawParameterTypes().stream().map(c->c.getName()).toList())+")";
                assertions.assertThat(rules.containsKey(signature)).as("미등록 SQL %s",signature).isTrue();String caller=type.getName().substring(PREFIX.length());
                assertions.assertThat(rules.getOrDefault(signature,Set.of())).as("저장 경계 %s -> %s",caller,signature).contains(caller);observed.computeIfAbsent(signature,k->new HashSet<>()).add(caller);
            }
        }
        assertions.assertThat(declared).containsExactlyInAnyOrderElementsOf(rules.keySet());
        for(var rule:rules.entrySet())assertions.assertThat(observed.getOrDefault(rule.getKey(),Set.of())).as(rule.getKey()).containsExactlyInAnyOrderElementsOf(rule.getValue());
        // 동명 타입·알려지지 않은 메서드·목록 밖 호출자를 허용하는 포괄 예외가 없습니다.
        assertThat(rules).doesNotContainKey("queue.UnrelatedReader.forWorker(java.lang.String)");
        assertThat(rules.get("queue.JobDelegationReader.forWorker(java.lang.String)")).doesNotContain("app.job.JobAdmissionService");
        Path sources=Path.of(System.getProperty("aigw.rootDir"),"modules/adapter/ai-gateway-db-adapter/src/main/java/com/nori/ai/gateway/persistence");
        var permitted=Set.of("repository/JobRepository.java","queue/JobDelegationReader.java","queue/JobTerminalCommitter.java","queue/ToolCallGateRepository.java");
        try(var paths=Files.walk(sources)){for(var file:paths.filter(p->p.toString().endsWith(".java")).toList())if(Files.readString(file).contains("delegation_id"))assertThat(permitted).contains(sources.relativize(file).toString().replace('\\','/'));}
        assertions.assertAll();
    }
    @Test void generalAuditWritesHaveExactlyThePlannedProductionCallers()throws Exception{
        var rules=new LinkedHashMap<String,Set<String>>();
        rules.put("persistence.audit.AuditWriter.write",Set.of("app.observability.AuditRecorder","persistence.repository.FeedbackRepository"));
        rules.put("persistence.audit.AuditWriter.writeForJob",Set.of("app.observability.AuditRecorder"));
        rules.put("app.observability.AuditRecorder.write",Set.of("app.security.ServiceTokenAuthFilter","app.job.JobAdmissionService"));
        rules.put("app.observability.AuditRecorder.writeForJob",Set.of("app.job.WorkflowExecutionRecords","app.job.WorkflowExecutionAdapter","app.job.LlmCallAuditRecorder"));
        rules.put("persistence.repository.AuditRepository.insert",Set.of("persistence.audit.AuditWriter"));
        rules.put("persistence.repository.AuditRepository.insertForJob",Set.of("persistence.audit.AuditWriter"));
        rules.put("core.workflow.WorkflowExecutor$ExecutionRecorder.blocked",Set.of("core.workflow.WorkflowExecutor"));
        var observed=new HashMap<String,Set<String>>();
        for(var type:mainClasses())for(var call:type.getMethodCallsFromSelf()){
            String target=call.getTargetOwner().getName().substring(Math.min(PREFIX.length(),call.getTargetOwner().getName().length()))+"."+call.getName();
            if(!call.getTargetOwner().getName().startsWith(PREFIX)||!rules.containsKey(target))continue;
            String caller=type.getName().substring(PREFIX.length());caller=caller.contains("$")?caller.substring(0,caller.indexOf('$')):caller;
            observed.computeIfAbsent(target,k->new HashSet<>()).add(caller);
        }
        for(var rule:rules.entrySet())assertThat(observed.getOrDefault(rule.getKey(),Set.of())).as(rule.getKey()).containsExactlyInAnyOrderElementsOf(rule.getValue());
    }
    static JavaClasses mainClasses() throws Exception {
        Set<Path> locations = new HashSet<>();
        // 참조된 타입의 자동 해석에 기대지 않고 모든 제품 main 산출물을 직접 수집합니다.
        for (String module : List.of("modules/apps/ai-gateway-app","modules/adapter/ai-gateway-db-adapter","modules/adapter/ai-gateway-object-storage-adapter","modules/ai-gateway-core","modules/adapter/ai-gateway-inference-adapter","modules/adapter/ai-gateway-source-support","modules/adapter/ai-gateway-system-adapter","modules/adapter/ai-gateway-loki-adapter","modules/adapter/ai-gateway-tempo-adapter","modules/adapter/ai-gateway-gitlab-adapter","modules/apps/ai-gateway-acceptance-cli")) {
            Path output = Path.of(System.getProperty("aigw.rootDir"),module,"build/classes/java/main");
            assertThat(output).isDirectory(); locations.add(output);
        }
        return new ClassFileImporter().importPaths(locations);
    }

    @Test void enforcesModuleDirectionsAndScopeConstructorBoundary() throws Exception {
        JavaClasses classes = mainClasses();
        assertThat(classes).isNotEmpty();
        for (var type : classes) {
            String name = type.getName();
            for (var dependency : type.getDirectDependenciesFromSelf()) {
                String target = dependency.getTargetClass().getName();
                boolean invalid = name.startsWith("com.nori.ai.gateway.core.") &&
                    (target.startsWith("org.springframework.") || target.startsWith("java.sql.") || target.startsWith("javax.sql.") ||
                     target.startsWith("java.net.http.") || target.startsWith("com.nori.ai.gateway.") && !target.startsWith("com.nori.ai.gateway.core."));
                invalid |= name.startsWith("com.nori.ai.gateway.integration.storage.") && target.startsWith("com.nori.ai.gateway.integration.") && !target.startsWith("com.nori.ai.gateway.integration.storage.");
                invalid |= name.startsWith("com.nori.ai.gateway.integration.") && !name.startsWith("com.nori.ai.gateway.integration.storage.") && target.startsWith("com.nori.ai.gateway.integration.storage.");
                invalid |= name.startsWith("com.nori.ai.gateway.persistence.") && target.startsWith("com.nori.ai.gateway.integration.");
                invalid |= name.startsWith("com.nori.ai.gateway.integration.") && target.startsWith("com.nori.ai.gateway.persistence.");

                invalid |= name.startsWith("com.nori.ai.gateway.eval.") && target.startsWith("com.nori.ai.gateway.") && !target.startsWith("com.nori.ai.gateway.eval.");
                assertThat(invalid).as("모듈 의존 방향: %s -> %s", name, target).isFalse();
            }
            for (var call : type.getConstructorCallsFromSelf()) {
                if (call.getTargetOwner().getName().equals("com.nori.ai.gateway.core.scope.VerifiedSystemScope")) {
                    assertThat(name).isIn("com.nori.ai.gateway.app.security.ScopeAssembler","com.nori.ai.gateway.core.scope.VerifiedSystemScope");
                }
            }
            assertThat(type.getAnnotations().stream().map(a -> a.getRawType().getName()))
                .doesNotContain("org.springframework.context.annotation.ComponentScan", "org.springframework.boot.autoconfigure.SpringBootApplication");
        }
    }

    @Test void restrictsRejectionAppendAndEveryVerifiedIdentityConstructorToTheirOwners() throws Exception {
        var expectedConstructors = Map.of(
            "com.nori.ai.gateway.persistence.audit.auth.AuthRejectionAppendRepository", "com.nori.ai.gateway.persistence.audit.auth.AuthRejectionPersistenceConfiguration",
            "com.nori.ai.gateway.persistence.audit.auth.AuthRejectionAppend", "com.nori.ai.gateway.app.security.AuthRejectionAuditor",
            "com.nori.ai.gateway.app.security.VerifiedServiceIdentity", "com.nori.ai.gateway.app.security.SecurityCredentialFiles",
            "com.nori.ai.gateway.app.security.ActorAssertionVerifier$VerifiedAssertion", "com.nori.ai.gateway.app.security.ActorAssertionVerifier");
        var constructorCallers = new HashMap<String,Set<String>>();
        var appendCallers = new HashSet<String>();
        var auditorCallers = new HashSet<String>();
        for (var type : mainClasses()) {
            assertThat(type.getName()).doesNotContain("StubAssertionSigner", "integration.fixtures.testing", "integration.fixtures.verify");
            for (var call : type.getConstructorCallsFromSelf()) {
                String target = call.getTargetOwner().getName();
                if (expectedConstructors.containsKey(target)) {
                    assertThat(type.getName()).as("신원 생성자 호출 경계").isEqualTo(expectedConstructors.get(target));
                    constructorCallers.computeIfAbsent(target,key -> new HashSet<>()).add(type.getName());
                }
            }
            for (var call : type.getMethodCallsFromSelf()) {
                if (call.getTargetOwner().getName().equals("com.nori.ai.gateway.persistence.audit.auth.AuthRejectionAppendRepository") && call.getName().equals("append"))
                    appendCallers.add(type.getName());
                if (call.getTargetOwner().getName().equals("com.nori.ai.gateway.app.security.AuthRejectionAuditor") && Set.of("unauthenticated","serviceVerified","actorVerified").contains(call.getName()))
                    auditorCallers.add(type.getName());
            }
        }
        assertThat(constructorCallers.keySet()).containsExactlyInAnyOrderElementsOf(expectedConstructors.keySet());
        assertThat(appendCallers).containsExactly("com.nori.ai.gateway.app.security.AuthRejectionAuditor");
        assertThat(auditorCallers).containsExactly("com.nori.ai.gateway.app.security.ServiceTokenAuthFilter");
    }
}
