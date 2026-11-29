package com.nori.ai.gateway.persistence.queue;

import javax.sql.DataSource;
import java.sql.Connection;

/** 인스턴스당 하나의 LISTEN 연결은 DB 예산에 포함하며 알림 유실은 dispatcher 보완 조회가 복구합니다. */
public final class JobQueueNotifications implements AutoCloseable {
    private final DataSource source;private volatile boolean running;private volatile Connection connection;private Thread listener;
    public JobQueueNotifications(DataSource source){this.source=source;}
    public synchronized void start(Runnable wake){if(running)return;running=true;listener=Thread.ofVirtual().name("job-queue-listen").start(()->listen(wake));}
    private void listen(Runnable wake){while(running){
        try(var current=source.getConnection()){
            connection=current;current.setAutoCommit(true);
            try(var statement=current.createStatement()){statement.execute("LISTEN aigw_jobs");}
            var postgres=current.unwrap(org.postgresql.PGConnection.class);
            while(running){var notifications=postgres.getNotifications(1000);if(notifications!=null&&notifications.length>0)wake.run();}
        }catch(java.sql.SQLException failure){if(running)com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"JOB_QUEUE_LISTENER_DISCONNECTED",failure);}
        finally{connection=null;}
        if(running)try{Thread.sleep(1000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
    }}
    @Override public synchronized void close(){running=false;if(listener!=null){listener.interrupt();if(Thread.currentThread()!=listener)try{listener.join(2000);if(listener.isAlive())throw new IllegalStateException("DB 알림 연결의 종료를 확인할 수 없습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("DB 알림 종료 대기가 중단되었습니다",interrupted);}}}
}
