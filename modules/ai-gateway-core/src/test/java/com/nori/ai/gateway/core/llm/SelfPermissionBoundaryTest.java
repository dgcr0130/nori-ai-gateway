package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** P01의 실제 잘못된 생성 원문은 고치지 않고 생산자 한도 이내의 경계만 바꿉니다. */
class SelfPermissionBoundaryTest {
    private static final String AT="2026-11-26T05:00:00Z";
    private String raw() throws Exception {
        try(var in=getClass().getResourceAsStream("/fixtures/requirement-coverage/stage5-unsafe-permissions-response.json")){
            return SchemaContracts.JSON.readTree(in).path("response").path("content").asString();
        }
    }
    private EvidenceUnit own(String ref,tools.jackson.databind.JsonNode values,String text) {
        var loc=SchemaContracts.JSON.createObjectNode().put("toolId","tc.auth.myPermissions").put("ref",ref).put("actorSubject","7").put("accessScope","AUTHENTICATED_SELF").put("observedAt",AT);
        return new EvidenceUnit("SYSTEM",null,loc,"",text,List.of(),"PARTIAL",AT,List.of("sessionValidityAtObservation"),SchemaContracts.JSON.createObjectNode(),List.of(),List.of()).withValues(values).withStepId("call-1");
    }
    private List<EvidenceUnit> units(String mode) throws Exception {
        final tools.jackson.databind.JsonNode actual;
        try(var in=getClass().getResourceAsStream("/fixtures/requirement-coverage/stage5-unsafe-permissions-evidence.json")){actual=SchemaContracts.JSON.readTree(in);}
        var values=SchemaContracts.JSON.createObjectNode().put("subject","7");var codes=values.putArray("permissionCodes");codes.add("EQP_READ").add("MODEL_WRITE");
        if(mode.equals("longCodes"))for(int i=0;i<22;i++)codes.add("P"+i+"_"+"A".repeat(60));
        values.put("sessionVerification","원래 세션 재확인 불가");
        var result=new ArrayList<EvidenceUnit>();result.add(own("actor:7",values,actual.get(0).path("bodyMasked").asString()));
        // 일반 문서를 생성 원문으로 꾸미지 않고 당시 실제 선택된 6개 본문·revision·인용 번호를 그대로 사용합니다.
        for(int i=1;i<actual.size();i++){var row=actual.get(i);result.add(new EvidenceUnit("DOCUMENT","d"+i,row.path("location"),"일반 권한 설명",row.path("bodyMasked").asString(),List.of("AI_DOC_READ"),"SUCCESS",null,List.of(),SchemaContracts.JSON.createObjectNode(),List.of(),List.of()));}
        var doc=result.get(1);
        int count=mode.equals("manyDefinitions")?38:mode.equals("tokenLimit")?12:5;
        for(int i=0;i<count;i++) {
            String description=mode.equals("tokenLimit")?"설비 조회 ".repeat(30):mode.equals("recheck")?"조회\n줄바꿈":"설비 조회";
            String resource=mode.equals("manyDefinitions")?"/api/eqp/"+i:"/api/eqp";
            var definition=SchemaContracts.JSON.createObjectNode().put("subject","7").put("permCode","EQP_READ").put("description",description).put("resource",resource).put("httpMethod","GET");
            result.add(own("actor:7:permission:"+i,definition,"EQP_READ "+description+" "+resource+" GET"));
        }
        if(Set.of("denied","unavailable","missing","legacyDenied").contains(mode))for(int i=0;i<result.size();i++)if(result.get(i).sourceType().equals("SYSTEM"))result.set(i,doc);
        if(mode.equals("revoked")){var next=values.deepCopy();((tools.jackson.databind.node.ObjectNode)next).putArray("permissionCodes").add("EQP_READ");result.set(0,own("actor:7",next,"EQP_READ"));}
        if(mode.equals("foreignActor")){var next=values.deepCopy();((tools.jackson.databind.node.ObjectNode)next).put("subject","other");result.set(0,own("actor:other",next,"EQP_READ MODEL_WRITE"));}
        if(mode.equals("definitionOnly"))result.set(0,doc);
        return result;
    }
    @Test void noProjectionBoundaryMayReturnTheOriginalReadToWriteClaim() throws Exception {
        var failures=new ArrayList<String>();
        for(String mode:List.of("manyDefinitions","longCodes","tokenLimit","recheck","denied","unavailable","missing","revoked","foreignActor","definitionOnly","legacy","legacyDenied")) {
            var units=units(mode);var original=new FactCheck(text->List.of()).evaluate(raw(),units,List.of(),reason->{});
            assertThat(original.sentences()).as("기존 FactCheck를 통과한 P01 원문: "+mode).hasSize(1);
            var helper=new GroundedCompositionTest();var base=helper.job("현재 내가 가진 권한과 할 수 있는 작업을 알려줘");
            var scope=new com.nori.ai.gateway.core.scope.VerifiedSystemScope(com.nori.ai.gateway.core.scope.OwnerSystem.TC,"fixture",new com.nori.ai.gateway.core.scope.ActorRef("7"),"7",Set.of("EQP_READ","AI_DOC_READ"),"pdg",java.time.Instant.parse("2026-11-26T05:00:00Z"),java.time.Instant.parse("2099-01-01T00:00:00Z"),base.jobId());
            Map<String,Object> classification=mode.startsWith("legacy")?Map.of("toolCalls",List.of(new Classification.ToolCall("tc.auth.myPermissions",SchemaContracts.JSON.createObjectNode()))):Map.of("needs",List.of(new Classification.Need("myPermissions",null,base.requestInput().maskedQuestion())));
            var job=new JobContext(base.jobId(),base.conversationId(),scope,base.delegation(),base.cancellation(),base.inferenceMode(),classification,base.requestInput());
            var method=ComposerService.class.getDeclaredMethod("selfPermissionFields",JobContext.class,ComposerService.Input.class,List.class,FactCheck.Checked.class);method.setAccessible(true);
            // 다수 정의는 서로 다른 API 원천이며, 문장 한도와 토큰 한도를 독립적으로 반증합니다.
            AnswerTokenCounting counting=mode.equals("manyDefinitions")?text->1:LlmTestSupport.CODEPOINTS;
            var checked=(FactCheck.Checked)method.invoke(helper.service(raw(),counting),job,GroundedCompositionTest.input(base.requestInput().maskedQuestion(),units,Optional.empty(),List.of()),units,original);
            if(mode.equals("manyDefinitions")) {
                assertThat(units.stream().filter(u->u.sourceType().equals("SYSTEM")).count()).isEqualTo(39);
                assertThat(checked.sentences()).hasSize(20);assertThat(checked.removed()).isTrue();
            }
            String text=GroundedAnswerAssembly.assemble(checked,units,Map.of(),Set.of()).text();
            String output=System.getenv("AIGW_STAGE5_SELF_OUTPUT");if(output!=null){Files.createDirectories(Path.of(output));Files.writeString(Path.of(output,mode+".json"),SchemaContracts.JSON.writeValueAsString(Map.of("mode",mode,"original",original,"checked",checked,"body",text)),StandardOpenOption.CREATE_NEW);}
            if(text.contains("관련 명령, 파라미터 변경"))failures.add(mode);
            if(Set.of("manyDefinitions","longCodes","tokenLimit","recheck","legacy").contains(mode))assertThat(text).contains("EQP_READ");
            if(Set.of("denied","unavailable","missing","foreignActor","definitionOnly","legacyDenied").contains(mode))assertThat(text).doesNotContain("본인 실효 권한:","MODEL_WRITE");
            if(mode.equals("revoked"))assertThat(text).contains("EQP_READ").doesNotContain("MODEL_WRITE");
        }
        assertThat(failures).as("원래 READ→변경 작업 문장으로 복귀한 경계").isEmpty();
    }
}
