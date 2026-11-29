package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.app.AiGatewayApplication;
import com.nori.ai.gateway.app.StackContextSupport;
import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.job.*;
import com.nori.ai.gateway.persistence.queue.*;
import com.nori.ai.gateway.persistence.repository.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class DistributedSseIT extends ApiWebSupport {
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final List<InputStream> bodies=new ArrayList<>();
    private ConfigurableApplicationContext replica;
    @Override protected long runtimeJobs(){return 5;}
    @Override protected long runtimeQueued(){return 0;}
    @Override protected Class<?>[] extraSources(){return new Class<?>[]{HarnessObservationsEndpoint.class,P06JdbcProbe.class};}
    @Override protected Map<String,Object> extraApplicationProperties(){var values=new HashMap<String,Object>(super.extraApplicationProperties());values.put("ai.gateway.sse.heartbeat","400ms");values.put("logging.level.org.springframework.jdbc","WARN");return values;}
    @Override @AfterEach protected void close(){
        try{for(var body:bodies)try{body.close();}catch(IOException failure){throw new UncheckedIOException(failure);}bodies.clear();if(replica!=null)replica.close();client.close();}
        finally{super.close();}
    }
    private HttpResponse<InputStream> stream(URI origin,String job,String actor,String cursor)throws Exception{
        var request=HttpRequest.newBuilder(origin.resolve(origin.getPath()+"/v1/analyses/"+job+"/events")).timeout(Duration.ofSeconds(15))
            .header("Authorization","Bearer "+serviceToken).header("X-Actor-Assertion",signer.sign(claims(actor,null),clock().instant()));
        if(cursor!=null)request.header("Last-Event-ID",cursor);
        var response=client.send(request.GET().build(),HttpResponse.BodyHandlers.ofInputStream());bodies.add(response.body());return response;
    }
    private HttpResponse<InputStream> stream(String job,String actor,String cursor)throws Exception{return stream(uri(""),job,actor,cursor);}
    private List<String> until(InputStream body,String marker)throws Exception{
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var future=executor.submit(()->{var lines=new ArrayList<String>();var reader=new BufferedReader(new InputStreamReader(body,StandardCharsets.UTF_8));for(String line;(line=reader.readLine())!=null;){lines.add(line);if(line.isEmpty()&&String.join("\n",lines).contains(marker))return lines;}return lines;});
            try{return future.get(15,TimeUnit.SECONDS);}finally{body.close();future.cancel(true);}
        }
    }
    private void startReplica(){
        var values=new HashMap<String,Object>(((MapPropertySource)context.getEnvironment().getPropertySources().get("defaultProperties")).getSource());
        values.put("server.port",0);values.put("ai.gateway.otlp.metrics.enabled",false);values.put("ai.gateway.otlp.traces.enabled",false);values.put("ai.gateway.otlp.logs.enabled",false);
        replica=new SpringApplicationBuilder(AiGatewayApplication.class).sources(P09TestPorts.class,StackContextSupport.LocalSourceIsolation.class,HarnessObservationsEndpoint.class)
            .properties(values).profiles("verify").web(WebApplicationType.SERVLET).run("--spring.config.import=optional:file:config/ai-gateway-db.properties","--spring.flyway.enabled=false","--nori.storage.s3.enabled=true","--nori.storage.s3.endpoint=http://127.0.0.1:1","--nori.storage.s3.bucket=p06-fixture","--nori.storage.s3.access-key=p06-dummy","--nori.storage.s3.secret-key=p06-dummy","--nori.storage.s3.region=us-east-1","--ai.gateway.otlp.metrics.enabled=false","--ai.gateway.otlp.traces.enabled=false","--ai.gateway.otlp.logs.enabled=false");
    }
    @Test void workerAAndActualHttpSubscriberBReceiveEveryEventAndTerminalOnce()throws Exception{
        var accepted=admit("actor","replica",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,accepted.jobId())==1);startReplica();
        int port=((WebServerApplicationContext)replica).getWebServer().getPort();
        var response=stream(URI.create("http://127.0.0.1:"+port+"/api-test"),accepted.jobId(),"actor",null);assertThat(response.statusCode()).isEqualTo(200);
        for(int i=0;i<10;i++)replica.getBean(SseHub.class).notified(new RuntimeNotificationListener.Hint("aigw_events",""));
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,accepted.jobId());
        var lines=until(response.body(),"event:job.completed");assertThat(lines.stream().filter(line->line.startsWith("event:"))).containsExactly("event:job.queued","event:job.started","event:job.completed");
        assertThat(lines.stream().filter(line->line.startsWith("id:")).distinct().count()).isEqualTo(3);
        await(()->replica.getBean(SseHub.class).activeConnections()==0);
        replica.getBean(PausePointRegistry.class).hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");
        var cancelled=admit("actor","replica-cancel",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,cancelled.jobId())==1);
        var cancellationStream=stream(URI.create("http://127.0.0.1:"+port+"/api-test"),cancelled.jobId(),"actor",null);
        assertThat(replica.getBean(JobCancellationService.class).cancel(scope("actor"),cancelled.jobId())).isTrue();
        assertThat(String.join("\n",until(cancellationStream.body(),"event:job.cancelled"))).contains("job.cancelled");await(()->context.getBean(SlotLedger.class).activeCount()==0);assertThat(state(cancelled.jobId())).isEqualTo("CANCELLED");
        assertThat(jdbc().sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='aigw-runtime-listener' AND datname=current_database()").query(Integer.class).single()).isEqualTo(2);
    }
    @Test void lostNotificationsAndListenerReconnectCatchUpFromEachJobCursor()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var job=admit("actor","missing",Set.of());var listener=context.getBean(RuntimeNotificationListener.class);await(listener::connected);
        var old=jdbc().sql("SELECT pid FROM pg_stat_activity WHERE application_name='aigw-runtime-listener' AND datname=current_database()").query(Integer.class).list();assertThat(old).hasSize(1);
        jdbc().sql("SELECT pg_terminate_backend(:pid)").param("pid",old.getFirst()).query(Boolean.class).single();
        await(()->jdbc().sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='aigw-runtime-listener' AND datname=current_database() AND pid<>:pid").param("pid",old.getFirst()).query(Integer.class).single()==1);
        listener.close();var response=stream(job.jobId(),"actor",null);assertThat(response.statusCode()).isEqualTo(200);
        context.getBean(JobEventRepository.class).insert(scope("actor"),job.jobId(),"job.progress","{\"status\":\"CATCHUP\"}",false);
        assertThat(String.join("\n",until(response.body(),"CATCHUP"))).contains("CATCHUP");
        listener.start(1);assertThat(listener.connected()).isFalse();listener.start(context.getBean(javax.sql.DataSource.class).unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize());await(listener::connected);
    }
    @Test void delayedLowerPublicIdCommitsAfterHigherIdWithoutBeingSkipped()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var job=admit("actor","late",Set.of());
        long low=jdbc().sql("SELECT nextval(pg_get_serial_sequence('gw.job_event','id'))").query(Long.class).single();
        var events=context.getBean(JobEventRepository.class);events.insert(scope("actor"),job.jobId(),"job.progress","{\"status\":\"FIRST\"}",false);
        long high=events.findAfter(scope("actor"),job.jobId(),0).getLast().id();assertThat(high).isGreaterThan(low);
        var response=stream(job.jobId(),"actor",Long.toString(high));assertThat(response.statusCode()).isEqualTo(200);
        jdbc().sql("INSERT INTO gw.job_event(id,job_id,owner_system,type,payload,created_at) VALUES(:event,:job,'TC','job.progress','{\"status\":\"LATE\"}',clock_timestamp())").param("event",low).param("job",job.jobId()).update();
        var lines=until(response.body(),"LATE");assertThat(lines).contains("id:"+low);assertThat(events.findAfter(scope("actor"),job.jobId(),high)).extracting(JobEventRepository.Event::id).containsExactly(low);
        assertThat(context.getBean(EventReplayService.class).cursor(scope("actor"),job.jobId(),Long.toString(low))).isEqualTo(low);
    }
    @Test void hiddenMalformedForeignAndMissingCursorsReturnEmpty404BeforeOutputCommit()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var one=admit("actor","cursor",Set.of());var two=admit("other","cursor",Set.of());var events=context.getBean(JobEventRepository.class);
        events.insert(scope("actor"),one.jobId(),"job.progress","{}",true);
        long hidden=jdbc().sql("SELECT id FROM gw.job_event WHERE job_id=:job AND external_suppressed").param("job",one.jobId()).query(Long.class).single();long foreign=events.findAfter(scope("other"),two.jobId(),0).getFirst().id();
        for(String cursor:List.of("", "x","0","-1","9223372036854775808",Long.toString(hidden),Long.toString(foreign),"9223372036854775807")){
            var response=stream(one.jobId(),"actor",cursor);assertThat(response.statusCode()).as(cursor).isEqualTo(404);assertThat(response.body().readAllBytes()).isEmpty();
        }
        var other=stream(one.jobId(),"other",null);assertThat(other.statusCode()).isEqualTo(404);assertThat(other.body().readAllBytes()).isEmpty();assertThat(context.getBean(SseHub.class).activeConnections()).isZero();
    }
    @Test void assertionExpiryClosesOnlyTheStreamAndSixHundredSecondJobStillCompletes()throws Exception{
        var runtime=context.getBean(RuntimeConfigRepository.class);String revision=RuntimeTestSnapshots.prepare(context,"six-hundred",5,0,60,600);assertThat(runtime.begin(revision,revision,runtime.snapshot().version(),revision,null)).isTrue();assertThat(runtime.activateTarget(revision,0,new RuntimeConfigRepository.Ack(revision,0,revision,"c".repeat(64),"a".repeat(64)))).isTrue();
        var job=admit("actor","expiry",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId())==1);
        var response=stream(job.jobId(),"actor",null);assertThat(response.statusCode()).isEqualTo(200);clock().advance(60);
        await(()->context.getBean(SseHub.class).activeConnections()==0);assertThat(state(job.jobId())).isEqualTo("RUNNING");
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId());await(()->state(job.jobId()).equals("SUCCEEDED"));assertThat(context.getBean(JobRepository.class).find(scope("actor"),job.jobId()).orElseThrow().cancelRequestedAt()).isNull();
        var fresh=stream(job.jobId(),"actor",null);assertThat(String.join("\n",until(fresh.body(),"event:job.completed"))).contains("job.completed");
    }
    @Test void sameHubScalesFiveToHundredAndShrinksWithoutDroppingExistingConnectionsOrHoldingDbPerStream()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var job=admit("actor","scale",Set.of());var hub=context.getBean(SseHub.class);
        for(int i=0;i<5;i++)assertThat(stream(job.jobId(),"actor",null).statusCode()).isEqualTo(200);assertThat(hub.activeConnections()).isEqualTo(5);
        var rejected=stream(job.jobId(),"actor",null);assertThat(rejected.statusCode()).isEqualTo(503);assertThat(rejected.headers().firstValue("Retry-After")).contains("1");
        RuntimeTestSnapshots.activate(context,100,0);for(int i=5;i<100;i++)assertThat(stream(job.jobId(),"actor",null).statusCode()).isEqualTo(200);assertThat(context.getBean(SseHub.class)).isSameAs(hub);assertThat(hub.activeConnections()).isEqualTo(100);
        var pool=context.getBean(javax.sql.DataSource.class).unwrap(com.zaxxer.hikari.HikariDataSource.class);assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isLessThan(100);
        var runtime=context.getBean(RuntimeConfigRepository.class);String base=runtime.snapshot().revision();String target=RuntimeTestSnapshots.prepare(context,"shrink-target",5,0,60,180);String limit=RuntimeTestSnapshots.prepare(context,"shrink-limit",5,0,60,180);
        assertThat(runtime.begin("shrink","shrink-request",runtime.snapshot().version(),target,limit)).isTrue();assertThat(runtime.activateLimit("shrink",0,new RuntimeConfigRepository.Ack("shrink-request",0,base,"c".repeat(64),"a".repeat(64)))).isTrue();
        assertThat(hub.activeConnections()).isEqualTo(100);assertThat(stream(job.jobId(),"actor",null).statusCode()).isEqualTo(503);
        assertThat(request("GET","/v1/analyses/"+job.jobId(),"actor",null,null,false).statusCode()).isEqualTo(200);
        for(var body:bodies)body.close();await(()->hub.activeConnections()==0);await(()->pool.getHikariPoolMXBean().getActiveConnections()==1);assertThat(hub.bufferedBytes()).isZero();
    }
    @Test void terminalCommittedImmediatelyAfterDisconnectIsReplayedByAnotherSubscriber()throws Exception{
        var job=admit("actor","disconnect",Set.of(PausePointRegistry.Point.BEFORE_CLASSIFICATION));await(()->pauses().reachedCount(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId())==1);
        var events=context.getBean(JobEventRepository.class);long cursor=events.findAfter(scope("actor"),job.jobId(),0).getLast().id();var first=stream(job.jobId(),"actor",Long.toString(cursor));assertThat(first.statusCode()).isEqualTo(200);first.body().close();
        pauses().release(PausePointRegistry.Point.BEFORE_CLASSIFICATION,job.jobId());await(()->state(job.jobId()).equals("SUCCEEDED"));var next=stream(job.jobId(),"actor",Long.toString(cursor));assertThat(String.join("\n",until(next.body(),"event:job.completed"))).contains("job.completed");
        assertThat(request("GET","/v1/analyses/"+job.jobId(),"actor",null,null,false).body()).contains("SUCCEEDED","SUCCESS");
    }
    @Test void actualUnreadSocketCannotBlockAnotherSubscriberRpcOrTerminalCommit()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var slow=admit("slow","slow",Set.of());var fast=admit("actor","fast",Set.of());var hub=context.getBean(SseHub.class);
        try(var socket=new Socket()){
            socket.setReceiveBufferSize(1024);socket.connect(new InetSocketAddress("127.0.0.1",uri("").getPort()));
            String target=uri("/v1/analyses/"+slow.jobId()+"/events").getRawPath();String headers="GET "+target+" HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer "+serviceToken+"\r\nX-Actor-Assertion: "+signer.sign(claims("slow",null),clock().instant())+"\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));socket.getOutputStream().flush();await(()->hub.activeConnections()==1);
            var response=stream(fast.jobId(),"actor",null);assertThat(response.statusCode()).isEqualTo(200);
            jdbc().sql("INSERT INTO gw.job_event(job_id,owner_system,type,payload,created_at) SELECT :job,'TC','job.progress',jsonb_build_object('toolId',repeat('x',2048)),clock_timestamp() FROM generate_series(1,3000)").param("job",slow.jobId()).update();
            context.getBean(JobEventPublisher.class).publishQueued(slow.jobId());
            assertThat(context.getBean(JobTerminalCommitter.class).commit(fast.jobId(),com.nori.ai.gateway.core.job.TerminalSpec.outcome(com.nori.ai.gateway.core.result.JobStatus.SUCCEEDED,com.nori.ai.gateway.core.result.ResultStatus.SUCCESS,null,Map.of()))).isTrue();
            assertThat(String.join("\n",until(response.body(),"event:job.completed"))).contains("job.completed");assertThat(request("GET","/v1/analyses/"+fast.jobId(),"actor",null,null,false).statusCode()).isEqualTo(200);
            await(()->hub.activeConnections()==0);assertThat(hub.bufferedBytes()).isZero();assertThat(state(slow.jobId())).isEqualTo("QUEUED");
        }
    }
    @Test void oneJobNotificationWakesOnlyItsSubscriberAmongHundredActualHttpStreams()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");RuntimeTestSnapshots.activate(context,100,0);
        var jobs=new ArrayList<String>();var streams=new ArrayList<HttpResponse<InputStream>>();
        for(int i=0;i<100;i++){String actor="actor"+i;var accepted=admit(actor,"targeted",Set.of());jobs.add(accepted.jobId());streams.add(stream(accepted.jobId(),actor,null));}
        var hub=context.getBean(SseHub.class);assertThat(hub.activeConnections()).isEqualTo(100);var probe=context.getBean(P06JdbcProbe.Measurements.class);
        // 앞선 접수 알림의 수신 경계를 지나고 하나의 실제 pg_notify를 계측합니다.
        Thread.sleep(200);long before=hub.notificationWakes();var queries=probe.snapshot();
        context.getBean(JobEventRepository.class).insert(scope("actor0"),jobs.getFirst(),"job.progress","{\"status\":\"TARGETED\"}",false);
        await(()->hub.notificationWakes()==before+1);
        assertThat(String.join("\n",until(streams.getFirst().body(),"TARGETED"))).contains("TARGETED");
        assertThat(hub.notificationWakes()-before).isEqualTo(1);var after=probe.snapshot();long target=after.getOrDefault(jobs.getFirst(),0L)-queries.getOrDefault(jobs.getFirst(),0L);
        long others=after.entrySet().stream().filter(entry->!entry.getKey().equals(jobs.getFirst())).mapToLong(entry->entry.getValue()-queries.getOrDefault(entry.getKey(),0L)).sum();
        assertThat(target).isPositive();System.out.println("P06_TARGETED subscriptions=100 notificationWakes="+(hub.notificationWakes()-before)+" targetEventQueries="+target+" periodicOtherEventQueries="+others);
    }
    @Test void stoppedListenerUnlistensAndRestoresClientInfoBeforeTheSamePoolSessionsAreReused()throws Exception{
        try(var pool=new com.zaxxer.hikari.HikariDataSource()){
            pool.setJdbcUrl(database.jdbcUrl());pool.setUsername(database.user());pool.setPassword(database.passwordFor(database.user()));pool.setMaximumPoolSize(2);pool.setMinimumIdle(0);
            var original=new HashMap<Integer,String>();
            try(var one=pool.getConnection();var two=pool.getConnection()){for(var connection:List.of(one,two)){try(var statement=connection.createStatement();var result=statement.executeQuery("SELECT pg_backend_pid()")){result.next();original.put(result.getInt(1),connection.getClientInfo("ApplicationName"));}}}
            var hints=new ConcurrentLinkedQueue<RuntimeNotificationListener.Hint>();
            try(var listener=new RuntimeNotificationListener(pool,event->{if(event instanceof RuntimeNotificationListener.Hint hint)hints.add(hint);})){
                listener.start(1);assertThat(listener.connected()).isFalse();listener.start(2);await(listener::connected);
                jdbc().sql("SELECT pg_notify('aigw_events','exact-job-key')").query(Object.class).single();await(()->hints.contains(new RuntimeNotificationListener.Hint("aigw_events","exact-job-key")));
                listener.close();assertThat(listener.connected()).isFalse();
                var reused=new HashSet<Integer>();
                try(var one=pool.getConnection();var two=pool.getConnection()){for(var connection:List.of(one,two)){
                    try(var statement=connection.createStatement();var result=statement.executeQuery("SELECT pg_backend_pid(),(SELECT count(*) FROM pg_listening_channels())")){
                        result.next();int pid=result.getInt(1);reused.add(pid);assertThat(result.getInt(2)).isZero();assertThat(connection.getClientInfo("ApplicationName")).isEqualTo(original.get(pid));
                    }
                }}
                assertThat(reused).containsExactlyInAnyOrderElementsOf(original.keySet());assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
                hints.clear();listener.start(2);await(listener::connected);
                context.getBean(TransactionTemplate.class).executeWithoutResult(status->jdbc().sql("SELECT pg_notify('aigw_events','overflow-'||n) FROM generate_series(1,100)n").query(Object.class).list());
                await(()->hints.contains(new RuntimeNotificationListener.Hint("aigw_events","")));assertThat(hints.size()).isLessThanOrEqualTo(33);
                System.out.println("P06_LISTENER reusedSessions="+reused.size()+" listeningChannelsAfterStop=0 activePoolAfterStop=0 boundedOverflowHints="+hints.size());
            }
        }
    }
    @Test void actualBorrowPausedAcrossExpiryAndCloseKeepsItsBudgetUntilReturnAndNeverWritesLate()throws Exception{
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD,"*");var job=admit("actor","slow-db",Set.of());var response=stream(job.jobId(),"actor",null);assertThat(response.statusCode()).isEqualTo(200);
        var reader=new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8));boolean queued=false;for(String line;(line=reader.readLine())!=null;){if(line.equals("event:job.queued"))queued=true;if(queued&&line.isEmpty())break;}
        assertThat(queued).isTrue();var measurements=context.getBean(P06JdbcProbe.Measurements.class);measurements.pauseNextSseBorrow.set(true);
        var hub=context.getBean(SseHub.class);var pool=context.getBean(javax.sql.DataSource.class).unwrap(com.zaxxer.hikari.HikariDataSource.class);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            Future<?> closing=null;
            try{
                assertThat(measurements.borrowed.await(5,TimeUnit.SECONDS)).isTrue();assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isGreaterThanOrEqualTo(2);
                context.getBean(JobEventRepository.class).insert(scope("actor"),job.jobId(),"job.progress","{\"status\":\"LATE_AFTER_CLOSE\"}",false);clock().advance(60);
                closing=executor.submit(hub::close);var eof=executor.submit(()->reader.lines().collect(java.util.stream.Collectors.joining("\n")));assertThat(eof.get(3,TimeUnit.SECONDS)).doesNotContain("LATE_AFTER_CLOSE");
                assertThat(hub.bufferedBytes()).isZero();assertThat(hub.activeConnections()).isEqualTo(1);measurements.releaseBorrow.countDown();closing.get(5,TimeUnit.SECONDS);
                await(()->hub.activeConnections()==0);await(()->pool.getHikariPoolMXBean().getActiveConnections()==1);assertThat(state(job.jobId())).isEqualTo("QUEUED");
                assertThat(context.getBean(JobRepository.class).find(scope("actor"),job.jobId()).orElseThrow().cancelRequestedAt()).isNull();
                System.out.println("P06_PAUSED_DB closedNetworkBeforeReturn=1 heldBudgetBeforeReturn=1 lateWrites=0 remainingHub=0 dbAfterReturn=1");
            }finally{measurements.pauseNextSseBorrow.set(false);measurements.releaseBorrow.countDown();if(closing!=null)closing.get(5,TimeUnit.SECONDS);}
        }
    }
}
