package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * 답변 정확도 측정 하네스가 재생하는 운영 녹화 형식(v1)입니다. 녹화 디렉터리는 질문별 도구 실행 {@code questions.jsonl}과
 * 문서 색인 {@code corpus.json}(문서 질문이 있을 때만)으로 이뤄집니다.
 * 도구 결과는 운영 게이트웨이 DB {@code gw.tool_execution.payload}를 그대로 옮기며, payload에 없는 실행 인자는 같은 Job의 실행 계획에서 가져옵니다.
 */
public final class AnswerEvalRecording {
    public static final int FORMAT_VERSION=1;
    public static final String QUESTIONS="questions.jsonl",CORPUS="corpus.json";
    private AnswerEvalRecording(){}

    /** 평가 세트 질문 하나의 운영 실행입니다. turns는 같은 대화의 이전 질문부터 평가 질문까지 순서대로입니다. */
    public record Question(int formatVersion,String id,List<Turn> turns) {
        public Question {
            if(formatVersion!=FORMAT_VERSION)throw new IllegalArgumentException("녹화 형식 판이 다릅니다: "+formatVersion);
            if(id==null||id.isBlank()||turns==null||turns.isEmpty())throw new IllegalArgumentException("녹화 질문 식별자나 대화가 비어 있습니다: "+id);
            turns=List.copyOf(turns);
        }
    }
    /** 운영에서 실제로 보낸 요청 하나와 그 Job이 실행한 도구입니다. referenceTime·timezone은 그 요청의 context 값입니다. */
    public record Turn(String question,String referenceTime,String timezone,List<Map<String,String>> selectedResourceRefs,String jobId,List<Call> calls) {
        public Turn {
            if(question==null||question.isBlank()||referenceTime==null||timezone==null||jobId==null)throw new IllegalArgumentException("녹화 대화의 질문·기준 시각·시간대·Job이 비어 있습니다");
            java.time.OffsetDateTime.parse(referenceTime);java.time.ZoneId.of(timezone);
            selectedResourceRefs=selectedResourceRefs==null?List.of():List.copyOf(selectedResourceRefs);calls=calls==null?List.of():List.copyOf(calls);
        }
    }
    /**
     * {@code gw.tool_execution} 한 행입니다. payload는 그 행의 {@code payload} 열(id·capabilityId·status·errorCode·result)을 그대로 담고,
     * stepId·arguments는 같은 Job 실행 계획의 단계에서 가져온 값입니다. 재생은 capabilityId와 정규화한 arguments가 같은 호출에만 이 결과를 돌려줍니다.
     */
    public record Call(String toolExecutionId,String stepId,String capabilityId,JsonNode arguments,JsonNode payload) {
        public Call {
            if(toolExecutionId==null||capabilityId==null||arguments==null||!arguments.isObject()||payload==null||!payload.isObject())throw new IllegalArgumentException("녹화 도구 실행 형식이 잘못되었습니다");
            if(!toolExecutionId.equals(payload.path("id").asString(""))||!capabilityId.equals(payload.path("capabilityId").asString(""))||!payload.path("status").isString())
                throw new IllegalArgumentException("녹화 도구 실행의 식별자·도구·상태가 payload와 다릅니다: "+toolExecutionId);
            if(payload.has("result")&&!payload.path("status").asString().equals(payload.path("result").path("status").asString("")))throw new IllegalArgumentException("녹화 도구 실행 상태가 결과와 다릅니다: "+toolExecutionId);
        }
        /** 재생 키입니다. 운영 계획과 하네스 계획의 인자를 같은 정규형으로 비교합니다. */
        public String key(){return key(capabilityId,arguments);}
        public static String key(String capabilityId,JsonNode arguments){return capabilityId+"\n"+SchemaContracts.canonicalize(arguments.toString());}
    }
    /**
     * 운영 Job이 결속한 문서 색인 하나입니다. 문서·부모·자식 문단은 {@code kn.document}·{@code kn.parent_chunk}·{@code kn.child_chunk}의 저장 값이고,
     * 검토 확정 답변({@code kn.index_answer})은 재현하지 않으므로 그 건수만 남깁니다.
     */
    public record Corpus(int formatVersion,String systemId,UUID indexSetId,String embeddingModel,int dimension,String configSha256,EmbeddingSpace embeddingSpace,int verifiedAnswerCount,List<DocumentCorpus.Document> documents) {
        public Corpus {
            if(formatVersion!=FORMAT_VERSION)throw new IllegalArgumentException("녹화 색인 형식 판이 다릅니다: "+formatVersion);
            if(systemId==null||indexSetId==null||verifiedAnswerCount<0)throw new IllegalArgumentException("녹화 색인 식별자가 잘못되었습니다");
            documents=documents==null?List.of():List.copyOf(documents);
        }
        public DocumentCorpus.Bundle bundle(){return new DocumentCorpus.Bundle(indexSetId,embeddingModel,dimension,configSha256,documents,List.of(),embeddingSpace);}
    }

