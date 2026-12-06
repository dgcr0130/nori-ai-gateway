package com.nori.ai.gateway.app.hooks;

import com.nori.ai.gateway.app.job.DeploymentEvidenceResolver;
import com.nori.ai.gateway.app.job.DirectSourceToolExecutor;
import com.nori.ai.gateway.core.dispatch.ToolExecutor;
import com.nori.ai.gateway.core.registry.ToolKind;
import com.nori.ai.gateway.integration.loki.LokiProperties;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import static org.assertj.core.api.Assertions.*;

class SourceToolExecutorOverrideTest {
    private static DirectSourceToolExecutor direct(ToolKind kind) {
        var beans=new StaticListableBeanFactory();
        return new DirectSourceToolExecutor(kind,beans.getBeanProvider(com.nori.ai.gateway.integration.loki.LokiLogConnector.class),beans.getBeanProvider(com.nori.ai.gateway.integration.tempo.TempoTraceConnector.class),
            beans.getBeanProvider(com.nori.ai.gateway.integration.gitlab.GitLabCodeConnector.class),beans.getBeanProvider(DirectSourceToolExecutor.GitExecutionScopes.class),Clock.systemUTC(),new LokiProperties(),
            new DeploymentEvidenceResolver(beans.getBeanProvider(com.nori.ai.gateway.integration.gitlab.GitLabPipelineLineageReader.class)));
    }
    private static ToolExecutor fixed(ToolKind kind){return new ToolExecutor(){public ToolKind toolKind(){return kind;}public com.nori.ai.gateway.core.result.ToolResultEnvelope execute(com.nori.ai.gateway.core.plan.PlanStep step,com.nori.ai.gateway.core.registry.CapabilityManifest manifest,com.nori.ai.gateway.core.scope.VerifiedSystemScope scope,com.nori.ai.gateway.core.dispatch.ExecutionContext context){throw new UnsupportedOperationException();}};}

    @Test void withoutTheBeanEachKindUsesTheDirectSourceExecutor() {
        for(var kind:List.of(ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT)) {
            var built=direct(kind);
            assertThat(SourceToolExecutorOverride.select(Optional.empty(),kind,()->built)).isSameAs(built).isInstanceOf(DirectSourceToolExecutor.class);
        }
    }
    @Test void withTheBeanEachKindUsesItsExecutorAndNeverBuildsTheDirectOne() {
        var built=new AtomicInteger();var replay=new EnumMap<ToolKind,ToolExecutor>(ToolKind.class);
        for(var kind:List.of(ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT))replay.put(kind,fixed(kind));
        SourceToolExecutorOverride override=replay::get;
        for(var kind:List.of(ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT))
            assertThat(SourceToolExecutorOverride.select(Optional.of(override),kind,()->{built.incrementAndGet();return direct(kind);})).isSameAs(replay.get(kind));
        assertThat(built).hasValue(0);
    }
    @Test void anExecutorOfAnotherKindOrNoneIsRejected() {
        assertThatThrownBy(()->SourceToolExecutorOverride.select(Optional.of(kind->fixed(ToolKind.TRACE)),ToolKind.LOG,()->direct(ToolKind.LOG))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->SourceToolExecutorOverride.select(Optional.of(kind->null),ToolKind.GIT,()->direct(ToolKind.GIT))).isInstanceOf(NullPointerException.class);
    }
}
