package com.nori.ai.gateway.core.workflow;

import com.nori.ai.gateway.core.authz.*;
import com.nori.ai.gateway.core.cache.ToolResultCache;
import com.nori.ai.gateway.core.blocks.*;
import com.nori.ai.gateway.core.dispatch.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.JobContext;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.result.*;
import java.time.*;
import java.util.*;

public final class WorkflowExecutor {
    private static final int FOLLOWUP_CONTEXT_LINES=80;
    /** record는 실제 Tool 호출, blocked는 호출 전에 막힌 단계 1회를 남긴다. trace는 dispatcher 사전 거절일 때만 있다. */
    public interface ExecutionRecorder {
        void record(JobContext job,ToolDispatcher.InvocationRecord invocation);
        void blocked(JobContext job,String capabilityId,ResultStatus status,Optional<ExecutionContext.DispatchTrace> trace);
    }
    private final CapabilityRegistry registry;private final PlanValidator validator;private final ToolDispatcher dispatcher;private final SourceAuthorizationStep authorization;
    private final ExpiryCheckpoint expiry;private final Clock clock;private final ToolResultCache cache;private final BlockBuilder blocks;private final ExecutionRecorder recorder;
    private final LogSummarizer summarizer;private final GeneralQueryHelpBuilder help;private final EvidenceCoverageEvaluator coverage;private final java.util.function.Supplier<ToolCallBudget> budgets;private final ReportSections reports=new ReportSections(new UiSchemaValidator());
    public WorkflowExecutor(CapabilityRegistry registry,PlanValidator validator,ToolDispatcher dispatcher,SourceAuthorizationStep authorization,ExpiryCheckpoint expiry,Clock clock,ToolResultCache cache,BlockBuilder blocks,ExecutionRecorder recorder,LogSummarizer summarizer,GeneralQueryHelpBuilder help) {
        this(registry,validator,dispatcher,authorization,expiry,clock,cache,blocks,recorder,summarizer,help,new EvidenceCoverageEvaluator());
    }
    public WorkflowExecutor(CapabilityRegistry registry,PlanValidator validator,ToolDispatcher dispatcher,SourceAuthorizationStep authorization,ExpiryCheckpoint expiry,Clock clock,ToolResultCache cache,BlockBuilder blocks,ExecutionRecorder recorder,LogSummarizer summarizer,GeneralQueryHelpBuilder help,EvidenceCoverageEvaluator coverage) {
        this(registry,validator,dispatcher,authorization,expiry,clock,cache,blocks,recorder,summarizer,help,coverage,ToolCallBudget::new);
    }
    /** {@code budgets} 는 Job 실행마다 새 Tool 호출 한도를 만든다(운영 = SPEC §28.8 기본 한도). */
    public WorkflowExecutor(CapabilityRegistry registry,PlanValidator validator,ToolDispatcher dispatcher,SourceAuthorizationStep authorization,ExpiryCheckpoint expiry,Clock clock,ToolResultCache cache,BlockBuilder blocks,ExecutionRecorder recorder,LogSummarizer summarizer,GeneralQueryHelpBuilder help,EvidenceCoverageEvaluator coverage,java.util.function.Supplier<ToolCallBudget> budgets) {
        this.budgets=Objects.requireNonNull(budgets);
        this.registry=registry;this.validator=validator;this.dispatcher=dispatcher;this.authorization=authorization;this.expiry=expiry;this.clock=clock;this.cache=cache;this.blocks=blocks;this.recorder=recorder;
        this.summarizer=summarizer;this.help=help;this.coverage=Objects.requireNonNull(coverage);
    }
    public WorkflowOutcome run(JobContext job,WorkflowExecutionPlan plan,WorkflowResourceResolver resolver) {
        return run(job,plan,resolver,budgets.get());
    }
    /** 규칙 문서 검색도 실제 도구 실행과 같은 Job 호출 예산을 소비합니다. */
    public WorkflowOutcome run(JobContext job,WorkflowExecutionPlan plan,WorkflowResourceResolver resolver,ToolCallBudget callBudget) {
        expiry.assertLive(job.cancellation());
        List<WorkflowOutcome.Trace> traces=new ArrayList<>();
        Set<String> selected=new HashSet<>();plan.steps().forEach(step->selected.add(step.definition().stepId()));
        for(var step:plan.definition().steps())if(!selected.contains(step.stepId()))traces.add(new WorkflowOutcome.Trace(step.stepId(),WorkflowOutcome.TraceOutcome.OPTIONAL_STEP_OMITTED));
        var preparation=validator.prepare(plan.toolPlan(),job.scope(),resolver);
        if(preparation instanceof PlanValidator.Rejected rejected)return new WorkflowOutcome(List.of(),List.of(),List.of(),emptyDeps(),traces,List.of(),Optional.of(rejected.outcome()));
        if(preparation instanceof PlanValidator.ReadRejected rejected) {
            var denied=new ToolResultEnvelope(null,"resource.lookup",null,null,job.scope().boundSystem(),rejected.status(),null,List.of(),null,null,List.of(),List.of(),null,null,null,null,List.of(),List.of(),List.of(),List.of(),List.of());
            return new WorkflowOutcome(List.of(new WorkflowOutcome.Stage("resource",denied,false,0)),List.of(),List.of(),emptyDeps(),traces,List.of(),Optional.empty());
        }
        var prepared=(PlanValidator.Prepared)preparation;
        var state=new RunState(new ArrayList<>(),new ArrayList<>(),new ArrayList<>(),new ArrayList<>(),new HashSet<>(),new ResultSourceDepsRecorder(),new HashMap<>(),callBudget,traces,new HashMap<>());
        var rejected=runSteps(job,plan,prepared,plan.steps(),resolver,state);
        if(rejected.isPresent())return rejected.get();
        var incidents=IncidentInvestigation.requested(job)?IncidentInvestigation.observations(state.stages(),summarizer):List.<IncidentInvestigation.Observation>of();
        if(!incidents.isEmpty()){investigate(job,plan,resolver,state,incidents);refreshIncidentAccess(job,resolver,state);}
        var ui=new ArrayList<>(state.ui());
        if(plan.definition().answerSource()==WorkflowDefinition.AnswerSource.REGISTRY_VIEW)ui.addAll(help.build(registry.view(job.scope()),job.scope().perm()));
        return new WorkflowOutcome(state.stages(),ui,state.evidence(),state.deps().snapshot(),traces,state.refs(),Optional.empty());
    }
    /** 한 Job 실행의 누적 상태. 1차 단계와 보완 round 단계가 같은 기록·의존성·바인딩·호출 한도를 공유한다. */
    private record RunState(List<WorkflowOutcome.Stage> stages,List<ResultBlock> ui,List<Evidence> evidence,List<String> refs,Set<String> actualIds,
            ResultSourceDepsRecorder deps,Map<String,StepBinding> bindings,ToolCallBudget calls,List<WorkflowOutcome.Trace> traces,Map<String,IncidentInvestigation.Observation> incidents) {}
    private void investigate(JobContext job,WorkflowExecutionPlan initial,WorkflowResourceResolver resolver,RunState state,List<IncidentInvestigation.Observation> events) {
        var active=initial;
        if(!state.calls().tryStartSupplementRound()){state.traces().add(new WorkflowOutcome.Trace("incident-round",WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));return;}
        var visited=new HashSet<String>();initial.toolPlan().plan().forEach(step->visited.add(queryKey(step)));
        var traceSteps=new HashMap<String,String>();int sequence=0;
        // 순서가 고정된 좁은 탐색입니다. 한 원천의 무진척을 다른 원천의 성공으로 덮지 않습니다.
        for(String capability:List.of("logs.search","trace.search","git.searchCode"))for(var event:events) {
            expiry.assertLive(job.cancellation());resolver.beforeRead();
            var ids=event.identifiers();String id=event.id()+"-"+(++sequence);
            boolean ambiguous=ids.traces().size()>1;
            boolean stable=capability.equals("trace.search")?ids.traces().size()==1:capability.equals("logs.search")?ids.traces().size()==1||ids.codeQuery()!=null:ids.codeQuery()!=null;
            if(!stable||ambiguous){state.traces().add(new WorkflowOutcome.Trace(id,ambiguous?WorkflowOutcome.TraceOutcome.AMBIGUOUS_IDENTIFIER:WorkflowOutcome.TraceOutcome.NO_STABLE_IDENTIFIER));continue;}
            if(!state.calls().available(capability)){state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));continue;}
            var depends=new ArrayList<String>();depends.add(event.sourceStep());
            if(capability.equals("git.searchCode")&&traceSteps.containsKey(event.id()))depends.add(traceSteps.get(event.id()));
            var step=IncidentInvestigation.lookup(event,capability,id,depends);
            if(!visited.add(queryKey(step))){state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.ALREADY_VISITED));continue;}
            var candidate=append(active,step);var preparation=validator.prepare(candidate.toolPlan(),job.scope(),resolver);
            if(!(preparation instanceof PlanValidator.Prepared prepared)){state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.SUPPLEMENT_REJECTED));continue;}
            state.incidents().put(id,event);int before=state.stages().size();
            var failed=runSteps(job,candidate,prepared,List.of(candidate.steps().getLast()),resolver,state);
            if(failed.isPresent()){state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.SUPPLEMENT_REJECTED));continue;}
            active=candidate;
            if(state.stages().size()>before) {
                var stage=state.stages().getLast();
                if(capability.equals("trace.search")&&stage.observed())traceSteps.put(event.id(),id);
                if(!stage.observed()||stage.count()==0||capability.equals("logs.search")&&stage.result().blocks().stream().flatMap(b->java.util.stream.StreamSupport.stream(b.content().path("items").spliterator(),false)).allMatch(row->row.path("text").asString().equals(event.text())&&row.path("occurredAt").asString().equals(event.occurredAt())&&row.path("app").asString().equals(event.app())&&row.path("namespace").asString().equals(event.namespace())))
                    state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.NO_NEW_EVIDENCE));
            }
        }
        // 검색에서 실제 확보한 경로·commit·stack 줄만 추가로 읽습니다. 임의 경로나 ref를 만들지 않습니다.
        for(var event:events) {
            var candidates=IncidentInvestigation.related(event,state.stages()).stream().filter(s->s.result().capabilityId().equals("git.searchCode")&&s.observed()).toList();
            PlanStep extra=null;String id=event.id()+"-context";
            for(var stage:candidates)for(var block:stage.result().blocks())for(var row:block.content().path("items")) {
                int frame=event.identifiers().frames().stream().filter(f->row.path("path").asString().endsWith("/"+f.file())||row.path("path").asString().equals(f.file())).mapToInt(LogSummarizer.Frame::line).findFirst().orElse(-1);
                boolean outside=frame>0&&(frame<row.path("startLine").asInt()||frame>row.path("endLine").asInt());
                boolean alreadyCovered=candidates.stream().flatMap(s->s.result().blocks().stream()).flatMap(b->java.util.stream.StreamSupport.stream(b.content().path("items").spliterator(),false))
                    .anyMatch(other->other.path("path").equals(row.path("path"))&&other.path("resolvedCommit").equals(row.path("resolvedCommit"))&&other.path("readKind").asString().equals("FILE_LINE_WINDOW")&&!other.path("truncated").asBoolean(false)&&frame>0&&frame>=other.path("startLine").asInt()&&frame<=other.path("endLine").asInt());
                if(alreadyCovered)continue;
                boolean clipped=stage.request()!=null&&stage.request().arguments().has("path")&&row.path("readKind").asString().equals("FILE_LINE_WINDOW")&&row.path("truncated").asBoolean(false)&&row.path("nextCodepoint").asInt(-1)>=0;
                if(!outside&&!clipped||!row.path("resolvedCommit").asString().matches("[0-9a-f]{40}|[0-9a-f]{64}"))continue;
                var args=SchemaContracts.JSON.createObjectNode().put("sourceRepo",row.path("sourceRepo").asString()).put("path",row.path("path").asString()).put("expectedCommit",row.path("resolvedCommit").asString()).put("service",event.app()).put("namespace",event.namespace());
                int from=outside?Math.max(1,frame-20):stage.request().arguments().path("fromLine").asInt(1);
                int to=outside?from+FOLLOWUP_CONTEXT_LINES-1:stage.request().arguments().path("toLine").asInt(from+FOLLOWUP_CONTEXT_LINES-1);
                args.put("fromLine",from).put("toLine",to).put("codepointOffset",outside?0:row.path("nextCodepoint").asInt());
                extra=new PlanStep(id,"git.searchCode",List.of(stage.stepId()),List.of(),args);break;
            }
            if(extra!=null) {
                if(!state.calls().available(extra.capabilityId()))state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));
                else if(visited.add(queryKey(extra))) {
                    var candidate=append(active,extra);var preparation=validator.prepare(candidate.toolPlan(),job.scope(),resolver);
                    if(preparation instanceof PlanValidator.Prepared prepared){state.incidents().put(id,event);runSteps(job,candidate,prepared,List.of(candidate.steps().getLast()),resolver,state);active=candidate;}
                    else state.traces().add(new WorkflowOutcome.Trace(id,WorkflowOutcome.TraceOutcome.SUPPLEMENT_REJECTED));
                }
            }
            state.traces().add(new WorkflowOutcome.Trace(event.id(),WorkflowOutcome.TraceOutcome.INVESTIGATION_BOUNDED));
        }
        var initialIds=events.stream().map(IncidentInvestigation.Observation::id).collect(java.util.stream.Collectors.toSet());
        for(var found:IncidentInvestigation.observations(state.stages(),summarizer))if(!initialIds.contains(found.id()))state.traces().add(new WorkflowOutcome.Trace(found.id(),WorkflowOutcome.TraceOutcome.NEW_OBSERVATION_NOT_EXPANDED));
    }
    /** 후속 실행 중 철회된 원천은 선택·보고에 다시 노출하지 않고 그 의존 단계에도 전파합니다. */
    private void refreshIncidentAccess(JobContext job,WorkflowResourceResolver resolver,RunState state) {
        var status=new HashMap<String,ResultStatus>();var sourceStatus=new HashMap<String,ResultStatus>();
        for(int i=0;i<state.stages().size();i++) {
            var stage=state.stages().get(i);var manifest=registry.find(job.scope(),stage.result().capabilityId()).orElse(null);if(manifest==null)continue;
            expiry.assertLive(job.cancellation());resolver.beforeRead();
            ResultStatus denied=sourceStatus.computeIfAbsent(manifest.sourceAllowlistRef(),key->{
                var decision=authorization.authorizeBefore(key,job.scope(),resolver.delegatedCall());
                return decision instanceof SourceAuthorizationStep.Granted?ResultStatus.SUCCESS:decision instanceof SourceAuthorizationStep.SourceUnavailable?ResultStatus.SOURCE_UNAVAILABLE:ResultStatus.DENIED;
            });
            if(stage.request()!=null)for(String dependency:stage.request().dependsOn())if(Set.of(ResultStatus.DENIED,ResultStatus.SOURCE_UNAVAILABLE).contains(status.getOrDefault(dependency,ResultStatus.SUCCESS)))denied=status.get(dependency);
            if(denied!=ResultStatus.SUCCESS)stage=new WorkflowOutcome.Stage(stage.stepId(),failure(manifest,denied),false,0,stage.request(),stage.incident());
            state.stages().set(i,stage);status.put(stage.stepId(),stage.result().status());
        }
        state.ui().clear();state.evidence().clear();
        for(var stage:state.stages())registry.find(job.scope(),stage.result().capabilityId()).ifPresent(m->{state.ui().addAll(blocks.build(m,stage.result()));state.evidence().addAll(stage.result().evidence());});
    }
    private String queryKey(PlanStep step){return step.capabilityId()+"\n"+SchemaContracts.canonicalize(step.arguments().toString());}
    private WorkflowExecutionPlan append(WorkflowExecutionPlan plan,PlanStep step) {
        var declaration=new WorkflowDefinition.Step(step.stepId(),step.capabilityId(),null,step.dependsOn(),false,List.of());
        var declarations=new ArrayList<>(plan.definition().steps());declarations.add(declaration);var steps=new ArrayList<>(plan.steps());steps.add(new WorkflowExecutionPlan.ExecutionStep(declaration,step));
        var tools=new ArrayList<>(plan.toolPlan().plan());tools.add(step);var original=plan.toolPlan();
        var definition=new WorkflowDefinition(plan.definition().ownerSystem(),plan.definition().taskType(),declarations,plan.definition().answerSource(),plan.definition().defaultWindowLength());
        return new WorkflowExecutionPlan(definition,new PlanEnvelope(original.requestId(),original.conversationId(),original.userRequest(),original.targetResources(),original.taskType(),tools),steps,plan.documents(),plan.requirements());
    }
    /** 단계를 순서대로 실행한다. 입력 검증 실패면 그 시점까지의 결과와 거절을 담은 Outcome 을 돌려준다. */
    private Optional<WorkflowOutcome> runSteps(JobContext job,WorkflowExecutionPlan plan,PlanValidator.Prepared prepared,List<WorkflowExecutionPlan.ExecutionStep> executions,WorkflowResourceResolver resolver,RunState state) {
        var stages=state.stages();var ui=state.ui();var evidence=state.evidence();var refs=state.refs();var actualIds=state.actualIds();var deps=state.deps();var bindings=state.bindings();var calls=state.calls();var traces=state.traces();
        for(var execution:executions) {
            long logStarted=System.nanoTime();
            var definition=execution.definition();
            com.nori.ai.gateway.core.logging.DiagnosticLog.body(System.getLogger(getClass().getName()),System.Logger.Level.INFO,"WORKFLOW_STEP_STARTED",SchemaContracts.JSON.writeValueAsString(execution.toolStep()),"jobId",job.jobId(),"stepId",definition.stepId());
            PlanStep step=execution.toolStep();
            var manifest=prepared.manifest(step.stepId());
            var invalid=new InputValidator().validate(manifest,step.arguments(),resolver.timezone(job.scope()));
            if(invalid!=null) {
                ErrorCode code=invalid.reason()==RejectReason.INPUT_BUDGET_EXCEEDED?ErrorCode.INPUT_BUDGET_EXCEEDED:ErrorCode.PLAN_INVALID;
                return Optional.of(new WorkflowOutcome(stages,ui,evidence,deps.snapshot(),traces,refs,Optional.of(new ValidationOutcome(false,List.of(),invalid.reason(),ResultStatus.FAILED,code,new Clarification(code,invalid.fields())))));
            }
            var inputs=new ToolResultCache.CacheInputs(Optional.empty(),Optional.empty(),manifest.sourceFreshnessPolicy());
            ToolResultEnvelope result=null;boolean hit=false;
            boolean cacheable=definition.cacheable()&&(manifest.toolKind()!=ToolKind.GIT||inputs.sourceRevision().isPresent());
            if(cacheable) {
                expiry.assertLive(job.cancellation());var attempt=prepared.newAttempt(step,job.scope(),StepAttempt.Purpose.CACHE_LOOKUP);
                var decision=authorization.authorizeStep(attempt,job.scope(),resolver.delegatedCall());
                if(decision instanceof SourceAuthorizationStep.StepGrant grant) {
                    var cached=cache.find(prepared,attempt,grant,job,inputs);if(cached.isPresent()){result=SchemaContracts.JSON.treeToValue(cached.get().value(),ToolResultEnvelope.class);deps.inherit(cached.get().sourceDeps());hit=true;}
                } else {result=failure(manifest,decision instanceof SourceAuthorizationStep.StepUnavailable?ResultStatus.SOURCE_UNAVAILABLE:ResultStatus.DENIED);recorder.blocked(job,manifest.capabilityId(),result.status(),Optional.empty());}
            }
            if(result==null) {
                // 실제 dispatcher 직전 Job Tool 호출 한도(SPEC §28.8: 전체 12·같은 Tool 3·Knowledge search 2).
                if(!calls.tryAcquire(manifest.capabilityId(),manifest.toolKind())){traces.add(new WorkflowOutcome.Trace(definition.stepId(),WorkflowOutcome.TraceOutcome.TOOL_LIMIT_REACHED));continue;}
                expiry.assertLive(job.cancellation());var attempt=prepared.newAttempt(step,job.scope(),StepAttempt.Purpose.DISPATCH);
                ToolDispatcher.InvocationOutcome invoked;var trace=new java.util.concurrent.atomic.AtomicReference<ExecutionContext.DispatchTrace>();
                try {
                    if(attempt.mode()==StepAttempt.Mode.BACKEND_READ_REQUIRED)invoked=dispatcher.dispatchBusiness(prepared,attempt,job.scope(),new ExecutionContext(resolver,trace::set));
                    else {
                        var decision=authorization.authorizeStep(attempt,job.scope(),resolver.delegatedCall());
                        if(!(decision instanceof SourceAuthorizationStep.StepGrant grant)){result=failure(manifest,decision instanceof SourceAuthorizationStep.StepUnavailable?ResultStatus.SOURCE_UNAVAILABLE:ResultStatus.DENIED);invoked=null;}
                        else {expiry.assertLive(job.cancellation());invoked=dispatcher.dispatchCurrent(prepared,attempt,job.scope(),grant,executionContext(job,plan,prepared,attempt,resolver,bindings,state.incidents().get(step.stepId()),trace::set));}
                    }
                } catch(WorkflowResourceResolver.ReadFailure failure){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(WorkflowExecutor.class.getName()),"WORKFLOW_EXECUTOR_FAILED",failure);result=failure(manifest,failure.status());invoked=null;}
                if(invoked==null)recorder.blocked(job,manifest.capabilityId(),result.status(),Optional.empty());
                if(invoked instanceof ToolDispatcher.Threw threw) {
                    try{recorder.record(job,threw.invocation());}catch(RuntimeException|Error storage){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(WorkflowExecutor.class.getName()),"WORKFLOW_EXECUTOR_FAILED",storage);threw.suppress(storage);}threw.rethrow();
                }
                if(invoked instanceof ToolDispatcher.Returned returned) {
                    returned.invocation().ifPresentOrElse(record->{if(!actualIds.add(record.id()))throw new IllegalStateException("실행 식별자가 중복되었습니다");recorder.record(job,record);refs.add(record.id());},
                        ()->recorder.blocked(job,manifest.capabilityId(),returned.result().status(),Optional.ofNullable(trace.get())));
                    result=returned.result();
                }
            }
            if(result==null)throw new IllegalStateException("단계 결과가 없습니다");
            boolean observed=result.observedAt()!=null&&Set.of(ResultStatus.SUCCESS,ResultStatus.EMPTY,ResultStatus.PARTIAL,ResultStatus.STALE,ResultStatus.CONFLICT).contains(result.status());
            int count=0;for(var block:result.blocks())if(block.content()!=null&&block.content().path("items").isArray())count+=block.content().get("items").size();
            com.nori.ai.gateway.core.logging.DiagnosticLog.body(System.getLogger(getClass().getName()),System.Logger.Level.INFO,"WORKFLOW_STEP_COMPLETED",SchemaContracts.JSON.writeValueAsString(result),"jobId",job.jobId(),"stepId",step.stepId(),"capability",manifest.capabilityId(),"status",result.status(),"cacheHit",hit,"durationMs",(System.nanoTime()-logStarted)/1_000_000);
            stages.add(new WorkflowOutcome.Stage(step.stepId(),result,observed,count,step,state.incidents().get(step.stepId())));
            ui.addAll(blocks.build(manifest,result));evidence.addAll(result.evidence());
            // 본인 조회는 결과 저장소의 actor 격리를 사용하며 빈 ANY 권한 의존성으로 영구 거부하지 않습니다.
            if(observed&&!manifest.authenticatedSelfRead())deps.record(manifest.sourceAllowlistRef(),manifest.requiredPermission());
            var hits=com.nori.ai.gateway.core.evidence.EvidenceAssembler.projectKnowledge(manifest,result,job.scope());
            if(!hits.isEmpty())deps.inherit(new ResultSourceDeps(List.of(),hits.stream().map(com.nori.ai.gateway.core.evidence.EvidenceAssembler.KnowledgeHit::document).distinct().toList()));
            if(result.dataRef()!=null&&!result.blocks().isEmpty())bindings.put(step.stepId(),new StepBinding(job.scope().boundSystem(),result.dataRef(),result.blocks().getFirst().content()));
            if(cacheable&&!hit&&observed) {
                expiry.assertLive(job.cancellation());var attempt=prepared.newAttempt(step,job.scope(),StepAttempt.Purpose.CACHE_PUT);
                var decision=authorization.authorizeStep(attempt,job.scope(),resolver.delegatedCall());
                if(decision instanceof SourceAuthorizationStep.StepGrant grant)cache.put(prepared,attempt,grant,job,inputs,new ToolResultCache.CachedValue(manifest.capabilityId(),SchemaContracts.JSON.valueToTree(result),new ResultSourceDeps(List.of(new ResultSourceDeps.Source(manifest.sourceAllowlistRef(),Set.copyOf(manifest.requiredPermission()))),List.of()),clock.instant().plusSeconds(60)));
            }
        }
        return Optional.empty();
    }
    private ResultSourceDeps emptyDeps(){return new ResultSourceDeps(List.of(),List.of());}
    private ExecutionContext executionContext(JobContext job,WorkflowExecutionPlan plan,PlanValidator.Prepared prepared,StepAttempt attempt,WorkflowResourceResolver resolver,Map<String,StepBinding> bindings,IncidentInvestigation.Observation incident,java.util.function.Consumer<ExecutionContext.DispatchTrace> trace) {
        var kind=prepared.manifest(attempt.binding().stepId()).toolKind();
        if(kind!=ToolKind.GIT)return new ExecutionContext(resolver,trace);
        var step=prepared.plan().plan().stream().filter(value->value.stepId().equals(attempt.binding().stepId())).findFirst().orElseThrow();var ancestors=new HashSet<String>();
        collectToolAncestors(step,prepared.plan(),ancestors);var selected=new LinkedHashMap<String,StepBinding>();
        for(var candidate:prepared.plan().plan())if(ancestors.contains(candidate.stepId())&&prepared.manifest(candidate.stepId()).toolKind()==ToolKind.TRACE&&bindings.containsKey(candidate.stepId())) {
            var binding=bindings.get(candidate.stepId());
            if(incident==null)selected.put(candidate.stepId(),binding);
            else {
                var value=SchemaContracts.JSON.createObjectNode();var items=value.putArray("items");
                for(var item:binding.value().path("items"))if(incident.identifiers().traces().contains(item.path("traceId").asString())) {
                    var copy=SchemaContracts.JSON.createObjectNode().put("traceId",item.path("traceId").asString());var spans=copy.putArray("spans");
                    for(var span:item.path("spans"))if(span.path("service").asString().equals(incident.app())&&span.path("namespace").asString().equals(incident.namespace()))spans.add(span);
                    if(!spans.isEmpty())items.add(copy);
                }
                if(!items.isEmpty())selected.put(candidate.stepId(),new StepBinding(binding.ownerSystem(),binding.dataRef(),value));
            }
        }
        return new ExecutionContext(resolver,trace,Optional.of(new ExecutionContext.BoundInputs(attempt,selected)));
    }
    private void collectToolAncestors(PlanStep step,PlanEnvelope plan,Set<String> selected) {
        for(String id:step.dependsOn())if(selected.add(id))collectToolAncestors(plan.plan().stream().filter(value->value.stepId().equals(id)).findFirst().orElseThrow(),plan,selected);
    }
    private ToolResultEnvelope failure(CapabilityManifest manifest,ResultStatus status){return new ToolResultEnvelope(null,manifest.capabilityId(),manifest.contractVersion(),manifest.schemaDigest(),manifest.ownerSystem(),status,null,List.of(),null,null,List.of(),List.of(),null,null,null,null,List.of(),List.of(),List.of(),List.of(),List.of());}
}
