package com.nori.ai.gateway.persistence.queue;

import java.sql.Connection;
import javax.sql.DataSource;
import org.springframework.context.ApplicationEventPublisher;

/** 모든 소비자가 한 LISTEN 연결을 공유합니다. callback은 유실 가능한 깨우기 신호만 전달합니다. */
public final class RuntimeNotificationListener implements AutoCloseable {
    public record Hint(String channel,String key) {}
    public record Committed(String channel,String key) {}
    private final DataSource source;
    private final ApplicationEventPublisher publisher;
    private volatile boolean running;
    private volatile Connection connection;
    private volatile boolean connected;
    private int hintCapacity=1;
    private final java.util.Set<Hint> pending=new java.util.LinkedHashSet<>();
    private final java.util.Set<String> overflow=new java.util.HashSet<>();
    private java.util.concurrent.ScheduledExecutorService sender;
    private Thread listener;
    public RuntimeNotificationListener(DataSource source,ApplicationEventPublisher publisher){this.source=source;this.publisher=publisher;}
    public synchronized void start(int poolSize){
        hintCapacity=Math.multiplyExact(poolSize,16);
        if(sender==null){sender=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("runtime-hint-sender").factory());sender.scheduleWithFixedDelay(this::sendPending,100,100,java.util.concurrent.TimeUnit.MILLISECONDS);}
        if(running||poolSize<=1)return;
        running=true;listener=Thread.ofVirtual().name("runtime-listen").start(this::listen);
    }
    @org.springframework.context.event.EventListener public synchronized void committed(Committed event){
        var hint=new Hint(event.channel(),event.key());if(pending.contains(hint))return;
        if(pending.size()>=hintCapacity||hint.key().length()>128)overflow.add(hint.channel());else pending.add(hint);
    }
    private void sendPending(){
        java.util.List<Hint> hints;
        synchronized(this){if(pending.isEmpty()&&overflow.isEmpty())return;hints=new java.util.ArrayList<>();for(var hint:pending)if(!overflow.contains(hint.channel()))hints.add(hint);for(String channel:overflow)hints.add(new Hint(channel,""));pending.clear();overflow.clear();}
        // 원래 저장 TX의 연결 정리가 끝난 별도 thread에서만 전송합니다. 실패는 DB 정본을 되돌리지 않습니다.
        try(var current=source.getConnection();var statement=current.prepareStatement("SELECT pg_notify(item.channel,item.key) FROM jsonb_to_recordset(CAST(? AS jsonb)) AS item(channel text,key text)")){
            statement.setString(1,com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(hints));statement.execute();
        }catch(java.sql.SQLException|RuntimeException failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"RUNTIME_HINT_SEND_FAILED",failure);}
    }
    private void listen(){
        while(running){
            try(var current=source.getConnection()){
                connection=current;boolean autoCommit=current.getAutoCommit();String application=current.getClientInfo("ApplicationName");
                try{current.setAutoCommit(true);current.setClientInfo("ApplicationName","aigw-runtime-listener");
                try(var statement=current.createStatement()){
                    statement.execute("LISTEN aigw_jobs; LISTEN aigw_events; LISTEN aigw_cancel; LISTEN aigw_projection; LISTEN aigw_runtime");
                }
                connected=true;
                // 재접속 전 유실 구간도 각 소비자가 자신의 DB 정본에서 보완합니다.
                publisher.publishEvent(new Hint("*",""));
                var postgres=current.unwrap(org.postgresql.PGConnection.class);
                while(running){
                    var notifications=postgres.getNotifications(1000);
                    if(notifications==null)continue;
                    // key를 보존하여 다른 Job/시스템에 조회 herd를 만들지 않습니다. 넘친 채널만 보완합니다.
                    var hints=new java.util.LinkedHashSet<Hint>();var overflow=new java.util.HashSet<String>();
                    for(var notification:notifications){String channel=notification.getName(),key=notification.getParameter();var hint=new Hint(channel,key);if(hints.contains(hint))continue;
                        if(key.length()>128||hints.size()>=hintCapacity)overflow.add(channel);else hints.add(hint);}
                    for(var hint:hints)if(!overflow.contains(hint.channel()))publisher.publishEvent(hint);
                    for(String channel:overflow)publisher.publishEvent(new Hint(channel,""));
                }
                }finally{
                    connected=false;
                    try{try(var statement=current.createStatement()){statement.execute("UNLISTEN *");}current.setClientInfo("ApplicationName",application==null?"":application);current.setAutoCommit(autoCommit);}
                    catch(java.sql.SQLException cleanup){try{current.abort(Runnable::run);}catch(java.sql.SQLException abort){cleanup.addSuppressed(abort);}throw cleanup;}
                }
            }catch(java.sql.SQLException|RuntimeException failure){
                if(running)com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"RUNTIME_LISTENER_DISCONNECTED",failure);
            }finally{connected=false;connection=null;}
            if(running)try{Thread.sleep(1000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
        }
    }
    public boolean connected(){return connected;}
    @Override public void close(){
        final java.util.concurrent.ScheduledExecutorService previous;final Thread current;
        synchronized(this){running=false;previous=sender;sender=null;pending.clear();overflow.clear();current=listener;}
        if(previous!=null){previous.shutdownNow();try{if(!previous.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS))throw new IllegalStateException("DB 알림 송신의 종료를 확인할 수 없습니다");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("DB 알림 송신 종료가 중단되었습니다",interrupted);}}
        if(current==null)return;
        // 정상 연결은 유계 수신 timeout 뒤 UNLISTEN하여 풀에 돌려줍니다. borrow/재접속 대기만 깨웁니다.
        if(connection==null)current.interrupt();
        if(Thread.currentThread()!=current)try{
            current.join(3000);
            if(current.isAlive())throw new IllegalStateException("DB 알림 연결의 종료를 확인할 수 없습니다");
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("DB 알림 종료 대기가 중단되었습니다",interrupted);}
    }
}
