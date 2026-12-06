package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.SourceToolExecutorOverride;
import com.nori.ai.gateway.core.dispatch.*;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.integration.fixtures.StandardSystemStub;
import java.util.*;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * 표준 업무 조회 대역({@link StandardSystemStub})의 응답과 로그·트레이스·Git 실행 결과를 녹화로 돌려줍니다. 한 번에 한 대화 차례만 재생하며 호출마다 결과를 남깁니다.
 * 녹화에 같은 도구·인자가 없으면 조회 실패(업무는 503 SOURCE_UNAVAILABLE, 로그·트레이스·Git은 SOURCE_UNAVAILABLE 결과)로 답하고 MISSING으로 남겨,
 * 하네스 출력이 그 질문을 재생 불완전으로 표시하게 합니다. 로그·트레이스·Git은 시험 연결 지점({@link SourceToolExecutorOverride})으로 직결 실행기 대신 끼웁니다.
 */
public final class AnswerEvalReplay implements Function<StandardSystemStub.Request,StandardSystemStub.Reply> {
    public enum Source {RECORDED,MISSING}
    /** 업무 조회 요청 하나의 재생 결과입니다. */
    public record Event(String jobId,String capabilityId,JsonNode arguments,Source source,String recordedToolExecutionId) {
        public String key(){return AnswerEvalRecording.Call.key(capabilityId,arguments);}
    }
    private List<AnswerEvalRecording.Call> pending=List.of();
    private final List<Event> events=new ArrayList<>();
    /** 대역 HTTP 처리기는 응답 함수의 예외를 400으로 바꾸므로 녹화 해석 실패를 따로 모아 차례 종료에서 다시 던집니다. */
    private final List<RuntimeException> failures=new ArrayList<>();
    private boolean active;

    /** 다음 대화 차례의 녹화 호출을 결속합니다. 이전 차례를 끝내지 않았으면 실패합니다. */
    public synchronized void begin(List<AnswerEvalRecording.Call> calls) {
        if(active)throw new IllegalStateException("이전 대화 차례의 재생이 끝나지 않았습니다");
        var keys=new HashSet<String>();for(var call:calls)if(!keys.add(call.key()))throw new IllegalArgumentException("한 대화 차례의 녹화에 같은 도구·인자가 중복됩니다: "+call.key());
        pending=new ArrayList<>(calls);events.clear();failures.clear();active=true;
    }
    /** 차례를 끝내고 그동안의 재생 결과와 쓰이지 않은 녹화 호출을 돌려줍니다. 녹화를 해석하지 못한 호출이 있었으면 실패합니다. */
    public synchronized Turn end() {
        if(!active)throw new IllegalStateException("재생 중인 대화 차례가 없습니다");
        active=false;var result=new Turn(List.copyOf(events),List.copyOf(pending));pending=List.of();events.clear();
        if(!failures.isEmpty()){var failure=new IllegalStateException("녹화 재생 응답을 만들지 못했습니다",failures.getFirst());failures.clear();throw failure;}
        return result;
    }
    public record Turn(List<Event> events,List<AnswerEvalRecording.Call> unused) {}

    @Override public synchronized StandardSystemStub.Reply apply(StandardSystemStub.Request request) {
        try {
            if(!active)throw new IllegalStateException("재생 중인 대화 차례 밖의 업무 조회입니다");
            var body=request.body();String capability=body.path("toolId").asString();var arguments=body.path("arguments");
            String key=AnswerEvalRecording.Call.key(capability,arguments);
            var recorded=pending.stream().filter(call->call.key().equals(key)).findFirst();
            var reply=recorded.map(call->reply(body,call.payload())).orElseGet(()->failure(body,ResultStatus.SOURCE_UNAVAILABLE,java.time.Instant.now().toString()));
            recorded.ifPresent(pending::remove);
            events.add(new Event(body.path("jobId").asString(),capability,arguments.deepCopy(),recorded.isPresent()?Source.RECORDED:Source.MISSING,recorded.map(AnswerEvalRecording.Call::toolExecutionId).orElse(null)));
            return reply;
        } catch(RuntimeException failure) {failures.add(failure);throw failure;}
    }

