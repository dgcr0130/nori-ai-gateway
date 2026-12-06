package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.hooks.PausePointRegistry;
import com.nori.ai.gateway.app.hooks.TestHookRegistry;
import com.nori.ai.gateway.app.inference.OllamaEndpointStub;
import com.nori.ai.gateway.core.budget.CallType;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/**
 * N10 ScriptedChatTransport: 무장 Job 만 고정 응답, 결속 없는 동시 Job 은 로컬 LIVE endpoint 대역. 고정 응답 경로에서도 Client 의 예산 assert·잘림 감지가 앞뒤에 있다.
 * PromptWatchHook 은 sentinel 건수만 반환한다.
 */
class LlmScriptedTransportIT extends LlmStubSupport {
    @Override protected Map<String,Object> extraApplicationProperties() {
        var properties = new HashMap<String,Object>(super.extraApplicationProperties());
        properties.put("ai.gateway.capacity.max-running-jobs", 2);
        return properties;
    }

    @Test void onlyTheArmedJobIsScriptedWhileAnUnboundConcurrentJobUsesTheLiveEndpoint() throws Exception {
        var chats = new AtomicInteger();
        stub.respond(request -> request.path().equals("/v1/chat/completions")
            ? (chats.getAndIncrement() == 0 ? chat(wire("GQ", null, null, null, null), OllamaEndpointStub.promptTokens(request)) : chat("라이브 서술이다.", OllamaEndpointStub.promptTokens(request)))
            : OllamaEndpointStub.healthy(request));
        pauses().hold(PausePointRegistry.Point.DISPATCH_HOLD, "*");
        String body = "{\"actorSub\":\"actor\",\"requestKey\":\"armed-http\",\"scenario\":{\"taskType\":\"GENERAL_QUERY\",\"llmScript\":["
            + "{\"callType\":\"CLASSIFY\",\"content\":" + json.writeValueAsString(wire("GQ", null, null, null, null)) + ",\"finishReason\":\"stop\",\"usage\":{\"completionTokens\":" + Math.max(30,answerTokens(wire("GQ", null, null, null, null))) + "}},"
            + "{\"callType\":\"COMPOSER\",\"content\":\"스크립트 서술이다.\",\"finishReason\":\"stop\",\"usage\":{\"completionTokens\":" + Math.max(10,answerTokens("스크립트 서술이다.")) + "}}],"
            + "\"promptWatch\":{\"sentinels\":[\"ARMEDQZ\",\"LIVEQZ\"]}}}";
        assertThat(hook("/__test/arm", "POST", body, hookToken).statusCode()).isEqualTo(204);
        var armed = admitUnarmed("armed-http", "ARMEDQZ 무엇을 물을 수 있나", Map.of(), null);
        var live = admitUnarmed("live-unbound", "LIVEQZ 무엇을 물을 수 있나", Map.of(), null);
        pauses().release(PausePointRegistry.Point.DISPATCH_HOLD, "*");
        assertThat(terminal(armed)).isEqualTo("SUCCEEDED");
        assertThat(terminal(live)).isEqualTo("SUCCEEDED");
        assertThat(payload(armed.jobId()).path("answer").path("kind").asString()).isEqualTo("ANSWER");assertThat(payload(armed.jobId()).path("answer").path("citations")).isEmpty();
        assertThat(payload(armed.jobId()).path("answer").path("text").asString()).isEqualTo("스크립트 서술이다.");
        assertThat(payload(live.jobId()).path("answer").path("text").asString()).isEqualTo("라이브 서술이다.");
        assertThat(scripts().scriptedCalls(armed.jobId(), CallType.CLASSIFY) + scripts().scriptedCalls(armed.jobId(), CallType.COMPOSER)).isEqualTo(2);
        assertThat(scripts().scriptedCalls(live.jobId(), CallType.CLASSIFY) + scripts().scriptedCalls(live.jobId(), CallType.COMPOSER)).isZero();
        assertThat(chats).as("LIVE endpoint 수신 = 결속 없는 Job 의 분류 1 + Composer 1").hasValue(2);
        assertThat(stub.received()).filteredOn(request -> request.path().equals("/v1/chat/completions")).allSatisfy(request -> assertThat(request.body()).contains("LIVEQZ").doesNotContain("ARMEDQZ"));
        var watch = hook("/__test/prompt-watch/armed-http", "GET", null, hookToken);
        assertThat(watch.statusCode()).isEqualTo(200);
        var rows = json.readTree(watch.body());
        assertThat(rows).hasSize(4).allSatisfy(row -> assertThat(new TreeSet<>(row.propertyNames())).containsExactly("callType", "matchCount", "sentinelIndex"));
        assertThat(watch.body()).doesNotContain("무엇을", "ARMEDQZ", "LIVEQZ", "boundSystem");
        assertThat(scripts().promptWatch(armed.jobId()).orElseThrow()).contains(new com.nori.ai.gateway.app.hooks.LlmScriptRegistry.WatchRow(CallType.CLASSIFY, 0, 1),
            new com.nori.ai.gateway.app.hooks.LlmScriptRegistry.WatchRow(CallType.CLASSIFY, 1, 0), new com.nori.ai.gateway.app.hooks.LlmScriptRegistry.WatchRow(CallType.COMPOSER, 0, 1));
        assertThat(hook("/__test/prompt-watch/armed-http", "GET", null, null).statusCode()).as("hook 토큰 없음").isEqualTo(404);
        assertThat(hook("/__test/prompt-watch/live-unbound", "GET", null, hookToken).statusCode()).as("무장 없는 Job").isEqualTo(404);
    }

