package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;

/** 모델이 쓴 문장을 그대로 답변 본문으로 옮기고, 모델이 고른 근거 번호만 인용으로 연결합니다. */
final class GroundedAnswerAssembly {
    private GroundedAnswerAssembly() {}
    static GroundedAnswer assemble(List<GroundedAnswer.Sentence> sentences,List<EvidenceUnit> units) {
        var cited=new TreeSet<Integer>();var prose=new ArrayList<String>();
        for(var sentence:sentences) {
            var value=new StringBuilder(sentence.text());sentence.citations().forEach(n->value.append('[').append(n).append(']'));
            prose.add(value.toString());cited.addAll(sentence.citations());
        }
        return new GroundedAnswer("ANSWER",String.join(" ",prose),citations(units,cited),sentences);
    }
    private static List<GroundedAnswer.Citation> citations(List<EvidenceUnit> units,SortedSet<Integer> numbers) {
        return numbers.stream().map(n->citation(n,units.get(n-1))).toList();
    }
    static GroundedAnswer.Citation citation(int number,EvidenceUnit unit) {
        return new GroundedAnswer.Citation(number,"e"+number,unit.sourceType(),unit.location(),title(unit));
    }
    /** 업무 시스템 본문은 첫 줄을 [제목]으로 시작하므로 그 제목을 쓰고, 다른 근거는 헤더·파일 경로·앱·서비스 이름을 씁니다. */
    static String title(EvidenceUnit unit) {
        return switch(unit.sourceType()) {
            case "SYSTEM" -> {String first=unit.body().split("\n",2)[0].strip();yield first.length()>2&&first.startsWith("[")&&first.endsWith("]")?first.substring(1,first.length()-1):first;}
            case "DOCUMENT" -> unit.header();
            case "GIT" -> unit.location().path("path").asString();
            case "LOG" -> unit.location().path("app").asString();
            case "TRACE" -> unit.location().path("service").asString();
            default -> throw new IllegalArgumentException("근거 종류가 잘못되었습니다: "+unit.sourceType());
        };
    }
}