    /**
     * 로그·트레이스·Git 실행 하나를 재생합니다. 같은 도구·인자의 녹화가 있으면 그 저장 결과를 현재 Job의 실행 id·범위로 다시 묶어 돌려주고,
     * 없으면 직결 실행기가 Source를 쓸 수 없을 때와 같은 SOURCE_UNAVAILABLE 결과를 돌려주고 MISSING으로 남깁니다.
     */
    public synchronized ToolResultEnvelope source(PlanStep step,CapabilityManifest manifest,VerifiedSystemScope scope) {
        try {
            if(!active)throw new IllegalStateException("재생 중인 대화 차례 밖의 Source 실행입니다");
            var arguments=step.arguments();String key=AnswerEvalRecording.Call.key(manifest.capabilityId(),arguments);
            var recorded=pending.stream().filter(call->call.key().equals(key)).findFirst();
            var result=recorded.map(call->envelope(call.payload(),manifest,scope)).orElseGet(()->ToolResults.result(manifest,scope,ResultStatus.SOURCE_UNAVAILABLE,List.of(),java.time.Instant.now(),List.of(),Set.of(),List.of(),null));
            recorded.ifPresent(pending::remove);
            events.add(new Event(scope.requestId(),manifest.capabilityId(),arguments.deepCopy(),recorded.isPresent()?Source.RECORDED:Source.MISSING,recorded.map(AnswerEvalRecording.Call::toolExecutionId).orElse(null)));
            return result;
        } catch(RuntimeException failure) {failures.add(failure);throw failure;}
    }
    /**
     * 저장 실행 결과(payload.result, 커넥터가 해석한 결과 봉투)를 현재 Job에서 새로 실행한 결과로 다시 묶습니다. 실행 id·자료 참조·근거 id는 새로 만들고,
     * 소유 시스템·근거 접근 범위·계약 판·스키마 지문은 현재 실행 범위와 Manifest 값으로 바꿉니다. 상태·항목·누락·경고·보존 구간·관측 시각은 녹화 그대로입니다.
     * 검증된 결과가 없어 payload에 result가 없는 실패 행은 그 상태의 빈 결과로 되돌리며 관측 시각은 재생 시각입니다.
     */
    static ToolResultEnvelope envelope(JsonNode payload,CapabilityManifest manifest,VerifiedSystemScope scope) {
        var status=ResultStatus.valueOf(payload.path("status").asString());var stored=payload.path("result");
        if(!stored.isObject()) {
            if(!Set.of(ResultStatus.DENIED,ResultStatus.SOURCE_UNAVAILABLE,ResultStatus.TIMEOUT,ResultStatus.FAILED,ResultStatus.OUT_OF_RETENTION,ResultStatus.UNSUPPORTED).contains(status))
                throw new IllegalArgumentException("Source 녹화에 실행 결과가 없습니다: "+payload.path("id").asString());
            return ToolResults.result(manifest,scope,status,List.of(),java.time.Instant.now(),List.of(),Set.of(),List.of(),null);
        }
        var recorded=SchemaContracts.JSON.treeToValue(stored,ToolResultEnvelope.class);
        if(!manifest.capabilityId().equals(recorded.capabilityId()))throw new IllegalArgumentException("Source 녹화 결과의 도구가 다릅니다: "+payload.path("id").asString());
        var system=scope.boundSystem();String id=UUID.randomUUID().toString();
        var ref=recorded.dataRef()==null?null:new OwnedReference(system,"data://"+system.name()+"/tool/"+id);
        var blocks=recorded.blocks().stream().map(block->new ResultBlock(block.type(),block.dataRef()==null?null:block.dataRef().equals(recorded.dataRef())?ref:new OwnedReference(system,block.dataRef().ref()),block.content())).toList();
        var evidence=recorded.evidence().stream().map(item->new Evidence(UUID.randomUUID().toString(),system,item.sourceType(),item.sourceRef()==null?null:new OwnedReference(system,item.sourceRef().ref()),
            item.eventTime(),item.observedAt(),item.traceId(),item.deploymentRef()==null?null:new OwnedReference(system,item.deploymentRef().ref()),item.verificationStatus(),scope.actorRef())).toList();
        return new ToolResultEnvelope(id,manifest.capabilityId(),manifest.contractVersion(),manifest.schemaDigest(),system,recorded.status(),ref,recorded.evidenceRefs(),recorded.observedAt(),recorded.sourceRevision(),
            recorded.missingFields(),recorded.warnings(),recorded.errorCode(),recorded.traceId(),recorded.metadata(),recorded.clarification(),blocks,recorded.claims(),evidence,recorded.citations(),recorded.composerInputs());
    }
    /** 설정 revision 조립이 받는 로그·트레이스·Git 실행기입니다. 조립은 시험 시작 전에 일어나므로 재생 대상은 각 시험이 {@link #replay}에 넣습니다. */
    public static final class Sources implements SourceToolExecutorOverride {
        public volatile AnswerEvalReplay replay;
        @Override public ToolExecutor executor(ToolKind kind) {
            return new ToolExecutor() {
                @Override public ToolKind toolKind(){return kind;}
                @Override public ToolResultEnvelope execute(PlanStep step,CapabilityManifest manifest,VerifiedSystemScope scope,ExecutionContext context) {
                    var bound=replay;if(bound==null)throw new IllegalStateException("Source 재생기가 결속되지 않았습니다");
                    if(manifest.toolKind()!=kind)throw new IllegalStateException("Source 실행 종류가 다릅니다: "+manifest.capabilityId());
                    return bound.source(step,manifest,scope);
                }
            };
        }
    }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    public static class SourceConfiguration {
        @org.springframework.context.annotation.Bean Sources answerEvalSources(){return new Sources();}
    }

