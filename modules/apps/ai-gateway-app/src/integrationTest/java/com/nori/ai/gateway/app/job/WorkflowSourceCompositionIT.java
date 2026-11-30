package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.integration.source.*;
import com.nori.ai.gateway.integration.loki.*;
import com.nori.ai.gateway.core.authz.SourceAuthorizationStep;
import com.nori.ai.gateway.core.port.SourceRetentionReader;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import java.time.Clock;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class WorkflowSourceCompositionIT extends P09QueueSupport {
    @Override protected boolean systemClock(){return true;}
    @Test void absentProductionSourceProvidersFailClosedWhileOtherActualBusinessStepsContinue() throws Exception {
        assertThat(context.getBeansOfType(LokiLogConnector.class)).isEmpty();assertThat(context.getBeansOfType(com.nori.ai.gateway.integration.tempo.TempoTraceConnector.class)).isEmpty();
        var accepted=incident("absent-source",Set.of());await(()->state(accepted.jobId()).equals("PARTIAL"));
        var payload=json.readTree(jdbc().sql("SELECT payload::text FROM gw.result WHERE job_id=:job").param("job",accepted.jobId()).query(String.class).single());
        var stages=java.util.stream.StreamSupport.stream(payload.path("toolSummary").spliterator(),false).filter(stage->Set.of("call-2","call-3").contains(stage.path("stepId").asString())).toList();assertThat(stages).hasSize(2).allSatisfy(stage->assertThat(stage.path("status").asString()).isEqualTo("SOURCE_UNAVAILABLE"));
        assertThat(calls().count("getEqpSnapshot")).isOne();assertThat(calls().count("listDlq")).isZero();assertThat(count("cache_entry")).isZero();
    }
}

class WorkflowDuplicateSourceIT extends P09QueueSupport {
    private final java.util.concurrent.atomic.AtomicReference<WorkflowSourceFixture.Server> observedServer=new java.util.concurrent.atomic.AtomicReference<>();
    @Override protected Map<String,Object> extraApplicationProperties(){var properties=new HashMap<String,Object>(super.extraApplicationProperties());properties.put("p09.duplicate-server",observedServer);return properties;}
    @Override protected void startApplication(Class<?>... sources){assertThatThrownBy(()->super.startApplication(sources)).isInstanceOfSatisfying(org.springframework.beans.factory.NoUniqueBeanDefinitionException.class,failure->{assertThat(failure.getNumberOfBeansFound()).isEqualTo(2);assertThat(failure.getBeanNamesFound()).containsExactlyInAnyOrder("workflowLoki","duplicateWorkflowLoki");});}
    @TestConfiguration(proxyBeanMethods=false) static class Duplicates {
        @Bean @SuppressWarnings("unchecked") LokiLogConnector duplicateWorkflowLoki(WorkflowSourceFixture.Server server,SourceAuthorizationStep authorization,Clock clock,SourceRetentionReader retention,LokiProperties properties,org.springframework.core.env.ConfigurableEnvironment environment){
            var observed=(java.util.concurrent.atomic.AtomicReference<WorkflowSourceFixture.Server>)((org.springframework.core.env.MapPropertySource)environment.getPropertySources().get("defaultProperties")).getSource().get("p09.duplicate-server");observed.set(server);
            return new LokiLogConnector(new SourceHttpClient(server.base(),"loki",server.observations),new SourceReadAccess(authorization,clock),retention,properties,clock);
        }
    }
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,WorkflowSourceFixture.class,Duplicates.class};}
    @Test void duplicateConcreteProvidersRemainAnExplicitFailureAndNeverChooseOneToSendHttp() throws Exception {
        assertThat(context).isNull();var server=observedServer.get();assertThat(server).isNotNull();assertThat(server.logs).hasValue(0);assertThat(server.traces).hasValue(0);assertThat(server.stopped).hasValue(0);assertThat(server.executor.isTerminated()).isTrue();
        var source=new org.springframework.jdbc.datasource.DriverManagerDataSource(database.jdbcUrl(),database.user(),database.passwordFor(database.user()));var jdbc=org.springframework.jdbc.core.simple.JdbcClient.create(source);var transactions=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(source));
        assertThat(new com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository(jdbc,transactions).snapshot().revision()).isEqualTo("test-runtime");
        for(String table:List.of("cache_entry","job","result","tool_execution","runtime_execution_bundle"))assertThat(jdbc.sql("SELECT count(*) FROM gw."+table).query(Integer.class).single()).as(table).isZero();
    }
}
