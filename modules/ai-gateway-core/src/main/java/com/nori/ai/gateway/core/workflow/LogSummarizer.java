package com.nori.ai.gateway.core.workflow;

import java.util.*;
import java.util.regex.Pattern;

public final class LogSummarizer {
    private static final Pattern TERMS=Pattern.compile("\\b(?:[A-Z][A-Z0-9_]*_[A-Z0-9_]+|(?:[a-zA-Z_$][\\w$]*\\.)*[A-Z][\\w$]*(?:Exception|Error))\\b");
    private static final Pattern TRACE=Pattern.compile("(?i)\\btrace(?:Id|_id)?[=: ]+[\"']?([0-9a-f]{16,32})\\b");
    private static final Pattern LOGGER=Pattern.compile("\\b(?:[a-z][\\w$]*\\.){2,}[A-Z][\\w$]*\\b");
    private static final Pattern CODE_LABEL=Pattern.compile("(?i)\\b(?:errorCode|error_code|code)[=:]\\s*[\"']?([A-Z][A-Z0-9_]{1,127})\\b");
    private static final Pattern LOGGER_LABEL=Pattern.compile("\\blogger[=:]\\s*[\"']?((?:[a-z][\\w$]*\\.)+[A-Z][\\w$]*)");
    private static final Pattern FRAME=Pattern.compile("\\bat\\s+((?:[a-zA-Z_$][\\w$]*\\.)+[a-zA-Z_$][\\w$]*)\\(([A-Za-z_$][\\w$]*\\.java):([1-9][0-9]{0,6})\\)");
    private static final Pattern EQP=Pattern.compile("(?i)\\b(?:eqpId|eqp_id|equipmentId)[=:]\\s*[\"']?([A-Za-z0-9][A-Za-z0-9_.:-]{0,63})\\b");
    private static final Pattern WORK=Pattern.compile("(?i)\\b(?:workId|work_id)[=:]\\s*[\"']?([A-Za-z0-9][A-Za-z0-9_.:-]{0,63})\\b");
    public record Frame(String method,String file,int line) {}
    /** 자동 조회에는 라벨이 붙은 식별자와 Java stack frame만 사용합니다. 일반 대문자 단어는 명령이 아닙니다. */
    public record Identifiers(List<String> codes,List<String> exceptions,List<String> loggers,List<String> traces,List<String> equipment,List<String> works,List<Frame> frames) {
        public Identifiers {codes=List.copyOf(codes);exceptions=List.copyOf(exceptions);loggers=List.copyOf(loggers);traces=List.copyOf(traces);equipment=List.copyOf(equipment);works=List.copyOf(works);frames=List.copyOf(frames);}
        public String codeQuery(){return !codes.isEmpty()?codes.getFirst():!frames.isEmpty()?frames.getFirst().method().substring(0,frames.getFirst().method().lastIndexOf('.')):!exceptions.isEmpty()?exceptions.getFirst():!loggers.isEmpty()?loggers.getFirst():null;}
    }
    public Identifiers identifiers(String line) {
        var exceptions=extract(List.of(line)).exceptionClasses();var frames=new ArrayList<Frame>();var m=FRAME.matcher(line);
        while(m.find())frames.add(new Frame(m.group(1),m.group(2),Integer.parseInt(m.group(3))));
        return new Identifiers(matches(CODE_LABEL,line),exceptions,matches(LOGGER_LABEL,line),matches(TRACE,line).stream().filter(v->v.matches("[0-9a-f]{32}")).toList(),matches(EQP,line),matches(WORK,line),frames);
    }
    private static List<String> matches(Pattern pattern,String line){var values=new LinkedHashSet<String>();var m=pattern.matcher(line);while(m.find())values.add(m.group(1));return List.copyOf(values);}
    public record Summary(List<String> errorCodes,List<String> exceptionClasses,List<String> loggerNames,List<String> traceIds) {
        public Summary {errorCodes=List.copyOf(errorCodes);exceptionClasses=List.copyOf(exceptionClasses);loggerNames=List.copyOf(loggerNames);traceIds=List.copyOf(traceIds);}
        public List<String> terms(){var values=new LinkedHashSet<String>();values.addAll(errorCodes);values.addAll(exceptionClasses);values.addAll(loggerNames);return List.copyOf(values);}
    }
    public Summary extract(List<String> lines) {
        Set<String> codes=new LinkedHashSet<>(),exceptions=new LinkedHashSet<>(),loggers=new LinkedHashSet<>(),traces=new LinkedHashSet<>();
        for(String line:lines){var terms=TERMS.matcher(line);while(terms.find()){String term=terms.group();if(term.endsWith("Exception")||term.endsWith("Error"))exceptions.add(term);else codes.add(term);}var logger=LOGGER.matcher(line);while(logger.find())loggers.add(logger.group());var trace=TRACE.matcher(line);while(trace.find())traces.add(trace.group(1));}
        return new Summary(List.copyOf(codes),List.copyOf(exceptions),List.copyOf(loggers),List.copyOf(traces));
    }
}