    public static Map<String,Question> readQuestions(Path directory)throws IOException {
        var result=new LinkedHashMap<String,Question>();Path file=directory.resolve(QUESTIONS);
        for(String line:Files.readAllLines(file,StandardCharsets.UTF_8)){
            if(line.isBlank())continue;var value=SchemaContracts.JSON.readValue(line,Question.class);
            if(result.putIfAbsent(value.id(),value)!=null)throw new IllegalArgumentException("녹화 질문 id가 중복됩니다: "+value.id());
        }
        return result;
    }
    public static Optional<Corpus> readCorpus(Path directory)throws IOException {
        Path file=directory.resolve(CORPUS);
        return Files.isRegularFile(file)?Optional.of(SchemaContracts.JSON.readValue(Files.readString(file,StandardCharsets.UTF_8),Corpus.class)):Optional.empty();
    }
    public static void writeQuestions(Path directory,List<Question> questions)throws IOException {
        Files.createDirectories(directory);var lines=new StringBuilder();
        for(var question:questions)lines.append(SchemaContracts.JSON.writeValueAsString(question)).append('\n');
        Files.writeString(directory.resolve(QUESTIONS),lines.toString(),StandardCharsets.UTF_8);
    }
    public static void writeCorpus(Path directory,Corpus corpus)throws IOException {
        Files.createDirectories(directory);Files.writeString(directory.resolve(CORPUS),SchemaContracts.JSON.writeValueAsString(corpus)+"\n",StandardCharsets.UTF_8);
    }

    /**
     * 운영 녹화 절차의 DB 조인을 같은 스키마에서 수행합니다. 응답 메시지({@code gw.message} role='assistant', response_ref=jobId)의
     * {@code tool_execution_refs} 순서로 실행 행을 id로 읽고, 같은 도구의 실행 계획 단계와 순서대로 짝지어 인자를 붙입니다.
     * 응답 메시지가 없는 Job(응답 전 실패)은 녹화할 실행이 없습니다.
     * @param planSteps 그 Job 실행 계획의 단계(운영에서는 WORKFLOW_PLAN 로그의 toolPlan.plan)
     */
    public static List<Call> calls(JdbcClient jdbc,String jobId,List<com.nori.ai.gateway.core.plan.PlanStep> planSteps) {
        var refs=jdbc.sql("SELECT tool_execution_refs::text FROM gw.message WHERE role='assistant' AND response_ref=:job").param("job",jobId).query(String.class).list();
        if(refs.size()>1)throw new IllegalStateException("응답 메시지가 여럿입니다: "+jobId);
        if(refs.isEmpty())return List.of();
        var remaining=new ArrayList<>(planSteps);var result=new ArrayList<Call>();
        for(var id:SchemaContracts.JSON.readTree(refs.getFirst())) {
            var row=jdbc.sql("SELECT capability_id,payload::text FROM gw.tool_execution WHERE id=:id").param("id",id.asString()).query().singleRow();
            String capability=(String)row.get("capability_id");
            var step=remaining.stream().filter(value->value.capabilityId().equals(capability)).findFirst().orElseThrow(()->new IllegalStateException("실행 행에 맞는 계획 단계가 없습니다: "+id.asString()));
            remaining.remove(step);
            result.add(new Call(id.asString(),step.stepId(),capability,step.arguments().deepCopy(),SchemaContracts.JSON.readTree((String)row.get("payload"))));
        }
        return List.copyOf(result);
    }
}
