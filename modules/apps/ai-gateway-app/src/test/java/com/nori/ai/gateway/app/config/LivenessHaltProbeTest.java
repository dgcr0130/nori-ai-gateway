package com.nori.ai.gateway.app.config;

import static org.assertj.core.api.Assertions.*;
import com.nori.ai.gateway.app.job.recovery.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration;
import org.springframework.boot.availability.*;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.*;
import org.springframework.boot.health.autoconfigure.application.AvailabilityHealthContributorAutoConfiguration;
import org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.health.contributor.*;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 실제 application.yaml의 probe 그룹에서 멈춘 게이트만 liveness를 내리고 문서 준비 실패는 내리지 않는지 확인합니다. */
class LivenessHaltProbeTest {
    @Test void onlyHaltedGateTurnsLivenessDownWhileDocumentPreparationFailureKeepsItUp(){
        var gate=new ReadinessGate(List.of(new ReadinessPrecondition(){public int order(){return 0;}public void run(){throw new PreparationFailed();}}),event->{});
        var jobs=new JobConfiguration();
        new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(ApplicationAvailabilityAutoConfiguration.class,HealthContributorAutoConfiguration.class,HealthContributorRegistryAutoConfiguration.class,AvailabilityHealthContributorAutoConfiguration.class,AvailabilityProbesAutoConfiguration.class,HealthEndpointAutoConfiguration.class))
            .withBean("recoveryHealthIndicator",HealthIndicator.class,()->jobs.recoveryHealthIndicator(gate))
            .withBean("haltHealthIndicator",HealthIndicator.class,()->jobs.haltHealthIndicator(gate))
            .run(context->{
                assertThat(context).hasNotFailed();
                AvailabilityChangeEvent.publish(context,LivenessState.CORRECT);AvailabilityChangeEvent.publish(context,ReadinessState.ACCEPTING_TRAFFIC);
                var health=context.getBean(HealthEndpoint.class);
                assertThat(health.healthForPath("liveness").getStatus()).isEqualTo(Status.UP);
                gate.run(null);
                assertThat(gate.halted()).isFalse();
                assertThat(health.healthForPath("readiness").getStatus()).isEqualTo(Status.UP);
                assertThat(health.healthForPath("liveness").getStatus()).isEqualTo(Status.UP);
                gate.down();
                assertThat(gate.halted()).isTrue();
                assertThat(health.healthForPath("liveness").getStatus()).isEqualTo(Status.DOWN);
                assertThat(health.healthForPath("readiness").getStatus()).isEqualTo(Status.DOWN);
            });
    }
}
