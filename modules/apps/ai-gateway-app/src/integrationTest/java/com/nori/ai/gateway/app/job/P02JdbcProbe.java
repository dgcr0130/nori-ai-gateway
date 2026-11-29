package com.nori.ai.gateway.app.job;

import java.lang.reflect.*;
import java.sql.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** 격리 회귀의 실제 JDBC 경계를 계측하며 제품의 정원/시간 정책에는 관여하지 않습니다. */
@TestConfiguration(proxyBeanMethods=false)
public class P02JdbcProbe {
    public static final class Measurements {
        final AtomicLong borrowNanos=new AtomicLong(),holdNanos=new AtomicLong(),txNanos=new AtomicLong(),lockSqlNanos=new AtomicLong();
        final AtomicInteger inUse=new AtomicInteger(),workflows=new AtomicInteger(),workflowsInTx=new AtomicInteger();
        final AtomicLong sqlExecutions=new AtomicLong(),leaseQueries=new AtomicLong(),dispatchQueries=new AtomicLong();
        final AtomicReference<String> dispatchSql=new AtomicReference<>();volatile boolean failNotifications;
        final java.util.concurrent.ConcurrentMap<Long,AtomicLong> threadExecutions=new java.util.concurrent.ConcurrentHashMap<>();
        long currentThreadQueries(){var count=threadExecutions.get(Thread.currentThread().threadId());return count==null?0:count.get();}
        public void workflow(){workflows.incrementAndGet();if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())workflowsInTx.incrementAndGet();}
        private void max(AtomicLong metric,long start){metric.accumulateAndGet(System.nanoTime()-start,Math::max);}
        public String report(){return "borrowMaxUs="+borrowNanos.get()/1000+" connectionHoldMaxUs="+holdNanos.get()/1000+" txMaxUs="+txNanos.get()/1000+" lockSqlMaxUs="+lockSqlNanos.get()/1000+" inUse="+inUse.get()+" workflowInTx="+workflowsInTx.get();}
    }
    @Bean Measurements p02Measurements(){return new Measurements();}
    @Bean static org.springframework.beans.factory.config.BeanPostProcessor p02JdbcMeasurements(org.springframework.beans.factory.ObjectProvider<Measurements> provider){
        return new org.springframework.beans.factory.config.BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                if(!(bean instanceof com.zaxxer.hikari.HikariDataSource source))return bean;
                return new MeasuredDataSource(source,provider);
            }
        };
    }
    private static final class MeasuredDataSource extends org.springframework.jdbc.datasource.DelegatingDataSource implements AutoCloseable {
        private final com.zaxxer.hikari.HikariDataSource source;
        private final org.springframework.beans.factory.ObjectProvider<Measurements> provider;
        MeasuredDataSource(com.zaxxer.hikari.HikariDataSource source,org.springframework.beans.factory.ObjectProvider<Measurements> provider){super(source);this.source=source;this.provider=provider;}
        @Override public Connection getConnection()throws SQLException{long start=System.nanoTime();var raw=super.getConnection();var m=provider.getObject();m.max(m.borrowNanos,start);return connection(raw,m);}
        @Override public void close(){source.close();}
    }
    private static Connection connection(Connection raw,Measurements m){
        long acquired=System.nanoTime();long[] begun={0};var closed=new AtomicBoolean();m.inUse.incrementAndGet();
        return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
            if(method.getName().equals("close")){
                try{return invoke(raw,method,args);}finally{if(closed.compareAndSet(false,true)){m.max(m.holdNanos,acquired);m.inUse.decrementAndGet();}}
            }
            if(method.getName().equals("setAutoCommit")&&Boolean.FALSE.equals(args[0]))begun[0]=System.nanoTime();
            Object result=invoke(raw,method,args);
            if((method.getName().equals("commit")||method.getName().equals("rollback"))&&begun[0]!=0){m.max(m.txNanos,begun[0]);begun[0]=0;}
            if(result instanceof PreparedStatement statement){String sql=(String)args[0];return statement(statement,sql,m);}
            return result;
        });
    }
    private static PreparedStatement statement(PreparedStatement raw,String sql,Measurements m){
        if(sql.contains("WITH executable AS"))m.dispatchSql.set(sql);
        return (PreparedStatement)Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),new Class<?>[]{PreparedStatement.class},(proxy,method,args)->{
            long started=System.nanoTime();try{if(m.failNotifications&&sql.contains("pg_notify")&&method.getName().startsWith("execute"))throw new SQLTransientConnectionException("격리 알림 전송 실패");return invoke(raw,method,args);}finally{if(method.getName().startsWith("execute")){m.sqlExecutions.incrementAndGet();m.threadExecutions.computeIfAbsent(Thread.currentThread().threadId(),id->new AtomicLong()).incrementAndGet();if(sql.contains("lease_until"))m.leaseQueries.incrementAndGet();if(sql.contains("WITH executable AS"))m.dispatchQueries.incrementAndGet();if(sql.contains("FOR UPDATE"))m.max(m.lockSqlNanos,started);}}
        });
    }
    private static Object invoke(Object target,Method method,Object[] args)throws Throwable{
        try{return method.invoke(target,args);}catch(InvocationTargetException failure){throw failure.getCause();}
    }
}
