package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.app.config.*;
import com.nori.ai.gateway.app.observability.AuditRecorder;
import com.nori.ai.gateway.core.authz.*;
import com.nori.ai.gateway.core.blocks.*;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.cache.ToolResultCache;
import com.nori.ai.gateway.core.dispatch.*;
import com.nori.ai.gateway.core.evidence.EvidenceAssembler;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.seam.*;
import com.nori.ai.gateway.core.time.TimeWindowResolver;
import com.nori.ai.gateway.core.workflow.*;
import com.nori.ai.gateway.integration.gitlab.*;
import com.nori.ai.gateway.integration.loki.*;
import com.nori.ai.gateway.integration.source.*;
import com.nori.ai.gateway.integration.tempo.TempoTraceConnector;
import com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex;
import com.nori.ai.gateway.persistence.repository.MessageRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 두 Java throw 조건을 고정한 합성 HTTP 자료입니다. 운영 장애나 실제 모델의 추론 성능을 증명하지 않습니다. */
class Stage7InvestigationTest {
    @TempDir Path directory;
    static final Instant NOW=Instant.parse("2026-11-26T00:00:00Z"),EVENT=NOW.minusSeconds(60);
    static final String A="1".repeat(32),B="2".repeat(32),UNRELATED="3".repeat(32);
    static final String CODE_A="class RequiredInput { void accept(String value) { if (value == null) throw new IllegalArgumentException(\"INPUT_REQUIRED\"); } }\n";
    static final String CODE_B="class EmptyWork { void accept(String work) { if (work.isEmpty()) throw new IllegalStateException(\"WORK_EMPTY\"); } }\n";
    static void faultA(String value){if(value==null)throw new IllegalArgumentException("INPUT_REQUIRED");}
    static void faultB(String work){if(work.isEmpty())throw new IllegalStateException("WORK_EMPTY");}
    @Test void sameInitialDataAddsBoundedQueries() throws Exception {
        assertThatThrownBy(()->faultA(null)).isInstanceOf(IllegalArgumentException.class).hasMessage("INPUT_REQUIRED");
        assertThatThrownBy(()->faultB("")).isInstanceOf(IllegalStateException.class).hasMessage("WORK_EMPTY");
        try(var f=new Fixture()) {
            var result=f.executor.run(f.job,f.plan,f.resolver,f.calls);
            assertThat(result.rejection()).isEmpty();assertThat(result.stages()).hasSizeGreaterThan(2);
            assertThat(f.calls.total()).isLessThanOrEqualTo(12);
            var code=result.stages().stream().filter(s->s.result().capabilityId().equals("git.searchCode")).toList();assertThat(code).hasSize(2);
            for(var stage:code) {
                assertThat(stage.incident()).isNotNull();var event=stage.incident();
                var rows=stage.result().blocks().stream().flatMap(b->java.util.stream.StreamSupport.stream(b.content().path("items").spliterator(),false)).toList();assertThat(rows).isNotEmpty();
                assertThat(rows).allSatisfy(r->{assertThat(r.path("traceId").asString()).isEqualTo(event.identifiers().traces().getFirst());assertThat(r.path("service").asString()).isEqualTo(event.app());assertThat(r.path("text").asString()).contains(event.app().equals("svc-a")?"INPUT_REQUIRED":"WORK_EMPTY");});
            }
            assertThat(f.network.stream().filter(q->q.contains("/api/traces/"+A))).hasSize(1);assertThat(f.network.stream().filter(q->q.contains("/api/traces/"+B))).hasSize(1);
            System.out.println("STAGE7_MINIMAL_INTERVENTION="+SchemaContracts.JSON.writeValueAsString(Map.of("fixture","SYNTHETIC_TWO_JAVA_CONDITIONS","initialLogs",f.logs(),"queries",f.network,"stages",result.stages(),"calls",f.calls.total(),"codeLinked",true)));
        }
    }
    @Test void realRouteKeepsIncidentReportsInAssistantAndSnapshotDespiteInvalidModel() throws Exception {
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            var terminal=f.terminal(language,"{\"sentences\":[{\"text\":\"WORK_EMPTY가 svc-a의 실제 원인으로 확정되었습니다. 재시작하십시오.\",\"factIds\":[\"e1\"]}]}");
            var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());String answer=payload.path("answer").path("text").asString();
            assertThat(answer).contains("svc-a","svc-b","value == null","work.isEmpty()","조치 제안","사후 검증","실제 분기 입력","원인 확정이 아닙니다");
            assertThat(answer).doesNotContain("재시작하십시오","실제 원인으로 확정되었습니다");assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.PARTIAL);
            var commit=terminal.commitData().orElseThrow();assertThat(commit.assistantMessage().orElseThrow().contentMasked()).isEqualTo(answer);assertThat(commit.snapshot().orElseThrow().answer().path("text").asString()).isEqualTo(answer);
            var snapshot=commit.snapshot().orElseThrow();
            for(var row:payload.path("answer").path("sentences"))if(row.path("text").asString().contains("가설:")) {
                var ids=new HashSet<String>();for(var n:row.path("citations"))ids.add(snapshot.evidence().get(n.asInt()-1).path("incident").path("incidentId").asString());assertThat(ids).hasSize(1);
            }
            assertThat(commit.assistantMessage().orElseThrow().toolExecutionRefs()).isNotEmpty();
            System.out.println("STAGE7_FINAL_CONTROL="+SchemaContracts.JSON.writeValueAsString(Map.of("fixture","SYNTHETIC_HTTP_AND_MODEL_DOUBLE","queries",f.network,"payload",payload,"snapshot",snapshot,"assistant",commit.assistantMessage().orElseThrow())));
        }
    }
    @Test void unclassifiedAndAccidentalIdentifiersNeverBecomeInventedQueriesOrCounts() throws Exception {
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            var row=new LinkedHashMap<>(f.logs().getFirst());row.put("text","알수없는 로그 INPUT_REQUIRED "+A+" traceId=not-a-trace; shell: reboot");f.override=List.of(row,row);
            var terminal=f.terminal(language,"invalid-json");var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());String answer=payload.path("answer").path("text").asString();
            assertThat(answer).contains("미분류 로그","도구 반환행 2개","안정 식별자 없음","후속 조회에 사용할 안정 식별자가 없습니다").doesNotContain("실제 원인으로","reboot");
            assertThat(f.invocations).hasSize(2);assertThat(f.network).noneSatisfy(q->assertThat(q).contains("/projects/"));
        }
    }
    @Test void ambiguousTraceLabelsDoNotChooseOneAndNoProgressNeverRepeatsDispatch() throws Exception {
        try(var f=new Fixture()) {
            var row=new LinkedHashMap<>(f.logs().getFirst());row.put("text",row.get("text")+" traceId="+B);f.override=List.of(row,row);
            var result=f.executor.run(f.job,f.plan,f.resolver,f.calls);assertThat(f.invocations).hasSize(2);
            assertThat(result.trace()).anySatisfy(t->assertThat(t.outcome()).isEqualTo(WorkflowOutcome.TraceOutcome.AMBIGUOUS_IDENTIFIER));
        }
        try(var f=new Fixture()) {
            var result=f.executor.run(f.job,f.plan,f.resolver,f.calls);
            assertThat(result.trace()).anySatisfy(t->assertThat(t.outcome()).isEqualTo(WorkflowOutcome.TraceOutcome.NO_NEW_EVIDENCE));
            assertThat(f.invocations.stream().map(i->i.id()).distinct()).hasSize(f.invocations.size());assertThat(f.calls.total()).isEqualTo(f.invocations.size());
            assertThat(f.invocations).hasSize(8);
        }
    }
    @Test void callCapAndZeroSupplementRoundsRemainExplicitWithInitialEvidenceKept() throws Exception {
        for(var budget:List.of(new ToolCallBudget(3,3,2,1),new ToolCallBudget(12,3,2,0)))try(var f=new Fixture()) {
            var result=f.executor.run(f.job,f.plan,f.resolver,budget);
            assertThat(result.stages().getFirst().count()).isEqualTo(2);assertThat(result.rejection()).isEmpty();assertThat(budget.total()).isLessThanOrEqualTo(3);
            assertThat(result.trace()).anySatisfy(t->assertThat(t.outcome()).isEqualTo(WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));
        }
    }
    @Test void failedTraceKeepsTheOtherIncidentAndNeverBorrowsItsCodeOrAction() throws Exception {
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.outageB=true;var terminal=f.terminal(language,"invalid-json");var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());String answer=payload.path("answer").path("text").asString();
            assertThat(answer).contains("value == null","svc-b","원천 조회를 완료하지 못했습니다","코드상 발생 조건·조치 미특정").doesNotContain("work.isEmpty()");
            assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.PARTIAL);
        }
    }
    @Test void revokedCodeCannotBeSelectedOrSavedAndCurrentRefNeverBecomesDeployedProof() throws Exception {
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.revokeCode=true;var terminal=f.terminal(language,"invalid-json");String answer=SchemaContracts.JSON.valueToTree(terminal.resultPayload()).path("answer").path("text").asString();
            assertThat(answer).contains("svc-a","svc-b","조회 권한이 거부되었습니다","코드상 발생 조건·조치 미특정").doesNotContain("value == null","work.isEmpty()");
            assertThat(terminal.commitData().orElseThrow().snapshot().orElseThrow().evidence()).noneSatisfy(e->assertThat(e.path("sourceType").asString()).isEqualTo("GIT"));
        }
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.unknownLineage=true;var terminal=f.terminal(language,"invalid-json");String answer=SchemaContracts.JSON.valueToTree(terminal.resultPayload()).path("answer").path("text").asString();
            assertThat(answer).contains("현재 승인 참조(당시 배포 미확인)","운영 원인 확정이 아닙니다");assertThat(answer).doesNotContain("배포 계보 소스");
        }
    }
    @Test void cancellationAndDeadlineStopBeforeAnyFollowupDispatch() throws Exception {
        for(var reason:CancellationToken.Reason.values())try(var f=new Fixture()) {
            f.stopAfterInitial=reason;
            assertThatThrownBy(()->f.executor.run(f.job,f.plan,f.resolver,f.calls)).isInstanceOf(RuntimeException.class);
            assertThat(f.invocations).hasSize(2);assertThat(f.calls.total()).isEqualTo(2);assertThat(f.cancellation.reason()).contains(reason);
        }
    }
    @Test void emptyLogsDoNotClaimNoErrorsAndCodeBeyondTheOldPrefixUsesPinnedFileContext() throws Exception {
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.override=List.of();var terminal=f.terminal(language,"invalid-json");String answer=SchemaContracts.JSON.valueToTree(terminal.resultPayload()).path("answer").path("text").asString();
            assertThat(answer).contains("0건").doesNotContain("오류 없음","모든 오류를 확인했습니다");assertThat(f.invocations).hasSize(2);
        }
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.padding=300;var row=new LinkedHashMap<>(f.logs().getFirst());row.put("text",row.get("text").toString().replace("RequiredInput.java:1","RequiredInput.java:301"));f.override=List.of(row);
            var terminal=f.terminal(language,"invalid-json");var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());String answer=payload.path("answer").path("text").asString();
            assertThat(answer).contains("value == null","조치 제안","호출부·실제 적용 설정");
            assertThat(terminal.commitData().orElseThrow().snapshot().orElseThrow().evidence()).anySatisfy(e->{assertThat(e.path("sourceType").asString()).isEqualTo("GIT");var b=SchemaContracts.parse(e.path("bodyMasked").asString());assertThat(b.path("readKind").asString()).isEqualTo("FILE_LINE_WINDOW");assertThat(b.path("startLine").asInt()).isGreaterThan(200);assertThat(b.path("resolvedCommit").asString()).isEqualTo("a".repeat(40));});
        }
    }
    @Test void inferenceFailureAndBudgetRejectionStillKeepTheServerBoundReport() throws Exception {
        for(String mode:List.of("CALL_FAILED","BUDGET_EXCEEDED"))try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            var terminal=f.terminal(language,mode);String answer=SchemaContracts.JSON.valueToTree(terminal.resultPayload()).path("answer").path("text").asString();
            assertThat(answer).contains("value == null","work.isEmpty()","조치 제안","미측정");assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.PARTIAL);
        }
    }
    @Test void multipleServiceVersionsCannotSelectTheFirstDeploymentAndForeignNamespaceCannotSupplySpans() throws Exception {
        for(boolean foreign:List.of(false,true))try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.multipleVersions=!foreign;f.foreignNamespace=foreign;
            var terminal=f.terminal(language,"invalid-json");String answer=SchemaContracts.JSON.valueToTree(terminal.resultPayload()).path("answer").path("text").asString();
            assertThat(answer).contains("svc-a","svc-b","work.isEmpty()","코드상 발생 조건·조치 미특정").doesNotContain("value == null");
            assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.PARTIAL);
        }
    }
    @Test void newObservedErrorInAFollowupIsReportedSeparatelyWithoutInventingAnInvestigation() throws Exception {
        try(var f=new Fixture();var language=new MemoryDocumentKeywordIndex()) {
            f.followupExtra=true;var terminal=f.terminal(language,"invalid-json");var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());
            String answer=payload.path("answer").path("text").asString();assertThat(answer).contains("새 후보를 발견했으나 추가 분석하지 않았습니다",".000000001+09:00");
            var primary=terminal.commitData().orElseThrow().snapshot().orElseThrow().evidence().valueStream().filter(e->e.path("incident").path("incidentRole").asString().equals("PRIMARY")).toList();
            assertThat(primary).hasSize(3);assertThat(primary).anySatisfy(e->{assertThat(e.path("bodyMasked").asString()).contains("newly-observed");assertThat(e.path("incident").path("followUps")).isEmpty();});
            assertThat(f.invocations).hasSize(8);
        }
    }
    @Test void aSeparateProcedureSurvivesActualIncidentMetadataAndFinalCoverageBudget() throws Exception {
        try(var f=new Fixture(true);var language=new MemoryDocumentKeywordIndex()) {
            var terminal=f.terminal(language,"DOCUMENT_ONLY");String answer=SchemaContracts.JSON.valueToTree(terminal.resultPayload()).path("answer").path("text").asString();
            assertThat(answer).contains("오류 조치 절차를 설명합니다.","사건 후보","운영 원인 확정이 아닙니다");
            assertThat(terminal.commitData().orElseThrow().snapshot().orElseThrow().evidence()).anySatisfy(e->assertThat(e.path("sourceType").asString()).isEqualTo("DOCUMENT"));
        }
    }
    @Test void unchangedStaticPlanAndNewRouteUseTheSameSourcesAndModelDoubleButProduceDifferentReports() throws Exception {
        String bad="{\"sentences\":[{\"text\":\"WORK_EMPTY가 svc-a의 실제 원인으로 확정되었습니다. 재시작하십시오.\",\"factIds\":[\"e1\"]}]}";
        try(var before=new Fixture(false,true);var after=new Fixture();var firstLanguage=new MemoryDocumentKeywordIndex();var secondLanguage=new MemoryDocumentKeywordIndex()) {
            assertThat(before.logs()).isEqualTo(after.logs());assertThat(before.plan.toolPlan()).isEqualTo(after.plan.toolPlan());assertThat(before.scope).isEqualTo(after.scope);
            var control=before.terminal(firstLanguage,bad);var intervention=after.terminal(secondLanguage,bad);
            var old=control.commitData().orElseThrow().snapshot().orElseThrow();var current=intervention.commitData().orElseThrow().snapshot().orElseThrow();
            assertThat(before.invocations).hasSize(2);assertThat(after.invocations).hasSize(8);
            assertThat(old.evidence()).noneSatisfy(e->assertThat(e.path("sourceType").asString()).isEqualTo("GIT"));
            assertThat(current.answer().path("text").asString()).contains("value == null","work.isEmpty()","사후 검증");
            System.out.println("STAGE7_FINAL_STATIC_CONTRAST="+SchemaContracts.JSON.writeValueAsString(Map.of("fixture","SYNTHETIC_HTTP_MODEL_DOUBLE_STATIC_INTENT_CONTROL","onlyControlSwitch","별도 시험 intent 이름으로 동일 정적 ToolPlan을 실행; 제품 설정·예산·모델 불변","initialLogs",before.logs(),"before",Map.of("queries",before.network,"payload",control.resultPayload(),"snapshot",old,"toolCalls",before.invocations.size()),"after",Map.of("queries",after.network,"payload",intervention.resultPayload(),"snapshot",current,"toolCalls",after.invocations.size()))));
        }
    }
    @Test void productionIncidentTaskKeepsKoreanConsumerAndVerifiedLineagesIncidentSpecific() throws Exception {
        var intent=productionIncidentIntent();assertThat(intent.taskType()).isEqualTo(TaskType.INCIDENT_ANALYSIS);
        try(var f=new Fixture(false,false,intent,true);var language=new MemoryDocumentKeywordIndex()) {
            assertThat(f.plan.definition().taskType()).isEqualTo(TaskType.INCIDENT_ANALYSIS);assertThat(f.plan.toolPlan().taskType()).isEqualTo(TaskType.INCIDENT_ANALYSIS);
            var terminal=f.terminal(language,"invalid-json");var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());var commit=terminal.commitData().orElseThrow();var snapshot=commit.snapshot().orElseThrow();String answer=payload.path("answer").path("text").asString();
            assertThat(answer).contains("오류 코드: INPUT_REQUIRED","예외 클래스: IllegalArgumentException","추적 ID: "+A,"설비 ID: EQP_A","작업 ID: WORK_B","배포 계보로 확인한 소스 커밋","이번 조회에서 새 근거를 얻지 못했습니다","정해진 범위의 후속 조사를 마쳤습니다","실제 적용 설정","플러그인 파일 식별 해시");
            assertThat(answer).doesNotContain("codes=","exceptions=","traces=","equipment=","works=","NO_NEW_EVIDENCE","INVESTIGATION_BOUNDED","logs.search:","trace.search:","git.searchCode:","effective config","plugin digest","provenance","로그 stack");
            assertThat(commit.assistantMessage().orElseThrow().contentMasked()).isEqualTo(answer);assertThat(snapshot.answer().path("text").asString()).isEqualTo(answer);assertThat(terminal.resultStatus()).isEqualTo(ResultStatus.PARTIAL);
            int code=0;for(var evidence:snapshot.evidence())if(evidence.path("sourceType").asString().equals("GIT")) {
                code++;var body=SchemaContracts.parse(evidence.path("bodyMasked").asString());boolean first=body.path("service").asString().equals("svc-a");String trace=first?A:B,repo=first?f.repoA:f.repoB,hash=(first?"a":"b").repeat(40);
                assertThat(body.path("codeRefKind").asString()).isEqualTo("DEPLOYED_SOURCE_COMMIT");assertThat(body.path("traceId").asString()).isEqualTo(trace).isNotEqualTo(UNRELATED);assertThat(body.path("namespace").asString()).isEqualTo(first?"ns-a":"ns-b");assertThat(body.path("serviceVersion").asString()).isEqualTo(first?"101":"102");assertThat(evidence.path("location").path("sourceRepo").asString()).isEqualTo(repo);assertThat(body.path("deployedSourceCommit").asString()).isEqualTo(hash);assertThat(body.path("resolvedCommit").asString()).isEqualTo(hash);
                var parent=snapshot.evidence().valueStream().filter(e->e.path("incident").path("incidentRole").asString().equals("PRIMARY")&&e.path("incident").path("incidentId").equals(evidence.path("incident").path("incidentId"))).findFirst().orElseThrow();assertThat(parent.path("location").path("app").asString()).isEqualTo(first?"svc-a":"svc-b");
            }
            assertThat(code).isPositive();
            for(var sentence:payload.path("answer").path("sentences"))if(sentence.path("text").asString().startsWith("가설:")) {
                var owners=new HashSet<String>();for(var n:sentence.path("citations"))owners.add(snapshot.evidence().get(n.asInt()-1).path("incident").path("incidentId").asString());assertThat(owners).hasSize(1);
            }
            var deployments=commit.evidence().stream().map(TerminalSpec.StoredEvidence::value).filter(e->e.deploymentRef()!=null).toList();
            assertThat(deployments).hasSize(2);for(var e:deployments){boolean first=e.traceId().equals(A);assertThat(e.traceId()).isIn(A,B);assertThat(e.deploymentRef().ref()).contains("/pipelines/"+(first?"101":"102")+"/repos/"+(first?f.repoA:f.repoB)+"/commits/"+(first?"a":"b").repeat(40));}
            assertThat(payload.path("coverage")).allSatisfy(v->{assertThat(v.path("requirement").path("factNumbers")).isNotEmpty();assertThat(v.path("requirement").path("sentenceIndexes")).isNotEmpty();assertThat(v.path("requirement").path("reasons")).anySatisfy(r->assertThat(r.asString()).isEqualTo("INCIDENT_CAUSALITY_UNVERIFIED"));});
            assertThat(snapshot.evidence()).anySatisfy(e->assertThat(e.path("incident").path("termination").toString()).contains("NO_NEW_EVIDENCE","INVESTIGATION_BOUNDED"));
            System.out.println("STAGE7_CLOSURE_VERIFIED="+SchemaContracts.JSON.writeValueAsString(Map.of("fixture","LOCAL_SYNTHETIC_HTTP_AND_MODEL_DOUBLE","configuredIntent",intent,"taskType",f.plan.definition().taskType(),"queries",f.network,"payload",payload,"assistant",commit.assistantMessage().orElseThrow(),"snapshot",snapshot,"deploymentEvidence",deployments)));
        }
    }
    @Test void productionIncidentUnknownLineagePreservesKoreanUncertaintyAndMachineContracts() throws Exception {
        try(var f=new Fixture(false,false,productionIncidentIntent(),true);var language=new MemoryDocumentKeywordIndex()) {
            f.unknownLineage=true;var terminal=f.terminal(language,"invalid-json");var payload=SchemaContracts.JSON.valueToTree(terminal.resultPayload());var commit=terminal.commitData().orElseThrow();var snapshot=commit.snapshot().orElseThrow();String answer=payload.path("answer").path("text").asString();
            assertThat(answer).contains("현재 승인 참조(당시 배포 미확인)","운영 원인 확정이 아닙니다").doesNotContain("NO_NEW_EVIDENCE","INVESTIGATION_BOUNDED","codes=","exceptions=");assertThat(commit.assistantMessage().orElseThrow().contentMasked()).isEqualTo(answer);assertThat(snapshot.answer().path("text").asString()).isEqualTo(answer);
            assertThat(snapshot.evidence()).anySatisfy(e->{assertThat(e.path("sourceType").asString()).isEqualTo("GIT");var body=SchemaContracts.parse(e.path("bodyMasked").asString());assertThat(body.path("codeRefKind").asString()).isEqualTo("CURRENT_APPROVED_REF");assertThat(body.path("deployedSourceCommit").asString()).isEqualTo("UNKNOWN");});assertThat(commit.evidence().stream().anyMatch(e->e.value().deploymentRef()!=null)).isFalse();
            System.out.println("STAGE7_CLOSURE_UNKNOWN="+SchemaContracts.JSON.writeValueAsString(Map.of("fixture","LOCAL_SYNTHETIC_HTTP_AND_MODEL_DOUBLE","taskType",f.plan.definition().taskType(),"queries",f.network,"payload",payload,"assistant",commit.assistantMessage().orElseThrow(),"snapshot",snapshot)));
        }
    }
    static ClassificationIntent productionIncidentIntent() throws Exception {
        var path=Path.of(System.getProperty("aigw.rootDir")).resolve("config/ai-gateway.yaml");var yaml=new org.yaml.snakeyaml.Yaml().load(Files.readString(path));
        var intents=SchemaContracts.JSON.valueToTree(yaml).path("ai").path("gateway").path("systems").path("TC").path("intents");
        for(var node:intents)if(node.path("id").asString().equals("incident"))return SchemaContracts.JSON.convertValue(node,ClassificationIntent.class);
        throw new AssertionError("운영 설정의 오류 조사 intent가 없습니다");
    }
    final class Fixture implements AutoCloseable {
        final List<String> network=new ArrayList<>();final List<ToolDispatcher.InvocationRecord> invocations=new ArrayList<>();
        final HttpServer server;final Clock clock=Clock.fixed(NOW,ZoneOffset.UTC);final ExpiryCheckpoint expiry=new ExpiryCheckpoint();
        List<Map<String,Object>> override;boolean outageB,revokeCode,revoked,unknownLineage,multipleVersions,foreignNamespace,followupExtra;int padding;CancellationToken.Reason stopAfterInitial;
        final Set<String> permissions;
        final VerifiedSystemScope scope;
        final CancellationToken cancellation=new CancellationToken();final ToolCallBudget calls=new ToolCallBudget();
        final GatewaySystemsProperties systems;final CapabilityRegistry registry;final WorkflowPlanBuilder builder;
        final WorkflowExecutionPlan plan;final JobContext job;final WorkflowResourceResolver resolver;
        final com.nori.ai.gateway.core.workflow.WorkflowExecutor executor;
        final String repoA,repoB;
        TerminalSpec terminal(MemoryDocumentKeywordIndex language,String model) throws Exception {
            var policy=TokenBudgetPolicy.current();var captured=new ArrayList<String>();
            // 토큰 계수도 고정 double이며 실제 tokenizer 품질/모델 성능 검증이 아닙니다.
            AnswerTokenCounting count=text->Math.max(1,text.codePointCount(0,text.length())/8);
            InferenceClient inference=new InferenceClient(){public ChatOutcome chat(CallType t,List<ChatMessage> m,int max){throw new AssertionError();}public ChatOutcome chat(CallType t,List<ChatMessage> m,int max,CancellationToken c,StructuredOutput s){captured.add(m.getLast().content());if(model.equals("CALL_FAILED"))return new CallFailed(FailureReason.TRANSPORT,"FixtureFailure",Duration.ZERO,100);if(model.equals("BUDGET_EXCEEDED"))return new BudgetExceeded(100);String body=model;if(model.equals("DOCUMENT_ONLY")){String id="";for(var fact:SchemaContracts.parse(m.getLast().content()).path("facts"))if(fact.path("sourceType").asString().equals("DOCUMENT"))id=fact.path("id").asString();assertThat(id).isNotEmpty();body=SchemaContracts.JSON.writeValueAsString(Map.of("sentences",List.of(Map.of("text","오류 조치 절차를 설명합니다.","factIds",List.of(id)))));}return new Completed(body,"stop",100,100,Duration.ZERO,100);}public List<float[]> embed(List<String> t){throw new AssertionError("실제 모델 호출 금지");}};
            var composer=new ComposerService(inference,new PromptReducer(m->100,policy),policy,count,expiry,LlmCallObserver.NONE,a->{},"안내",language);
            var inputs=new GroundingInputs(systems,registry,new ContentSanitizer(),Map.of(repoA,"22",repoB,"23"));
            var transmission=new WorkflowGrounding.TransmissionBudget(){public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h){return composer.fitsGrounded(j,u,h);}public boolean fits(JobContext j,List<EvidenceUnit> u,Optional<ClassificationService.HistoryPair> h,List<ComposerService.CoverageDigest> c){return composer.fitsGrounded(j,u,h,c);}};
            DocumentSearch search=(s,q,t,p)->{if(!scope.perm().contains("AI_DOC_READ"))throw new AssertionError("문서 조회 불필요");var location=new DocumentLocation("fixture","procedure.md","a".repeat(64),"오류 조치 절차",1,1);String body="오류 조치 절차를 설명합니다.";var child=new DocumentCorpus.Child(UUID.randomUUID(),1,location,"오류 조치 절차",body,List.of(),new float[]{1});var parent=new DocumentCorpus.Parent(UUID.randomUUID(),location,"오류 조치 절차",body,AnswerSnapshot.sha(body),List.of(child));return new DocumentSearch.Round(List.of(),List.of(new DocumentSearch.Hit(parent,child,Set.of("AI_DOC_READ"))),List.of(),List.of());};
            var grounding=new WorkflowGrounding(search,language,SearchSettings.defaults(),new EvidenceSelection(count,policy.evidenceTokens()),inputs,clock,expiry,transmission);
            var factory=mock(WorkflowResourceResolverFactory.class);when(factory.forJob(any(),any())).thenReturn(resolver);var messages=mock(MessageRepository.class);when(messages.updateResolvedTimeWindow(any(),anyString(),anyString(),any())).thenReturn(true);
            var adapter=new WorkflowExecutionAdapter(registry,builder,executor,factory,new TimeWindowResolver(),messages,expiry,new ContentSanitizer(),new TerminalOutcomeAssembler(),new ConversationSummaryBuilder(),new EvidenceAssembler(),mock(AuditRecorder.class),Optional.of(composer),new LogSummarizer(),Optional.empty(),Optional.of(grounding));
            return adapter.execute(job);
        }
        Fixture() throws Exception {this(false,false);}
        Fixture(boolean withDocument) throws Exception {this(withDocument,false);}
        Fixture(boolean withDocument,boolean staticControl) throws Exception {
            this(withDocument,staticControl,null,false);
        }
        Fixture(boolean withDocument,boolean staticControl,ClassificationIntent productionIntent,boolean verifiedLineage) throws Exception {
            repoA=verifiedLineage?"nori-repo-a":"repo-a";repoB=verifiedLineage?"nori-repo-b":"repo-b";
            permissions=withDocument?Set.of("AI_LOG_READ","AI_TRACE_READ","AI_CODE_READ","AI_DOC_READ"):Set.of("AI_LOG_READ","AI_TRACE_READ","AI_CODE_READ");
            scope=new VerifiedSystemScope(OwnerSystem.TC,"service",new ActorRef("actor"),"actor",permissions,"a".repeat(64),NOW.minusSeconds(1),NOW.plusSeconds(180),"job");
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{
                String uri=exchange.getRequestURI().toString();network.add(uri);String path=exchange.getRequestURI().getPath();var q=query(exchange.getRequestURI());Object body;
                if(path.equals("/api/traces/"+B)&&outageB){try{exchange.sendResponseHeaders(503,-1);}finally{exchange.close();}return;}
                if(path.equals("/api/traces/"+B)&&revokeCode)revoked=true;
                if(path.contains("query_range")) {
                    var streams=new ArrayList<Object>();for(var row:logs()) {
                        String ns=(String)row.get("namespace"),app=(String)row.get("app"),text=(String)row.get("text");String search=q.getOrDefault("query","");
                        if(!search.contains("app=\""+app+"\"")||!search.contains("namespace=\""+ns+"\""))continue;
                        if(search.contains("|=")&&!search.contains(text.contains(A)?A:B)&&!search.contains(text.contains(A)?"INPUT_REQUIRED":"WORK_EMPTY"))continue;
                        streams.add(Map.of("stream",Map.of("app",app,"namespace",ns),"values",List.of(List.of(SourceHttpClient.nanos(EVENT),text))));
                        if(followupExtra&&search.contains("|=")&&app.equals("svc-a"))streams.add(Map.of("stream",Map.of("app",app,"namespace",ns),"values",List.of(List.of(SourceHttpClient.nanos(EVENT.plusNanos(1)),"ERROR traceId="+A+" newly-observed"))));
                    }
                    body=Map.of("status","success","data",Map.of("resultType","streams","result",streams));
                } else if(path.equals("/api/search"))body=Map.of("traces",List.of(Map.of("traceID",UNRELATED)));
                else if(path.startsWith("/api/traces/")) {
                    String id=path.substring(path.lastIndexOf('/')+1),service=id.equals(B)?"svc-b":"svc-a",ns=id.equals(B)?"ns-b":"ns-a",version=id.equals(B)?"102":"101";
                    var batches=new ArrayList<Object>();batches.add(batch(id,service,foreignNamespace&&id.equals(A)?"foreign":ns,version));if(multipleVersions&&id.equals(A))batches.add(batch(id,service,ns,"103"));body=Map.of("batches",batches);
                } else if(path.contains("/pipelines/"))body=List.of(Map.of("id",1,"name","package","status",unknownLineage?"failed":"success"));
                else if(path.endsWith("/trace"))body="sibling "+(path.contains("/11/")?repoA+" @ "+"a".repeat(40):repoB+" @ "+"b".repeat(40))+"\n";
                else if(path.contains("/commits/"))body=Map.of("id",path.contains("/22/")?"a".repeat(40):"b".repeat(40));
                else if(path.contains("/repository/files/"))body=Map.of("file_path",path.contains("/22/")?"src/RequiredInput.java":"src/EmptyWork.java","encoding","base64","commit_id",path.contains("/22/")?"a".repeat(40):"b".repeat(40),"content",Base64.getEncoder().encodeToString((("// 통제용 줄 채움\n").repeat(padding)+(path.contains("/22/")?CODE_A:CODE_B)).getBytes(StandardCharsets.UTF_8)));
                else if(path.contains("/search"))body=path.contains("/22/")&&q.getOrDefault("search","").matches(".*(?:INPUT_REQUIRED|RequiredInput|IllegalArgumentException).*")?List.of(Map.of("path","src/RequiredInput.java","data",CODE_A,"startline",padding+1)):path.contains("/23/")&&q.getOrDefault("search","").matches(".*(?:WORK_EMPTY|EmptyWork|IllegalStateException).*")?List.of(Map.of("path","src/EmptyWork.java","data",CODE_B,"startline",padding+1)):List.of();
                else body=List.of();
                byte[] bytes=(body instanceof String text?text:SchemaContracts.JSON.writeValueAsString(body)).getBytes(StandardCharsets.UTF_8);
                try{exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}
            });server.start();
            var config=new GatewaySystemsProperties.SystemConfig("fixture","digest","jwks",null,null,List.of(),List.of(),List.of(new GatewaySystemsProperties.App("svc-a","ns-a",List.of("AI_LOG_READ")),new GatewaySystemsProperties.App("svc-b","ns-b",List.of("AI_LOG_READ"))),List.of(new GatewaySystemsProperties.Repository("22","main","src",List.of("AI_CODE_READ")),new GatewaySystemsProperties.Repository("23","main","src",List.of("AI_CODE_READ"))),List.of(new GatewaySystemsProperties.Trace("svc-a","ns-a",List.of("AI_TRACE_READ")),new GatewaySystemsProperties.Trace("svc-b","ns-b",List.of("AI_TRACE_READ"))),"REVIEW",Map.of());
            systems=new GatewaySystemsProperties(Map.of("TC",config));var versions=new ContractVersionPolicy();registry=new CapabilityRegistry(SystemTools.manifests(systems),Set.of(ImplementationPhase.PHASE_1),versions);
            var mappings=new HashMap<String,SourcePermissionMap.Entry>();for(var m:SystemTools.manifests(systems))mappings.put(m.sourceAllowlistRef(),new SourcePermissionMap.Entry(Set.copyOf(m.requiredPermission()),false));
            var authorization=new SourceAuthorizationStep(new SourcePermissionMap(mappings),(source,s)->revoked&&source.endsWith("git.searchCode"));var access=new SourceReadAccess(authorization,clock);
            URI base=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            var logs=new LokiLogConnector(new SourceHttpClient(base,"loki",SourceObservability.noop()),access,ignored->Optional.of(new com.nori.ai.gateway.core.port.SourceRetentionReader.VerifiedOldest(NOW.minusSeconds(3600),NOW)),new LokiProperties(),clock);
            var tempo=new TempoTraceConnector(new SourceHttpClient(base,"tempo",SourceObservability.noop()),access);
            var repos=List.of(new GitLabSourcePolicy.Repository(22,repoA,Set.of("main"),Set.of("src"),"fixture"),new GitLabSourcePolicy.Repository(23,repoB,Set.of("main"),Set.of("src"),"fixture"));
            var lineage=List.of(new GitLabSourcePolicy.LineageEntry("svc-a",11,"package",repoA,22,"SIBLING_CLONE_LOG","fixture"),new GitLabSourcePolicy.LineageEntry("svc-b",12,"package",repoB,23,"SIBLING_CLONE_LOG","fixture"));
            var policy=new GitLabSourcePolicy(repos,lineage);Path token=directory.resolve("fixture-read-token");Files.writeString(token,"fixture");var http=new SourceHttpClient(base,"gitlab",SourceObservability.noop());
            var git=new GitLabCodeConnector(http,access,policy,new GitLabReadTokenFile(token));var reader=new GitLabPipelineLineageReader(http,access,policy,new GitLabReadTokenFile(token));
            var beans=new StaticListableBeanFactory(Map.of("logs",logs,"tempo",tempo,"git",git,"lineage",reader,"scopes",new DirectSourceToolExecutor.GitExecutionScopes(repos,lineage)));
            var tools=new ArrayList<ToolExecutor>();for(var kind:List.of(ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT))tools.add(new DirectSourceToolExecutor(kind,beans.getBeanProvider(LokiLogConnector.class),beans.getBeanProvider(TempoTraceConnector.class),beans.getBeanProvider(GitLabCodeConnector.class),beans.getBeanProvider(DirectSourceToolExecutor.GitExecutionScopes.class),clock,new LokiProperties(),new DeploymentEvidenceResolver(beans.getBeanProvider(GitLabPipelineLineageReader.class)),Optional.empty(),systems));
            resolver=new WorkflowResourceResolver(){public Lookup lookup(ResourceRef ref,VerifiedSystemScope s){throw new AssertionError("설비 조회 불필요");}public SourceBinding source(CapabilityManifest m,VerifiedSystemScope s){return new SourceBinding(s.boundSystem(),m.sourceAllowlistRef(),true);}public ZoneId timezone(VerifiedSystemScope s){return ZoneOffset.UTC;}public DelegatedCall delegatedCall(){return new DelegatedCall("actor","d".repeat(22));}public void beforeRead(){if(stopAfterInitial!=null&&invocations.size()>=2){if(stopAfterInitial==CancellationToken.Reason.TIMEOUT){cancellation.deadline(NOW,clock);cancellation.remaining(Duration.ofSeconds(30));}else cancellation.signal(stopAfterInitial);}expiry.assertLive(cancellation);}public CancellationToken cancellation(){return cancellation;}};
            var validator=new PlanValidator(registry,new PlanInjectionSeam.NoOp(),clock,12,12);var dispatcher=new ToolDispatcher(registry,validator,new ToolResultContractValidator(versions),new DispatchInjectionSeam.NoOp(),tools,clock);
            var cache=mock(ToolResultCache.class);when(cache.find(any(),any(),any(),any(),any())).thenReturn(Optional.empty());
            var recorder=new com.nori.ai.gateway.core.workflow.WorkflowExecutor.ExecutionRecorder(){public void record(JobContext j,ToolDispatcher.InvocationRecord i){invocations.add(i);}public void blocked(JobContext j,String c,ResultStatus s,Optional<ExecutionContext.DispatchTrace> t){}};
            executor=new com.nori.ai.gateway.core.workflow.WorkflowExecutor(registry,validator,dispatcher,authorization,expiry,clock,cache,new BlockBuilder(new UiSchemaValidator()),recorder,new LogSummarizer(),new GeneralQueryHelpBuilder());
            String question="어제 오류를 모두 확인하고 코드 조건과 조치 방법을 보고해 주세요.";
            String incidentIntent=staticControl?"staticIncident":"incident";
            var needs=new ArrayList<Classification.Need>();needs.add(new Classification.Need(incidentIntent,null,question));if(withDocument){String guide="오류 조치 절차를 설명해 주세요.";needs.add(new Classification.Need("errorHowto",null,guide));question+=" "+guide;}
            var task=productionIntent==null?TaskType.LIVE_QUERY:productionIntent.taskType();
            var classified=new Classification(task,List.of(),List.of(),Map.of("from",NOW.minusSeconds(3600).toString(),"to",NOW.toString()),question,question,Optional.empty(),needs);
            job=new JobContext("job","conversation",scope,"d".repeat(22),cancellation,InferenceMode.ENABLED,classified.jobClassification(),new JobRequestInput("m",1,question,Map.of("context",Map.of("timezone","UTC","referenceTime",NOW.toString()))));
            var intents=new ArrayList<ClassificationIntent>();intents.add(productionIntent==null?new ClassificationIntent(incidentIntent,"오류 조사",List.of("logs.search","trace.search"),false,ClassificationIntent.PeriodRequirement.REQUIRED,task,false,false,null):productionIntent);if(withDocument)intents.add(new ClassificationIntent("errorHowto","오류 조치 절차",List.of(),false,ClassificationIntent.PeriodRequirement.NONE,TaskType.KNOWLEDGE_QUERY,true,false,null,List.of("procedure.md"),"오류 조치 절차",false));
            builder=new WorkflowPlanBuilder(registry,intents);
            var definition=builder.definition(job);plan=builder.build(definition,registry.view(scope),job,Map.of("from",NOW.minusSeconds(3600).toString(),"to",NOW.toString()));
        }
        List<Map<String,Object>> logs(){return override!=null?override:List.of(Map.of("app","svc-a","namespace","ns-a","occurredAt",EVENT.toString(),"text","ERROR code=INPUT_REQUIRED exception=IllegalArgumentException logger=com.fixture.RequiredInput traceId="+A+" eqpId=EQP_A at com.fixture.RequiredInput.accept(RequiredInput.java:1)"),Map.of("app","svc-b","namespace","ns-b","occurredAt",EVENT.toString(),"text","ERROR code=WORK_EMPTY exception=IllegalStateException logger=com.fixture.EmptyWork traceId="+B+" workId=WORK_B at com.fixture.EmptyWork.accept(EmptyWork.java:1)"));}
        @Override public void close(){server.stop(0);}
    }
    static Map<String,Object> attr(String k,String v){return Map.of("key",k,"value",Map.of("stringValue",v));}
    static Map<String,Object> batch(String id,String service,String ns,String version){return Map.of("resource",Map.of("attributes",List.of(attr("service.name",service),attr("k8s.namespace.name",ns),attr("service.version",version))),"scopeSpans",List.of(Map.of("spans",List.of(Map.of("spanId",id.substring(0,16),"name","accept","startTimeUnixNano",SourceHttpClient.nanos(EVENT),"endTimeUnixNano",SourceHttpClient.nanos(EVENT.plusSeconds(1)))))));}
    static Map<String,String> query(URI uri){var result=new HashMap<String,String>();if(uri.getRawQuery()!=null)for(String entry:uri.getRawQuery().split("&")){var p=entry.split("=",2);result.put(URLDecoder.decode(p[0],StandardCharsets.UTF_8),URLDecoder.decode(p[1],StandardCharsets.UTF_8));}return result;}
}
