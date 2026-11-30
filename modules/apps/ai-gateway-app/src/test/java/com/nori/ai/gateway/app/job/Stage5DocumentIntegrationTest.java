package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.scope.*;
import com.nori.ai.gateway.core.workflow.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class Stage5DocumentIntegrationTest {
    static VerifiedSystemScope scope(Set<String> permissions){return new VerifiedSystemScope(OwnerSystem.TC,"fixture",new ActorRef("7"),"7",permissions,"pdg",Instant.EPOCH,Instant.parse("2099-01-01T00:00:00Z"),"stage5");}
    private final Path root=Path.of(System.getProperty("aigw.rootDir","../../..")).toAbsolutePath().normalize();
    @Test void actualDocumentsParseSynchronizeSearchAndSelectWithOriginalRevisionAndPermissions() throws Exception {
        var scope=scope(Set.of("AI_DOC_READ"));
        try(var fixture=new Stage5DocumentFixture(root,scope)) {
            assertThat(fixture.bundle.documents()).hasSize(8).allSatisfy(doc->{assertThat(doc.issues()).as(doc.objectKey()).isEmpty();assertThat(doc.parents()).isNotEmpty();});
            var observations=new ArrayList<Object>();
            for(String query:List.of("root 모델 새로 등록 Create", "모델 Check Out 편집 Check In", "SERVER 배포 LOCAL Deploy", "데모 모두 연결 설비만 MES만 연결", "MODEL_WRITE 권한")) {
                var found=fixture.search.search(scope,query,List.of(),SearchSettings.defaults());
                assertThat(found.keyword()).as(query).isNotEmpty();
                var selection=new EvidenceSelection(text->text.length(),100000).select(List.of(found),List.of(),SearchSettings.defaults());
                assertThat(selection.units()).isNotEmpty().allSatisfy(unit->{assertThat(unit.permissions()).containsExactly("AI_DOC_READ");assertThat(unit.location().path("revision").asString()).hasSize(64);});
                observations.add(Map.of("query",query,"found",found,"selected",SchemaContracts.JSON.readTree(selection.json())));
            }
            var denied=fixture.search.search(scope(Set.of()),"모델 생성 배포",List.of(),SearchSettings.defaults());
            assertThat(denied.keyword()).isEmpty();assertThat(denied.semantic()).isEmpty();assertThat(denied.identifier()).isEmpty();
            String output=System.getenv("AIGW_STAGE5_OUTPUT");
            if(output!=null){var dir=Path.of(output);Files.createDirectories(dir);Files.writeString(dir.resolve("document-path.json"),SchemaContracts.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("bundle",fixture.bundle,"searches",observations)),StandardOpenOption.CREATE_NEW);}
        }
    }
    @Test void stateReaderRejectsStaleDeletedAndPermissionDeniedDocumentsAfterTheSameProducerRebuild() throws Exception {
        var scope=scope(Set.of("AI_DOC_READ"));
        try(var fixture=new Stage5DocumentFixture(root,scope)) {
            var doc=fixture.bundle.documents().getFirst();var key=DocumentReferences.key(OwnerSystem.TC,doc.parents().getFirst().location());
            assertThat(fixture.index.states(Set.of("AI_DOC_READ"),Set.of(key)).get(key)).isEqualTo(KnowledgeDocumentStateReader.State.AVAILABLE);
            assertThat(fixture.index.states(Set.of(),Set.of(key)).get(key)).isEqualTo(KnowledgeDocumentStateReader.State.UNAVAILABLE);
            var original=fixture.objects.get(doc.objectKey());var changed=new String(original,java.nio.charset.StandardCharsets.UTF_8)+"\n## 회귀 revision 확인\n새 문서 판본입니다.\n";
            fixture.objects.put(doc.objectKey(),changed.getBytes(java.nio.charset.StandardCharsets.UTF_8));fixture.synchronize();
            assertThat(fixture.index.states(Set.of("AI_DOC_READ"),Set.of(key)).get(key)).isEqualTo(KnowledgeDocumentStateReader.State.UNAVAILABLE);
            var current=fixture.bundle.documents().stream().filter(d->d.objectKey().equals(doc.objectKey())).findFirst().orElseThrow();
            var next=DocumentReferences.key(OwnerSystem.TC,current.parents().getFirst().location());
            assertThat(fixture.index.states(Set.of("AI_DOC_READ"),Set.of(next)).get(next)).isEqualTo(KnowledgeDocumentStateReader.State.AVAILABLE);
            fixture.objects.remove(doc.objectKey());fixture.synchronize();
            assertThat(fixture.index.states(Set.of("AI_DOC_READ"),Set.of(next)).get(next)).isEqualTo(KnowledgeDocumentStateReader.State.UNAVAILABLE);
        }
    }
    @Test void scopedHowtoSourcesAreFilteredBeforeRankingAndBalancedAcrossThreeRequirements() throws Exception {
        var scope=scope(Set.of("AI_DOC_READ"));
        var groups=List.of(List.of("00.rag/user/model-registration-and-branching.md"),List.of("00.rag/user/model-details-and-flow-editing.md"),List.of("00.rag/user/deployment-workflow.md"));
        var allowed=new HashSet<String>();groups.forEach(allowed::addAll);
        try(var fixture=new Stage5DocumentFixture(root,scope)) {
            var round=fixture.search.search(scope,"모델 생성 edit 배포 방법","모델 생성 edit 배포 방법",List.of(),SearchSettings.defaults(),allowed);
            assertThat(round.keyword()).isNotEmpty().allSatisfy(hit->assertThat(allowed).contains(hit.child().location().objectKey()));
            String question="모델 생성, edit, 배포 방법을 알려줘";
            var plan=new Stage5QueryContractTest().plan(question,"{\"needs\":[{\"intent\":\"modelCreateHowto\",\"subject\":null,\"request\":\"모델 생성\"},{\"intent\":\"modelEditHowto\",\"subject\":null,\"request\":\"edit\"},{\"intent\":\"modelDeployHowto\",\"subject\":null,\"request\":\"배포 방법을 알려줘\"}]}",scope.perm());
            var input=new com.nori.ai.gateway.core.job.JobRequestInput("m",1,question,Map.of());
            var job=new com.nori.ai.gateway.core.job.JobContext(scope.requestId(),"conversation",scope,"fixture",new com.nori.ai.gateway.core.job.CancellationToken(),com.nori.ai.gateway.core.job.InferenceMode.ENABLED,Map.of("taskType","KNOWLEDGE_QUERY","targets",List.of()),input);
            var inputs=new WorkflowGrounding.Inputs(){public WorkflowGrounding.SourceUnits collect(com.nori.ai.gateway.core.job.JobContext j,WorkflowExecutionPlan p,WorkflowOutcome o){return new WorkflowGrounding.SourceUnits(List.of(),Set.of());}public Map<String,String> glossary(com.nori.ai.gateway.core.job.JobContext j){return Map.of();}};
            var grounding=new WorkflowGrounding(fixture.search,fixture.index,SearchSettings.defaults(),new EvidenceSelection(String::length,100000),inputs,java.time.Clock.systemUTC(),new com.nori.ai.gateway.core.expiry.ExpiryCheckpoint());
            var outcome=new WorkflowOutcome(List.of(),List.of(),List.of(),new ResultSourceDeps(List.of(),List.of()),List.of(),List.of(),Optional.empty());
            var prepared=grounding.prepare(job,plan,outcome,new ToolCallBudget());
            assertThat(prepared.selected().units().stream().map(unit->unit.location().path("objectKey").asString()).distinct()).containsAll(allowed);
            assertThat(prepared.selected().units()).anySatisfy(unit->assertThat(unit.location().path("section").asString()).isEqualTo("root 모델을 새로 등록하기"));
            assertThat(prepared.selected().units()).anySatisfy(unit->{assertThat(unit.location().path("section").asString()).isEqualTo("모델 서버 배포 절차 개요");assertThat(unit.values().path("documentGuideExcerpt").asBoolean()).isTrue();assertThat(unit.body()).contains("선택에 추가","설정 및 배포","시나리오 선택","SERVER","READY","대상별 진행 현황","PARTIAL_FAILED","필수 선행 단계가 아니");});
            assertThat(prepared.outcome().stages()).hasSizeBetween(1,2);
            String demoQuestion="데모 진행방법과 모드별 동작원리를 알려줘";
            var demoPlan=new Stage5QueryContractTest().plan(demoQuestion,"{\"needs\":[{\"intent\":\"demoHowto\",\"subject\":null,\"request\":\"데모 진행방법과 모드별 동작원리를 알려줘\"}]}",scope.perm());
            var demoJob=new com.nori.ai.gateway.core.job.JobContext(scope.requestId(),"conversation",scope,"fixture",new com.nori.ai.gateway.core.job.CancellationToken(),com.nori.ai.gateway.core.job.InferenceMode.ENABLED,Map.of("taskType","KNOWLEDGE_QUERY","targets",List.of()),new com.nori.ai.gateway.core.job.JobRequestInput("m",1,demoQuestion,Map.of()));
            var demo=grounding.prepare(demoJob,demoPlan,outcome,new ToolCallBudget());
            assertThat(demo.selected().units()).anySatisfy(unit->{assertThat(unit.location().path("section").asString()).isEqualTo("데모 시작·반복·종료 절차 개요");assertThat(unit.body()).contains("중지할 때까지 반복","한 번씩","전체 종료","다른 설비는 계속","현재 상태","종료 요청에 실패");});
            String output=System.getenv("AIGW_STAGE5_OUTPUT");if(output!=null){Files.createDirectories(Path.of(output));Files.writeString(Path.of(output,"howto-selection.json"),SchemaContracts.JSON.writeValueAsString(Map.of("modelHowto",prepared.selected(),"demoHowto",demo.selected())),StandardOpenOption.CREATE_NEW);}
            var denied=fixture.search.search(scope(Set.of()),"모델 생성","모델 생성",List.of(),SearchSettings.defaults(),allowed);
            assertThat(denied.keyword()).isEmpty();assertThat(denied.semantic()).isEmpty();
        }
    }
}
