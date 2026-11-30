package com.nori.ai.gateway.core.workflow;
import com.nori.ai.gateway.core.registry.TaskType;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.Classification;
import com.nori.ai.gateway.core.llm.ClassificationIntent;
import com.nori.ai.gateway.core.plan.PlanStep;
import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.job.TerminalSpec;
import com.nori.ai.gateway.core.result.JobStatus;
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
        var requirement=new EvidenceCoverage.Requirement("r"+(into.size()+1),request,intent,subject,steps,docs,List.of(),List.of(),EvidenceCoverage.Completion.UNANSWERED,reasons,documentKeys);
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
            var next=new EvidenceCoverage.Requirement(requirement.id(),requirement.request(),requirement.intent(),requirement.subject(),requirement.stepIds(),requirement.documents(),numbers,List.of(),EvidenceCoverage.Completion.UNANSWERED,List.copyOf(reasons),requirement.documentKeys());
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
    /** 모델의 선언이나 공통 단어/숫자로 완료하지 않고 검증 후 남은 문장과 원천의 대상·단계·필드 관계를 대조합니다. */
    public List<EvidenceCoverage> answered(List<EvidenceCoverage> selected,GroundedAnswer answer,List<EvidenceUnit> units) {
        var result=new ArrayList<EvidenceCoverage>();
        for(var coverage:selected) {
            var r=coverage.requirement();if(r==null){result.add(coverage);continue;}
            var indexes=new ArrayList<Integer>();var reasons=new LinkedHashSet<>(r.reasons());
            var scoped=fields(r,r.factNumbers(),units);
            if(scoped.stream().anyMatch(field->field.value().isNull()||field.value().isString()&&field.value().asString().equals("UNKNOWN")))reasons.add("UNKNOWN_VALUE");
            String context=selected.stream().map(EvidenceCoverage::requirement).filter(Objects::nonNull)
                .filter(other->Objects.equals(other.subject(),r.subject())&&other.stepIds().equals(r.stepIds())).map(EvidenceCoverage.Requirement::request).collect(java.util.stream.Collectors.joining(" "));
            boolean registrationVerified=com.nori.ai.gateway.core.llm.VerifiedRegistrationFields.covers(r.request(),r.subject(),units,answer.sentences(),context);
            boolean selfVerified=com.nori.ai.gateway.core.llm.VerifiedSelfPermissions.covers(r.intent(),units,answer.sentences());
            if(r.intent().equals("myPermissions")&&!selfVerified&&units.stream().anyMatch(u->u.location().path("accessScope").asString().equals("AUTHENTICATED_SELF")))reasons.add("SELF_PERMISSION_DETAILS_INCOMPLETE");
            var scenario=com.nori.ai.gateway.core.llm.VerifiedScenarioFields.project(r.subject(),r.intent(),units);
            var projected=com.nori.ai.gateway.core.llm.VerifiedRegistrationFields.project(r.request(),r.subject(),units,context);
            if(parameterRequest(r,units)&&!registrationVerified)reasons.add("PARAMETER_RELATION_UNVERIFIED");
            for(int i=0;i<answer.sentences().size();i++) {
                var sentence=answer.sentences().get(i);
                if(!sentence.citations().isEmpty()&&r.factNumbers().containsAll(sentence.citations())&&citationScope(r,sentence.citations(),units)
                        &&(r.subject()==null||SearchText.containsExact(sentence.text(),r.subject())||sentence.citations().stream().allMatch(n->units.get(n-1).boundToBusinessTarget(r.subject())&&r.stepIds().contains(units.get(n-1).stepId())))
                        &&(registrationVerified?projected.orElseThrow().sentences().contains(sentence):
                            relevant(r.request(),r.subject(),sentence.text())||scoped.stream().anyMatch(field->sentence.citations().contains(field.number())&&sentence.text().contains(field.label()))
                            ||r.intent().equals("incident")&&sentence.citations().stream().allMatch(n->com.nori.ai.gateway.core.llm.IncidentReport.bound(units.get(n-1)))
                            ||documentContext(r,sentence,selected,units)||selfVerified||scenario.map(p->p.sentences().contains(sentence)).orElse(false)||r.documents()&&!r.documentKeys().isEmpty()&&sentence.citations().stream().anyMatch(n->r.documentKeys().contains(units.get(n-1).location().path("objectKey").asString()))))indexes.add(i+1);
            }
            boolean verified=!indexes.isEmpty()&&(registrationVerified||selfVerified||fieldBound(r,answer,indexes,units));
            if(indexes.isEmpty())reasons.add("ANSWER_MISSING");else if(!verified)reasons.add("SEMANTIC_UNVERIFIED");
            if(answer.kind().equals("PARTIAL")&&!verified)reasons.add("ANSWER_PARTIAL");
            var completion=indexes.isEmpty()?EvidenceCoverage.Completion.UNANSWERED:!verified?EvidenceCoverage.Completion.UNVERIFIED:reasons.isEmpty()?EvidenceCoverage.Completion.ANSWERED:EvidenceCoverage.Completion.PARTIAL;
            var next=new EvidenceCoverage.Requirement(r.id(),r.request(),r.intent(),r.subject(),r.stepIds(),r.documents(),r.factNumbers(),indexes,completion,List.copyOf(reasons),r.documentKeys());
            result.add(new EvidenceCoverage(coverage.need(),coverage.status(),coverage.serverAdded(),coverage.sources(),coverage.reportItems(),List.copyOf(reasons),next));
        }
        return List.copyOf(result);
    }
    private static boolean citationScope(EvidenceCoverage.Requirement r,List<Integer> numbers,List<EvidenceUnit> units) {
        for(int number:numbers) {
            var unit=units.get(number-1);if(unit.sourceType().equals("DOCUMENT"))continue;
            if(unit.stepId()==null||!r.stepIds().contains(unit.stepId())&&!(r.intent().equals("incident")&&com.nori.ai.gateway.core.llm.IncidentReport.bound(unit)&&r.stepIds().contains(unit.location().path("originStep").asString())))return false;
            if(unit.sourceType().equals("SYSTEM")&&r.subject()!=null) {
                String ref=unit.location().path("ref").asString("");
                if(unit.values()!=null&&unit.values().has("eqpId")&&!unit.values().path("eqpId").asString().equals(r.subject()))return false;
                boolean summary=ref.equals(unit.location().path("toolId").asString()+":result-summary")&&unit.values()!=null&&unit.values().path("arguments").path("eqp").asString().equals(r.subject());
                if(!summary&&!ref.equals(r.subject())&&!ref.startsWith(r.subject()+":")&&!com.nori.ai.gateway.core.llm.VerifiedRegistrationFields.bound(unit,units,r.subject()))return false;
            }
        }
        return true;
    }
    private static boolean documentContext(EvidenceCoverage.Requirement r,GroundedAnswer.Sentence sentence,List<EvidenceCoverage> coverage,List<EvidenceUnit> units) {
        if(!r.documents())return false;
        for(int n:sentence.citations()) {
            var unit=units.get(n-1);if(!unit.sourceType().equals("DOCUMENT"))continue;
            // 주제가 헤더에만 있는 정상 절차도 연결하되 같은 문서를 여러 요구가 공유하면 구획 의미를 추측하지 않습니다.
            long owners=coverage.stream().filter(value->value.requirement()!=null&&value.requirement().documents()&&value.requirement().factNumbers().contains(n)).count();
            if(owners==1&&com.nori.ai.gateway.core.llm.GroundedFacts.kstText(unit.body()).contains(sentence.text()))return true;
        }
        return false;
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
    private static boolean parameterRequest(EvidenceCoverage.Requirement r,List<EvidenceUnit> units) {
        for(int n:r.factNumbers()) {
            var values=units.get(n-1).values();if(values==null||!values.has("paramName")||!values.has("paramValue")||!values.has("paramVersion"))continue;
            if(SearchText.containsExact(r.request(),values.path("paramName").asString("")))return true;
            if(fields(r,List.of(n),units).stream().anyMatch(field->Set.of("paramName","paramValue","paramVersion").contains(field.key())))return true;
        }
        return false;
    }
    private static boolean fieldBound(EvidenceCoverage.Requirement r,GroundedAnswer answer,List<Integer> indexes,List<EvidenceUnit> units) {
        // 자유 서술·절차·인과성은 토큰 검사만으로 전부 답했다고 인증할 수 없습니다.
        if(r.documents()||r.subject()==null||r.factNumbers().isEmpty())return false;
        var fields=fields(r,r.factNumbers(),units);if(!onlyFields(r,fields)||parameterRequest(r,units))return false;
        var covered=new HashSet<Field>();var sentences=new HashSet<Integer>();
        for(var field:fields)if(field.typed())for(int i:indexes) {
            var sentence=answer.sentences().get(i-1);String text=sentence.text().strip();
            if(com.nori.ai.gateway.core.llm.VerifiedRegistrationFields.ownershipMatches(text,sentence.citations(),units)
                    &&sentence.citations().contains(field.number())&&(text.equals(field.line())||text.equals(r.subject()+" "+field.line()))) {covered.add(field);sentences.add(i);}
        }
        return !fields.isEmpty()&&covered.containsAll(fields)&&sentences.containsAll(indexes);
    }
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
    private static List<String> acquisitionNotices(Map<String,Object> payload,List<EvidenceUnit> units) {
        var result=new ArrayList<String>();var seen=new HashSet<String>();
        var summaries=SchemaContracts.JSON.valueToTree(payload.getOrDefault("toolSummary",List.of()));
        for(var summary:summaries)for(var scope:summary.path("retentionMeta").path("sourceCoverage")) {
            if(scope.path("limitations").isEmpty()&&scope.path("missingRanges").isEmpty()&&scope.path("unverifiedRanges").isEmpty())continue;
            String key=scope.toString();if(!seen.add(key))continue;
            result.add("- 로그 "+scope.path("namespace").asString()+"/"+scope.path("source").asString()+": 요청 "+range(scope.path("requestedRange"))+"; 조회 시도 "+ranges(scope.path("scannedRanges"))+"; 누락 "+ranges(scope.path("missingRanges"))+"; 미확인 "+ranges(scope.path("unverifiedRanges"))+"; 제한 "+String.join(", ",scope.path("limitations").valueStream().map(v->collectionReason(v.asString())).toList()));
            int issueCount=0;for(var issue:scope.path("issues")){if(issueCount++>=6){result.add("  추가 사유별 구간은 저장된 원본에 있습니다.");break;}result.add("  "+collectionReason(issue.path("reason").asString())+": "+range(issue.path("range")));}
        }
        int code=0;
        for(var unit:units)if(unit.sourceType().equals("GIT")) {
            var body=SchemaContracts.parse(unit.body());String key=unit.location()+":"+body.path("startLine")+":"+body.path("endLine")+":"+body.path("startCodepoint");
            if(!seen.add(key))continue;if(code++>=6){result.add("- 추가 코드 확인 범위는 저장된 근거에 있으며 화면 요약에서 제외되었습니다.");break;}
            result.add("- 코드 "+unit.location().path("sourceRepo").asString()+"/"+unit.location().path("path").asString()+": 줄 "+(body.path("startLine").asInt()>0?body.path("startLine").asInt()+"~"+body.path("endLine").asInt():"미확인")+", 요청 ref "+body.path("requestedRef").asString(unit.location().path("ref").asString())+", 확인 commit "+body.path("resolvedCommit").asString("UNKNOWN")+", "+(body.path("codeRefKind").asString("UNKNOWN").equals("DEPLOYED_SOURCE_COMMIT")?"배포 계보로 확인한 소스 commit":"현재 승인 ref(당시 배포 미확인)")+", 당시 배포 commit "+body.path("deployedSourceCommit").asString("UNKNOWN")+", 잘림 "+body.path("truncated").asBoolean(false)+", 다음 문자 위치 "+body.path("nextCodepoint").asInt(-1)+". 줄 밖 호출부·설정·운영 원인은 미확인입니다.");
        }
        return result;
    }
    private static String range(tools.jackson.databind.JsonNode value) {
        if(!value.isObject())return "미확인";
        return "["+collectionTime(value.path("startAt").asString())+" ~ "+collectionTime(value.path("endAt").asString())+")";
    }
    private static String collectionTime(String value) {
        var instant=java.time.Instant.parse(value);
        return instant.getNano()==0?com.nori.ai.gateway.core.llm.GroundedFacts.kst(value):java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(java.time.ZoneId.of("Asia/Seoul")))+" (KST)";
    }
    private static String collectionReason(String value) {
        return switch(value){case "RETENTION_UNKNOWN"->"보관 범위 미확인";case "RETENTION_GAP","OUT_OF_RETENTION"->"보관 범위 밖";case "SAME_TIMESTAMP_SATURATION"->"동일 나노초 로그 상한 포화";case "FOREIGN_LABELS_REJECTED"->"허용 범위 밖 응답 제외";case "TOTAL_LIMIT"->"전체 로그 건수 상한";case "DEADLINE"->"조회 마감 도달";case "SOURCE_FAILURE"->"원천 조회 실패";case "RETENTION_SOURCE_FAILURE"->"보관 정보 조회 실패";default->"미확인 수집 범위";};
    }
    private static String ranges(tools.jackson.databind.JsonNode values) {
        if(values.isEmpty())return "없음";var result=new ArrayList<String>();
        for(var value:values){if(result.size()==4){result.add("외 "+(values.size()-4)+"개 구간(저장된 원본 참조)");break;}result.add(range(value));}
        return String.join(", ",result);
    }
    private static String reasonText(String reason) {
        if(reason.startsWith("INVESTIGATION:"))return "후속 조사 종료: "+investigationReason(reason.substring("INVESTIGATION:".length()));
        if(reason.startsWith("EVIDENCE_NOT_SELECTED"))return "선택 예산 안에 해당 요구의 근거가 없습니다";
        if(reason.startsWith("MISSING_FIELD"))return "수집 자료에 누락 항목이 있습니다";
        if(reason.startsWith("WARNING"))return "수집 경고가 있어 전체 범위 확인을 보장할 수 없습니다";
        return switch(reason) {
            case "INCIDENT_CAUSALITY_UNVERIFIED" -> "로그 관측·코드 조건은 운영 원인 입증과 구분됩니다";
            case "INCIDENT_SCOPE_UNVERIFIED" -> "조회된 오류 후보의 분석이며 전체 장애 건수는 미확인입니다";
            case "DENIED" -> "조회 권한이 거부되었습니다";
            case "SOURCE_UNAVAILABLE" -> "원천 조회를 완료하지 못했습니다";
            case "FAILED" -> "원천 조회가 실패했습니다";
            case "OUT_OF_RETENTION" -> "보관 범위 밖의 자료입니다";
            case "MISSING_RANGES" -> "수집하지 못한 기간이 있습니다";
            case "UNVERIFIED_RANGES" -> "보관 여부를 확인하지 못한 기간이 있습니다";
            case "TRUNCATED_ITEMS", "SOURCE_TRUNCATED" -> "예산 또는 항목 제한으로 일부 자료가 제외되었습니다";
            case "DOCUMENT_NOT_SELECTED" -> "답변에 필요한 문서 근거가 없습니다";
            case "STALE" -> "최신 자료가 아닐 수 있습니다";
            case "CONFLICT" -> "서로 맞지 않는 자료를 확정하지 못했습니다";
            case "PARTIAL" -> "수집 자료가 부분적입니다";
            case "ANSWER_MISSING" -> "이 요구에 연결된 검증된 답변이 없습니다";
            case "ANSWER_PARTIAL" -> "작성한 답변의 일부를 검증하지 못했습니다";
            case "SEMANTIC_UNVERIFIED", "DECOMPOSITION_UNVERIFIED" -> "요구의 의미와 답변 전체 충족 여부를 확인하지 못했습니다";
            case "REQUEST_NOT_MAPPED" -> "이 요구를 실행 계획에 연결하지 못했습니다";
            case "UNSUPPORTED" -> "이 요구에 사용할 수 있는 조회 또는 문서 제공자가 없습니다";
            case "PARAMETER_RELATION_UNVERIFIED" -> "파라미터 이름·값·버전과 적용 버전의 관계를 확인하지 못했습니다";
            case "NOT_EXECUTED" -> "필요한 조회를 실행하지 못했습니다";
            case "UNKNOWN_VALUE" -> "수집 자료에 미확인 값이 있습니다";
            case "SELF_PERMISSION_DETAILS_INCOMPLETE" -> "본인 권한 코드·API 정의의 일부를 출력 예산 또는 검증 제한으로 설명하지 못했습니다";
            case "NO_ROWS" -> "조회 범위에서 본문 자료가 반환되지 않았습니다";
            case "COMPLETENESS_UNVERIFIED" -> "전체 조회 범위의 완전성은 미확인입니다";
            default -> "자료 수집 또는 답변 확인을 완료하지 못했습니다";
        };
    }
    /** 기계 상태는 그대로 저장하고 사건 보고와 범위 안내에는 같은 한국어 설명을 사용합니다. */
    public static String investigationReason(String reason) {
        return switch(reason) {
            case "OPTIONAL_STEP_OMITTED" -> "선택 조회를 생략했습니다";
            case "SKIPPED_NO_INPUT" -> "조회에 필요한 입력이 없습니다";
            case "TOOL_LIMIT_REACHED" -> "호출 한도에 도달했습니다";
            case "SUPPLEMENT_REJECTED" -> "추가 조회 계획이 검증에서 거부되었습니다";
            case "NO_STABLE_IDENTIFIER" -> "후속 조회에 사용할 안정 식별자가 없습니다";
            case "AMBIGUOUS_IDENTIFIER" -> "식별자가 여러 개여서 후속 대상을 확정하지 못했습니다";
            case "NO_NEW_EVIDENCE" -> "이번 조회에서 새 근거를 얻지 못했습니다";
            case "ALREADY_VISITED" -> "이미 실행한 같은 조회를 반복하지 않았습니다";
            case "INVESTIGATION_BOUNDED" -> "정해진 범위의 후속 조사를 마쳤습니다";
            case "NEW_OBSERVATION_NOT_EXPANDED" -> "새 후보를 발견했으나 추가 분석하지 않았습니다";
            default -> "조사 종료 사유를 확인하지 못했습니다";
        };
    }
    public static String sourceStatusText(String status) {
        return switch(status) {
            case "SUCCESS" -> "자료를 확인했습니다";
            case "EMPTY" -> "조회된 자료가 없습니다";
            case "TIMEOUT" -> "조회 제한 시간에 도달했습니다";
            case "ACCEPTED_ASYNC" -> "조회 요청이 접수됐으며 완료 여부는 미확인입니다";
            case "PARTIAL","STALE","CONFLICT","DENIED","UNSUPPORTED","SOURCE_UNAVAILABLE","FAILED","OUT_OF_RETENTION" -> reasonText(status);
            default -> "조회 상태를 확인하지 못했습니다";
        };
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
