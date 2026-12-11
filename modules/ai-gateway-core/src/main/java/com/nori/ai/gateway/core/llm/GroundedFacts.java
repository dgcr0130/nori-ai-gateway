package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.budget.ChatMessage;
import com.nori.ai.gateway.core.evidence.EvidenceJson;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/** 선택 예산과 작성 전송이 공유하는 전체 사실 직렬화입니다. values는 서버 대조에만 남깁니다. */
public final class GroundedFacts {
    public static final String PROMPT_PATH="prompts/compose-v2.txt";
    private static final String PROMPT=loadPrompt();
    private static final DateTimeFormatter KST=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss '(KST)'",Locale.ROOT)
        .withZone(ZoneId.of("Asia/Seoul"));
    private static final Pattern UTC=Pattern.compile("(?<![a-zA-Z0-9_])\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|\\+00:00)(?![a-zA-Z0-9_])");
    private static final Pattern UNIX_NANOS=Pattern.compile("[0-9]+");
    private static final BigInteger NANOS_PER_SECOND=BigInteger.valueOf(1_000_000_000L);
    private GroundedFacts() {}
    public static String prompt(){return PROMPT;}
    public static String kst(String timestamp) {
        return timestamp==null?null:KST.format(OffsetDateTime.parse(timestamp).toInstant());
    }
    public static String kstText(String text) {
        var matcher=UTC.matcher(text);var converted=new StringBuilder();
        while(matcher.find()) {
            String replacement=matcher.group();
            try {replacement=kst(replacement);}catch(DateTimeException invalid){/* 실제 날짜가 아닌 본문 토큰은 원문 그대로 대조합니다. */}
            matcher.appendReplacement(converted,java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(converted);return converted.toString();
    }
    public static String kstLine(String line) {
        int separator=line.indexOf(": ");if(separator<0)return line;
        String value=line.substring(separator+2);
        return UTC.matcher(value).matches()?line.substring(0,separator+2)+kstText(value):line;
    }
    public static String data(String question,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history) {
        return data(question,units,history,List.of());
    }
    /** LOG는 앱과 KST 발생 시각, TRACE는 KST 시작·종료 시각을 싣습니다.
     * GIT는 저장소·경로·ref와 코드 본문을 싣고, 나머지 본문 필드는 codeMeta에 담습니다. */
    public static String data(String question,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history,List<ComposerService.CoverageDigest> coverage) {
        var user=SchemaContracts.JSON.createObjectNode().put("question",question);var facts=user.putArray("facts");
        for(int i=0;i<units.size();i++) {
            var unit=units.get(i);var fact=facts.addObject().put("id","e"+(i+1)).put("sourceType",unit.sourceType()).put("status",unit.status()).put("observedAt",kst(unit.observedAt()));
            fact.set("missingFields",SchemaContracts.JSON.valueToTree(unit.missingFields()));
            fact.set("warnings",SchemaContracts.JSON.valueToTree(unit.warnings()));
            fact.set("retentionMeta",unit.retentionMeta());
            if(unit.stepId()!=null)fact.put("stepId",unit.stepId());
            String text=unit.body();
            switch(unit.sourceType()) {
                case "DOCUMENT" -> fact.put("header",unit.header());
                case "LOG" -> {
                    fact.put("app",requiredLocation(unit,"app"));
                    fact.put("occurredAt",kst(requiredLocation(unit,"occurredAt")));
                }
                case "TRACE" -> {
                    fact.put("startedAt",kstNanos(unit,"startTimeUnixNano"));
                    fact.put("endedAt",kstNanos(unit,"endTimeUnixNano"));
                }
                case "GIT" -> {
                    // 코드 검색 조각에는 소유 클래스 선언이 빠지는 일이 많아 파일 경로가 없으면 주석·역할의 주인을 알 수 없습니다.
                    String ref=requiredLocation(unit,"ref");
                    fact.put("sourceRepo",unit.location().path("sourceRepo").asString());
                    fact.put("path",unit.location().path("path").asString());
                    fact.put("ref",ref);
                    var codeMeta=codeBody(unit.body());
                    var snippet=codeMeta.remove("text");
                    if(snippet==null||!snippet.isString())throw new IllegalStateException("GIT 근거 body의 text 문자열이 필요합니다");
                    text=snippet.asString();
                    fact.set("codeMeta",codeMeta);
                }
            }
            fact.put("text",kstText(text));
        }
        history.ifPresent(pair->user.set("history",SchemaContracts.JSON.valueToTree(List.of(pair))));
        if(!coverage.isEmpty())user.set("coverage",SchemaContracts.JSON.valueToTree(coverage));
        return EvidenceJson.write(user);
    }
    private static String requiredLocation(EvidenceUnit unit,String field) {
        var location=unit.location();
        var value=location==null?null:location.get(field);
        if(value==null||!value.isString()||value.asString().isEmpty()) {
            throw new IllegalStateException(unit.sourceType()+" 근거 location의 "+field+" 문자열이 필요합니다");
        }
        return value.asString();
    }
    private static String kstNanos(EvidenceUnit unit,String field) {
        String value=requiredLocation(unit,field);
        if(!UNIX_NANOS.matcher(value).matches())throw new IllegalStateException("TRACE 근거 location의 "+field+"는 숫자 문자열이어야 합니다");
        var parts=new BigInteger(value).divideAndRemainder(NANOS_PER_SECOND);
        return KST.format(Instant.ofEpochSecond(parts[0].longValueExact(),parts[1].longValueExact()));
    }
    private static ObjectNode codeBody(String body) {
        JsonNode parsed;
        try {
            parsed=body==null?null:SchemaContracts.JSON.readTree(body);
        } catch(JacksonException invalid) {
            throw new IllegalStateException("GIT 근거 body의 JSON 형식이 잘못되었습니다");
        }
        if(!(parsed instanceof ObjectNode code))throw new IllegalStateException("GIT 근거 body는 JSON 객체여야 합니다");
        return code;
    }
    public static List<ChatMessage> messages(String owner,String data) {
        return List.of(new ChatMessage(ChatMessage.Role.SYSTEM,PROMPT+"\nboundSystem: "+owner),new ChatMessage(ChatMessage.Role.USER,data));
    }
    public static StructuredOutput output(int facts) {
        if(facts<0)throw new IllegalArgumentException("근거 개수가 잘못되었습니다");
        var ids=new ArrayList<String>();for(int i=1;i<=facts;i++)ids.add("e"+i);
        var identifier=new LinkedHashMap<String,Object>();identifier.put("type","string");if(facts>0)identifier.put("enum",ids);
        var text=Map.of("type","string","minLength",1,"maxLength",1000,"pattern","^[^\\r\\n\\u0085\\u2028\\u2029]+(?![\\s\\S])");
        // 근거가 없어도 모델이 직접 답하며, 그때는 인용할 근거 번호가 없습니다.
        var item=Map.of("type","object","properties",Map.of("text",text,"factIds",Map.of("type","array","minItems",facts==0?0:1,"maxItems",facts==0?0:6,"items",identifier)),"required",List.of("text","factIds"),"additionalProperties",false);
        var schema=Map.of("type","object","properties",Map.of("sentences",Map.of("type","array","minItems",1,"maxItems",20,"items",item)),"required",List.of("sentences"),"additionalProperties",false);
        return new StructuredOutput(SchemaContracts.JSON.writeValueAsString(schema));
    }
    private static String loadPrompt() {
        try(var input=GroundedFacts.class.getClassLoader().getResourceAsStream(PROMPT_PATH)) {
            if(input==null)throw new IllegalStateException("근거 작성 지시문이 없습니다");
            String value=new String(input.readAllBytes(),StandardCharsets.UTF_8);
            if(value.isBlank()||value.indexOf('\r')>=0)throw new IllegalStateException("근거 작성 지시문 형식이 잘못되었습니다");
            return value;
        }catch(java.io.IOException failure){throw new IllegalStateException("근거 작성 지시문을 읽을 수 없습니다",failure);}
    }
}
