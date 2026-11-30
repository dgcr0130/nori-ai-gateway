package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;

/** 서버가 명시한 안내 개요와 잘못 변형된 인용을 선택 원문으로 보존합니다. 질문별 정답이나 새 사실을 만들지 않습니다. */
final class DocumentGuidanceProjection {
    private static final tools.jackson.databind.json.JsonMapper STRICT=SchemaContracts.JSON.rebuild().enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    record Projection(List<GroundedAnswer.Sentence> sentences,boolean incomplete) {}
    static Optional<Projection> project(String raw,List<EvidenceUnit> units,FactCheck.Checked checked,Set<String> permissions) {
        var guides=new LinkedHashSet<Integer>();
        for(int i=0;i<units.size();i++)if(units.get(i).sourceType().equals("DOCUMENT")&&units.get(i).values()!=null
                &&units.get(i).values().path("documentGuideExcerpt").asBoolean(false)&&permissions.containsAll(units.get(i).permissions()))guides.add(i+1);
        if(guides.isEmpty())return Optional.empty();
        final tools.jackson.databind.JsonNode root;try{root=SchemaContracts.parse(raw);STRICT.readTree(raw);}catch(RuntimeException invalid){return Optional.empty();}
        if(!root.isObject()||root.size()!=1||!root.path("sentences").isArray()||root.path("sentences").size()>20)return Optional.empty();
        var result=new ArrayList<GroundedAnswer.Sentence>();var copied=new HashSet<Integer>();boolean incomplete=false;
        for(var row:root.path("sentences")) {
            if(!row.isObject()||row.size()!=2||!row.path("text").isString()||!row.path("factIds").isArray()||row.path("factIds").isEmpty()||row.path("factIds").size()>6)return Optional.empty();
            String rowText=row.path("text").asString();if(rowText.isEmpty()||rowText.codePointCount(0,rowText.length())>1000||rowText.codePoints().anyMatch(c->c=='\n'||c=='\r'||c==0x85||c==0x2028||c==0x2029))return Optional.empty();
            var numbers=new TreeSet<Integer>();boolean valid=true;
            for(var id:row.get("factIds")) {
                if(!id.isString()||!id.asString().matches("e[1-9][0-9]{0,8}")){valid=false;break;}
                int n=Integer.parseInt(id.asString().substring(1));if(n>units.size()){valid=false;break;}numbers.add(n);
            }
            if(!valid||numbers.isEmpty()){incomplete=true;continue;}
            String text=row.path("text").asString();var sentence=new GroundedAnswer.Sentence(text,List.copyOf(numbers));
            boolean foreign=unsupportedForeign(text,numbers,units)&&numbers.stream().allMatch(n->units.get(n-1).sourceType().equals("DOCUMENT")&&permissions.containsAll(units.get(n-1).permissions()));
            var quote=numbers.stream().filter(n->foreign||guides.contains(n)).toList();
            if(!quote.isEmpty())for(int n:quote)copy(n,units,result,copied);
            else if(checked.sentences().contains(sentence))result.add(sentence);
            else incomplete=true;
        }
        for(int n:guides)copy(n,units,result,copied);
        return Optional.of(new Projection(List.copyOf(result),incomplete));
    }
    private static void copy(int n,List<EvidenceUnit> units,List<GroundedAnswer.Sentence> result,Set<Integer> copied) {
        if(!copied.add(n))return;
        for(String line:GroundedFacts.kstText(units.get(n-1).body()).split("\\n"))if(!line.isBlank())
            result.add(new GroundedAnswer.Sentence("문서 원문: “"+line+"”",List.of(n)));
    }
    private static boolean unsupportedForeign(String text,Set<Integer> numbers,List<EvidenceUnit> units) {
        var available=new HashSet<Integer>();for(int n:numbers)units.get(n-1).body().codePoints().forEach(available::add);
        return text.codePoints().anyMatch(c->{var script=Character.UnicodeScript.of(c);return script!=Character.UnicodeScript.HANGUL&&script!=Character.UnicodeScript.LATIN
            &&script!=Character.UnicodeScript.COMMON&&script!=Character.UnicodeScript.INHERITED&&!available.contains(c);});
    }
}
