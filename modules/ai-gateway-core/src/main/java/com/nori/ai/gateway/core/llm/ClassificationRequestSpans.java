package com.nori.ai.gateway.core.llm;

import java.util.*;

/**
 * 분류 need 의 request 를 질문의 원문 구간으로 맞춘다.
 *
 * <p>원문 그대로인 request 는 그대로 둔다. 그렇지 않으면 공백으로 나눈 토큰을 질문에서 앞에서부터 순서대로 찾고,
 * 원문 그대로인 다른 need 와 앞서 맞춘 need 가 차지한 구간에 걸린 토큰(공통 대상 등)은 뺀 뒤 남은 첫 토큰 시작부터
 * 마지막 토큰 끝까지를 구간으로 한다. 이렇게 해야 한 원문 조각이 다른 need 의 의도·대상에 함께 묶이지 않는다.
 * 토큰이 순서대로 모두 있지 않거나, 남은 토큰이 없거나, 구간이 다른 need 의 구간과 겹치면 맞출 수 없다.
 */
final class ClassificationRequestSpans {
    private ClassificationRequestSpans() {}

    /** request 의 토큰이 질문에 순서대로 모두 있는지 본다. */
    static boolean alignable(String question, String request) {
        return positions(question, request).isPresent();
    }

    /** need 순서대로 맞춘 request 목록을 돌려준다. request 가 없는 need 는 null 그대로다. 하나라도 맞출 수 없으면 비어 있다. */
    static Optional<List<String>> align(String question, List<String> requests) {
        var owned = new ArrayList<int[]>();
        var result = new ArrayList<String>(Collections.nCopies(requests.size(), (String) null));
        for (int i = 0; i < requests.size(); i++) {
            String request = requests.get(i);
            if (request == null || !question.contains(request)) continue;
            int start = question.indexOf(request);
            owned.add(new int[]{start, start + request.length()});
            result.set(i, request);
        }
        for (int i = 0; i < requests.size(); i++) {
            String request = requests.get(i);
            if (request == null || question.contains(request)) continue;
            var found = positions(question, request);
            if (found.isEmpty()) return Optional.empty();
            var kept = found.get().stream().filter(token -> owned.stream().noneMatch(span -> overlaps(token, span))).toList();
            if (kept.isEmpty()) return Optional.empty();
            int[] span = {kept.getFirst()[0], kept.getLast()[1]};
            if (owned.stream().anyMatch(other -> overlaps(span, other))) return Optional.empty();
            owned.add(span);
            result.set(i, question.substring(span[0], span[1]));
        }
        return Optional.of(Collections.unmodifiableList(result));
    }

    private static Optional<List<int[]>> positions(String question, String request) {
        var result = new ArrayList<int[]>();
        int from = 0;
        for (String token : request.strip().split("\\s+")) {
            int at = question.indexOf(token, from);
            if (at < 0) return Optional.empty();
            result.add(new int[]{at, at + token.length()});
            from = at + token.length();
        }
        return Optional.of(result);
    }

    private static boolean overlaps(int[] a, int[] b) {
        return a[0] < b[1] && b[0] < a[1];
    }
}
