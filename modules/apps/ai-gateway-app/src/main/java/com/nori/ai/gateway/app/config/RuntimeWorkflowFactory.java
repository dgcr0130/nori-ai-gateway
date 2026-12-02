package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.app.job.*;
import com.nori.ai.gateway.app.observability.AuditRecorder;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.expiry.ExpiryCheckpoint;
import com.nori.ai.gateway.core.job.GenerationSemaphore;
import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.llm.*;
import com.nori.ai.gateway.core.plan.PlanValidator;
import com.nori.ai.gateway.core.port.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.sanitize.ContentSanitizer;
import com.nori.ai.gateway.core.scope.OwnerSystem;
import com.nori.ai.gateway.core.seam.*;
import com.nori.ai.gateway.core.workflow.*;
import com.nori.ai.gateway.integration.inference.RevisionInferenceRuntime;
import com.nori.ai.gateway.persistence.repository.*;
import java.time.Clock;
import java.util.*;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.*;

/** 기존 도메인/Workflow 구현을 저장된 불변 설정으로 조립합니다. 업무 규칙을 별도로 복제하지 않습니다. */
public final class RuntimeWorkflowFactory implements RuntimeConfigRegistry.Factory {
    private final ConfigurableApplicationContext application;
    public RuntimeWorkflowFactory(ConfigurableApplicationContext application){this.application=application;}
    private <T>T bean(Class<T> type){return application.getBean(type);}
    private <T>Optional<T> optional(Class<T> type){return Optional.ofNullable(application.getBeanProvider(type).getIfAvailable());}
    @Override public Map<String,Object> resources(Map<String,Object> gateway){
        var result=new LinkedHashMap<>(RuntimeConfigRegistry.resourceSnapshot());
        var declared=bean(SourceConnectorConfiguration.SourceSnapshot.class);
        var snapshot=new SourceConnectorConfiguration.SourceSnapshot(available(declared.loki(),optional(com.nori.ai.gateway.integration.loki.LokiLogConnector.class).isPresent()),available(declared.tempo(),optional(com.nori.ai.gateway.integration.tempo.TempoTraceConnector.class).isPresent()),available(declared.gitlab(),optional(com.nori.ai.gateway.integration.gitlab.GitLabCodeConnector.class).isPresent()),declared.gitLabPolicy(),declared.repositories(),declared.deployLineage(),declared.lokiRetentionProbe());
        result.put("sources",RuntimeSourceSnapshot.capture(snapshot,bean(com.nori.ai.gateway.integration.loki.LokiProperties.class)));
        result.put("resolvedGateway",resolve(gateway,""));return Map.copyOf(result);
    }
    private static SourceConnectorConfiguration.SourceNode available(SourceConnectorConfiguration.SourceNode node,boolean available){return new SourceConnectorConfiguration.SourceNode(node.sourceId(),node.baseUrl(),node.serviceTargetVerified()&&available,node.tokenRequired(),node.tokenPath());}
    private Object resolve(Object value,String key){
        if(value instanceof String text){
            if(!text.contains("${"))return text;
            // 정본은 자격 원문을 받지 않습니다. placeholder도 검증할 파일/주소 참조에만 허용합니다.
            boolean file=Set.of("serviceTokenSha256File","actorJwksFile","gatewayTokenFile","apiKeyFile","trustStoreFile","trustStorePasswordFile","file","tokenizerFile","accessKeyFile","secretKeyFile").contains(key);
            boolean url=Set.of("backendUrl","baseUrl","s3Endpoint").contains(key);
            if(!file&&!url)throw new IllegalArgumentException("실행 묶음에는 파일·주소 참조만 해석할 수 있습니다");
            String resolved=application.getEnvironment().resolveRequiredPlaceholders(text);
            if(file){
                var path=java.nio.file.Path.of(resolved);
                if(!path.isAbsolute()&&Set.of("file","tokenizerFile").contains(key)){path=java.nio.file.Path.of(System.getProperty("aigw.rootDir",".")).resolve(path).normalize();resolved=path.toString().replace('\\','/');}
                if(!java.nio.file.Files.isRegularFile(path))throw new IllegalArgumentException("실행 파일 참조를 확인할 수 없습니다");
            }
            if(url){var uri=java.net.URI.create(resolved);if(uri.getHost()==null||uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null)throw new IllegalArgumentException("실행 주소 참조가 잘못되었습니다");}
            return resolved;
        }
        if(value instanceof Map<?,?> values){var result=new LinkedHashMap<String,Object>();values.forEach((name,item)->result.put((String)name,resolve(item,(String)name)));return result;}
        if(value instanceof List<?> values)return values.stream().map(item->resolve(item,key)).toList();return value;
    }
    public static ConfigurableEnvironment environment(Map<String,Object> gateway){
        var env=new StandardEnvironment();env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        byte[] yaml=new org.yaml.snakeyaml.Yaml().dump(Map.of("ai",Map.of("gateway",gateway))).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var resource=new org.springframework.core.io.ByteArrayResource(yaml){@Override public String getFilename(){return "ai-gateway.yaml";}};
        try{for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("stored-runtime",resource))env.getPropertySources().addLast(source);}
        catch(java.io.IOException failure){throw new IllegalStateException("저장 설정을 읽을 수 없습니다",failure);}return env;
    }
    @Override public RuntimeConfigRegistry.Bundle create(String revision,Map<String,Object> original,Map<String,Object> resources){
        if(!Integer.valueOf(1).equals(resources.get("version"))||!(resources.get("resolvedGateway") instanceof Map<?,?>))throw new IllegalStateException("지원하지 않는 실행 묶음입니다");
        var gateway=SchemaContracts.JSON.convertValue(resources.get("resolvedGateway"),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        var env=environment(gateway);var systems=GatewaySystemsProperties.load(env);
        if("disabled".equals(env.getProperty("ai.gateway.inference.mode"))&&!java.util.Arrays.asList(application.getEnvironment().getActiveProfiles()).contains("verify"))throw new IllegalStateException("운영 설정의 추론 비활성 전환은 지원하지 않습니다");
        var core=new CoreBeansConfiguration();var clock=bean(Clock.class);var expiry=bean(ExpiryCheckpoint.class);var sanitizer=bean(ContentSanitizer.class);var audit=bean(AuditRecorder.class);
        var registry=(CapabilityRegistry)application.getAutowireCapableBeanFactory().initializeBean(core.capabilityRegistry(systems,bean(ContractVersionPolicy.class)),"runtimeCapabilities-"+revision);
        var validator=core.planValidator(registry,bean(PlanInjectionSeam.class),clock);var permissions=core.sourcePermissionMap(registry);
        var authorization=bean(com.nori.ai.gateway.core.authz.SourceAuthorizationStep.class).withPermissions(permissions);
        var records=new WorkflowExecutionRecords(bean(ToolExecutionRepository.class),sanitizer,expiry,registry,audit);
        var cache=core.toolResultCache(new WorkflowCacheStore(bean(CacheRepository.class),sanitizer,registry),validator,bean(com.nori.ai.gateway.core.result.ResultAccessEvaluator.class),bean(com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.class),expiry,clock);
        var query=(com.nori.ai.gateway.integration.system.HttpSystemQueryAdapter)application.getAutowireCapableBeanFactory().initializeBean(new com.nori.ai.gateway.integration.system.HttpSystemQueryAdapter(new SystemQueryConfiguration().systemQuerySettings(systems,env,Integer.valueOf(3).equals(original.get("derivationContractVersion"))?1:2),clock,sanitizer,bean(com.nori.ai.gateway.core.port.ToolCallGate.class),bean(com.nori.ai.gateway.integration.system.HttpOutboundLimiter.class)),"runtimeBusiness-"+revision);
        var sourceFactory=new SourceConnectorConfiguration.FactoryConfiguration();var observations=optional(com.nori.ai.gateway.integration.source.SourceObservability.class).orElseGet(()->sourceFactory.sourceObservability(bean(io.micrometer.core.instrument.MeterRegistry.class),bean(io.opentelemetry.api.OpenTelemetry.class),application.getBeanProvider(com.nori.ai.gateway.app.hooks.SourceRequestProbe.class)));
        var sources=RuntimeSourceSnapshot.bind(resources.get("sources"),systems,new com.nori.ai.gateway.integration.source.SourceReadAccess(authorization,clock),observations,bean(SourceRetentionReader.class),clock);
        var tools=new ArrayList<com.nori.ai.gateway.core.dispatch.ToolExecutor>();tools.add(new BusinessToolExecutor(query,clock));
        for(var kind:List.of(ToolKind.LOG,ToolKind.TRACE,ToolKind.GIT))tools.add(new DirectSourceToolExecutor(kind,
            sources.logs(),sources.traces(),sources.code(),sources.scopes(),clock,sources.properties(),sources.deployments(),optional(com.nori.ai.gateway.app.hooks.SourceRequestProbe.class),systems));
        // 기존 등록된 확장 제공자도 같은 불변 Registry로 검증합니다. 동일 종류의 중복은 기존 dispatcher가 거절합니다.
        application.getBeansOfType(com.nori.ai.gateway.core.dispatch.ToolExecutor.class).values().stream()
            .filter(tool->!(tool instanceof BusinessToolExecutor)&&!(tool instanceof DirectSourceToolExecutor)).forEach(tools::add);
        var dispatcher=core.toolDispatcher(registry,validator,core.toolResultContractValidator(bean(ContractVersionPolicy.class)),bean(DispatchInjectionSeam.class),tools,clock);
        var executor=core.coreWorkflowExecutor(registry,validator,dispatcher,authorization,expiry,clock,cache,bean(com.nori.ai.gateway.core.blocks.BlockBuilder.class),records,bean(LogSummarizer.class),bean(com.nori.ai.gateway.core.blocks.GeneralQueryHelpBuilder.class),bean(EvidenceCoverageEvaluator.class));
        var history=new ClassificationInputs(systems,registry,bean(MessageRepository.class),bean(com.nori.ai.gateway.app.web.ResultResponseAssembler.class),env.getProperty("ai.gateway.classification.historyPairs",Integer.class,2),bean(JobRepository.class),bean(com.nori.ai.gateway.core.feedback.ReviewedGlossary.class));
        RevisionInferenceRuntime runtime=null;Optional<ClassificationService> classifier=Optional.empty();Optional<ComposerService> composer=Optional.empty();Optional<WorkflowGrounding> grounding=Optional.empty();
        var selectedProfile=com.nori.ai.gateway.integration.inference.ModelProfileSettings.selected(env);
        var embeddingProfile=selectedProfile==null?Optional.<EmbeddingProfile>empty():Optional.of(selectedProfile.embedding());var embeddingSpace=embeddingProfile.map(EmbeddingSpace::of);
        try{
            if("enabled".equals(env.getProperty("ai.gateway.inference.mode"))){
                runtime=new RevisionInferenceRuntime(env,bean(GenerationSemaphore.class),(transport,counter)->optional(com.nori.ai.gateway.app.hooks.LlmScriptRegistry.class).<com.nori.ai.gateway.integration.inference.ChatTransport>map(scripts->new com.nori.ai.gateway.app.hooks.ScriptedChatTransport(transport,scripts,counter)).orElse(transport),revision,optional(InferencePermitPort.class).orElse(null),SchemaContracts.JSON.writeValueAsString(original.get("inference")));var inf=runtime.client;var policy=runtime.settings.policy();var counter=runtime.counter;var tokenizer=runtime.tokenizer;
                var observer=optional(LlmCallObserver.class).orElse(LlmCallObserver.NONE);
                var llmAudit=new LlmCallAuditRecorder(audit,runtime.settings.generationModel(),Map.of(CallType.CLASSIFY,"classify-v4",CallType.COMPOSER,"compose-v1"));
                // 선례 벡터는 묶음을 만들 때 한 번 계산합니다. 임베딩이 실패하면 기록하고, 첫 분류가 다시 임베딩하며 그때도 실패하면 그 분류가 실패합니다.
                var precedents=new ClassificationExamples(embeddingProfile.map(EmbeddingProfile::maxBatchSize).orElse(1));
                try{precedents.prepare(inf,systems.systems().values().stream().flatMap(system->system.classificationExamples().stream()).toList(),()->com.nori.ai.gateway.core.job.InferenceCallContext.operation("SYSTEM",com.nori.ai.gateway.core.job.InferenceCallContext.OwnerKind.INDEX,new com.nori.ai.gateway.core.job.CancellationToken(),com.nori.ai.gateway.core.job.InferenceCallContext.Purpose.INDEX_EMBEDDING));}
                catch(InferenceClient.EmbeddingFailed unavailable){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(RuntimeWorkflowFactory.class.getName()),"CLASSIFICATION_EXAMPLES_PREPARE_FAILED",unavailable);}
                classifier=Optional.of(new ClassificationService(inf,policy,tokenizer::countText,counter,expiry,observer,llmAudit,(String)resources.get("classify"),history,precedents));
                var presentations=new HashMap<OwnerSystem,ComposerService.Presentation>();systems.systems().forEach((id,system)->{var descriptions=new HashMap<String,String>();system.tools().forEach(tool->descriptions.put(tool.id(),tool.description()));var tables=new HashSet<String>();system.intents().stream().filter(ClassificationIntent::answerTable).forEach(intent->tables.addAll(intent.toolIds()));presentations.put(OwnerSystem.valueOf(id),new ComposerService.Presentation(descriptions,tables));});
                String fingerprint=RuntimeConfigGenerator.hash(RuntimeConfigGenerator.bytes(Map.of("gateway",gateway,"resources",resources)));
                var compose=new ComposerService(inf,new PromptReducer(counter,policy),policy,tokenizer::countText,expiry,observer,llmAudit,(String)resources.get("compose"),bean(SearchLanguage.class),fingerprint,presentations,(String)resources.get("grounded"));composer=Optional.of(compose);
                var projects=new HashMap<String,String>();sources.scopes().getObject().repositories().forEach(repo->projects.put(repo.sourceRepo(),repo.projectId()));
                var inputs=new GroundingInputs(systems,registry,sanitizer,projects,bean(com.nori.ai.gateway.core.feedback.ReviewedGlossary.class),history);
                var search=core.documentSearch(bean(DocumentIndexRepository.class),bean(com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex.class),inf,bean(SearchExecution.class),embeddingSpace.orElse(null));
                var budget=new WorkflowGrounding.TransmissionBudget(){public boolean fits(com.nori.ai.gateway.core.job.JobContext job,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> pairs){return compose.fitsGrounded(job,units,pairs);}public boolean fits(com.nori.ai.gateway.core.job.JobContext job,List<EvidenceUnit> units,Optional<ClassificationService.HistoryPair> pairs,List<ComposerService.CoverageDigest> coverage){return compose.fitsGrounded(job,units,pairs,coverage);}};
                grounding=Optional.of(new WorkflowGrounding(search,bean(SearchLanguage.class),core.searchSettings(env),new EvidenceSelection(tokenizer::countText,policy.evidenceTokens()),inputs,clock,expiry,budget,bean(com.nori.ai.gateway.core.result.KnowledgeDocumentStateReader.class)));
            }
            var adapter=new WorkflowExecutionAdapter(registry,core.workflowPlanBuilder(registry,systems),executor,new WorkflowResourceResolverFactory(permissions,registry,expiry),bean(com.nori.ai.gateway.core.time.TimeWindowResolver.class),bean(MessageRepository.class),expiry,sanitizer,bean(TerminalOutcomeAssembler.class),bean(ConversationSummaryBuilder.class),bean(com.nori.ai.gateway.core.evidence.EvidenceAssembler.class),audit,composer,bean(LogSummarizer.class),optional(com.nori.ai.gateway.app.hooks.PausePointRegistry.class),grounding);
            var workflow=(com.nori.ai.gateway.core.job.WorkflowExecutor)application.getAutowireCapableBeanFactory().initializeBean(adapter,"runtimeWorkflow-"+revision);
            var finalRuntime=runtime;var finalClassifier=classifier;
            var probe=runtime==null?null:new com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe(new com.nori.ai.gateway.integration.inference.InferenceEndpointConfig(env),runtime.client,runtime.tokenizer);
            var mode=com.nori.ai.gateway.core.job.InferenceMode.valueOf(env.getRequiredProperty("ai.gateway.inference.mode").toUpperCase(java.util.Locale.ROOT));
            return new RuntimeConfigRegistry.Bundle(){public GatewaySystemsProperties systems(){return systems;}public Optional<ClassificationService> classifier(){return finalClassifier;}public com.nori.ai.gateway.core.job.InferenceMode mode(){return mode;}public com.nori.ai.gateway.core.job.WorkflowExecutor workflow(){return workflow;}public Optional<InferenceClient> inference(){return finalRuntime==null?Optional.empty():Optional.of(finalRuntime.client);}public org.springframework.core.env.Environment environment(){return env;}public Optional<EmbeddingProfile> embeddingProfile(){return embeddingProfile;}public Optional<EmbeddingSpace> embeddingSpace(){return embeddingSpace;}
                public RuntimeConfigRegistry.Reference bindKnowledge(com.nori.ai.gateway.core.scope.VerifiedSystemScope scope){return bindKnowledge(scope,new com.nori.ai.gateway.core.job.CancellationToken());}
                public RuntimeConfigRegistry.Reference bindKnowledge(com.nori.ai.gateway.core.scope.VerifiedSystemScope scope,com.nori.ai.gateway.core.job.CancellationToken cancellation){
                    if(scope.execution()==null||embeddingSpace().isEmpty())return ()->{};
                    var store=bean(DocumentIndexRepository.class);var bundle=store.bindJob(scope,embeddingSpace().get());if(bundle.isEmpty())return ()->{};
                    var index=bean(com.nori.ai.gateway.persistence.knowledge.MemoryDocumentKeywordIndex.class);
                    return index.retain(scope,bundle.get().id(),()->store.load(scope,bundle.get().id()),cancellation)::close;
                }
                public com.nori.ai.gateway.integration.inference.OpenAiReadinessProbe.Observation probe(){if(probe==null)throw new IllegalStateException("추론이 비활성인 묶음입니다");return probe.probe();}
                public void close(){try{if(probe!=null)probe.close();}finally{if(finalRuntime!=null)finalRuntime.close();}}};
        }catch(RuntimeException|Error failure){
            if(runtime!=null)try{runtime.close();}catch(RuntimeException|Error cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}throw failure;
        }
    }
}
