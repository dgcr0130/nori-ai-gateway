package com.nori.ai.gateway.app.job;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** afterCommit listener가 두 번째 연결을 기다리지 않는 최소 실제 pool 경계입니다. */
class SmallPoolDispatchIT extends P09QueueSupport {
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 20;}
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,P02JdbcProbe.class};}
    @Override protected Map<String,Object> extraApplicationProperties(){var properties=new HashMap<String,Object>(super.extraApplicationProperties());properties.put("spring.datasource.hikari.maximum-pool-size",1);properties.put("spring.datasource.hikari.minimum-idle",1);return properties;}
    @Test void concurrentAfterCommitHintsReturnTheirOriginalConnectionBeforeTheSchedulerBorrows()throws Exception{
        assertThat(context.getBean(javax.sql.DataSource.class).unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isOne();
        var barrier=new CyclicBarrier(5);var accepted=new ArrayList<JobAdmissionService.Accepted>();
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()){
            var futures=new ArrayList<Future<JobAdmissionService.Accepted>>();for(int i=0;i<5;i++){int actor=i;futures.add(workers.submit(()->{barrier.await();return admit("pool-"+actor,"key",Set.of());}));}
            for(var future:futures)accepted.add(future.get(10,TimeUnit.SECONDS));
        }
        await(()->accepted.stream().allMatch(job->state(job.jobId()).equals("SUCCEEDED")));await(()->context.getBean(SlotLedger.class).activeCount()==0);
        assertThat(context.getBean(JobDispatcher.class).failure()).isEmpty();assertThat(jdbc().sql("SELECT sum(held) FROM gw.capacity_pool WHERE pool_key IN ('ADMISSION','JOB')").query(Long.class).single()).isZero();
    }
}
