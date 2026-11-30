package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;

/** 실행 의미를 추론하지 않고 서버가 대상에 결속한 Flow·데모 원천 행을 보존합니다. */
public final class VerifiedScenarioFields {
    private VerifiedScenarioFields() {}
    public record Projection(List<GroundedAnswer.Sentence> sentences,Set<Integer> numbers) {}
    public static Optional<Projection> project(String subject,String intent,List<EvidenceUnit> units) {
        String tool=switch(intent){case "modelFlow"->"tc.model.flows";case "demoScenario"->"tc.demo.scenarios";default->null;};
        if(tool==null||subject==null)return Optional.empty();
        var sentences=new ArrayList<GroundedAnswer.Sentence>();var numbers=new HashSet<Integer>();
        for(int i=0;i<units.size();i++) {
            var unit=units.get(i);
            if(!unit.boundToBusinessTarget(subject)||!unit.location().path("toolId").asString().equals(tool)
                    ||!Set.of("SUCCESS","PARTIAL").contains(unit.status()))continue;
            // 원천의 이름표·식별자·UNKNOWN·관측 범위를 함께 남겨 실행 사실이나 빈 값의 뜻을 만들지 않습니다.
            var rows=Arrays.stream(GroundedFacts.kstText(unit.body()).split("\\n")).filter(row->row.contains(": ")).toList();
            if(rows.isEmpty())continue;
            String prefix=subject+" ";StringBuilder text=new StringBuilder(prefix);
            for(String row:rows) {
                if(row.codePointCount(0,row.length())>900)return Optional.empty();
                if(text.length()+row.length()>950){sentences.add(new GroundedAnswer.Sentence(text.toString().strip(),List.of(i+1)));text=new StringBuilder(prefix);}
                text.append(row).append("; ");
            }
            if(text.length()>prefix.length())sentences.add(new GroundedAnswer.Sentence(text.toString().strip(),List.of(i+1)));
            numbers.add(i+1);
        }
        if(sentences.isEmpty()||sentences.size()>20)return Optional.empty();
        return Optional.of(new Projection(List.copyOf(sentences),Set.copyOf(numbers)));
    }
}
