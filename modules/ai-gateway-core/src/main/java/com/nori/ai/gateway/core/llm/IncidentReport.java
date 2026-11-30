package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import com.nori.ai.gateway.core.workflow.EvidenceCoverageEvaluator;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** 서버가 결속한 사건의 선택 원천만 보고합니다. 모델의 인과 판정·사건 ID를 신뢰하지 않습니다. */
public final class IncidentReport {
    private IncidentReport() {}
    private static final Pattern THROW=Pattern.compile("if\\s*\\(([^\\r\\n;{}]{1,200})\\)\\s*(?:\\{\\s*)?throw\\s+new\\s+([A-Za-z_$][\\w$.]*(?:Exception|Error))\\s*\\(\\s*\"([^\"\\r\\n]{1,128})\"");
    private record CodeMatch(int number,String condition,String method,String exception,String message,JsonNode body) {}
    public static boolean bound(EvidenceUnit unit) {
        return unit.values()!=null&&unit.values().path("incidentId").asString("").matches("incident-[0-9a-f]{20}")
            &&unit.values().path("incidentId").equals(unit.location().path("incidentId"))
            &&unit.location().path("ownerSystem").asString("").matches("[A-Z][A-Z0-9_]*")&&!unit.location().path("originStep").asString("").isBlank()&&unit.stepId()!=null;
    }
    public static boolean present(List<EvidenceUnit> units){return units.stream().anyMatch(u->bound(u)&&u.sourceType().equals("LOG")&&u.values().path("incidentRole").asString().equals("PRIMARY"));}
    public record Projection(List<GroundedAnswer.Sentence> sentences,boolean omitted) {public Projection {sentences=List.copyOf(sentences);}}
    public static Projection project(List<EvidenceUnit> units,Set<String> permissions,java.util.function.Predicate<List<GroundedAnswer.Sentence>> fits) {
        var result=new ArrayList<GroundedAnswer.Sentence>();var seen=new HashSet<String>();boolean omitted=false;
        for(int i=0;i<units.size();i++) {
            var log=units.get(i);if(!bound(log)||!log.sourceType().equals("LOG")||!log.values().path("incidentRole").asString().equals("PRIMARY")||!permissions.containsAll(log.permissions()))continue;
            String id=log.values().path("incidentId").asString();if(!seen.add(id))continue;int number=i+1;
            var ids=log.values().path("identifiers");String labels=labels(ids);
            String scope=log.location().path("namespace").asString()+"/"+log.location().path("app").asString();
            String at=displayTime(log.location().path("occurredAt").asString());
            String window="";var w=log.values().path("timeWindow");if(w.path("from").isString()&&w.path("to").isString())window="; 조회 ["+GroundedFacts.kst(w.path("from").asString())+" ~ "+GroundedFacts.kst(w.path("to").asString())+")";
            var rows=new ArrayList<GroundedAnswer.Sentence>();
            rows.add(new GroundedAnswer.Sentence("사건 후보 "+id+": "+scope+" / "+at+window+". 관측 "+(log.values().path("classification").asString().equals("ERROR")?"오류":"미분류 로그")+" "+labels+"; 동일 고유 행 1개, 도구 반환행 "+log.values().path("observedRows").asInt()+"개(중복·재전송 구분 불가, 장애 건수 아님).",List.of(number)));
            int codeNumber=0;String condition=null,method=null,throwType=null,message=null;JsonNode code=null;
            var matches=new LinkedHashMap<String,CodeMatch>();
            for(int n=0;n<units.size();n++) {
                var unit=units.get(n);if(!bound(unit)||!unit.sourceType().equals("GIT")||!id.equals(unit.values().path("incidentId").asString())||!permissions.containsAll(unit.permissions())||!unit.location().path("ownerSystem").equals(log.location().path("ownerSystem")))continue;
                var body=SchemaContracts.parse(unit.body());if(!identity(log,unit,body)||!body.path("readKind").asString().equals("FILE_LINE_WINDOW")||!body.path("resolvedCommit").asString().matches("[0-9a-f]{40}|[0-9a-f]{64}"))continue;
                var match=THROW.matcher(body.path("text").asString());
                while(match.find()) {
                    boolean error=contains(ids.path("codes"),match.group(3))&&containsSimple(ids.path("exceptions"),match.group(2));
                    for(var frame:ids.path("frames")) {
                        int line=frame.path("line").asInt();String file=frame.path("file").asString(),path=unit.location().path("path").asString();
                        String text=body.path("text").asString();var keyword=Pattern.compile("\\bthrow\\s+new\\b").matcher(match.group());if(!keyword.find())continue;int throwAt=match.start()+keyword.start();
                        int throwLine=body.path("startLine").asInt(0)+(int)text.substring(0,throwAt).chars().filter(c->c=='\n').count();
                        if(error&&(path.equals(file)||path.endsWith("/"+file))&&line==throwLine&&line<=body.path("endLine").asInt(0)) {
                            String key=unit.location().path("sourceRepo").asString()+"\n"+path+"\n"+body.path("resolvedCommit").asString()+"\n"+throwLine+"\n"+match.group(1)+"\n"+frame.path("method").asString();
                            matches.putIfAbsent(key,new CodeMatch(n+1,match.group(1).strip(),frame.path("method").asString(),match.group(2),match.group(3),body));
                        }
                    }
                }
            }
            if(matches.size()==1){var match=matches.values().iterator().next();codeNumber=match.number();condition=match.condition();method=match.method();throwType=match.exception();message=match.message();code=match.body();}
            if(codeNumber>0) {
                var unit=units.get(codeNumber-1);boolean deployed=code.path("codeRefKind").asString().equals("DEPLOYED_SOURCE_COMMIT");
                String provenance=deployed?"배포 계보로 확인한 소스 커밋":"현재 승인 참조(당시 배포 미확인)";
                rows.add(new GroundedAnswer.Sentence("코드상 발생 조건: 로그의 호출 스택 "+method+"에 대응하는 소스 줄에 `"+condition+"`이면 "+throwType+"(\""+message+"\")를 던지는 분기가 있습니다. "+unit.location().path("sourceRepo").asString()+"/"+unit.location().path("path").asString()+" 줄 "+code.path("startLine").asInt()+"~"+code.path("endLine").asInt()+", "+provenance+" "+code.path("resolvedCommit").asString("UNKNOWN")+".",List.of(codeNumber)));
                rows.add(new GroundedAnswer.Sentence("가설: 관측 오류와 위 분기가 대응할 수 있습니다. 조치 제안: "+method+"에 전달된 `"+condition+"` 조건의 입력을 대조하고 계약에 맞는 값의 공급·검증을 보완하십시오. 사후 검증: 동일 오류 입력과 정상 입력을 재현하여 "+message+" 및 해당 추적 기록을 비교하십시오. 조치 효과는 미측정이며 실행하지 않았습니다.",List.of(number,codeNumber)));
            } else rows.add(new GroundedAnswer.Sentence("코드상 발생 조건·조치 미특정: "+(matches.size()>1?"동일한 호출 스택 줄에 여러 코드 분기 후보가 있어 하나를 선택하지 않았습니다.":"선택 근거에 동일 사건의 호출 스택 줄·오류 메시지 원문·예외 클래스를 함께 대조할 코드가 없습니다.")+" 다음 조사 대상은 "+labels+"의 호출 입력과 관련 분기입니다.",List.of(number)));
            String follow=String.join(", ",log.values().path("followUps").valueStream().map(v->toolName(v.path("capabilityId").asString())+": "+EvidenceCoverageEvaluator.sourceStatusText(v.path("status").asString())).distinct().toList());
            String stops=String.join(", ",log.values().path("termination").valueStream().map(v->EvidenceCoverageEvaluator.investigationReason(v.asString())).toList());
            rows.add(new GroundedAnswer.Sentence("남은 범위: 실제 분기 입력·상위 유입 이유·호출부·실제 적용 설정·플러그인 파일 식별 해시·실제 실행과 소스의 일치 여부는 미확인입니다. 후속 조회 결과: "+(follow.isEmpty()?"없음":follow)+"; 종료 사유: "+(stops.isEmpty()?"미확인":stops)+". 조회된 자료만 분석했으며 전체 오류 확인이나 운영 원인 확정이 아닙니다.",List.of(number)));
            var next=new ArrayList<>(result);next.addAll(rows);
            if(fits.test(next))result.addAll(rows);
            else {
                // 사건 하나의 긴 코드가 다음 사건의 존재와 누락까지 없애지 않게 최소 관측을 남깁니다.
                next=new ArrayList<>(result);next.add(rows.getFirst());
                if(fits.test(next))result.add(rows.getFirst());omitted=true;
            }
        }
        return new Projection(result,omitted);
    }
    private static boolean identity(EvidenceUnit log,EvidenceUnit git,JsonNode body) {
        var traces=log.values().path("identifiers").path("traces");
        if(!body.path("traceId").isString())return traces.isEmpty()&&body.path("codeRefKind").asString().equals("CURRENT_APPROVED_REF");
        return contains(traces,body.path("traceId").asString())&&body.path("service").asString().equals(log.location().path("app").asString())
            &&body.path("namespace").asString().equals(log.location().path("namespace").asString());
    }
    private static String displayTime(String value) {
        var at=java.time.Instant.parse(value);
        return at.getNano()==0?GroundedFacts.kst(value):java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(at.atZone(java.time.ZoneId.of("Asia/Seoul")))+" (KST)";
    }
    private static boolean contains(JsonNode array,String value){for(var row:array)if(row.asString().equals(value))return true;return false;}
    private static boolean containsSimple(JsonNode array,String value){for(var row:array){String actual=row.asString();if(actual.contains(".")&&value.contains(".")?actual.equals(value):simple(actual).equals(simple(value)))return true;}return false;}
    private static String simple(String value){return value.substring(value.lastIndexOf('.')+1);}
    private static String labels(JsonNode ids) {
        var names=Map.of("codes","오류 코드","exceptions","예외 클래스","traces","추적 ID","equipment","설비 ID","works","작업 ID");
        var result=new ArrayList<String>();for(String key:List.of("codes","exceptions","traces","equipment","works"))for(var value:ids.path(key))result.add(names.get(key)+": "+value.asString());
        return result.isEmpty()?"안정 식별자 없음":String.join(", ",result);
    }
    private static String toolName(String id){return switch(id){case "logs.search"->"로그 조회";case "trace.search"->"추적 조회";case "git.searchCode"->"코드 조회";default->"후속 조회";};}
    public static FactCheck.Checked merge(FactCheck.Checked checked,List<EvidenceUnit> units,Set<String> permissions,java.util.function.Predicate<List<GroundedAnswer.Sentence>> fits) {
        if(!present(units))return checked;
        var kept=checked.sentences().stream().filter(s->s.citations().stream().noneMatch(n->n>0&&n<=units.size()&&Set.of("LOG","TRACE","GIT").contains(units.get(n-1).sourceType()))).toList();
        var projection=project(units,permissions,rows->{var combined=new ArrayList<>(kept);combined.addAll(rows);return fits.test(combined);});
        var result=new ArrayList<>(kept);result.addAll(projection.sentences());
        // 자료가 모두 읽혔더라도 이 계약은 관측/코드 조건이며 운영 원인의 완전한 입증은 아닙니다.
        return new FactCheck.Checked(result,true);
    }
}
