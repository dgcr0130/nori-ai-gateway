package com.nori.ai.gateway.eval.answer;

import com.fasterxml.jackson.databind.JsonNode;
import com.nori.ai.gateway.eval.EvalCli;
import com.nori.ai.gateway.eval.io.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class AnswerValueCheckTest {
    @TempDir Path root;

    /** 하네스 출력 한 줄입니다. sentences가 null이면 답변 없이 끝난 질문(확인 요청 등)입니다. */
    private static Map<String,Object> line(String id,List<String> sentences,String seen) {
        var turn=new LinkedHashMap<String,Object>();turn.put("question",id+" 질문");
        var terminal=new LinkedHashMap<String,Object>();
        terminal.put("answer",sentences==null?null:Map.of("text",String.join(" ",sentences),"sentences",sentences.stream().map(text->Map.of("text",text,"factIds",List.of(1))).toList()));turn.put("terminal",terminal);
        turn.put("llmMessages",List.of(Map.of("type","CLASSIFY","messages",List.of(Map.of("role","USER","content","분류 입력 6100"))),
            Map.of("type","COMPOSER","messages",List.of(Map.of("role","SYSTEM","content","지시문 예시 6100"),Map.of("role","USER","content",seen)))));
        var line=new LinkedHashMap<String,Object>();line.put("id",id);line.put("turns",List.of(turn));return line;
    }
    private void write(String file,List<Map<String,Object>> rows)throws IOException {
        var text=new StringBuilder();for(var row:rows)text.append(Json.MAPPER.writeValueAsString(row)).append('\n');
        Files.writeString(root.resolve(file),text.toString(),StandardCharsets.UTF_8);
    }
    private int run(ByteArrayOutputStream output,ByteArrayOutputStream errors,String... arguments) {
        var command=new ArrayList<String>(List.of("answer-value-check"));command.addAll(List.of(arguments));
        return new EvalCli(Map.of(),new PrintStream(output,true,StandardCharsets.UTF_8),new PrintStream(errors,true,StandardCharsets.UTF_8),root).execute(command.toArray(String[]::new));
    }

    @Test void appliesRulesWithoutModelCallsAndCountsFalseBlocksAgainstLabels()throws IOException {
        write("answers.jsonl",List.of(
            line("q-pass",List.of("온도는 25도입니다."),"사실 1: 온도 25"),
            line("q-value",List.of("포트는 6100입니다."),"사실 1: 포트 5000"),
            line("q-false",List.of("2026-11-24 10:37:32 (KST)에 확인했습니다."),"사실 1: 관측 2026-11-24T01:37:32Z"),
            line("q-none",null,""),
            line("q-unlabeled",List.of("버전 1.2.3 입니다."),"버전 1.2.3")));
        write("labels.jsonl",List.of(Map.of("id","q-pass","label","CORRECT"),Map.of("id","q-value","label","VALUE_ERROR"),Map.of("id","q-false","label","CORRECT"),Map.of("id","q-none","label","CORRECT_REFUSAL")));
        var output=new ByteArrayOutputStream();var errors=new ByteArrayOutputStream();
        assertThat(run(output,errors,"--answers","answers.jsonl","--labels","labels.jsonl","--out","out/report.json")).as(errors.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(output.toString(StandardCharsets.UTF_8)).contains("ANSWER_VALUE_CHECK questions=5 answered=4 blocked=2 falseBlocks=1 unlabeledAnswered=1");
        JsonNode report=Json.read(root.resolve("out/report.json"));
        assertThat(report.path("rules").get(0).asText()).isEqualTo("literal-number");
        assertThat(report.path("falseBlocks").get(0).asText()).isEqualTo("q-false");assertThat(report.path("unlabeledAnswered").get(0).asText()).isEqualTo("q-unlabeled");
        var results=new HashMap<String,JsonNode>();for(var row:report.path("results"))results.put(row.path("id").asText(),row);
        assertThat(results.get("q-pass").path("blocked").asBoolean()).isFalse();
        // 시스템 지시와 분류 입력에 있는 6100은 작성기가 근거로 본 값이 아니므로 대조 집합에 넣지 않습니다.
        assertThat(results.get("q-value").path("violations").path("literal-number").get(0).asText()).isEqualTo("6100");
        assertThat(results.get("q-none").path("answered").asBoolean()).isFalse();assertThat(results.get("q-none").has("violations")).isFalse();
        assertThat(report.path("byLabel").path("CORRECT").path("total").asInt()).isEqualTo(2);assertThat(report.path("byLabel").path("CORRECT").path("blocked").asInt()).isEqualTo(1);
        assertThat(report.path("byLabel").path("VALUE_ERROR").path("blocked").asInt()).isEqualTo(1);
    }

    @Test void unknownRuleAndLabelAndDuplicateLabelAreRejected()throws IOException {
        write("answers.jsonl",List.of(line("q",List.of("값 1"),"값 1")));
        write("labels.jsonl",List.of(Map.of("id","q","label","CORRECT")));
        var errors=new ByteArrayOutputStream();
        assertThat(run(new ByteArrayOutputStream(),errors,"--answers","answers.jsonl","--labels","labels.jsonl","--out","r.json","--rules","no-such-rule")).isEqualTo(2);
        assertThat(errors.toString(StandardCharsets.UTF_8)).contains("no-such-rule");
        write("labels.jsonl",List.of(Map.of("id","q","label","GOOD")));errors.reset();
        assertThat(run(new ByteArrayOutputStream(),errors,"--answers","answers.jsonl","--labels","labels.jsonl","--out","r.json")).isEqualTo(2);
        assertThat(errors.toString(StandardCharsets.UTF_8)).contains("알 수 없는 판정 라벨");
        write("labels.jsonl",List.of(Map.of("id","q","label","CORRECT"),Map.of("id","q","label","PARTIAL")));errors.reset();
        assertThat(run(new ByteArrayOutputStream(),errors,"--answers","answers.jsonl","--labels","labels.jsonl","--out","r.json")).isEqualTo(2);
        assertThat(errors.toString(StandardCharsets.UTF_8)).contains("중복");
        assertThat(root.resolve("r.json")).doesNotExist();
    }
}
