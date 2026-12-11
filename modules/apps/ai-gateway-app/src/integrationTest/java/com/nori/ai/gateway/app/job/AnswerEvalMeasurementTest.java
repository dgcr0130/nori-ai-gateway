package com.nori.ai.gateway.app.job;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.assertj.core.api.Assertions.*;

/**
 * 운영 추론 서버로 평가 세트를 실제 측정합니다. 추론 설정은 운영 설정 파일의 profile 그대로이며(같은 자원 그룹 동시 1건), 업무 조회는 녹화 재생,
 * 문서 검색은 녹화 색인으로 수행합니다. 명시 실행 전용입니다: {@code llm-golden} 태그와 환경 변수가 모두 있어야 돕니다.
 * <pre>
 * AIGW_ANSWER_EVAL_SET=&lt;평가 세트 jsonl&gt; AIGW_ANSWER_EVAL_OUT=&lt;출력 jsonl&gt; [AIGW_ANSWER_EVAL_RECORDING=&lt;녹화 디렉터리&gt;] [AIGW_ANSWER_EVAL_CANDIDATE=&lt;후보 설정 디렉터리&gt;] \
 * AIGW_PG_TEST_IMAGE=... ./gradlew :apps:ai-gateway-app:integrationTest -Paigw.requireDocker=true -PincludeTags=llm-golden --tests 'com.nori.ai.gateway.app.job.AnswerEvalMeasurementTest' --rerun --no-daemon
 * </pre>
 * 환경 변수는 Gradle 입력이 아니므로 {@code --rerun}으로 이전 결과 재사용을 막습니다.
 */
@Tag("llm-golden")
@EnabledIfEnvironmentVariable(named="AIGW_ANSWER_EVAL_SET",matches=".+")
class AnswerEvalMeasurementTest extends AnswerEvalHarness {
    @Override protected void inferenceEndpoints(Map<String,Object> properties){}
    @Override protected JobAdmissionService.Accepted admit(EvalQuestion question,int turn,String actor,String key,String text,Map<String,Object> fields,String conversation) {
        return admitUnarmed(actor,key,text,fields,conversation);
    }
    private static String environment(String name) {
        String value=System.getenv(name);if(value==null||value.isBlank())throw new IllegalStateException("측정 환경 변수가 없습니다: "+name);return value;
    }
    @Test void measure()throws Exception {
        var questions=readSet(Path.of(environment("AIGW_ANSWER_EVAL_SET")));var output=Path.of(environment("AIGW_ANSWER_EVAL_OUT"));
        Map<String,AnswerEvalRecording.Question> recordings=Map.of();
        String recording=System.getenv("AIGW_ANSWER_EVAL_RECORDING");
        if(recording!=null&&!recording.isBlank()) {
            var directory=Path.of(recording);recordings=AnswerEvalRecording.readQuestions(directory);
            AnswerEvalRecording.readCorpus(directory).ifPresent(this::seedCorpus);
        }
        String candidate=System.getenv("AIGW_ANSWER_EVAL_CANDIDATE");
        if(candidate!=null&&!candidate.isBlank())System.out.println("ANSWER_EVAL_CANDIDATE "+activateCandidate(AnswerEvalRevisions.read(Path.of(candidate))));
        System.out.println("ANSWER_EVAL_REVISION "+AnswerEvalRevisions.active(context));
        var lines=run(questions,recordings,output);
        assertThat(lines).hasSize(questions.size());
        System.out.println("ANSWER_EVAL_DONE questions="+lines.size()+" replayComplete="+lines.stream().filter(line->line.path("replayComplete").asBoolean()).count()+" out="+output.toAbsolutePath());
    }
}
