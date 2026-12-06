package com.nori.ai.gateway.core.workflow;
import com.nori.ai.gateway.core.registry.TaskType;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.Classification;
import com.nori.ai.gateway.core.llm.ClassificationIntent;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.job.TerminalSpec;
import java.util.*;
/** 검색 후보가 아닌 실제 예산 안에 담긴 본문만 충분성 근거로 사용합니다. */
public final class EvidenceCoverageEvaluator {
    public static List<com.nori.ai.gateway.core.llm.ComposerService.CoverageDigest> digests(List<EvidenceCoverage> values) {
        return values.stream().map(value->new com.nori.ai.gateway.core.llm.ComposerService.CoverageDigest(
            value.requirement()==null?value.need().name():value.requirement().id()+": "+value.requirement().request(),value.status().name(),
            value.sources().stream().map(EvidenceCoverage.Source::stepId).toList(),value.unavailableItems(),value.requirement())).toList();
    }
    /** 원문 구획은 누락 탐지용입니다. 자연어 의미 분해가 입증됐다는 판정으로 사용하지 않습니다. */
    public List<EvidenceCoverage> plan(String question,List<Classification.Need> needs,List<ClassificationIntent> intents,List<PlanStep> steps) {
        var result=new ArrayList<EvidenceCoverage>();var covered=new ArrayList<String>();
        for(int i=0;i<needs.size();i++) {
            var need=needs.get(i);var intent=intents.get(i);
            String request=need.request()!=null?need.request():needs.size()==1?question:intent.description();
            if(need.request()!=null||needs.size()==1)covered.add(request);
            var ids=steps.stream().filter(step->intent.toolIds().contains(step.capabilityId()))
                .filter(step->!intent.subjectRequired()||need.subject()!=null&&step.arguments().path(intent.subjectField()).asString("").equals(need.subject()))
                .map(PlanStep::stepId).toList();
            if(need.request()!=null&&need.subject()!=null&&!ids.isEmpty()&&intent.subjectRequired()) {
                int start=question.indexOf(need.request());
                if(start>0) {
                    String prefix=question.substring(0,start).strip();
                    // 원래 분류 설명에 있는 대상 수식 구문만 흡수합니다. 새 행위/결과를 키워드로 추측해 지우지 않습니다.
                    if(prefix.startsWith(need.subject())&&prefix.endsWith("의")) {
                        String qualifier=prefix.substring(need.subject().length());
                        if(!qualifier.isBlank()&&intent.description().contains(qualifier))covered.add(prefix);
                    }
                }
            }
            for(String atom:atoms(request)) {
                var reasons=new ArrayList<String>();
                if(need.request()==null&&needs.size()>1)reasons.add("DECOMPOSITION_UNVERIFIED");
                if(ids.isEmpty()&&!intent.documentSearch())reasons.add("UNSUPPORTED");
                add(result,atom,need.intent(),need.subject(),ids,intent.documentSearch(),reasons,intent.documentKeys());
            }
        }
        // 모델이 선택한 need 밖의 명시 구획은 도구가 성공했더라도 없애지 않습니다.
        for(String atom:unmapped(question,covered))
            add(result,atom,"",null,List.of(),false,List.of("REQUEST_NOT_MAPPED"));
        return List.copyOf(result);
    }
    private static List<String> atoms(String request) {
        return Arrays.stream(request.split("(?:\\s+(?:및|그리고)\\s+|하고\\s+|[/,;·+\\n]+)"))
            .map(String::strip).filter(value->!value.isBlank()).toList();
    }
    private static List<String> unmapped(String question,List<String> owned) {
        var remaining=question.toCharArray();
        for(String request:owned)for(int start=question.indexOf(request);start>=0;start=question.indexOf(request,start+request.length()))
            Arrays.fill(remaining,start,start+request.length(),'\u0000');
        var result=new ArrayList<String>();
        for(String span:new String(remaining).split("\\x00+")) {
            // 원문 request 밖에 남은 독립 연결어만 무시합니다. '결과' 내부 음절을 분리하지 않습니다.
            String rest=span.strip().replaceAll("^(?:(?:와|과|및|그리고|하고)(?:\\s+|$))+","");
            // 모델이 명사 구획만 반환할 때 남는 조사·정형 요청 어미에는 독립된 요구가 없습니다.
            if(rest.matches("[은는이가을를의]?\\s*(?:구분해서\\s*)?(?:(?:알려|설명|조회|확인)\\s*(?:줘|주세요|해\\s*주세요|해줘)|주세요)[.?!]*")||rest.matches("[은는이가을를의]"))continue;
            result.addAll(atoms(rest));
        }
        return result;
    }
    private static void add(List<EvidenceCoverage> into,String request,String intent,String subject,List<String> steps,boolean docs,List<String> reasons) {
        add(into,request,intent,subject,steps,docs,reasons,List.of());
    }
    private static void add(List<EvidenceCoverage> into,String request,String intent,String subject,List<String> steps,boolean docs,List<String> reasons,List<String> documentKeys) {
        var requirement=new EvidenceCoverage.Requirement("r"+(into.size()+1),request,intent,subject,steps,docs,List.of(),null,null,reasons,documentKeys);
        into.add(new EvidenceCoverage(docs?EvidenceNeed.N:EvidenceNeed.S,reasons.contains("UNSUPPORTED")?EvidenceCoverage.Status.UNSUPPORTED:EvidenceCoverage.Status.NOT_EXECUTED,false,List.of(),List.of(request),List.of(),requirement));
    }
    /** 선택에서 빠진 근거도 원천 관측 상태와 구별하며, 선택 번호는 원본 목록 기준으로만 연결합니다. */
    public List<EvidenceCoverage> selected(List<EvidenceCoverage> planned,WorkflowOutcome outcome,EvidenceSelection.Selected selected) {
        var result=new ArrayList<EvidenceCoverage>();
        for(var coverage:planned) {
            var requirement=coverage.requirement();if(requirement==null){result.add(coverage);continue;}
            var stages=outcome.stages().stream().filter(stage->requirement.stepIds().contains(stage.stepId())||requirement.intent().equals("incident")&&stage.incident()!=null&&requirement.stepIds().contains(stage.incident().sourceStep())||requirement.documents()&&stage.result().capabilityId().equals("documents.search")).toList();
            var reasons=new LinkedHashSet<>(requirement.reasons());
            if(requirement.intent().equals("incident")) {
                reasons.add("INCIDENT_CAUSALITY_UNVERIFIED");reasons.add("INCIDENT_SCOPE_UNVERIFIED");
                for(var trace:outcome.trace())if(trace.stepId().startsWith("incident-"))reasons.add("INVESTIGATION:"+trace.outcome().name());
            }
            var sources=new ArrayList<EvidenceCoverage.Source>();var numbers=new ArrayList<Integer>();
            for(var stage:stages) {
                var r=stage.result();sources.add(new EvidenceCoverage.Source(stage.stepId(),r.capabilityId(),r.observedAt(),stage.count()));
                if(!Set.of("SUCCESS","EMPTY").contains(r.status().name()))reasons.add(r.status().name());
                r.missingFields().forEach(value->reasons.add("MISSING_FIELD:"+value));r.warnings().forEach(value->reasons.add("WARNING:"+value.name()));
                if(r.metadata()!=null){if(r.metadata().truncated())reasons.add("SOURCE_TRUNCATED");if(!r.metadata().missingRanges().isEmpty())reasons.add("MISSING_RANGES");if(!r.metadata().unverifiedRanges().isEmpty())reasons.add("UNVERIFIED_RANGES");}
            }
            if(stages.isEmpty()&&!reasons.contains("UNSUPPORTED")&&!reasons.contains("REQUEST_NOT_MAPPED"))reasons.add("NOT_EXECUTED");
            for(int i=0;i<selected.units().size();i++)if(belongs(requirement,selected.units().get(i),stages)) {
                numbers.add(i+1);limits(selected.units().get(i),reasons);
            }
            var scoped=fields(requirement,numbers,selected.units());
            if(onlyFields(requirement,scoped))reasons.removeIf(reason->reason.startsWith("MISSING_FIELD:")&&numbers.stream().anyMatch(n->{
                var values=selected.units().get(n-1).values();String key=reason.substring("MISSING_FIELD:".length());
                return values!=null&&values.has(key)&&scoped.stream().noneMatch(field->field.key().equals(key));
            }));
            for(String id:requirement.stepIds())if(stages.stream().noneMatch(stage->stage.stepId().equals(id)))reasons.add("NOT_EXECUTED");
            if(requirement.documents()&&numbers.stream().noneMatch(n->selected.units().get(n-1).sourceType().equals("DOCUMENT")))reasons.add("DOCUMENT_NOT_SELECTED");
            for(String step:requirement.stepIds())if(numbers.stream().noneMatch(n->step.equals(selected.units().get(n-1).stepId()))) {
                var stage=stages.stream().filter(value->value.stepId().equals(step)).findFirst();
                if(stage.isPresent()&&stage.get().observed()) {
                    if(stage.get().count()==0){reasons.add("NO_ROWS");if(stage.get().result().metadata()==null)reasons.add("COMPLETENESS_UNVERIFIED");}
                    else reasons.add("EVIDENCE_NOT_SELECTED:"+step);
                }
            }
            if(selected.truncatedItems())reasons.add("TRUNCATED_ITEMS");
            var status=numbers.isEmpty()?status(stages,coverage.status()):EvidenceCoverage.Status.COLLECTED;
            var next=new EvidenceCoverage.Requirement(requirement.id(),requirement.request(),requirement.intent(),requirement.subject(),requirement.stepIds(),requirement.documents(),numbers,null,null,List.copyOf(reasons),requirement.documentKeys());
            result.add(new EvidenceCoverage(coverage.need(),status,coverage.serverAdded(),sources,coverage.reportItems(),List.copyOf(reasons),next));
        }
        return List.copyOf(result);
    }
    private static EvidenceCoverage.Status status(List<WorkflowOutcome.Stage> stages,EvidenceCoverage.Status fallback) {
        if(stages.stream().anyMatch(stage->stage.observed()&&stage.count()>0))return EvidenceCoverage.Status.COLLECTED;
        for(String state:List.of("DENIED","OUT_OF_RETENTION","SOURCE_UNAVAILABLE","UNSUPPORTED"))if(stages.stream().anyMatch(stage->stage.result().status().name().equals(state)))return EvidenceCoverage.Status.valueOf(state);
        if(stages.stream().anyMatch(stage->stage.observed()&&stage.count()==0))return EvidenceCoverage.Status.NO_DATA;
        return fallback;
    }
    private static boolean belongs(EvidenceCoverage.Requirement r,EvidenceUnit unit,List<WorkflowOutcome.Stage> stages) {
        if(unit.sourceType().equals("DOCUMENT"))return r.documents()&&(!r.documentKeys().isEmpty()?r.documentKeys().contains(unit.location().path("objectKey").asString()):relevant(r.request(),r.subject(),unit.header()+" "+unit.body()));
        if(unit.stepId()==null||!r.stepIds().contains(unit.stepId())&&!(r.intent().equals("incident")&&com.nori.ai.gateway.core.llm.IncidentReport.bound(unit)&&r.stepIds().contains(unit.location().path("originStep").asString())))return false;
        if(!unit.sourceType().equals("SYSTEM"))return r.subject()==null||SearchText.containsExact(unit.body(),r.subject());
        String tool=unit.location().path("toolId").asString("");
        if(stages.stream().noneMatch(stage->stage.stepId().equals(unit.stepId())&&stage.result().capabilityId().equals(tool)))return false;
        String ref=unit.location().path("ref").asString("");
        return r.subject()==null||ref.equals(r.subject())||ref.startsWith(r.subject()+":")
            ||ref.equals(tool+":result-summary")&&unit.values()!=null&&unit.values().path("arguments").path("eqp").asString("").equals(r.subject());
    }
    private static void limits(EvidenceUnit unit,Set<String> reasons) {
        if(!Set.of("SUCCESS","EMPTY").contains(unit.status()))reasons.add(unit.status());
        unit.missingFields().forEach(value->reasons.add("MISSING_FIELD:"+value));unit.warnings().forEach(value->reasons.add("WARNING:"+value));
        if(unit.retentionMeta()!=null){if(unit.retentionMeta().path("truncated").asBoolean(false))reasons.add("SOURCE_TRUNCATED");if(!unit.retentionMeta().path("missingRanges").isEmpty())reasons.add("MISSING_RANGES");if(!unit.retentionMeta().path("unverifiedRanges").isEmpty())reasons.add("UNVERIFIED_RANGES");}
    }
    private static boolean relevant(String request,String subject,String text) {
        String rest=subject==null?request:request.replace(subject,"");
        rest=rest.replaceAll("(?:알려\\s*(?:줘|주세요)|확인(?:\\s*해\\s*주세요|해)?|조회(?:\\s*해\\s*주세요|해)?|주세요|설명(?:\\s*해\\s*주세요|해)?|포함해|안내|방법|사용법|어제|오늘|모두|전부|정보)"," ");
        var anchors=Arrays.stream(rest.split("[^\\p{L}\\p{N}_.-]+")).map(value->value.replaceAll("[은는이가을를의]$","")).filter(value->value.length()>1).toList();
        return !anchors.isEmpty()&&anchors.stream().allMatch(anchor->SearchText.normalize(text).contains(SearchText.normalize(anchor)));
    }
    private record Field(int number,String key,String label,String line,tools.jackson.databind.JsonNode value,boolean typed) {}
    private static List<Field> fields(EvidenceCoverage.Requirement r,List<Integer> numbers,List<EvidenceUnit> units) {
        var result=new ArrayList<Field>();
        for(int number:numbers) {
            var unit=units.get(number-1);if(!unit.sourceType().equals("SYSTEM")||unit.values()==null)continue;
            for(String line:unit.body().split("\\n")) {
                int colon=line.indexOf(": ");if(colon<0)continue;
                String name=line.substring(0,colon).strip();int open=name.lastIndexOf('(');
                String key=open>=0&&name.endsWith(")")?name.substring(open+1,name.length()-1):name;
                String label=open>=0?name.substring(0,open).strip():key;
                var value=unit.values().get(key);if(value==null||!value.isValueNode())continue;
                if(!SearchText.containsExact(r.request(),key)&&!compact(r.request()).contains(compact(label)))continue;
                String raw=value.isString()?value.asString():value.toString();
                result.add(new Field(number,key,label,com.nori.ai.gateway.core.llm.GroundedFacts.kstLine(line.strip()),value,
                    !value.isNull()&&!raw.equals("UNKNOWN")&&line.substring(colon+2).equals(raw)));
            }
        }
        return result;
    }
    private static String compact(String text){return SearchText.normalize(text).replaceAll("\\s+","");}
    private static boolean onlyFields(EvidenceCoverage.Requirement r,List<Field> fields) {
        String rest=compact(r.request());if(r.subject()!=null)rest=rest.replace(compact(r.subject()),"");
        var aliases=new TreeSet<String>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        fields.forEach(field->{aliases.add(compact(field.key()));aliases.add(compact(field.label()));});
        for(String alias:aliases)rest=rest.replace(alias,"");
        return !fields.isEmpty()&&rest.replaceAll("(?:알려(?:줘|주세요)|확인(?:해|해주세요)?|조회(?:해|해주세요)?|값|정보|은|는|이|가|을|를|의|좀|주세요|[?.])","").isBlank();
    }
    /** 요구별 수집 상태만 결과에 싣습니다. 모델 답변은 판정하거나 바꾸지 않습니다. */
    public TerminalSpec complete(TerminalSpec spec,List<EvidenceCoverage> collected,List<EvidenceUnit> units) {
        if(spec.resultPayload()==null)return spec;
        if(collected.stream().noneMatch(value->value.requirement()!=null)&&units.stream().noneMatch(u->u.sourceType().equals("GIT")||u.retentionMeta()!=null&&!u.retentionMeta().path("sourceCoverage").isEmpty()))return spec;
        var payload=new LinkedHashMap<>(spec.resultPayload());
        payload.put("coverage",collected);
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
