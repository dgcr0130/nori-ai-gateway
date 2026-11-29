package com.nori.ai.gateway.app.web;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.nori.ai.gateway.core.port.ToolCallGate;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

class ToolCallControlControllerTest {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static String body(){return JSON.writeValueAsString(Map.of("version","1","systemId","TC","requestId",UUID.randomUUID().toString(),"calls",List.of(Map.of("id",UUID.randomUUID().toString(),"ticket","t".repeat(43),"bodySha256","a".repeat(64),"claim",UUID.randomUUID().toString(),"start",true,"deadline",java.time.Instant.now().plusSeconds(10).toString()))));}
    private MockHttpServletRequest request(byte[] bytes){var request=new MockHttpServletRequest("POST",ToolCallControlController.PATH);request.setContentType("application/json;charset=UTF-8");request.addHeader("Authorization","Bearer fixture-credential");request.setContent(bytes);return request;}
    @Test void malformedBoundaryNeverCallsGateAndTransientFailureRemainsDistinct()throws Exception{
        var gate=mock(ToolCallGate.class);var controller=new ToolCallControlController(gate);String valid=body();
        for(byte[] bytes:List.of("{}".getBytes(StandardCharsets.UTF_8),valid.replace("\"version\":\"1\"","\"version\":1").getBytes(StandardCharsets.UTF_8),valid.replace("\"version\":\"1\"","\"version\":\"1\",\"version\":\"1\"").getBytes(StandardCharsets.UTF_8),(valid+" {}").getBytes(StandardCharsets.UTF_8),new byte[]{(byte)0xc3,0x28},new byte[65537],valid.replace("t".repeat(43),"bad").getBytes(StandardCharsets.UTF_8))){assertThat(controller.control(request(bytes)).getStatusCode().value()).isEqualTo(400);}
        var wrong=request(valid.getBytes(StandardCharsets.UTF_8));wrong.setContentType("text/plain");assertThat(controller.control(wrong).getStatusCode().value()).isEqualTo(400);verifyNoInteractions(gate);
        var missing=request(valid.getBytes(StandardCharsets.UTF_8));missing.removeHeader("Authorization");assertThat(controller.control(missing).getStatusCode().value()).isEqualTo(401);
        when(gate.control(anyString(),anyString(),anyList())).thenThrow(new IllegalStateException("DB unavailable"));assertThat(controller.control(request(valid.getBytes(StandardCharsets.UTF_8))).getStatusCode().value()).isEqualTo(503);
    }
    @Test void duplicateIdsOversizedBatchAndNoncanonicalUuidAreRejected()throws Exception{
        var gate=mock(ToolCallGate.class);var controller=new ToolCallControlController(gate);var root=JSON.readTree(body()).deepCopy();var calls=(tools.jackson.databind.node.ArrayNode)root.get("calls");calls.add(calls.get(0));
        assertThat(controller.control(request(JSON.writeValueAsBytes(root))).getStatusCode().value()).isEqualTo(400);
        calls.removeAll();for(int i=0;i<171;i++)calls.add(JSON.readTree(body()).get("calls").get(0));assertThat(controller.control(request(JSON.writeValueAsBytes(root))).getStatusCode().value()).isEqualTo(400);
        var value=body().replaceFirst("[0-9a-f]{8}-[0-9a-f]{4}","0-0");assertThat(controller.control(request(value.getBytes(StandardCharsets.UTF_8))).getStatusCode().value()).isEqualTo(400);var badEnd=JSON.readTree(body());var invalid=(tools.jackson.databind.node.ObjectNode)badEnd.get("calls").get(0);
        invalid.put("deadline","not-a-time");assertThat(controller.control(request(JSON.writeValueAsBytes(badEnd))).getStatusCode().value()).isEqualTo(400);
        invalid.put("deadline",1);assertThat(controller.control(request(JSON.writeValueAsBytes(badEnd))).getStatusCode().value()).isEqualTo(400);verifyNoInteractions(gate);
    }
}
