package com.nori.ai.gateway.core.workflow;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.AnswerTokenCounting;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.util.*;

public final class EvidenceSelection {
    public record Selected(List<EvidenceUnit> units,String json,boolean truncatedItems) {
        public Selected { units=List.copyOf(units); }
        @Override public String toString(){return "SelectedEvidence[보호됨]";}
    }
    private final AnswerTokenCounting tokens;private final int budget;
    public EvidenceSelection(AnswerTokenCounting tokens,int budget){this.tokens=tokens;if(budget<1)throw new IllegalArgumentException("근거 예산이 잘못되었습니다");this.budget=budget;}
    public boolean fitsTransmission(String data,String schema){return tokens.count(data)<=budget&&tokens.count(schema)<=budget;}
    public Selected select(List<DocumentSearch.Round> rounds,List<EvidenceUnit> other,SearchSettings settings) {
        return select(rounds, other, settings, units -> tokens.count(json(units)) <= budget);
    }
    /** 본문·순서는 그대로 두고 요청별 실제 직렬화/문맥/출력 문법 예산으로 전체 단위를 선택합니다. */
    public Selected select(List<DocumentSearch.Round> rounds,List<EvidenceUnit> other,SearchSettings settings,java.util.function.Predicate<List<EvidenceUnit>> fits) {
        return select(rounds,other,settings,fits,List.of());
    }
    public Selected select(List<DocumentSearch.Round> rounds,List<EvidenceUnit> other,SearchSettings settings,java.util.function.Predicate<List<EvidenceUnit>> fits,List<List<String>> keyGroups) {
        var ranked=RankFusion.fuse(rounds,settings.rrfK());var parents=new LinkedHashMap<String,EvidenceUnit>();
        var children=new HashMap<UUID,List<DocumentLocation>>();
        for(var score:ranked)com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.INFO,"DOCUMENT_SEARCH_HIT","objectKey",score.hit().child().location().objectKey(),"revision",score.hit().child().location().revision(),"block",score.hit().parent().id(),"chunk",score.hit().child().id(),"score",score.score(),"title",score.hit().parent().header());
        for(var score:ranked)children.computeIfAbsent(score.hit().parent().id(),key->new ArrayList<>()).add(score.hit().child().location());
        for(var round:rounds)for(var answer:round.verified())for(var hit:answer.parents()) {
            var locations=children.computeIfAbsent(hit.parent().id(),key->new ArrayList<>());var parent=hit.parent().location();
            for(var location:answer.locations())if(parent.bucket().equals(location.bucket())&&parent.objectKey().equals(location.objectKey())&&parent.revision().equals(location.revision())&&parent.section().equals(location.section())&&parent.lineFrom()<=location.lineFrom()&&parent.lineTo()>=location.lineTo()&&!locations.contains(location))locations.add(location);
        }
        for(var round:rounds)for(var answer:round.verified())for(var hit:answer.parents())parents.putIfAbsent(hit.parent().id().toString(),EvidenceUnit.document(hit,children.get(hit.parent().id())));
        for(var score:ranked)parents.putIfAbsent(score.hit().parent().id().toString(),EvidenceUnit.document(score.hit(),children.get(score.hit().parent().id())));
        if(!keyGroups.isEmpty()) {
            var ordered=new LinkedHashMap<String,EvidenceUnit>();
            // 한 요구의 높은 순위 문서가 복합 안내의 다른 원천을 모두 밀어내지 않게 교대로 선택합니다.
            for(int pass=0;pass<settings.evidenceLimit();pass++)for(var group:keyGroups) {
                var next=parents.entrySet().stream().filter(entry->!ordered.containsKey(entry.getKey())&&group.contains(entry.getValue().location().path("objectKey").asString())).findFirst();
                next.ifPresent(entry->ordered.put(entry.getKey(),entry.getValue()));
            }
            parents.forEach(ordered::putIfAbsent);parents=ordered;
        }
        var units=new ArrayList<EvidenceUnit>();int documents=0;
        var reserved=new ArrayList<EvidenceUnit>();
        // 별도 요구에 지정된 문서가 실제 검색됐으면 원천 행을 채우기 전에 그 전체 단위의 공간을 남깁니다.
        for(var group:keyGroups)for(var parent:parents.values())if(group.contains(parent.location().path("objectKey").asString())){var candidate=new ArrayList<>(reserved);candidate.add(parent);if(!reserved.contains(parent)&&fits.test(candidate))reserved.add(parent);break;}
        boolean truncated=false;for(var unit:other)if(fits(units,unit,candidate->{var combined=new ArrayList<>(candidate);combined.addAll(reserved);return fits.test(combined);}))units.add(unit);else truncated=true;
        for(var unit:parents.values())if(documents<settings.evidenceLimit()&&fits(units,unit,fits)){units.add(unit);documents++;}else truncated=true;
        return new Selected(units,json(units),truncated);
    }
    private boolean fits(List<EvidenceUnit> selected,EvidenceUnit next,java.util.function.Predicate<List<EvidenceUnit>> fits) {
        // 원래 관측이 예산/권한으로 빠지면 그 사건의 후속 자료만 단독으로 남기지 않습니다.
        if(com.nori.ai.gateway.core.llm.IncidentReport.bound(next)&&next.values().path("incidentRole").asString().equals("RELATED")&&selected.stream().noneMatch(parent->
                com.nori.ai.gateway.core.llm.IncidentReport.bound(parent)&&parent.values().path("incidentRole").asString().equals("PRIMARY")
                    &&parent.location().path("incidentId").equals(next.location().path("incidentId"))&&parent.location().path("ownerSystem").equals(next.location().path("ownerSystem"))))return false;
        var copy=new ArrayList<>(selected);copy.add(next);return fits.test(List.copyOf(copy));
    }
    public static String json(List<EvidenceUnit> units) {
        var data=SchemaContracts.JSON.createObjectNode();var array=data.putArray("evidence");
        for(int i=0;i<units.size();i++) {
            var unit=units.get(i);var item=SchemaContracts.JSON.valueToTree(unit);
            ((tools.jackson.databind.node.ObjectNode)item).put("id","e"+(i+1)).put("number",i+1);array.add(item);
        }
        return com.nori.ai.gateway.core.evidence.EvidenceJson.write(data);
    }
}
