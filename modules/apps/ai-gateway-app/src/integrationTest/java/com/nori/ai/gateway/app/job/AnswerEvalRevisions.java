package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import com.nori.ai.gateway.persistence.queue.RuntimeConfigRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 측정 후보 설정으로 새 실행 revision을 준비·활성화합니다. 활성 revision의 정본 문서와 실행 묶음을 복사해 분류·작성 지시문과
 * 의도 설명만 바꾸며, 수용량·자원 한도는 활성 revision 행의 값을 그대로 씁니다. 활성화 뒤 접수한 Job만 새 revision을 씁니다.
 */
public final class AnswerEvalRevisions {
    public static final String CLASSIFY="classify.txt",COMPOSE="compose.txt",GROUNDED="grounded.txt",INTENT_DESCRIPTIONS="intent-descriptions.json";
    private AnswerEvalRevisions(){}
    /**
     * 바꿀 값입니다. 비어 있는 지시문은 활성 revision 값을 그대로 둡니다. compose는 일반 안내 작성, grounded는 근거 기반 작성의 지시문입니다.
     * intentDescriptions는 TC 시스템 의도 id별 새 설명이며 설정에 없는 id는 거절합니다.
     */
    public record Candidate(Optional<String> classifyPrompt,Optional<String> composePrompt,Optional<String> groundedPrompt,Map<String,String> intentDescriptions) {
        public Candidate {intentDescriptions=Map.copyOf(intentDescriptions);}
    }
    /** Job이 실행한 설정을 가리키는 지문입니다. contentSha256은 정본 문서, bundleSha256은 지시문을 포함한 실행 묶음의 SHA-256입니다. */
    public record Fingerprint(String revision,String contentSha256,String bundleSha256) {}

    /** 후보 디렉터리에서 {@value #CLASSIFY}·{@value #COMPOSE}·{@value #GROUNDED}·{@value #INTENT_DESCRIPTIONS}(있는 파일만)를 읽습니다. */
    public static Candidate read(Path directory)throws IOException {
        if(!Files.isDirectory(directory))throw new IllegalArgumentException("후보 설정 디렉터리가 없습니다: "+directory);
        Map<String,String> descriptions=Map.of();Path intents=directory.resolve(INTENT_DESCRIPTIONS);
        if(Files.isRegularFile(intents))descriptions=SchemaContracts.JSON.readValue(Files.readString(intents,StandardCharsets.UTF_8),new tools.jackson.core.type.TypeReference<Map<String,String>>(){});
        return new Candidate(text(directory.resolve(CLASSIFY)),text(directory.resolve(COMPOSE)),text(directory.resolve(GROUNDED)),descriptions);
    }
    private static Optional<String> text(Path file)throws IOException {return Files.isRegularFile(file)?Optional.of(Files.readString(file,StandardCharsets.UTF_8)):Optional.empty();}

    public static Fingerprint fingerprint(JdbcClient jdbc,String revision) {
        String content=jdbc.sql("SELECT content_sha256 FROM gw.config_revision WHERE revision=:id").param("id",revision).query(String.class).single();
        String bundle=jdbc.sql("SELECT payload_sha256 FROM gw.runtime_execution_bundle WHERE config_revision=:id").param("id",revision).query(String.class).single();
        return new Fingerprint(revision,content,bundle);
    }
    public static Fingerprint active(ConfigurableApplicationContext context) {
        return fingerprint(context.getBean(JdbcClient.class),context.getBean(RuntimeConfigRepository.class).snapshot().revision());
    }

    /** 후보로 새 revision을 만들고 활성화한 뒤 그 지문을 돌려줍니다. 활성화에 실패하면 예외를 던집니다. */
    public static Fingerprint activate(ConfigurableApplicationContext context,Candidate candidate) {
        var repository=context.getBean(RuntimeConfigRepository.class);var jdbc=context.getBean(JdbcClient.class);
        String current=repository.snapshot().revision();var previous=repository.executionRevision(current);
        var gateway=SchemaContracts.JSON.readValue(previous.document(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});describe(gateway,candidate.intentDescriptions());
        String document=SchemaContracts.canonicalize(SchemaContracts.JSON.writeValueAsString(gateway)),hash=AnswerSnapshot.sha(document),relay="c".repeat(64);
        var row=jdbc.sql("SELECT desired_jobs,desired_admission,queue_wait_seconds,job_lifetime_seconds,resource_limits::text AS limits FROM gw.config_revision WHERE revision=:id").param("id",current).query().singleRow();
        var limits=SchemaContracts.JSON.readValue((String)row.get("limits"),new tools.jackson.core.type.TypeReference<Map<String,Long>>(){});
        String id="answer-eval-"+UUID.randomUUID();
        repository.prepare(new RuntimeConfigRepository.Revision(id,hash,document,"fixture","pipeline","job","commit",hash,relay,hash,hash,"fixture-v2",
            ((Number)row.get("desired_jobs")).longValue(),((Number)row.get("desired_admission")).longValue(),((Number)row.get("queue_wait_seconds")).longValue(),((Number)row.get("job_lifetime_seconds")).longValue(),limits));
        var resources=SchemaContracts.JSON.readValue(previous.bundle(),new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        candidate.classifyPrompt().ifPresent(value->resources.put("classify",value));candidate.composePrompt().ifPresent(value->resources.put("compose",value));candidate.groundedPrompt().ifPresent(value->resources.put("grounded",value));
        @SuppressWarnings("unchecked")var resolved=(Map<String,Object>)resources.get("resolvedGateway");
        if(resolved==null)throw new IllegalStateException("활성 실행 묶음에 해석된 설정이 없습니다: "+current);
        describe(resolved,candidate.intentDescriptions());
        String payload=SchemaContracts.canonicalize(SchemaContracts.JSON.writeValueAsString(resources));repository.prepareExecutionBundle(id,payload,AnswerSnapshot.sha(payload));
        if(!repository.begin(id,id,repository.snapshot().version(),id,null)||!repository.activateTarget(id,0,new RuntimeConfigRepository.Ack(id,0,id,relay,"a".repeat(64))))throw new IllegalStateException("측정 후보 revision 활성화 실패: "+id);
        return fingerprint(jdbc,id);
    }
    /** TC 시스템 의도 설명을 바꿉니다. 설정에 없는 의도 id가 있으면 거절합니다. */
    @SuppressWarnings("unchecked")
    private static void describe(Map<String,Object> gateway,Map<String,String> descriptions) {
        if(descriptions.isEmpty())return;
        var systems=(Map<String,Object>)gateway.get("systems");var tc=systems==null?null:(Map<String,Object>)systems.get("TC");
        var intents=tc==null?null:(List<Object>)tc.get("intents");
        if(intents==null)throw new IllegalStateException("설정에 TC 의도 목록이 없습니다");
        var remaining=new HashSet<>(descriptions.keySet());
        for(Object value:intents){var intent=(Map<String,Object>)value;String description=descriptions.get((String)intent.get("id"));if(description!=null){intent.put("description",description);remaining.remove((String)intent.get("id"));}}
        if(!remaining.isEmpty())throw new IllegalArgumentException("설정에 없는 의도 설명입니다: "+new TreeSet<>(remaining));
    }
}
