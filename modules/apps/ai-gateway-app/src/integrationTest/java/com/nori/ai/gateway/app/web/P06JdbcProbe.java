package com.nori.ai.gateway.app.web;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** 실제 SSE JDBC 소비자의 조회 수만 계측하며 반환 값과 제품 판단에는 관여하지 않습니다. */
@TestConfiguration(proxyBeanMethods=false)
public class P06JdbcProbe {
    public static final class Measurements {
        final ConcurrentHashMap<String,AtomicLong> queries=new ConcurrentHashMap<>();
        public volatile boolean failNotifications;
        public final AtomicLong notificationFailures=new AtomicLong();
        public final AtomicBoolean pauseNextSseBorrow=new AtomicBoolean();
        public final CountDownLatch borrowed=new CountDownLatch(1),releaseBorrow=new CountDownLatch(1);
        public Map<String,Long> snapshot(){var values=new TreeMap<String,Long>();queries.forEach((job,count)->values.put(job,count.get()));return values;}
    }
    @Bean Measurements p06Measurements(){return new Measurements();}
    @Bean static org.springframework.beans.factory.config.BeanPostProcessor p06MeasurementsDataSource(org.springframework.beans.factory.ObjectProvider<Measurements> measurements){
        return new org.springframework.beans.factory.config.BeanPostProcessor(){public Object postProcessAfterInitialization(Object bean,String name){
            if(!(bean instanceof com.zaxxer.hikari.HikariDataSource raw))return bean;
            return new Measured(raw,measurements);
        }};
    }
    private static final class Measured extends org.springframework.jdbc.datasource.DelegatingDataSource implements AutoCloseable {
        private final com.zaxxer.hikari.HikariDataSource raw;private final org.springframework.beans.factory.ObjectProvider<Measurements> measurements;
        Measured(com.zaxxer.hikari.HikariDataSource raw,org.springframework.beans.factory.ObjectProvider<Measurements> measurements){super(raw);this.raw=raw;this.measurements=measurements;}
        public Connection getConnection()throws SQLException{
            var connection=super.getConnection();
            if(Thread.currentThread().getName().startsWith("sse-replay-")&&measurements.getObject().pauseNextSseBorrow.compareAndSet(true,false)){
                var values=measurements.getObject();values.borrowed.countDown();boolean interrupted=false;
                // 실제 PG 연결을 빌린 뒤 반환을 보류하여 취소를 무시하는 DB 경계를 재현합니다.
                while(values.releaseBorrow.getCount()>0)try{values.releaseBorrow.await();}catch(InterruptedException closing){interrupted=true;}
                if(interrupted)Thread.currentThread().interrupt();
            }
            return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                Object result=invoke(connection,method,args);
                if(result instanceof PreparedStatement statement&&args[0] instanceof String sql&&(sql.contains("gw.job_event")||sql.contains("pg_notify")))return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),new Class<?>[]{PreparedStatement.class},(p,m,a)->{
                    if(sql.contains("pg_notify")&&m.getName().startsWith("execute")&&measurements.getObject().failNotifications){measurements.getObject().notificationFailures.incrementAndGet();throw new SQLTransientConnectionException("격리 알림 전송 실패");}
                    if(m.getName().startsWith("execute")&&Thread.currentThread().getName().startsWith("sse-replay-"))measurements.getObject().queries.computeIfAbsent(Thread.currentThread().getName().substring(11),ignored->new AtomicLong()).incrementAndGet();
                    return invoke(statement,m,a);
                });
                return result;
            });
        }
        public void close(){raw.close();}
    }
    private static Object invoke(Object target,Method method,Object[] args)throws Throwable{try{return method.invoke(target,args);}catch(InvocationTargetException failure){throw failure.getCause();}}
}