    @Test void oversizedUnitsAreSkippedBeforeTheScriptedComposerTransport() throws Exception {
        var server = context.getBean(WorkflowSourceFixture.Server.class);
        server.traceVersions = List.of("image-tag"); server.spanName = "설비추적구간이름".repeat(700);
        int evidenceLimit=context.getBean(com.nori.ai.gateway.core.budget.TokenBudgetPolicy.class).evidenceTokens();
        server.logText="EQP-001 장애 관측 자료 "+"과대본문예산자료 ".repeat(evidenceLimit);
        var counter=context.getBean(com.nori.ai.gateway.integration.tokenizer.HfTokenizerCounter.class);
        int logTokens=counter.countText(WorkflowContent.text(server.logText,new com.nori.ai.gateway.core.sanitize.ContentSanitizer())),spanTokens=counter.countText(server.spanName);
        assertThat(logTokens).isGreaterThan(evidenceLimit);assertThat(spanTokens).isGreaterThan(evidenceLimit);
        System.out.println("P09_SCRIPTED_OVERSIZE evidenceLimit="+evidenceLimit+" logTokens="+logTokens+" traceNameTokens="+spanTokens);
        context.getBean(com.nori.ai.gateway.integration.fixtures.StandardSystemStub.class).select("composer-oversize");
        var job = admitScripted("scripted-budget", "EQP-001 장애 원인 찾아줘", workflowFields(), List.of(classify(wire("INC", "EQP-001", null, null, null)), compose("서술")), Optional.empty(), null);
        assertThat(terminal(job)).isEqualTo("PARTIAL");
        assertThat(result(job.jobId())).containsEntry("status", "PARTIAL").containsEntry("error_code", null);
        // 모든 원천 단위가 예산을 넘어 작성기에 보낼 근거가 0건이면 모델을 부르지 않고 답변을 만들지 않습니다.
        assertThat(payload(job.jobId()).has("answer")).isFalse();
        assertThat(payload(job.jobId()).path("missingFields").toString()).contains("truncatedItems");
        assertThat(scripts().scriptedCalls(job.jobId(), CallType.COMPOSER)).isZero();
        assertThat(stub.count("/v1/chat/completions")).isZero();
    }

