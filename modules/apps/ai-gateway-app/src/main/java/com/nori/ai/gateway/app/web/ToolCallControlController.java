package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.core.port.ToolCallGate;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 업무 인자·권한을 재해석하지 않고 저장된 호출 capability와 원래 담당 시도만 확인합니다. */
@RestController
public final class ToolCallControlController {
    public static final String PATH="/internal/ai/v1/calls/control";
    private static final int MAX_BYTES=65536,MAX_BATCH=170;
    private static final JsonMapper JSON=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public record ControlResponse(String version,String requestId,List<ToolCallGate.Decision> decisions){@Override public String toString(){return "ToolCallControlResponse[보호됨]";}}
    private final ToolCallGate gate;
    public ToolCallControlController(ToolCallGate gate){this.gate=gate;}
    @PostMapping(PATH) public ResponseEntity<?> control(HttpServletRequest request)throws IOException{
        var auth=Collections.list(request.getHeaders("Authorization"));
        if(auth.size()!=1||!auth.getFirst().matches("Bearer [^\\s]+"))return ResponseEntity.status(401).build();
        final String system,requestId;final List<ToolCallGate.Probe> probes=new ArrayList<>();
        try{
            String type=request.getContentType();if(type==null||!type.split(";",2)[0].strip().equalsIgnoreCase("application/json"))throw new IllegalArgumentException();
            byte[] bytes=request.getInputStream().readNBytes(MAX_BYTES+1);if(bytes.length>MAX_BYTES)throw new IllegalArgumentException();
            String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            var body=JSON.readTree(text);
            fields(body,Set.of("version","systemId","requestId","calls"));
            if(!string(body,"version").equals("1"))throw new IllegalArgumentException();
            system=string(body,"systemId");if(!system.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))throw new IllegalArgumentException();
            requestId=uuid(string(body,"requestId")).toString();var calls=body.get("calls");
            if(!calls.isArray()||calls.isEmpty()||calls.size()>MAX_BATCH)throw new IllegalArgumentException();
            var seen=new HashSet<UUID>();
            for(var call:calls){
                fields(call,Set.of("id","ticket","bodySha256","claim","start","deadline"));
                UUID id=uuid(string(call,"id"));String ticket=string(call,"ticket"),hash=string(call,"bodySha256");
                if(!seen.add(id)||!ticket.matches("[A-Za-z0-9_-]{43}")||!hash.matches("[0-9a-f]{64}")||!call.get("start").isBoolean())throw new IllegalArgumentException();
                String end=string(call,"deadline");if(!end.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z"))throw new IllegalArgumentException();
                probes.add(new ToolCallGate.Probe(id,ticket,hash,uuid(string(call,"claim")),call.get("start").asBoolean(),java.time.Instant.parse(end)));
            }
        }catch(java.nio.charset.CharacterCodingException|tools.jackson.core.JacksonException|IllegalArgumentException|java.time.DateTimeException invalid){return ResponseEntity.badRequest().header("Cache-Control","no-store").build();}
        try{
            var decisions=gate.control(system,auth.getFirst().substring(7),probes);
            return ResponseEntity.ok().header("Cache-Control","no-store").body(new ControlResponse("1",requestId,decisions));
        }catch(RuntimeException unavailable){return ResponseEntity.status(503).header("Cache-Control","no-store").build();}
    }
    private static void fields(JsonNode node,Set<String> fields){if(node==null||!node.isObject()||!Set.copyOf(node.propertyNames()).equals(fields))throw new IllegalArgumentException();}
    private static String string(JsonNode node,String field){if(!node.get(field).isString())throw new IllegalArgumentException();return node.get(field).asString();}
    private static UUID uuid(String text){UUID id=UUID.fromString(text);if(!id.toString().equals(text))throw new IllegalArgumentException();return id;}
}
