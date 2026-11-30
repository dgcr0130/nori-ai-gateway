package com.nori.ai.gateway.core.workflow;

import com.nori.ai.gateway.core.job.*;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.plan.ResourceRef;
import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import java.time.Clock;
import java.util.*;
import com.nori.ai.gateway.core.llm.*;

/** 분류를 다시 부르지 않고 규칙 검색·재선택·작성 허용을 결정합니다. */
public final class WorkflowGrounding {
    public record SourceUnits(List<EvidenceUnit> units,Set<String> invalidSteps,List<String> businessTargets,List<String> codeTargets) {
        public SourceUnits(List<EvidenceUnit> units,Set<String> invalidSteps,List<String> businessTargets){this(units,invalidSteps,businessTargets,List.of());}
        public SourceUnits(List<EvidenceUnit> units,Set<String> invalidSteps){this(units,invalidSteps,List.of());}
        public SourceUnits {units=List.copyOf(units);invalidSteps=Set.copyOf(invalidSteps);businessTargets=List.copyOf(businessTargets);codeTargets=List.copyOf(codeTargets);}
    }
    public interface Inputs {
        SourceUnits collect(JobContext job,WorkflowExecutionPlan plan,WorkflowOutcome outcome);
        Map<String,String> glossary(JobContext job);
        default List<String> permissions(JobContext job,String capabilityId){return List.of();}
        default List<CitedHistoryContext.Pair> history(JobContext job){return List.of();}
    }
    /** 계획을 다시 받지 않는 refresh에서도 최초 관측 업무·코드 대상의 판정을 유지합니다. */
    public record Prepared(WorkflowOutcome outcome,EvidenceSelection.Selected selected,boolean sufficient,Optional<ClassificationService.HistoryPair> history,List<String> businessTargets,List<String> codeTargets) {
        public Prepared(WorkflowOutcome outcome,EvidenceSelection.Selected selected,boolean sufficient,Optional<ClassificationService.HistoryPair> history,List<String> businessTargets){this(outcome,selected,sufficient,history,businessTargets,List.of());}
        public Prepared {businessTargets=List.copyOf(businessTargets);codeTargets=List.copyOf(codeTargets);}
        public Prepared(WorkflowOutcome outcome,EvidenceSelection.Selected selected,boolean sufficient,Optional<ClassificationService.HistoryPair> history){this(outcome,selected,sufficient,history,List.of());}
        public Prepared(WorkflowOutcome outcome,EvidenceSelection.Selected selected,boolean sufficient){this(outcome,selected,sufficient,Optional.empty());}
    }
    @FunctionalInterface public interface TransmissionBudget {
        boolean fits(JobContext job,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history);
        default boolean fits(JobContext job,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> history,List<ComposerService.CoverageDigest> coverage){return fits(job,units,history);}
    }
    private final TransmissionBudget transmission;
    private final DocumentSearch search;private final SearchLanguage language;private final SearchSettings settings;
    private final EvidenceSelection selection;private final Inputs inputs;private final Clock clock;private final ExpiryCheckpoint expiry;
    private final Optional<KnowledgeDocumentStateReader> currentDocuments;
    private final EvidenceCoverageEvaluator coverage=new EvidenceCoverageEvaluator();
    public WorkflowGrounding(DocumentSearch search,SearchLanguage language,SearchSettings settings,EvidenceSelection selection,Inputs inputs,Clock clock,ExpiryCheckpoint expiry) {
        this(search,language,settings,selection,inputs,clock,expiry,(job,units,history)->true);
    }
    public WorkflowGrounding(DocumentSearch search,SearchLanguage language,SearchSettings settings,EvidenceSelection selection,Inputs inputs,Clock clock,ExpiryCheckpoint expiry,TransmissionBudget transmission) {
        this(search,language,settings,selection,inputs,clock,expiry,transmission,Optional.empty());
    }
    /** 생산 조립은 고정 색인과 별개인 현재 문서 상태를 명시적으로 공급합니다. */
    public WorkflowGrounding(DocumentSearch search,SearchLanguage language,SearchSettings settings,EvidenceSelection selection,Inputs inputs,Clock clock,ExpiryCheckpoint expiry,TransmissionBudget transmission,KnowledgeDocumentStateReader currentDocuments) {
        this(search,language,settings,selection,inputs,clock,expiry,transmission,Optional.of(currentDocuments));
    }
    private WorkflowGrounding(DocumentSearch search,SearchLanguage language,SearchSettings settings,EvidenceSelection selection,Inputs inputs,Clock clock,ExpiryCheckpoint expiry,TransmissionBudget transmission,Optional<KnowledgeDocumentStateReader> currentDocuments) {
        this.search=search;this.language=language;this.settings=settings;this.selection=selection;this.inputs=inputs;this.clock=clock;this.expiry=expiry;
        this.transmission=transmission;this.currentDocuments=currentDocuments;
    }
    public List<String> permissions(JobContext job,String capabilityId){return inputs.permissions(job,capabilityId);}
    public Prepared prepare(JobContext job,WorkflowExecutionPlan plan,WorkflowOutcome outcome,ToolCallBudget calls) {
        var source=inputs.collect(job,plan,outcome);var stages=new ArrayList<>(outcome.stages());
        for(int i=0;i<stages.size();i++)if(source.invalidSteps().contains(stages.get(i).stepId()))stages.set(i,failure(stages.get(i),job));
        var targets=SchemaContracts.JSON.convertValue(job.classification().getOrDefault("targets",List.of()),new tools.jackson.core.type.TypeReference<List<ResourceRef>>(){}).stream().map(ResourceRef::ref).toList();
        var rounds=new ArrayList<DocumentSearch.Round>();var traces=new ArrayList<>(outcome.trace());
        var history=currentHistory(job);
        var keyGroups=plan.documents().keyGroups();
        var selected=select(job,rounds,source.units(),history,keyGroups);boolean sufficient=false;
        if(plan.documents().required()) {
            for(int round=0;round<=settings.retryCount();round++) {
                if(round>0&&!calls.tryStartSupplementRound()){traces.add(new WorkflowOutcome.Trace("documents-"+(round+1),WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));break;}
                if(!calls.tryAcquireDocumentSearch()){traces.add(new WorkflowOutcome.Trace("documents.search",WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));break;}
                expiry.assertLive(job.cancellation());
                try {
                    String query=round==0?plan.documents().searchQuery():plan.documents().retryQuery();
                    if(round>0&&query.equals(plan.documents().searchQuery())) {
                        var glossary=inputs.glossary(job);query=glossary.isEmpty()?job.requestInput().maskedQuestion():query+" "+String.join(" ",new TreeMap<>(glossary).values());
                    }
                    var bound=CitedHistoryContext.reference(job);if(bound.isPresent())query=CitedHistoryContext.retrievalQuery(query,bound.get(),history);
                    var ownCodes=new TreeSet<String>();
                    for(var unit:source.units())if(unit.location().path("accessScope").asString().equals("AUTHENTICATED_SELF")
                            &&unit.location().path("actorSubject").asString().equals(job.scope().sub())&&unit.values()!=null)
                        for(var code:unit.values().path("permissionCodes"))if(code.isString()&&code.asString().matches("[A-Z0-9_]{1,64}"))ownCodes.add(code.asString());
                    // 검증 주체의 실제 보유 코드로 설명 자료를 찾고 일반 기능 목록을 본인 작업으로 대체하지 않습니다.
                    if(!ownCodes.isEmpty())query=String.join(" ",ownCodes.stream().limit(16).toList())+" 권한 코드 작업 의미 "+query;
                    var debug=System.getLogger(WorkflowGrounding.class.getName());
                    if(debug.isLoggable(System.Logger.Level.DEBUG))debug.log(System.Logger.Level.DEBUG,
                        "GROUNDING_SEARCH job={0} round={1} querySha={2}",job.jobId(),round,AnswerSnapshot.sha(query));
                    var currentSelection=selected;
                    var searchKeys=new LinkedHashSet<String>();
                    for(var group:keyGroups)if(round==0||currentSelection.units().stream().noneMatch(unit->unit.sourceType().equals("DOCUMENT")&&group.contains(unit.location().path("objectKey").asString())))searchKeys.addAll(group);
                    if(searchKeys.isEmpty())keyGroups.forEach(searchKeys::addAll);
                    var found=search.search(job.scope(),query,job.requestInput().maskedQuestion(),targets,settings,searchKeys,job.cancellation());expiry.assertLive(job.cancellation());
                    var verifiedHistory=currentHistory(job);
                    var verified=found.verified().stream().filter(answer->{
                        var candidate=select(job,List.of(new DocumentSearch.Round(List.of(),List.of(),List.of(),List.of(answer))),List.of(),verifiedHistory);
                        return sufficient(job,targets,List.of(),List.of(),candidate.units(),verifiedHistory);
                    }).toList();
                    found=new DocumentSearch.Round(found.semantic(),found.keyword(),found.identifier(),verified);rounds.add(found);
                    var collected=new HashSet<UUID>();for(var hit:RankFusion.fuse(List.of(found),settings.rrfK()))collected.add(hit.hit().child().id());
                    for(var answer:verified)for(var hit:answer.parents())collected.add(hit.child().id());
                    int count=collected.size();stages.add(documentStage(job,round,count==0?ResultStatus.EMPTY:ResultStatus.SUCCESS,count));
                }catch(InferenceClient.EmbeddingFailed unavailable) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(WorkflowGrounding.class.getName()),"WORKFLOW_GROUNDING_FAILED",unavailable);
                    stages.add(documentStage(job,round,ResultStatus.SOURCE_UNAVAILABLE,0));break;
                }
                history=currentHistory(job);selected=select(job,rounds,source.units(),history,keyGroups);
                sufficient=sufficient(job,targets,source.businessTargets(),source.codeTargets(),selected.units(),history);
                var selectedNow=selected;
                if(sufficient&&keyGroups.stream().allMatch(group->selectedNow.units().stream().anyMatch(unit->unit.sourceType().equals("DOCUMENT")&&group.contains(unit.location().path("objectKey").asString()))))break;
            }
        } else sufficient=sufficient(job,targets,source.businessTargets(),source.codeTargets(),selected.units(),history);
        // 실패 뒤에도 이전 회차의 선택과 자료 상태를 보존합니다.
        history=currentHistory(job);selected=select(job,rounds,source.units(),history,keyGroups);sufficient=sufficient(job,targets,source.businessTargets(),source.codeTargets(),selected.units(),history);
        if(!plan.requirements().isEmpty())selected=boundRequirements(job,plan.requirements(),
            new WorkflowOutcome(stages,outcome.blocks(),outcome.evidence(),outcome.sourceDeps(),traces,outcome.toolExecutionRefs(),outcome.rejection()),selected,history);
        // 스냅샷의 실제 선택 본문과 결속할 수 있는 해시/개수만 남기며 검색식·대상·근거 원문은 로깅하지 않습니다.
        var diagnostic=System.getLogger(WorkflowGrounding.class.getName());
        if(diagnostic.isLoggable(System.Logger.Level.DEBUG))diagnostic.log(System.Logger.Level.DEBUG,
            "GROUNDING_DIAGNOSTIC job={0} planQuerySha={1} planRetrySha={2} targetCount={3} targetsSha={4} selectedBodyShas={5} rounds={6} sufficient={7}",
            job.jobId(),AnswerSnapshot.sha(plan.documents().searchQuery()),AnswerSnapshot.sha(plan.documents().retryQuery()),targets.size(),
            AnswerSnapshot.sha(SchemaContracts.JSON.writeValueAsString(targets)),selected.units().stream().map(u->AnswerSnapshot.sha(u.body())).toList(),rounds.size(),sufficient);
        var docs=new LinkedHashSet<>(outcome.sourceDeps().knowledgeDocuments());
        for(var unit:selected.units())if(unit.sourceType().equals("DOCUMENT"))docs.add(DocumentReferences.key(job.scope().boundSystem(),SchemaContracts.JSON.treeToValue(unit.location(),DocumentLocation.class)));
        var sources=new ArrayList<>(outcome.sourceDeps().sources());
        // 기존 Source 안의 ANY 계약을 바꾸지 않고 각 선택 항목의 필수 권한을 모두 요구합니다.
        for(int i=0;i<selected.units().size();i++)for(String permission:selected.units().get(i).permissions())
            sources.add(new ResultSourceDeps.Source("answer:"+(i+1)+":"+permission,Set.of(permission)));
        var deps=new ResultSourceDeps(sources,List.copyOf(docs));
        var invalidRefs=new HashSet<com.nori.ai.gateway.core.scope.OwnedReference>();var invalidEvidence=new HashSet<String>();
        for(var stage:outcome.stages())if(source.invalidSteps().contains(stage.stepId())) {
            for(var block:stage.result().blocks())invalidRefs.add(block.dataRef());for(var value:stage.result().evidence())invalidEvidence.add(value.evidenceId());
        }
        var blocks=outcome.blocks().stream().filter(b->!invalidRefs.contains(b.dataRef())).toList();
        var evidence=outcome.evidence().stream().filter(e->!invalidEvidence.contains(e.evidenceId())).toList();
        var quoted=new ArrayList<EvidenceUnit>();
        boolean ownPermissions=plan.requirements().stream().anyMatch(value->value.requirement()!=null&&value.requirement().intent().equals("myPermissions"));
        for(var unit:selected.units()) {
            if(unit.sourceType().equals("DOCUMENT")&&plan.documents().quoteKeys().contains(unit.location().path("objectKey").asString())
                    &&unit.location().path("section").asString().endsWith("절차 개요"))
                unit=unit.withValues(SchemaContracts.JSON.createObjectNode().put("documentGuideExcerpt",true));
            if(ownPermissions&&unit.sourceType().equals("DOCUMENT")) {
                // 본인 권한과 별도 문서 요구를 구별하는 기존 서버 key 결속을 작성 시점까지 보존합니다.
                String objectKey=unit.location().path("objectKey").asString();
                var owners=plan.requirements().stream().map(EvidenceCoverage::requirement).filter(Objects::nonNull)
                    .filter(r->r.documents()&&r.documentKeys().contains(objectKey))
                    .map(EvidenceCoverage.Requirement::intent).distinct().toList();
                var metadata=unit.values()==null?SchemaContracts.JSON.createObjectNode():(tools.jackson.databind.node.ObjectNode)unit.values().deepCopy();
                var intents=metadata.putArray("documentRequirementIntents");owners.forEach(intents::add);
                unit=unit.withValues(metadata);
            }
            quoted.add(unit);
        }
        selected=new EvidenceSelection.Selected(quoted,EvidenceSelection.json(quoted),selected.truncatedItems());
        var updated=new WorkflowOutcome(stages,blocks,evidence,deps,traces,outcome.toolExecutionRefs(),outcome.rejection(),outcome.coverage());
        if(!plan.requirements().isEmpty())updated=updated.withCoverage(coverage.selected(plan.requirements(),updated,selected));
        if(!plan.requirements().isEmpty())sufficient=sufficient(job,targets,source.businessTargets(),source.codeTargets(),selected.units(),history,updated.coverage());
        return new Prepared(updated,selected,sufficient,matchedHistory(job,targets,selected.units(),history),source.businessTargets(),source.codeTargets());
    }
    private List<CitedHistoryContext.Pair> currentHistory(JobContext job){return CitedHistoryContext.reference(job).isEmpty()?List.of():inputs.history(job);}
    private List<String> targets(JobContext job){return SchemaContracts.JSON.convertValue(job.classification().getOrDefault("targets",List.of()),new tools.jackson.core.type.TypeReference<List<ResourceRef>>(){}).stream().map(ResourceRef::ref).toList();}
    private Optional<ClassificationService.HistoryPair> matchedHistory(JobContext job,List<String> targets,List<EvidenceUnit> units,List<CitedHistoryContext.Pair> available) {
        return CitedHistoryContext.reference(job).flatMap(bound->CitedHistoryContext.composerHistory(bound,job.requestInput().maskedQuestion(),targets,available,units,job.scope().perm()));
    }
    private boolean sufficient(JobContext job,List<String> targets,List<String> businessTargets,List<String> codeTargets,List<EvidenceUnit> units,List<CitedHistoryContext.Pair> available) {
        return coverage.sufficient(job.requestInput().maskedQuestion(),targets,businessTargets,codeTargets,units,language,settings.coreTermLimit(),inputs.glossary(job))||matchedHistory(job,targets,units,available).isPresent();
    }
    private boolean sufficient(JobContext job,List<String> targets,List<String> businessTargets,List<String> codeTargets,List<EvidenceUnit> units,List<CitedHistoryContext.Pair> available,List<EvidenceCoverage> requirements) {
        if(sufficient(job,targets,businessTargets,codeTargets,units,available))return true;
        // 부분 사실도 원문 요구의 동일한 충분성 경로를 통과해야 합니다. 단순한 근거 개수로 대체하지 않습니다.
        for(var value:requirements)if(value.requirement()!=null){
            var requirement=value.requirement();var facts=new ArrayList<EvidenceUnit>();
            for(int number:requirement.factNumbers())if(number>0&&number<=units.size())facts.add(units.get(number-1));
            var subjects=requirement.subject()==null?List.<String>of():List.of(requirement.subject());
            if(coverage.sufficient(requirement.request(),subjects,businessTargets,codeTargets,facts,language,settings.coreTermLimit(),inputs.glossary(job)))return true;
        }
        return false;
    }
    /** 사실 서술 충분성과 분리한 현재 관측 진단입니다. 선택 전체가 서버 단계에 결속되어야 합니다. */
    public boolean onlyBoundedObservations(JobContext job,Prepared prepared) {
        var units=prepared.selected().units();if(units.isEmpty())return false;
        var reportOwners=new HashSet<String>();var supportOwners=new ArrayList<Set<String>>();
        for(int i=0;i<units.size();i++) {
            var unit=units.get(i);int number=i+1;
            if(unit.observedAt()==null||!job.scope().perm().containsAll(unit.permissions())||!Set.of("SUCCESS","EMPTY","PARTIAL","STALE","CONFLICT").contains(unit.status()))return false;
            if(unit.location().has("ownerSystem")&&!unit.location().path("ownerSystem").asString().equals(job.scope().boundSystem().name()))return false;
            var stage=prepared.outcome().stages().stream().filter(value->value.stepId().equals(unit.stepId())&&value.observed()
                &&value.result().ownerSystem().equals(job.scope().boundSystem())&&value.result().observedAt()!=null
                &&value.result().observedAt().toString().equals(unit.observedAt())&&value.result().status().name().equals(unit.status())
                &&Set.of("SUCCESS","EMPTY","PARTIAL","STALE","CONFLICT").contains(value.result().status().name())).findFirst();
            if(stage.isEmpty())return false;
            var owners=prepared.outcome().coverage().stream().map(EvidenceCoverage::requirement).filter(Objects::nonNull)
                .filter(value->!value.documents()&&value.factNumbers().contains(number)
                    &&(value.stepIds().contains(unit.stepId())||value.intent().equals("incident")&&value.stepIds().contains(unit.location().path("originStep").asString())))
                .map(EvidenceCoverage.Requirement::id).collect(java.util.stream.Collectors.toSet());
            if(owners.isEmpty())return false;
            boolean incident=Set.of("LOG","TRACE","GIT").contains(unit.sourceType())&&com.nori.ai.gateway.core.llm.IncidentReport.bound(unit)
                &&unit.location().path("ownerSystem").asString().equals(job.scope().boundSystem().name());
            String tool=unit.location().path("toolId").asString("");var values=unit.values();
            boolean empty=unit.sourceType().equals("SYSTEM")&&!tool.isEmpty()&&tool.equals(stage.get().result().capabilityId())
                &&unit.location().path("ref").asString().equals(tool+":result-summary")&&stage.get().count()==0
                &&values!=null&&values.path("toolId").asString().equals(tool)&&values.path("status").asString().equals(unit.status())
                &&values.path("count").isIntegralNumber()&&values.path("count").asInt()==0&&values.path("arguments").isObject();
            boolean support=Set.of("LOG","TRACE","GIT").contains(unit.sourceType())&&unit.location().path("toolId").asString("").isEmpty();
            if(!incident&&!empty&&!support)return false;
            if(empty||incident&&unit.sourceType().equals("LOG")&&unit.values().path("incidentRole").asString().equals("PRIMARY"))reportOwners.addAll(owners);
            else supportOwners.add(owners);
        }
        return !reportOwners.isEmpty()&&supportOwners.stream().allMatch(owners->owners.stream().anyMatch(reportOwners::contains));
    }
    private boolean fits(JobContext job,List<EvidenceUnit> units,List<CitedHistoryContext.Pair> available) {
        return fits(job,units,available,List.of());
    }
    private boolean fits(JobContext job,List<EvidenceUnit> units,List<CitedHistoryContext.Pair> available,List<EvidenceCoverage> requirements) {
        try {
            var history=matchedHistory(job,targets(job),units,available);
            var digest=EvidenceCoverageEvaluator.digests(requirements);
            return selection.fitsTransmission(GroundedFacts.data(job.requestInput().maskedQuestion(),units,history,digest),GroundedFacts.output(units.size()).schema())&&transmission.fits(job,units,history,digest);
        }catch(IllegalArgumentException invalid){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(WorkflowGrounding.class.getName()),"WORKFLOW_GROUNDING_FAILED",invalid);return false;}
    }
    private EvidenceSelection.Selected boundRequirements(JobContext job,List<EvidenceCoverage> requirements,WorkflowOutcome outcome,EvidenceSelection.Selected initial,List<CitedHistoryContext.Pair> available) {
        var selected=initial;
        // 요구 상태·경고를 지우는 대신 전송 가능한 전체 근거 단위만 남깁니다. 최종 선택 순서가 인용 번호의 정본입니다.
        while(!selected.units().isEmpty()&&!fits(job,selected.units(),available,coverage.selected(requirements,outcome,selected))) {
            var units=new ArrayList<>(selected.units());var pinned=new HashSet<Integer>();
            // 요구 digest까지 포함한 마지막 축소에서도 별도 절차 문서를 원천 행보다 먼저 버리지 않습니다.
            for(var value:requirements)if(value.requirement()!=null&&value.requirement().documents())for(int i=0;i<units.size();i++)if(units.get(i).sourceType().equals("DOCUMENT")&&value.requirement().documentKeys().contains(units.get(i).location().path("objectKey").asString())){pinned.add(i);break;}
            int remove=units.size()-1;while(remove>=0&&pinned.contains(remove))remove--;if(remove<0)remove=units.size()-1;
            units.remove(remove);selected=new EvidenceSelection.Selected(units,EvidenceSelection.json(units),true);
        }
        return selected;
    }
    private EvidenceSelection.Selected select(JobContext job,List<DocumentSearch.Round> rounds,List<EvidenceUnit> sources,List<CitedHistoryContext.Pair> available) {
        return selection.select(rounds,sources,settings,units->fits(job,units,available));
    }
    private EvidenceSelection.Selected select(JobContext job,List<DocumentSearch.Round> rounds,List<EvidenceUnit> sources,List<CitedHistoryContext.Pair> available,List<List<String>> keyGroups) {
        return selection.select(rounds,sources,settings,units->fits(job,units,available),keyGroups);
    }
    /** 검색 뒤 작성 직전의 현재 접근을 다시 확인하며 과거 답변을 근거로 사용하지 않습니다. */
    public Prepared refresh(JobContext job,Prepared prepared) {
        var units=currentUnits(job,prepared.selected().units());
        boolean permissionRemoved=prepared.selected().units().stream().anyMatch(unit->!job.scope().perm().containsAll(unit.permissions()));
        var selected=new EvidenceSelection.Selected(units,EvidenceSelection.json(units),prepared.selected().truncatedItems()||permissionRemoved);
        var updated=prepared.outcome();
        if(!units.equals(prepared.selected().units())) {
            var previousDocuments=documentKeys(job,prepared.selected().units());var documents=new LinkedHashSet<>(updated.sourceDeps().knowledgeDocuments());
            documents.removeAll(previousDocuments);documents.addAll(documentKeys(job,units));
            var sources=new ArrayList<>(updated.sourceDeps().sources().stream().filter(source->!source.sourceId().startsWith("answer:")).toList());
            for(int i=0;i<units.size();i++)for(String permission:units.get(i).permissions())sources.add(new ResultSourceDeps.Source("answer:"+(i+1)+":"+permission,Set.of(permission)));
            updated=new WorkflowOutcome(updated.stages(),updated.blocks(),updated.evidence(),new ResultSourceDeps(sources,List.copyOf(documents)),updated.trace(),updated.toolExecutionRefs(),updated.rejection(),updated.coverage());
        }
        if(updated.coverage().stream().anyMatch(value->value.requirement()!=null)) {
            selected=boundRequirements(job,updated.coverage(),updated,selected,currentHistory(job));
            updated=updated.withCoverage(coverage.selected(updated.coverage(),updated,selected));
        }
        units=selected.units();
        var available=currentHistory(job);var targets=targets(job);var history=matchedHistory(job,targets,units,available);
        boolean requirements=updated.coverage().stream().anyMatch(value->value.requirement()!=null);
        boolean sufficient=(requirements?sufficient(job,targets,prepared.businessTargets(),prepared.codeTargets(),units,available,updated.coverage()):sufficient(job,targets,prepared.businessTargets(),prepared.codeTargets(),units,available))&&fits(job,units,available,updated.coverage());
        var debug=System.getLogger(WorkflowGrounding.class.getName());
        if(debug.isLoggable(System.Logger.Level.DEBUG))debug.log(System.Logger.Level.DEBUG,"GROUNDING_HISTORY job={0} sourceJob={1} citationSha={2} matched={3} sufficient={4}",job.jobId(),
            CitedHistoryContext.reference(job).map(ref->ref.pair().sourceJobId()).orElse("NONE"),CitedHistoryContext.reference(job).map(ref->AnswerSnapshot.sha(SchemaContracts.JSON.writeValueAsString(ref.pair().citations()))).orElse("NONE"),history.isPresent(),sufficient);
        return new Prepared(updated,selected,sufficient,history,prepared.businessTargets(),prepared.codeTargets());
    }
    private Set<ResultSourceDeps.DocKey> documentKeys(JobContext job,List<EvidenceUnit> units) {
        var keys=new LinkedHashSet<ResultSourceDeps.DocKey>();
        for(var unit:units)if(unit.sourceType().equals("DOCUMENT"))keys.add(DocumentReferences.key(job.scope().boundSystem(),SchemaContracts.JSON.treeToValue(unit.location(),DocumentLocation.class)));
        return keys;
    }
    private List<EvidenceUnit> currentUnits(JobContext job,List<EvidenceUnit> selected) {
        var permitted=selected.stream().filter(unit->job.scope().perm().containsAll(unit.permissions())).toList();
        if(currentDocuments.isEmpty())return permitted;
        var keys=documentKeys(job,permitted);if(keys.isEmpty())return permitted;
        Map<ResultSourceDeps.DocKey,KnowledgeDocumentStateReader.State> states;
        try{states=currentDocuments.orElseThrow().states(job.scope().perm(),keys);}
        catch(RuntimeException unavailable){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"GROUNDING_DOCUMENT_STATE_UNKNOWN",unavailable);states=Map.of();}
        var current=states;
        return permitted.stream().filter(unit->!unit.sourceType().equals("DOCUMENT")||current.get(DocumentReferences.key(job.scope().boundSystem(),SchemaContracts.JSON.treeToValue(unit.location(),DocumentLocation.class)))==KnowledgeDocumentStateReader.State.AVAILABLE).toList();
    }
    private WorkflowOutcome.Stage documentStage(JobContext job,int round,ResultStatus status,int count) {
        boolean observed=status==ResultStatus.SUCCESS||status==ResultStatus.EMPTY;
        var result=new ToolResultEnvelope(null,"documents.search",null,null,job.scope().boundSystem(),status,null,List.of(),observed?clock.instant():null,null,List.of(),List.of(),null,null,null,null,List.of(),List.of(),List.of(),List.of(),List.of());
        return new WorkflowOutcome.Stage("documents-"+(round+1),result,observed,count);
    }
    private WorkflowOutcome.Stage failure(WorkflowOutcome.Stage stage,JobContext job) {
        var r=stage.result();var result=new ToolResultEnvelope(r.toolExecutionId(),r.capabilityId(),r.contractVersion(),r.schemaDigest(),job.scope().boundSystem(),ResultStatus.FAILED,null,List.of(),null,null,r.missingFields(),r.warnings(),ErrorCode.CONTRACT_INVALID,r.traceId(),r.metadata(),null,List.of(),List.of(),List.of(),List.of(),List.of());
        return new WorkflowOutcome.Stage(stage.stepId(),result,false,0,stage.request(),stage.incident());
    }
}
