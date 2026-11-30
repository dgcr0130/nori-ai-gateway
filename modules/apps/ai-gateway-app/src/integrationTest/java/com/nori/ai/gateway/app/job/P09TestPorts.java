package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.core.job.*;

import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.seam.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

@TestConfiguration(proxyBeanMethods=false)
public class P09TestPorts {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    @ConditionalOnProperty(name="aigw.test.register-wm-system",havingValue="true") public static class RegisteredSystems {
        @org.springframework.context.annotation.Bean static org.springframework.beans.factory.config.BeanPostProcessor idempotentSystemRegistration(org.springframework.core.env.Environment environment){return new org.springframework.beans.factory.config.BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                if(!name.equals("fixtureSystems")||!(bean instanceof com.nori.ai.gateway.app.config.GatewaySystemsProperties systems))return bean;
                // 시스템 간 멱등성은 실제로 둘 다 등록된 입력에서 검사합니다. WM 업무 도구·자료 권한은 만들지 않습니다.
                var tc=systems.systems().get("TC");var registered=new HashMap<>(systems.systems());var tokenFile=java.nio.file.Path.of(tc.serviceTokenSha256File()).resolveSibling("wm-service-token.sha256");
                try{java.nio.file.Files.writeString(tokenFile,com.nori.ai.gateway.core.result.AnswerSnapshot.sha(environment.getProperty("aigw.test.wm-service-token",UUID.randomUUID().toString()))+"\n");}catch(java.io.IOException failure){throw new IllegalStateException("추가 시험 시스템 자격 준비 실패",failure);}
                registered.put("WM",new com.nori.ai.gateway.app.config.GatewaySystemsProperties.SystemConfig("wm-ui-backend",tokenFile.toString(),tc.actorJwksFile(),null,null,List.of(),List.of(),List.of(),List.of(),List.of(),"AI_REVIEW",Map.of(),List.of()));return new com.nori.ai.gateway.app.config.GatewaySystemsProperties(registered);
            }
        };}
    }
    public static final String PDG="a".repeat(64);
    public static final class Observations {
        public final List<JobContext> workflows=new CopyOnWriteArrayList<>();
        public final AtomicInteger published=new AtomicInteger();
    }
    @Bean com.nori.ai.gateway.integration.fixtures.StandardSystemStub standardBackend(java.time.Clock clock)throws java.io.IOException{return new com.nori.ai.gateway.integration.fixtures.StandardSystemStub(clock);}
    @Bean com.nori.ai.gateway.integration.fixtures.GatewayTokenFixture backendTokenFixture(org.springframework.core.env.Environment environment,com.nori.ai.gateway.integration.fixtures.StandardSystemStub backend)throws java.io.IOException {
        String ingress=environment.getProperty("ai.gateway.systems[TC].service-token-sha256-file");
        return new com.nori.ai.gateway.integration.fixtures.GatewayTokenFixture(ingress==null?null:java.nio.file.Path.of(ingress).getParent(),backend.token);
    }
    @Bean @Primary com.nori.ai.gateway.app.config.GatewaySystemsProperties fixtureSystems(org.springframework.core.env.Environment environment,com.nori.ai.gateway.integration.fixtures.StandardSystemStub backend,com.nori.ai.gateway.integration.fixtures.GatewayTokenFixture token)throws java.io.IOException {
        if(token.file()==null)return new com.nori.ai.gateway.app.config.GatewaySystemsProperties(java.util.Map.of());
        return StandardSystemConfiguration.systems(environment,backend.base().toString(),token.file().toString());
    }
    @Bean Observations p09Observations(){return new Observations();}
    public interface WorkflowObserver {void before(JobContext job)throws InterruptedException;}
    @Bean static org.springframework.beans.factory.config.BeanPostProcessor p13WorkflowObservation(org.springframework.beans.factory.ObjectProvider<Observations> observations,org.springframework.beans.factory.ObjectProvider<P02JdbcProbe.Measurements> measurements,org.springframework.beans.factory.ObjectProvider<WorkflowObserver> observers) {
        return new org.springframework.beans.factory.config.BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if(!(bean instanceof WorkflowExecutionAdapter adapter))return bean;
                var actual=org.mockito.Mockito.spy(adapter);
                // 실제 실행은 BEFORE_COMPOSER 정지점의 InterruptedException 을 선언하지만 stub 등록은 호출하지 않는다.
                try{org.mockito.Mockito.doAnswer(invocation->{var job=invocation.getArgument(0,JobContext.class);observations.getObject().workflows.add(job);measurements.ifAvailable(P02JdbcProbe.Measurements::workflow);for(var observer:observers.orderedStream().toList())observer.before(job);return invocation.callRealMethod();})
                    .when(actual).execute(org.mockito.ArgumentMatchers.any(JobContext.class));}catch(InterruptedException impossible){throw new IllegalStateException("관찰 stub 등록이 중단되었습니다",impossible);}
                return actual;
            }
        };
    }
}
