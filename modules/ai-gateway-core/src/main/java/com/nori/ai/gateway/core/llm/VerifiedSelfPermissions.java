package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;

/** 서버가 인증 주체에 결속한 권한 코드·현재 API 정의만 문장으로 조립합니다. 일반 문서는 보유 권한을 만들지 않습니다. */
public final class VerifiedSelfPermissions {
    private VerifiedSelfPermissions() {}
    public record Projection(List<GroundedAnswer.Sentence> sentences,Set<Integer> numbers,Set<String> codes) {
        public Projection{sentences=List.copyOf(sentences);numbers=Set.copyOf(numbers);codes=Set.copyOf(codes);}
    }
    public static Optional<Projection> project(String subject,List<EvidenceUnit> units) {
        var sentences=new ArrayList<GroundedAnswer.Sentence>();var numbers=new HashSet<Integer>();var codes=new TreeSet<String>();
        if(subject==null)return Optional.empty();
        var summaries=units.stream().filter(unit->bound(unit,subject)&&unit.values().path("permissionCodes").isArray()).toList();
        // 서로 다른 관측/조회에서 온 권한을 합집합으로 만들거나 정의만으로 보유 코드를 복원하지 않습니다.
        if(summaries.size()!=1)return Optional.empty();
        var summary=summaries.getFirst();
        for(var code:summary.values().get("permissionCodes")) {
            if(!code.isString()||!code.asString().matches("[A-Z0-9_]{1,64}"))return Optional.empty();
            codes.add(code.asString());
        }
        for(int i=0;i<units.size();i++) {
            var unit=units.get(i);if(!bound(unit,subject)||!Objects.equals(unit.stepId(),summary.stepId())||!Objects.equals(unit.observedAt(),summary.observedAt()))continue;var values=unit.values();numbers.add(i+1);
            if(values.path("permissionCodes").isArray()) {
                if(codes.isEmpty())sentences.add(new GroundedAnswer.Sentence("실효 권한 코드(permissionCodes): 없음",List.of(i+1)));
                else {
                    StringBuilder chunk=new StringBuilder();
                    for(String code:codes){if(chunk.length()+code.length()>850){sentences.add(new GroundedAnswer.Sentence("본인 실효 권한: "+chunk,List.of(i+1)));chunk.setLength(0);}if(!chunk.isEmpty())chunk.append(", ");chunk.append(code);}
                    if(!chunk.isEmpty())sentences.add(new GroundedAnswer.Sentence("본인 실효 권한: "+chunk,List.of(i+1)));
                }
                if(values.path("sessionVerification").isString())sentences.add(new GroundedAnswer.Sentence("세션 확인 범위(sessionVerification): "+values.get("sessionVerification").asString(),List.of(i+1)));
            }else if(codes.contains(values.path("permCode").asString())&&values.path("description").isString()&&values.path("resource").isString()&&values.path("httpMethod").isString()) {
                sentences.add(new GroundedAnswer.Sentence(values.get("permCode").asString()+": "+values.get("description").asString()+", 등록 API 경로(resource): "+values.get("resource").asString()+", HTTP 메서드(httpMethod): "+values.get("httpMethod").asString(),List.of(i+1)));
                if(values.path("permissionMeaningScope").isString()&&sentences.stream().noneMatch(s->s.text().startsWith("권한 의미의 범위")))
                    sentences.add(new GroundedAnswer.Sentence("권한 의미의 범위(permissionMeaningScope): "+values.get("permissionMeaningScope").asString(),List.of(i+1)));
            }
        }
        // 완전한 후보를 유지하고 작성 소비자가 문장/토큰/재검증별로 안전하게 부분 출력합니다.
        if(sentences.isEmpty())return Optional.empty();
        return Optional.of(new Projection(sentences,numbers,codes));
    }
    private static boolean bound(EvidenceUnit unit,String subject) {
        if(!unit.sourceType().equals("SYSTEM")||unit.values()==null||!unit.permissions().isEmpty()||unit.observedAt()==null||unit.stepId()==null
                ||!unit.observedAt().equals(unit.location().path("observedAt").asString())||!Set.of("SUCCESS","PARTIAL").contains(unit.status()))return false;
        String ref=unit.location().path("ref").asString("");
        return unit.location().path("accessScope").asString().equals("AUTHENTICATED_SELF")&&unit.location().path("actorSubject").asString().equals(subject)
            &&unit.values().path("subject").asString().equals(subject)&&(ref.equals("actor:"+subject)||ref.startsWith("actor:"+subject+":permission:"));
    }
    public static boolean covers(String intent,List<EvidenceUnit> units,List<GroundedAnswer.Sentence> sentences) {
        if(!intent.equals("myPermissions"))return false;
        var actors=units.stream().filter(unit->unit.location().path("accessScope").asString().equals("AUTHENTICATED_SELF")).map(unit->unit.location().path("actorSubject").asString()).distinct().toList();
        return actors.size()==1&&project(actors.getFirst(),units).filter(p->{
            var defined=new HashSet<String>();
            for(int n:p.numbers()) {
                var values=units.get(n-1).values();if(values.path("permissionCodes").isArray())continue;
                for(String key:List.of("permCode","description","resource","httpMethod"))if(!values.path(key).isString()||values.path(key).asString().isBlank())return false;
                defined.add(values.path("permCode").asString());
            }
            return defined.containsAll(p.codes())&&sentences.containsAll(p.sentences());
        }).isPresent();
    }
}
