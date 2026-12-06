package com.nori.ai.gateway.eval.answer;

import com.fasterxml.jackson.databind.JsonNode;
import com.nori.ai.gateway.eval.*;
import com.nori.ai.gateway.eval.io.Json;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 측정 하네스 출력(JSONL, 질문당 한 줄)의 답변에 값 대조 규칙을 LLM 호출 없이 적용합니다. 질문마다 마지막 대화 차례의 답변을 차단/통과로 정하고,
 * 판정 라벨 파일과 대조해 정답(CORRECT)인데 막힌 거짓 차단을 셉니다. 규칙은 {@link Rule} 구현을 {@link #RULES}에 이름으로 넣어 바꿔 끼웁니다.
 * <pre>answer-value-check --answers &lt;하네스 출력 jsonl&gt; --labels &lt;라벨 jsonl&gt; --out &lt;보고서 json&gt; [--rules 규칙,규칙]</pre>
 * 라벨 파일은 줄마다 {@code {"id":"질문 id","label":"CORRECT"}}이며 label은 {@link Label} 값입니다.
 */
public final class AnswerValueCheck {
    /** 정답표 라벨 8종입니다. 실패는 사유가 맞는지에 따라 둘로 나눕니다. */
    public enum Label {CORRECT,PARTIAL,VALUE_ERROR,RELATION_ERROR,UNSUPPORTED_CLAIM,CORRECT_REFUSAL,WRONG_REFUSAL,FAILURE_REASON_CORRECT,FAILURE_REASON_WRONG}
    /** 규칙이 보는 답변 하나입니다. sentences는 답변 문장이고 seen은 작성기가 실제로 받은 시스템 지시 밖 메시지(근거·질문·이전 대화)를 이은 글입니다. */
    public record Answer(String id,String question,List<String> sentences,String seen) {}
    /** 값 대조 규칙입니다. 문장을 고치지 않고 걸린 값만 돌려줍니다. 비어 있으면 통과입니다. */
    public interface Rule {
        String id();
        List<String> violations(Answer answer);
    }
    /**
     * 예시 규칙입니다. 답변 문장에서 숫자가 든 낱말(수치·버전·IP·영문+숫자 식별자)을 뽑아, 작성기가 본 글에 글자 그대로 없는 것을 걸린 값으로 냅니다.
     * 단위·시각 형식 변환(예: UTC를 KST로 옮긴 시각)은 구분하지 않으므로 4단계 실제 규칙이 아닙니다.
     */
    public static final class LiteralNumberRule implements Rule {
        private static final Pattern TOKEN=Pattern.compile("[A-Za-z0-9_.:/-]*[0-9][A-Za-z0-9_.:/-]*");
        @Override public String id(){return "literal-number";}
        @Override public List<String> violations(Answer answer) {
            var result=new LinkedHashSet<String>();
            for(String sentence:answer.sentences()) {
                var matcher=TOKEN.matcher(sentence);
                while(matcher.find()){String token=matcher.group().replaceAll("^[.:/-]+|[.:/-]+$","");if(!token.isEmpty()&&!answer.seen().contains(token))result.add(token);}
            }
            return List.copyOf(result);
        }
    }
    public static final Map<String,Rule> RULES=Map.of("literal-number",new LiteralNumberRule());

    public int execute(Args args,Path root,PrintStream out) {
        args.only("--answers","--labels","--out","--rules");
        var rules=new ArrayList<Rule>();
        for(String id:args.value("--rules",String.join(",",new TreeSet<>(RULES.keySet()))).split(",")){var rule=RULES.get(id.strip());if(rule==null)throw new EvalException(2,"알 수 없는 값 대조 규칙입니다: "+id);rules.add(rule);}
        var labels=labels(root.resolve(args.required("--labels")).normalize());
        var questions=new ArrayList<Map<String,Object>>();var labelCounts=new TreeMap<String,Map<String,Integer>>();
        var falseBlocks=new ArrayList<String>();var unlabeled=new ArrayList<String>();int answered=0,blocked=0;
        for(var line:lines(root.resolve(args.required("--answers")).normalize())) {
            String id=Json.required(line,"id");var answer=answer(id,line);var label=labels.get(id);
            var row=new LinkedHashMap<String,Object>();row.put("id",id);row.put("label",label==null?null:label.name());row.put("answered",answer.isPresent());
            boolean block=false;
            if(answer.isPresent()) {
                answered++;var hits=new TreeMap<String,List<String>>();
                for(var rule:rules){var values=rule.violations(answer.get());if(!values.isEmpty())hits.put(rule.id(),values);}
                block=!hits.isEmpty();row.put("violations",hits);if(block)blocked++;
                if(label==null)unlabeled.add(id);else if(block&&label==Label.CORRECT)falseBlocks.add(id);
            }
            row.put("blocked",block);questions.add(row);
            if(label!=null){var counts=labelCounts.computeIfAbsent(label.name(),key->new TreeMap<>(Map.of("total",0,"blocked",0)));counts.merge("total",1,Integer::sum);if(block)counts.merge("blocked",1,Integer::sum);}
        }
        var report=new LinkedHashMap<String,Object>();report.put("rules",rules.stream().map(Rule::id).toList());report.put("questions",questions.size());report.put("answered",answered);report.put("blocked",blocked);
        report.put("falseBlocks",falseBlocks);report.put("unlabeledAnswered",unlabeled);report.put("byLabel",labelCounts);report.put("results",questions);
        Path output=root.resolve(args.required("--out")).normalize();Json.write(output,report);
        out.println("ANSWER_VALUE_CHECK questions="+questions.size()+" answered="+answered+" blocked="+blocked+" falseBlocks="+falseBlocks.size()+" unlabeledAnswered="+unlabeled.size()+" out="+output);
        return 0;
    }
    /** 마지막 대화 차례의 답변입니다. 답변이 없으면(확인 요청·실패 등) 대조하지 않습니다. 작성기 메시지가 없으면 본 글은 빈 글입니다. */
    static Optional<Answer> answer(String id,JsonNode line) {
        var turns=line.path("turns");if(!turns.isArray()||turns.isEmpty())throw new EvalException(2,"하네스 출력에 대화 차례가 없습니다: "+id);
        var turn=turns.get(turns.size()-1);var value=turn.path("terminal").path("answer");
        if(value.isMissingNode()||value.isNull())return Optional.empty();
        var sentences=new ArrayList<String>();
        if(value.path("sentences").isArray()&&!value.path("sentences").isEmpty())for(var sentence:value.path("sentences"))sentences.add(Json.required(sentence,"text"));
        else sentences.add(Json.required(value,"text"));
        var seen=new StringBuilder();
        for(var call:turn.path("llmMessages"))if(call.path("type").asText().equals("COMPOSER"))for(var message:call.path("messages"))if(!message.path("role").asText().equals("SYSTEM"))seen.append(message.path("content").asText()).append('\n');
        return Optional.of(new Answer(id,Json.required(turn,"question"),List.copyOf(sentences),seen.toString()));
    }
    private static Map<String,Label> labels(Path file) {
        var result=new HashMap<String,Label>();
        for(var line:lines(file)) {
            String id=Json.required(line,"id");Label label;
            try{label=Label.valueOf(Json.required(line,"label"));}catch(IllegalArgumentException invalid){throw new EvalException(2,"알 수 없는 판정 라벨입니다: "+id);}
            if(result.putIfAbsent(id,label)!=null)throw new EvalException(2,"판정 라벨 id가 중복됩니다: "+id);
        }
        return result;
    }
    private static List<JsonNode> lines(Path file) {
        List<String> lines;
        try{lines=Files.readAllLines(file,StandardCharsets.UTF_8);}catch(IOException missing){throw new EvalException(2,"입력 파일을 읽을 수 없습니다: "+file);}
        return lines.stream().filter(line->!line.isBlank()).map(line->Json.parse(line.getBytes(StandardCharsets.UTF_8))).toList();
    }
}