    /**
     * 저장 실행 결과를 표준 응답 봉투로 되돌립니다. 자료 상태는 HTTP 200과 items·missingFields·warnings·보존 구간을 그대로 싣고,
     * 실패 상태는 Gateway 응답 해석기가 같은 상태로 읽는 HTTP 코드로 답합니다(DENIED 403, SOURCE_UNAVAILABLE 503, TIMEOUT 504, FAILED 400).
     * 검증된 결과가 없어 payload에 result가 없는 실패 행은 관측 시각이 없으므로 재생 시각을 씁니다.
     */
    static StandardSystemStub.Reply reply(JsonNode request,JsonNode payload) {
        var status=ResultStatus.valueOf(payload.path("status").asString());var result=payload.path("result");
        boolean failed=Set.of(ResultStatus.DENIED,ResultStatus.SOURCE_UNAVAILABLE,ResultStatus.TIMEOUT,ResultStatus.FAILED).contains(status);
        if(failed&&!result.isObject())return failure(request,status,java.time.Instant.now().toString());
        if(!result.isObject()||!result.path("observedAt").isString())throw new IllegalArgumentException("업무 조회 녹화에 실행 결과·관측 시각이 없습니다: "+payload.path("id").asString());
        String observed=result.get("observedAt").asString();
        if(failed)return failure(request,status,observed);
        var body=envelope(request,status,observed);
        boolean data=Set.of(ResultStatus.SUCCESS,ResultStatus.EMPTY,ResultStatus.PARTIAL,ResultStatus.STALE,ResultStatus.CONFLICT).contains(status);
        if(data) {
            var blocks=result.path("blocks");if(!blocks.isArray()||blocks.size()!=1)throw new IllegalArgumentException("업무 조회 녹화는 표 블록 하나를 가져야 합니다: "+payload.path("id").asString());
            body.putObject("data").set("items",blocks.get(0).path("content").path("items").deepCopy());
        } else body.putNull("data");
        body.set("missingFields",strings(result.path("missingFields")));body.set("warnings",strings(result.path("warnings")));
        var retention=body.putObject("retentionMeta");retention.set("missingRanges",ranges(result.path("metadata").path("missingRanges")));retention.set("unverifiedRanges",ranges(result.path("metadata").path("unverifiedRanges")));
        body.putNull("errorCode");
        return new StandardSystemStub.Reply(200,body);
    }
    private static StandardSystemStub.Reply failure(JsonNode request,ResultStatus status,String observed) {
        int http=switch(status){case DENIED->403;case SOURCE_UNAVAILABLE->503;case TIMEOUT->504;case FAILED->400;default->throw new IllegalArgumentException("실패 상태가 아닙니다: "+status);};
        var body=envelope(request,status,observed);body.putNull("data");body.putArray("missingFields");body.putArray("warnings");
        var retention=body.putObject("retentionMeta");retention.putArray("missingRanges");retention.putArray("unverifiedRanges");
        body.put("errorCode",switch(http){case 403->"DELEGATION_DENIED";case 503->"SOURCE_UNAVAILABLE";case 504->"TIMEOUT";default->"INPUT_INVALID";});
        return new StandardSystemStub.Reply(http,body);
    }
    private static tools.jackson.databind.node.ObjectNode envelope(JsonNode request,ResultStatus status,String observed) {
        var body=SchemaContracts.JSON.createObjectNode();for(String key:List.of("version","systemId","jobId","toolId"))body.put(key,request.path(key).asString());
        body.put("status",status.name()).put("observedAt",observed);return body;
    }
    private static JsonNode strings(JsonNode values){if(!values.isArray())throw new IllegalArgumentException("업무 조회 녹화의 목록 값이 배열이 아닙니다");return values.deepCopy();}
    private static JsonNode ranges(JsonNode values) {
        if(!values.isArray())throw new IllegalArgumentException("업무 조회 녹화의 보존 구간이 배열이 아닙니다");
        var result=SchemaContracts.JSON.createArrayNode();
        for(var value:values)result.addObject().put("from",value.path("from").asString()).put("to",value.path("to").asString());
        return result;
    }
}
