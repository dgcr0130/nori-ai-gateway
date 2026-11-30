package com.nori.ai.gateway.integration.loki;

import com.nori.ai.gateway.integration.source.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.nori.ai.gateway.core.port.SourceRetentionReader;
import com.nori.ai.gateway.core.retention.*;
import com.nori.ai.gateway.core.result.*;
import java.time.*;
import java.util.*;
import java.math.BigInteger;

public final class LokiLogConnector {
    public record LogQuery(TimeWindow window, List<String> terms, int limit) {
        public LogQuery { Objects.requireNonNull(window); terms = List.copyOf(terms); if (limit <= 0) throw new IllegalArgumentException("조회 건수가 잘못되었습니다"); }
        @Override public String toString() { return "LogQuery[보호됨]"; }
    }
    public record LogLine(String app, Instant occurredAt, String text, String namespace) {
        public LogLine(String app,Instant occurredAt,String text){this(app,occurredAt,text,"");}
        @Override public String toString() { return "LogLine[보호됨]"; }
    }
    public record LogResult(ResultStatus status, List<LogLine> items, List<TimeWindow> missingRanges,
            Set<Warning> warnings, int rejectedLabels, List<SourceCoverage> sourceCoverage) {
        public LogResult(ResultStatus status,List<LogLine> items,List<TimeWindow> missing,Set<Warning> warnings,int rejected){this(status,items,missing,warnings,rejected,List.of());}
        public LogResult { items = List.copyOf(items); missingRanges = List.copyOf(missingRanges); warnings = Set.copyOf(warnings); sourceCoverage=List.copyOf(sourceCoverage); }
        @Override public String toString() { return "LogResult[status=" + status + ", count=" + items.size() + "]"; }
    }
    record Batch(List<LogLine> items, int rawCount, Instant oldestAt, int rejectedLabels) {}
    private final SourceHttpClient http;
    private final SourceReadAccess access;
    private final SourceRetentionReader retention;
    private final LokiProperties properties;
    private final Clock clock;
    public LokiLogConnector(SourceHttpClient http, SourceReadAccess access, SourceRetentionReader retention, LokiProperties properties, Clock clock) {
        this.http = Objects.requireNonNull(http); this.access = Objects.requireNonNull(access); this.retention = Objects.requireNonNull(retention);
        this.properties = Objects.requireNonNull(properties); this.clock = Objects.requireNonNull(clock);
    }
    public LogResult search(SourceReadAccess.Request request, LogQuery query) {
        try{return searchGuarded(request,query);}
        catch(SourceReadAccess.GuardStopped stopped){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(LokiLogConnector.class.getName()),"LOKI_LOG_CONNECTOR_FAILED",stopped);throw stopped.rethrow();}
        catch(SourceReadAccess.Rejected rejected){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(LokiLogConnector.class.getName()),"LOKI_LOG_CONNECTOR_FAILED",rejected);return result(rejected.status());}
    }
    private static final class AppScan {
        final SystemSourceScope.App app; final TimeWindow requested;
        final List<TimeWindow> scanned=new ArrayList<>(), missing=new ArrayList<>(), unverified=new ArrayList<>();
        final Set<String> limitations=new LinkedHashSet<>();final List<SourceCoverage.RangeIssue> issues=new ArrayList<>();final Deque<TimeWindow> pending=new ArrayDeque<>();
        final List<LogLine> items=new ArrayList<>();TimeWindow available;Instant nextEnd;
        AppScan(SystemSourceScope.App app,TimeWindow requested){this.app=app;this.requested=requested;}
        TimeWindow next(Duration split) {
            if(!pending.isEmpty())return pending.removeFirst();
            if(available==null||!nextEnd.isAfter(available.startAt()))return null;
            Instant start=nextEnd.minus(split);if(start.isBefore(available.startAt()))start=available.startAt();
            var value=new TimeWindow(start,nextEnd);nextEnd=start;return value;
        }
        void remaining(String reason) {
            if(!pending.isEmpty()){pending.forEach(r->issues.add(new SourceCoverage.RangeIssue(reason,r)));missing.addAll(pending);pending.clear();limitations.add(reason);}
            if(available!=null&&nextEnd.isAfter(available.startAt())){missing.add(new TimeWindow(available.startAt(),nextEnd));issues.add(new SourceCoverage.RangeIssue(reason,new TimeWindow(available.startAt(),nextEnd)));nextEnd=available.startAt();limitations.add(reason);}
        }
        SourceCoverage coverage(){return new SourceCoverage(app.name(),app.namespace(),requested,merge(scanned),merge(missing),merge(unverified),List.copyOf(limitations),issues);}
    }
    private LogResult searchGuarded(SourceReadAccess.Request request,LogQuery query) {
        Objects.requireNonNull(query);
        if(request.locations().apps().isEmpty())return result(ResultStatus.DENIED);
        if(query.limit()>properties.maxLinesTotal())throw new IllegalArgumentException("조회 건수가 전체 상한을 초과했습니다");
        var authorized=access.check(request,request.sourceAllowlistRef());if(authorized!=ResultStatus.SUCCESS)return result(authorized);
        if(request.locations().apps().stream().anyMatch(app->!request.scope().perm().containsAll(app.requiredPermissions())))return result(ResultStatus.DENIED);
        long deadline=http.deadline(properties.stepDeadline());var scans=new ArrayList<AppScan>();var warnings=new HashSet<Warning>();
        request.locations().apps().forEach(app->scans.add(new AppScan(app,query.window())));
        try {
            for(var scan:scans) {
                var app=scan.app;
                var oldest=retention.find(LokiSourcePolicy.retentionSourceId(request.scope().boundSystem().name(),app.namespace(),app.name()));
                var classified=new RetentionClassifier().classify(query.window(),oldest.<SourceRetentionAttributes>map(v->new SourceRetentionAttributes.VerifiedOldest(v.verifiedOldestAt())).orElseGet(SourceRetentionAttributes.Unverified::new),clock.instant());
                if(classified instanceof RetentionClassifier.OutOfRetention out){scan.missing.addAll(out.missingRanges());scan.limitations.add("OUT_OF_RETENTION");out.missingRanges().forEach(r->scan.issues.add(new SourceCoverage.RangeIssue("OUT_OF_RETENTION",r)));}
                if(classified instanceof RetentionClassifier.Partial part){scan.available=part.queryWindow();scan.missing.addAll(part.missingRanges());scan.limitations.add("RETENTION_GAP");part.missingRanges().forEach(r->scan.issues.add(new SourceCoverage.RangeIssue("RETENTION_GAP",r)));warnings.addAll(part.warnings());}
                if(classified instanceof RetentionClassifier.Full full){scan.available=full.queryWindow();warnings.addAll(full.warnings());}
                if(oldest.isEmpty()){scan.unverified.add(query.window());scan.limitations.add("RETENTION_UNKNOWN");scan.issues.add(new SourceCoverage.RangeIssue("RETENTION_UNKNOWN",query.window()));}
                if(scan.available!=null)scan.nextEnd=scan.available.endAt();
            }
        } catch(SourceReadAccess.GuardStopped|SourceReadAccess.Rejected guarded){throw guarded;}
        catch(RuntimeException failure){
            for(var scan:scans){scan.missing.add(query.window());scan.limitations.add("RETENTION_SOURCE_FAILURE");scan.issues.add(new SourceCoverage.RangeIssue("RETENTION_SOURCE_FAILURE",query.window()));}
            return finish(scans,warnings,0,ResultStatus.SOURCE_UNAVAILABLE);
        }
        if(scans.stream().allMatch(s->s.available==null))return finish(scans,warnings,0,ResultStatus.OUT_OF_RETENTION);
        int rejected=0;String stopped=null;
        // 같은 앱의 보충 조회가 다른 앱의 첫 조회를 선점하지 않도록 한 번씩 순회합니다.
        outer: while(true) {
            boolean worked=false;
            for(var scan:scans) {
                var range=scan.next(properties.splitInterval());if(range==null)continue;worked=true;
                if(http.expired(deadline)){scan.pending.addFirst(range);stopped="DEADLINE";break outer;}
                int replacing=(int)scan.items.stream().filter(v->inside(v.occurredAt(),range)).count();
                int remaining=query.limit()-scans.stream().mapToInt(s->s.items.size()).sum()+replacing;
                if(remaining==0){scan.pending.addFirst(range);stopped="TOTAL_LIMIT";break outer;}
                int limit=Math.min(properties.limitPerQuery(),remaining);
                authorized=access.check(request,request.sourceAllowlistRef());if(authorized!=ResultStatus.SUCCESS)return result(authorized);
                try {
                    Batch batch=query(http,scan.app.name(),scan.app.namespace(),query.terms(),range,limit,"backward",deadline,()->access.require(request,request.sourceAllowlistRef()));
                    scan.scanned.add(range);rejected+=batch.rejectedLabels();
                    scan.items.removeIf(v->inside(v.occurredAt(),range));scan.items.addAll(batch.items());
                    if(batch.rejectedLabels()>0){scan.unverified.add(range);scan.limitations.add("FOREIGN_LABELS_REJECTED");scan.issues.add(new SourceCoverage.RangeIssue("FOREIGN_LABELS_REJECTED",range));}
                    if(batch.rawCount()>=limit&&batch.oldestAt()!=null) {
                        Instant boundary=batch.oldestAt(),after=boundary.plusNanos(1);
                        if(range.startAt().equals(boundary)&&range.endAt().equals(after)) {
                            scan.unverified.add(range);scan.limitations.add("SAME_TIMESTAMP_SATURATION");scan.issues.add(new SourceCoverage.RangeIssue("SAME_TIMESTAMP_SATURATION",range));
                        } else {
                            // 경계 bucket을 별도 확인해야 같은 시각의 미수신 행을 잃지 않습니다.
                            scan.pending.addFirst(new TimeWindow(boundary,after));
                            if(range.startAt().isBefore(boundary))scan.pending.addLast(new TimeWindow(range.startAt(),boundary));
                        }
                    }
                } catch(SourceReadAccess.GuardStopped|SourceReadAccess.Rejected guarded){throw guarded;}
                catch(SourceHttpClient.Failure failure){scan.missing.add(range);scan.limitations.add(failure.deadline()?"DEADLINE":"SOURCE_FAILURE");scan.issues.add(new SourceCoverage.RangeIssue(failure.deadline()?"DEADLINE":"SOURCE_FAILURE",range));stopped=failure.deadline()?"DEADLINE":"SOURCE_FAILURE";break outer;}
                catch(RuntimeException failure){scan.missing.add(range);scan.limitations.add("SOURCE_FAILURE");scan.issues.add(new SourceCoverage.RangeIssue("SOURCE_FAILURE",range));stopped="SOURCE_FAILURE";break outer;}
            }
            if(!worked)break;
        }
        if(stopped!=null)for(var scan:scans)scan.remaining(stopped);
        return finish(scans,warnings,rejected,stopped!=null&&stopped.equals("SOURCE_FAILURE")?ResultStatus.SOURCE_UNAVAILABLE:null);
    }
    private static boolean inside(Instant at,TimeWindow range){return !at.isBefore(range.startAt())&&at.isBefore(range.endAt());}
    private static LogResult result(ResultStatus status){return new LogResult(status,List.of(),List.of(),Set.of(),0);}
    private static LogResult finish(List<AppScan> scans,Set<Warning> warnings,int rejected,ResultStatus failure) {
        var items=scans.stream().flatMap(s->s.items.stream()).sorted(Comparator.comparing(LogLine::occurredAt).reversed()).toList();
        var missing=merge(scans.stream().flatMap(s->s.missing.stream()).toList());
        boolean incomplete=!missing.isEmpty()||scans.stream().anyMatch(s->s.limitations.stream().anyMatch(v->!v.equals("RETENTION_UNKNOWN")));
        ResultStatus status=failure==ResultStatus.OUT_OF_RETENTION?failure:items.isEmpty()&&failure==ResultStatus.SOURCE_UNAVAILABLE?failure:incomplete?ResultStatus.PARTIAL:items.isEmpty()?ResultStatus.EMPTY:ResultStatus.SUCCESS;
        return new LogResult(status,items,missing,warnings,rejected,scans.stream().map(AppScan::coverage).toList());
    }
    private static List<TimeWindow> merge(List<TimeWindow> values) {
        var merged=new ArrayList<TimeWindow>();
        for(var current:values.stream().sorted(Comparator.comparing(TimeWindow::startAt)).toList()) {
            if(merged.isEmpty()||merged.getLast().endAt().isBefore(current.startAt()))merged.add(current);
            else {var last=merged.removeLast();merged.add(new TimeWindow(last.startAt(),last.endAt().isAfter(current.endAt())?last.endAt():current.endAt()));}
        }
        return List.copyOf(merged);
    }
    static Batch query(SourceHttpClient http, String app,String namespace, List<String> terms, TimeWindow window, int limit, String direction, long deadline) {
        return query(http,app,namespace,terms,window,limit,direction,deadline,()->{});
    }
    private static Batch query(SourceHttpClient http,String app,String namespace,List<String> terms,TimeWindow window,int limit,String direction,long deadline,Runnable beforeAttempt) {
        var uri = http.uri(List.of("loki", "api", "v1", "query_range"), Map.of("query", LokiSourcePolicy.selector(app,namespace, terms),
            "start", SourceHttpClient.nanos(window.startAt()), "end", SourceHttpClient.nanos(window.endAt()), "limit", limit, "direction", direction));
        JsonNode root = http.json(uri, null, deadline,beforeAttempt).body();
        if (!"success".equals(root.path("status").asText()) || !"streams".equals(root.path("data").path("resultType").asText())
                || !root.path("data").path("result").isArray()) throw new SourceHttpClient.Failure(false, false);
        List<LogLine> items = new ArrayList<>(); int count = 0, rejected = 0; Instant oldest = null;
        for (JsonNode stream : root.path("data").path("result")) {
            JsonNode labels = stream.path("stream"); JsonNode values = stream.path("values");
            if (!values.isArray()) throw new SourceHttpClient.Failure(false, false);
            boolean allowed = app.equals(labels.path("app").asText()) && namespace.equals(labels.path("namespace").asText());
            for (JsonNode row : values) {
                if (!row.isArray() || row.size() < 2 || !row.get(0).isTextual() || !row.get(1).isTextual()) throw new SourceHttpClient.Failure(false, false);
                Instant at = instant(row.get(0).asText());
                if (at.isBefore(window.startAt()) || !at.isBefore(window.endAt())) throw new SourceHttpClient.Failure(false, false);
                count++; if (oldest == null || at.isBefore(oldest)) oldest = at;
                if (allowed) items.add(new LogLine(app, at, row.get(1).asText(),namespace)); else rejected++;
            }
        }
        if (count > limit) throw new SourceHttpClient.Failure(false, false);
        return new Batch(List.copyOf(items), count, oldest, rejected);
    }
    private static Instant instant(String nanos) {
        BigInteger[] split = new BigInteger(nanos).divideAndRemainder(BigInteger.valueOf(1_000_000_000L));
        return Instant.ofEpochSecond(split[0].longValueExact(), split[1].longValueExact());
    }
}
