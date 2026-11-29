package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.persistence.repository.JobEventRepository;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Servlet 준비 이후에만 씁니다. 초기 emitter 버퍼와 blocking network write를 사용하지 않습니다. */
public final class GuardedSseWriter implements WriteListener,AutoCloseable {
    private static final Set<String> FIELDS=Set.of("type","jobId","seq","queuePosition","toolId","status","jobStatus","errorCode");
    private static final Set<String> TERMINAL=Set.of("job.completed","job.partial","job.failed","job.cancelled");
    private record Frame(byte[] bytes,boolean terminal) {}
    private final ServletOutputStream output;
    private final int maximumBytes;
    private final Runnable guard,ready,completed;
    private final JsonMapper json=JsonMapper.builder().build();
    private final ArrayDeque<Frame> queue=new ArrayDeque<>();
    private int queuedBytes;
    private Frame inFlight;
    private boolean initialized,closed;
    public GuardedSseWriter(ServletOutputStream output,int maximumBytes,Runnable guard,Runnable ready,Runnable completed){
        if(maximumBytes<1)throw new IllegalArgumentException("SSE 버퍼 예산이 잘못되었습니다");
        this.output=output;this.maximumBytes=maximumBytes;this.guard=guard;this.ready=ready;this.completed=completed;
    }
    public boolean send(String job,JobEventRepository.Event event){
        if(event.externalSuppressed())return !closed();
        var payload=json.createObjectNode();
        if(event.payload()==null){close();return false;}
        var saved=json.readTree(event.payload());
        if(saved.isObject())for(var field:saved.properties())if(FIELDS.contains(field.getKey())&&(field.getValue().isString()||field.getValue().isNumber()||field.getValue().isNull()))payload.set(field.getKey(),field.getValue());
        payload.put("type",event.type());payload.put("jobId",job);
        if(!event.type().matches("[a-z][a-z.]*"))throw new IllegalArgumentException("SSE 이벤트 종류가 잘못되었습니다");
        return offer(("id:"+event.id()+"\nevent:"+event.type()+"\ndata:"+json.writeValueAsString(payload)+"\n\n").getBytes(StandardCharsets.UTF_8),TERMINAL.contains(event.type()));
    }
    public boolean heartbeat(){return offer(":heartbeat\n\n".getBytes(StandardCharsets.UTF_8),false);}
    public boolean connected(){return offer(":connected\n\n".getBytes(StandardCharsets.UTF_8),false);}
    private synchronized boolean offer(byte[] bytes,boolean terminal){
        if(closed)return false;
        if(bytes.length>maximumBytes-queuedBytes){close();return false;}
        queue.addLast(new Frame(bytes,terminal));queuedBytes+=bytes.length;
        drain();return !closed||terminal;
    }
    @Override public synchronized void onWritePossible(){
        if(closed)return;
        initialized=true;ready.run();
    }
    public synchronized void flushReady(){drain();}
    private void drain(){
        if(!initialized||closed)return;
        try{
            while((inFlight!=null||!queue.isEmpty())&&output.isReady()){
                // 큐에 들어간 뒤 만료/삭제된 연결도 실제 인계 직전에 차단합니다.
                guard.run();
                if(inFlight==null){inFlight=queue.removeFirst();output.write(inFlight.bytes());continue;}
                // write 뒤 준비 상태가 바뀔 수 있습니다. flush도 별도 isReady 확인 뒤에만 수행합니다.
                output.flush();var frame=inFlight;inFlight=null;queuedBytes-=frame.bytes().length;
                if(frame.terminal()){close();return;}
            }
        }catch(UniformNotFound denied){close();}
        catch(IOException|RuntimeException failure){
            SseFailureLog.record(System.getLogger(getClass().getName()),"GUARDED_SSE_WRITER_FAILED",failure);close();
        }
    }
    @Override public void onError(Throwable failure){SseFailureLog.record(System.getLogger(getClass().getName()),"SSE_CONNECTION_DISCONNECTED",failure);close();}
    public synchronized boolean closed(){return closed;}
    public synchronized int bufferedBytes(){return queuedBytes;}
    @Override public synchronized void close(){if(!closed){closed=true;queue.clear();inFlight=null;queuedBytes=0;completed.run();}}
}
