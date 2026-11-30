package com.nori.ai.gateway.app.config;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 요청 결속과 read-only reader를 구분하여 잘못된 인자로 DB나 앱이 시작되지 않게 합니다. */
class RuntimeConfigStatusCommandTest {
    @TempDir Path directory;
    @org.junit.jupiter.api.BeforeEach void recordOwnedTemporaryDirectory(){System.out.println("P08_TEMP_DIRECTORY="+directory.toAbsolutePath());}
    @Test void currentAndGuardKeepTheSuppliedIdentifiersWithoutRequiringOperationArguments() {
        String digest="sha256:"+"a".repeat(64);
        var current=RuntimeConfigStatusCommand.parse(new String[]{"--runtimeConfigStatusMode=CURRENT_TC_DEPLOYMENT","--runtimeConfigStatusRequestId=e-query",
                "--runtimeConfigExpectedImageDigest="+digest,"--runtimeConfigStatusOutput="+directory.resolve("current.yaml")});
        assertThat(current.activationRequestId()).isNull();assertThat(current.statusRequestId()).isEqualTo("e-query");assertThat(current.expectedImageDigest()).isEqualTo(digest);
        var guard=RuntimeConfigStatusCommand.parse(new String[]{"--runtimeConfigStatusMode=TC_DEPLOYMENT_GUARD","--runtimeConfigStatusRequestId=e-query2",
                "--runtimeConfigExpectedImageDigest="+digest,"--runtimeConfigDeploymentRequestId=e-deploy","--runtimeConfigExpectedGuardVersion=17","--runtimeConfigStatusOutput="+directory.resolve("guard.yaml")});
        assertThat(guard.deploymentRequestId()).isEqualTo("e-deploy");assertThat(guard.expectedGuardVersion()).isEqualTo(17);
    }
    @Test void waitingAndBootstrapAreSuccessfulObservationsAndBadInputNeverCallsTheReader() throws Exception {
        var calls=new AtomicInteger();
        assertThat(RuntimeConfigStatusCommand.run(new String[]{"--unknown=1"},request->{calls.incrementAndGet();return Map.of();})).isEqualTo(2);
        assertThat(calls).hasValue(0);
        for(String decision:new String[]{"WAIT","BOOTSTRAP_REQUIRED","READY"}){
            Path output=directory.resolve(decision+".yaml");
            assertThat(RuntimeConfigStatusCommand.run(new String[]{"--activationRequestId=operation-request","--runtimeConfigStatusOutput="+output},request->{calls.incrementAndGet();return Map.of("decision",decision,"request",request.activationRequestId());})).isZero();
            assertThat(Files.readString(output)).contains("decision: "+decision,"request: operation-request");
        }
        assertThat(RuntimeConfigStatusCommand.run(new String[]{"--activationRequestId=request","--runtimeConfigStatusOutput="+directory.resolve("failed.yaml")},request->{throw new IllegalStateException("stale");})).isEqualTo(4);
        assertThat(Files.exists(directory.resolve("failed.yaml"))).isFalse();
    }
}
