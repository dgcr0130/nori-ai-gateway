package com.nori.ai.gateway.core.llm;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 분류가 확정된 질문 선례 묶음에서 현재 질문과 표현 형식이 가장 가까운 선례를 고릅니다.
 * 설비·코드 식별자는 가리고 글자 2·3-gram TF-IDF 코사인으로 비교하므로 식별자가 달라도 같은 표현의 선례를 찾습니다.
 * 점수가 같으면 묶음에 먼저 나온 선례를 고릅니다.
 */
public final class ClassificationExamples {
    /** 선례 질문 하나와 그 정답 need 목록입니다. 대상이 없는 need 는 subject 를 null 로 둡니다. */
    public record Example(String question, List<Need> needs) {
        public Example {
            if (question == null || question.isBlank() || question.codePointCount(0, question.length()) > 1000) throw invalid();
            needs = needs == null ? List.of() : List.copyOf(needs);
            if (needs.isEmpty() || needs.size() > 4) throw invalid();
        }
    }
    /**
     * 선례 need 하나입니다. act 는 그 요구의 동작(ClassificationIntent.ACTS)이며 모델이 선례의 동작 판단을 따르도록 함께 보입니다.
     * 의도의 동작이 하나뿐이면 act 를 생략할 수 있고, 동작이 여럿인 의도(unsupported)는 소유 시스템 설정 검사가 act 를 요구합니다.
     */
    public record Need(String intent, String subject, String act) {
        public Need {
            if (intent == null || !intent.matches("[A-Za-z0-9_.-]{1,128}")) throw invalid();
            if (subject != null && (subject.isBlank() || subject.codePointCount(0, subject.length()) > 256)) throw invalid();
            if (act != null && !ClassificationIntent.ACTS.contains(act)) throw invalid();
        }
        public Need(String intent, String subject) { this(intent, subject, null); }
    }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern CAMEL = Pattern.compile("[a-z][A-Z]");
    private static final Pattern SPACES = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final List<Example> examples;
    private final Map<String, Double> idf;
    private final List<Map<String, Double>> vectors;

    public ClassificationExamples(List<Example> examples) {
        this.examples = List.copyOf(examples);
        var grams = this.examples.stream().map(example -> grams(example.question())).toList();
        var frequency = new HashMap<String, Integer>();
        for (var counts : grams) for (String gram : counts.keySet()) frequency.merge(gram, 1, Integer::sum);
        var weights = new HashMap<String, Double>();
        frequency.forEach((gram, count) -> weights.put(gram, Math.log((this.examples.size() + 1.0) / (count + 1.0)) + 1.0));
        this.idf = Map.copyOf(weights);
        this.vectors = grams.stream().map(this::vector).toList();
    }

    /** 현재 질문과 가장 가까운 선례를 최대 limit 개 고릅니다. 선례가 없으면 빈 목록입니다. */
    public List<Example> nearest(String question, int limit) {
        if (limit < 0) throw new IllegalArgumentException("선례 수가 잘못되었습니다");
        var query = vector(grams(question));
        var order = new ArrayList<Integer>();
        var scores = new double[examples.size()];
        for (int i = 0; i < examples.size(); i++) {
            double score = 0;
            for (var weight : query.entrySet()) score += weight.getValue() * vectors.get(i).getOrDefault(weight.getKey(), 0.0);
            scores[i] = score;
            order.add(i);
        }
        order.sort(Comparator.<Integer>comparingDouble(i -> -scores[i]).thenComparingInt(i -> i));
        return order.stream().limit(limit).map(examples::get).toList();
    }

    public boolean isEmpty() { return examples.isEmpty(); }

    /** 식별자(숫자·밑줄·점·camelCase 를 가진 토큰)는 # 로 가리고 나머지 영문은 소문자로 맞춰 표현 형식만 남깁니다. */
    static String mask(String text) {
        var matcher = TOKEN.matcher(text);
        var masked = new StringBuilder();
        while (matcher.find()) matcher.appendReplacement(masked, java.util.regex.Matcher.quoteReplacement(identifier(matcher.group()) ? " # " : matcher.group().toLowerCase(Locale.ROOT)));
        matcher.appendTail(masked);
        return SPACES.matcher(masked).replaceAll(" ").strip();
    }

    private static boolean identifier(String token) {
        String inner = token.replaceAll("^\\.+|\\.+$", "");
        return token.chars().anyMatch(Character::isDigit) || token.indexOf('_') >= 0 || inner.indexOf('.') >= 0 || CAMEL.matcher(token).find();
    }

    /** 가린 문장의 글자(code point) 2·3-gram 빈도입니다. */
    static Map<String, Integer> grams(String text) {
        int[] points = mask(text).codePoints().toArray();
        var counts = new HashMap<String, Integer>();
        for (int size = 2; size <= 3; size++)
            for (int start = 0; start + size <= points.length; start++) counts.merge(new String(points, start, size), 1, Integer::sum);
        return counts;
    }

    private Map<String, Double> vector(Map<String, Integer> grams) {
        var vector = new HashMap<String, Double>();
        grams.forEach((gram, count) -> vector.put(gram, count * idf.getOrDefault(gram, 0.0)));
        double norm = Math.sqrt(vector.values().stream().mapToDouble(value -> value * value).sum());
        double divisor = norm == 0 ? 1.0 : norm;
        vector.replaceAll((gram, value) -> value / divisor);
        return vector;
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("분류 선례 선언이 잘못되었습니다"); }
}
