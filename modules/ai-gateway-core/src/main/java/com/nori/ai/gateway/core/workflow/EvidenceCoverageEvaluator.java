package com.nori.ai.gateway.core.workflow;
import com.nori.ai.gateway.core.registry.TaskType;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.job.TerminalSpec;
import java.util.*;
/** 검색 후보가 아닌 실제 예산 안에 담긴 본문만 충분성 근거로 사용합니다. */
public final class EvidenceCoverageEvaluator {
    /** 추가 의미 진단은 보존하되 원천 집계·문장 검증·0건 답변의 소유권은 바꾸지 않습니다. */
    public TerminalSpec complete(TerminalSpec spec,List<EvidenceCoverage> collected,List<EvidenceUnit> units) {
        if(spec.resultPayload()==null)return spec;
        if(collected.stream().noneMatch(value->value.requirement()!=null)&&units.stream().noneMatch(u->u.sourceType().equals("GIT")||u.retentionMeta()!=null&&!u.retentionMeta().path("sourceCoverage").isEmpty()))return spec;
        var payload=new LinkedHashMap<>(spec.resultPayload());
        GroundedAnswer answer=payload.containsKey("answer")?SchemaContracts.JSON.convertValue(payload.get("answer"),GroundedAnswer.class):
            units.isEmpty()?GroundedAnswer.noEvidence():new GroundedAnswer("PARTIAL","자료는 확보했으나 검증된 답변을 작성하지 못했습니다.",List.of(),List.of());
        payload.put("coverage",answered(collected,answer,units));
        return new TerminalSpec(spec.jobStatus(),spec.resultStatus(),spec.errorCode(),spec.eventType(),spec.externalSuppressed(),payload,spec.resultSourceDeps(),spec.terminalCause(),spec.commitData());
    }
    public boolean requiresDocuments(TaskType task){return task==TaskType.KNOWLEDGE_QUERY;}
    private static final Set<String> FUNCTIONS=Set.of("질문","답변","설명","방법","무엇","알려줘");
    public List<String> coreTerms(String question,SearchLanguage language,int limit) {
        return language.analyze(question).stream().filter(t->Set.of("NNG","NNP").contains(t.tag()))
            .map(t->SearchText.normalize(t.text())).filter(t->!FUNCTIONS.contains(t)).distinct().limit(limit).toList();
    }
    public boolean sufficient(String question,List<String> targets,List<EvidenceUnit> selected,SearchLanguage language,int limit,Map<String,String> glossary) {
        return sufficient(question,targets,targets,selected,language,limit,glossary);
    }
    /** 업무 대상은 실행 계획에서, 기존 어휘 대조 대상은 분류에서 받아 서로 섞지 않습니다. */
    public boolean sufficient(String question,List<String> targets,List<String> businessTargets,List<EvidenceUnit> selected,SearchLanguage language,int limit,Map<String,String> glossary) {
        return sufficient(question,targets,businessTargets,List.of(),selected,language,limit,glossary);
    }
    public boolean sufficient(String question,List<String> targets,List<String> businessTargets,List<String> codeTargets,List<EvidenceUnit> selected,SearchLanguage language,int limit,Map<String,String> glossary) {
        var system=selected.stream().filter(unit->unit.sourceType().equals("SYSTEM")&&Set.of("SUCCESS","EMPTY","PARTIAL","STALE","CONFLICT").contains(unit.status())).toList();
        if(covers(businessTargets,system))return true;
        var code=selected.stream().filter(unit->unit.sourceType().equals("GIT")&&Set.of("SUCCESS","PARTIAL","STALE","CONFLICT").contains(unit.status())).toList();
        if(covers(codeTargets,code))return true;
        var identifiers=SearchText.identifiers(question,targets);var nouns=coreTerms(question,language,limit);
        if(selected.isEmpty()||identifiers.isEmpty()&&nouns.isEmpty())return false;
        if(!identifiers.stream().allMatch(id->selected.stream().anyMatch(u->SearchText.containsExact(u.body(),id))))return false;
        var bodyTerms=new HashSet<String>();for(var unit:selected)for(var term:language.analyze(unit.body()))bodyTerms.add(SearchText.normalize(term.text()));
        long count=nouns.stream().filter(noun->{
            if(bodyTerms.contains(noun))return true;
            for(var entry:glossary.entrySet()) {
                String key=SearchText.normalize(entry.getKey()),value=SearchText.normalize(entry.getValue());
                if((noun.equals(key)||noun.equals(value))&&selected.stream().anyMatch(u->SearchText.containsExact(u.body(),key)||SearchText.containsExact(u.body(),value)))return true;
            }
            return false;
        }).count();
        return count>=Math.min(2,nouns.size());
    }
    private boolean covers(List<String> targets,List<EvidenceUnit> units) {
        return !targets.isEmpty()&&targets.stream().allMatch(target->units.stream().anyMatch(unit->SearchText.containsExact(unit.body(),target)));
    }
}