    @Test @Tag("AC-31") void stubUsageEqualsTheGatewayCountAndAShorterUsageIsDetectedAsTruncationBehindTheScript() throws Exception {
        var counted = admitScripted("usage-count", "EQP-001 상태 알려줘", windowOnly(), List.of(classify(wire("LQ", "EQP-001", null, null, null)), composeFacts(OBSERVED_TEXT,"e1")), Optional.empty(), null);
        assertThat(terminal(counted)).isEqualTo("SUCCEEDED");
        assertThat(payload(counted.jobId()).path("answer").path("text").asString()).isEqualTo(OBSERVED_TEXT+"[1]");
        var truncated = admitScripted("usage-short", "EQP-001 상태 알려줘", windowOnly(),
            List.of(classify(wire("LQ", "EQP-001", null, null, null)), new TestHookRegistry.LlmReply(CallType.COMPOSER, "상태를 확인했다[e1].", "stop", 1, 10)), Optional.empty(), null);
        assertThat(terminal(truncated)).isEqualTo("PARTIAL");
        assertThat(result(truncated.jobId())).containsEntry("error_code", "LLM_UNAVAILABLE");
        assertThat(scripts().scriptedCalls(truncated.jobId(), CallType.COMPOSER)).as("잘림 감지는 재시도하지 않는 호출 실패").isOne();
    }

    @Test void anIncidentExecutesOnlyLogsAndTracesAndKeepsPartialWhenRequiredReportsExceedTheBudget() throws Exception {
        perms = Set.of("EQP_READ", "COMM_LOG_READ", "DLQ_READ", "AI_LOG_READ", "AI_TRACE_READ");
        // 장애 의도의 4개 앱 로그 행과 빈 trace를 사용하며 업무 snapshot은 추가하지 않습니다.
        context.getBean(WorkflowSourceFixture.Server.class).logText="EQP-001 장애 원인 관측 자료";
        var job = admitScripted("omitted-only", "EQP-001 장애 원인 찾아줘", workflowFields(), List.of(classify(wire("INC", "EQP-001", null, null, null)), composeFacts(OBSERVED_TEXT,"e1")), Optional.empty(), null);
        assertThat(terminal(job)).isEqualTo("PARTIAL");
        var trace = new ArrayList<String>();
        payload(job.jobId()).path("trace").forEach(value -> trace.add(value.path("outcome").asString()));
        assertThat(trace).hasSize(16);assertThat(trace.stream().filter(value->value.equals("NO_STABLE_IDENTIFIER"))).hasSize(12);assertThat(trace.stream().filter(value->value.equals("INVESTIGATION_BOUNDED"))).hasSize(4);
        assertThat(jdbc().sql("SELECT capability_id FROM gw.tool_execution WHERE job_id=:id").param("id",job.jobId()).query(String.class).list()).containsExactlyInAnyOrder("logs.search","trace.search");
        assertThat(result(job.jobId())).containsEntry("status", "PARTIAL").containsEntry("error_code", null);
        assertThat(payload(job.jobId()).path("missingFields").toString()).contains("truncatedItems");
        assertThat(payload(job.jobId()).path("answer").path("kind").asString()).isEqualTo("ANSWER");
        assertThat(payload(job.jobId()).path("answer").path("sentences")).singleElement().satisfies(sentence -> assertThat(sentence.path("text").asString()).isEqualTo(OBSERVED_TEXT));
        assertThat(scripts().scriptedCalls(job.jobId(), CallType.COMPOSER)).isOne();
        var value=payload(job.jobId());var rows=new ArrayList<tools.jackson.databind.JsonNode>();for(var block:value.path("blocks"))for(var row:block.path("content").path("rows"))if(row.has("occurredAt"))rows.add(row);
        assertThat(rows).hasSize(4).allSatisfy(row->assertThat(row.path("text").asString()).isEqualTo("EQP-001 장애 원인 관측 자료"));
        var snapshot=json.readTree(jdbc().sql("SELECT jsonb_build_object('answer',answer,'evidence',evidence)::text FROM kn.answer_snapshot WHERE job_id=:job").param("job",job.jobId()).query(String.class).single());
        // 스냅샷 근거는 인용 여부와 무관하게 작성기에 보낸 선택 단위 전체(예산 안의 3건)이며 인용 번호는 그 안을 가리킵니다.
        assertThat(snapshot.path("answer")).isEqualTo(value.path("answer"));assertThat(snapshot.path("evidence")).hasSize(3);
        assertThat(value.path("answer").path("citations")).isNotEmpty().allSatisfy(citation->assertThat(citation.path("number").asInt()).isBetween(1,snapshot.path("evidence").size()));
    }
}
