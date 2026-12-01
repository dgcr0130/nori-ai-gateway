package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.util.Objects;

/**
 * 요청 하나에 결속한 제약입니다. schema 는 검사·계수에 쓰는 정규형이고 wire 는 모델에 보내는 같은 내용의 속성 순서입니다.
 * 원문은 로그와 예외의 문자열 표현에 싣지 않습니다.
 */
public record StructuredOutput(String schema, String wire) {
    public StructuredOutput {
        Objects.requireNonNull(schema);
        Objects.requireNonNull(wire);
        schema = SchemaContracts.canonicalize(schema);
        SchemaContracts.validateSchema(SchemaContracts.parse(schema));
        if (!SchemaContracts.canonicalize(wire).equals(schema)) throw new IllegalArgumentException("전송 스키마가 정규형과 다른 내용입니다");
    }

    /** 키 순서가 생성에 의미 없는 제약은 정규형을 그대로 전송합니다. */
    public StructuredOutput(String schema) { this(schema, SchemaContracts.canonicalize(schema)); }

    /** 구조화 출력 문법은 properties 순서대로 값을 생성하므로 작성한 속성 순서를 전송에 보존합니다. */
    public static StructuredOutput ordered(String schema) { return new StructuredOutput(schema, schema); }

    public boolean accepts(String content) {
        try {
            var strict = SchemaContracts.JSON.rebuild().enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
            return SchemaContracts.matches(SchemaContracts.parse(schema), strict.readTree(content));
        } catch (RuntimeException invalid) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(StructuredOutput.class.getName()),"STRUCTURED_OUTPUT_FAILED",invalid); return false; }
    }

    @Override public String toString() { return "StructuredOutput[보호됨]"; }
}
