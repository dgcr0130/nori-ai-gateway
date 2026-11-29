package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.integration.loki.LokiProperties;
import com.nori.ai.gateway.integration.source.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeSourceSnapshotTest {
    @Test void storedLokiLimitsAndContainerCredentialReferenceReconstructWithoutCurrentSingletonSettings(){
        var source=SourceConnectorConfiguration.SourceSnapshot.parse("{\"loki\":{\"serviceTargetVerified\":false},\"tempo\":{\"serviceTargetVerified\":false},\"gitlab\":{\"serviceTargetVerified\":false,\"readTokenFile\":\"/app/config/gitlab.token\",\"repositories\":[],\"deployLineage\":[]}}");
        var expected=new LokiProperties(Duration.ofHours(2),17,123,Duration.ofSeconds(9));var stored=RuntimeSourceSnapshot.capture(source,expected);
        var reconstructed=RuntimeSourceSnapshot.bind(stored,new GatewaySystemsProperties(Map.of()),mock(SourceReadAccess.class),mock(SourceObservability.class),key->Optional.empty(),Clock.systemUTC());
        assertThat(reconstructed.properties()).isEqualTo(expected);assertThat(reconstructed.properties().maxLinesTotal()).isEqualTo(123);
        var declaration=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.valueToTree(stored).path("declaration");assertThat(declaration.path("gitlab").path("readTokenFile").asString()).isEqualTo("/app/config/gitlab.token");assertThat(reconstructed.code().getIfAvailable()).isNull();
    }
}
