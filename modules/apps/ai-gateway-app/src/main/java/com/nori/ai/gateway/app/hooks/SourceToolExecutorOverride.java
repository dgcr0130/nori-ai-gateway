package com.nori.ai.gateway.app.hooks;

import com.nori.ai.gateway.core.dispatch.ToolExecutor;
import com.nori.ai.gateway.core.registry.ToolKind;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 시험 전용 연결 지점입니다. 이 Bean이 있으면 설정 revision 조립({@code RuntimeWorkflowFactory})이 로그·트레이스·Git 실행기를 여기서 받고,
 * 없으면 직결 실행기({@code DirectSourceToolExecutor})를 씁니다. 운영·verify 구성은 이 Bean을 등록하지 않습니다.
 */
@FunctionalInterface
public interface SourceToolExecutorOverride {
    ToolExecutor executor(ToolKind kind);

    /** 연결 지점이 없으면 direct가 만든 실행기를, 있으면 그 Bean이 준 같은 종류의 실행기를 돌려줍니다. */
    static ToolExecutor select(Optional<SourceToolExecutorOverride> override,ToolKind kind,Supplier<? extends ToolExecutor> direct) {
        if(override.isEmpty())return direct.get();
        var executor=Objects.requireNonNull(override.get().executor(kind),"시험 Source 실행기가 없습니다: "+kind);
        if(executor.toolKind()!=kind)throw new IllegalStateException("시험 Source 실행기 종류가 다릅니다: "+kind+" != "+executor.toolKind());
        return executor;
    }
}
