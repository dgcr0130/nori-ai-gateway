package com.nori.ai.gateway.app.config;

import jakarta.validation.constraints.*;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("ai.gateway.capacity")
public record CapacityProfile(@NotNull @Positive Integer maxRunningJobs, @Positive Integer generationConcurrency,
        @NotNull @PositiveOrZero Integer queuedDepth, @NotNull Duration queueWaitLimit, @NotNull Duration jobLifetimeLimit,
        @PositiveOrZero Integer maxQueuedJobs) {
    public CapacityProfile(Integer running,Integer generation,Integer queued,Duration wait,Duration lifetime) { this(running,generation,queued,wait,lifetime,null); }
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public CapacityProfile {
        if(queuedDepth!=null && maxQueuedJobs!=null && !queuedDepth.equals(maxQueuedJobs)) throw new IllegalArgumentException("대기 정원 구·신 키가 충돌합니다");
        if(maxQueuedJobs!=null) queuedDepth=maxQueuedJobs;
        if(maxRunningJobs!=null&&queuedDepth!=null)Math.addExact(maxRunningJobs,queuedDepth);
    }
    @AssertTrue(message="시간 한도는 양의 정수 초여야 합니다")
    public boolean isWholePositiveSeconds() {
        return valid(queueWaitLimit) && valid(jobLifetimeLimit);
    }
    private boolean valid(Duration value) { if(value==null||value.getSeconds()<=0||value.getNano()!=0)return false;try{value.toNanos();return true;}catch(ArithmeticException overflow){return false;} }
}
