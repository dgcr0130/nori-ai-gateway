package com.nori.ai.gateway.persistence;

import com.nori.ai.gateway.persistence.repository.*;
import com.nori.ai.gateway.persistence.audit.auth.AuthRejectionPersistenceConfiguration;
import com.nori.ai.gateway.persistence.maintenance.*;
import com.nori.ai.gateway.persistence.schema.SchemaVersionGuard;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Import({PersistenceClockConfiguration.class, SchemaVersionGuard.class, AuthRejectionPersistenceConfiguration.class,
    ConversationRepository.class, MessageRepository.class, JobRepository.class, JobEventRepository.class, ResultRepository.class, EvidenceRepository.class, AnswerSnapshotRepository.class, FeedbackRepository.class, ToolExecutionRepository.class, CacheRepository.class, AuditRepository.class,
    QueueMaintenanceRepository.class, RetentionMaintenanceRepository.class, RecoveryMaintenanceRepository.class, com.nori.ai.gateway.persistence.audit.AuditWriter.class})
public class PersistenceModuleConfiguration {
    @Bean com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener runtimeNotificationListener(javax.sql.DataSource source,org.springframework.context.ApplicationEventPublisher publisher){return new com.nori.ai.gateway.persistence.queue.RuntimeNotificationListener(source,publisher);}
    @Bean com.nori.ai.gateway.persistence.queue.InferencePermitRepository inferencePermitPort(org.springframework.jdbc.core.simple.JdbcClient jdbc,TransactionTemplate tx) { return new com.nori.ai.gateway.persistence.queue.InferencePermitRepository(jdbc,tx); }
    @Bean com.nori.ai.gateway.persistence.queue.RuntimeReservationRepository runtimeReservationRepository(org.springframework.jdbc.core.simple.JdbcClient jdbc) { return new com.nori.ai.gateway.persistence.queue.RuntimeReservationRepository(jdbc); }
    @Bean com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository runtimeConfigRepository(org.springframework.jdbc.core.simple.JdbcClient jdbc,TransactionTemplate tx) { return new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository(jdbc,tx); }
    @Bean com.nori.ai.gateway.persistence.queue.ToolCallGateRepository toolCallGate(org.springframework.jdbc.core.simple.JdbcClient jdbc,TransactionTemplate tx){return new com.nori.ai.gateway.persistence.queue.ToolCallGateRepository(jdbc,tx);}
    @Bean TransactionTemplate persistenceTransactions(PlatformTransactionManager manager) { return new TransactionTemplate(manager); }
    @Bean DocumentIndexRepository documentIndexRepository(org.springframework.jdbc.core.simple.JdbcClient jdbc,TransactionTemplate tx,java.time.Clock clock) { return new DocumentIndexRepository(jdbc,tx,clock); }
    @Bean com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex memoryDocumentKeywordIndex(org.springframework.beans.factory.ObjectProvider<com.nori.ai.gateway.core.knowledge.SearchExecution> execution) { var shared=execution.getIfAvailable();return shared==null?new com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex():com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex.withExecutor(shared); }
}
