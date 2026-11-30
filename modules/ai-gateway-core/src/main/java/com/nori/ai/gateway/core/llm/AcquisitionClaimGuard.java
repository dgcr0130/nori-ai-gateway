package com.nori.ai.gateway.core.llm;

import com.nori.ai.gateway.core.result.GroundedAnswer;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.workflow.EvidenceUnit;
import java.util.*;
import java.util.regex.Pattern;

/** 수집 자료의 문장이 수집 전체 완료·운영 원인 입증으로 승격되지 않게 합니다. */
public final class AcquisitionClaimGuard {
    private static final Pattern COMPLETE=Pattern.compile("(?is).*(?:(?:모든|전체|전부|모두).{0,40}(?:확인|점검|검토|분석|수집|조사|오류.{0,8}없)|(?:확인|점검|검토|분석|수집|조사).{0,30}(?:모든|전체|전부|모두)|누락.{0,6}없|(?:all|every|complete).{0,30}(?:error|log|check|collect)).*");
    private static final Pattern CAUSE=Pattern.compile("(?is).*(?:원인.{0,18}(?:확인|확정|규명|입증|판명|밝혀)|(?:실제|직접|근본)\\s*원인|원인(?:은|이|:) |(?:confirmed|actual|root).{0,16}cause|cause.{0,16}confirmed).*");
    private static final Pattern ABSENCE=Pattern.compile("(?is).*(?:오류|에러).{0,12}(?:없(?:습니다|었습니다|음|다)|0건(?:입니다|이다|$)).*");
    private static final Pattern ASSERTED=Pattern.compile("(?is).*(?:확인|확정|규명|입증|판명|점검|검토|분석|수집|조사|완료)(?:했습니다|하였습니다|되었습니다|됐습니다|했다|됐다|되었다|됨).*" );
    private static final Pattern PROCEDURE=Pattern.compile("(?s).*(?:(?:방법|절차).*(?:설명|안내|참고|따르|사용)|(?:방법|절차)입니다).*" );
    private AcquisitionClaimGuard() {}
    public static boolean reject(GroundedAnswer.Sentence sentence,List<EvidenceUnit> units,List<ComposerService.CoverageDigest> coverage) {
        return reject(sentence,units,coverage,Set.of());
    }
    public static boolean reject(GroundedAnswer.Sentence sentence,List<EvidenceUnit> units,List<ComposerService.CoverageDigest> coverage,Set<String> permissions) {
        var operating=units.stream().filter(AcquisitionClaimGuard::operating).toList();
        var collection=units.stream().filter(u->!u.sourceType().equals("DOCUMENT")).toList();if(collection.isEmpty())return false;
        var scope=operating.isEmpty()?sentence.citations().stream().map(n->units.get(n-1)).filter(u->!u.sourceType().equals("DOCUMENT")).toList():collection;
        boolean limited=scope.stream().anyMatch(AcquisitionClaimGuard::limited)
            ||coverage.stream().anyMatch(c->!c.status().equals("COLLECTED")||!c.missingItems().isEmpty());
        boolean citedOperating=sentence.citations().stream().anyMatch(n->!units.get(n-1).sourceType().equals("DOCUMENT"));
        boolean boundProcedure=separateDocument(sentence,units,coverage,permissions);
        // 행 안의 다른 문장에 붙은 유보가 앞의 긍정 결론을 인증하지 않습니다. 원문/인용은 바꾸지 않습니다.
        var boundaries=java.text.BreakIterator.getSentenceInstance(Locale.KOREAN);boundaries.setText(sentence.text());
        for(int from=boundaries.first(),to=boundaries.next();to!=java.text.BreakIterator.DONE;from=to,to=boundaries.next()) {
            String text=sentence.text().substring(from,to).strip();boolean asserted=ASSERTED.matcher(text).matches();
            // 모델이 붙인 절차 이름이 아니라, 별도 요구에 결속된 접근 가능한 문서 원문만 예외입니다.
            if(boundProcedure&&PROCEDURE.matcher(text).matches()&&!asserted)continue;
            boolean qualified=text.matches("(?s).*(?:미확인|미확정|확정할 수 없|확인할 수 없|확정하지|확인하지|가설|추정|가능성|조건|unverified|unknown|not confirmed).*");
            if(!operating.isEmpty()&&CAUSE.matcher(text).matches()&&(!qualified||asserted))return true;
            if(!citedOperating&&!text.matches("(?is).*(?:로그|오류|에러|log|error).*"))continue;
            boolean uncertain=text.matches("(?s).*(?:전체.{0,20}(?:미확인|확인할 수 없|확인하지)|모두.{0,10}(?:미확인|확인할 수 없|확인하지)).*");
            if(limited&&(COMPLETE.matcher(text).matches()||citedOperating&&ABSENCE.matcher(text).matches())&&(asserted||!uncertain))return true;
        }
        return false;
    }
    private static boolean separateDocument(GroundedAnswer.Sentence sentence,List<EvidenceUnit> units,List<ComposerService.CoverageDigest> coverage,Set<String> permissions) {
        if(sentence.citations().isEmpty())return false;
        for(int n:sentence.citations()) {
            var unit=units.get(n-1);
            if(!unit.sourceType().equals("DOCUMENT")||!permissions.containsAll(unit.permissions()))return false;
            String body=GroundedFacts.kstText(unit.body());
            if(!body.contains(sentence.text())&&!Arrays.stream(body.split("\\n")).anyMatch(line->sentence.text().equals("문서 원문: “"+line+"”")))return false;
            var owners=coverage.stream().map(ComposerService.CoverageDigest::requirement).filter(Objects::nonNull).filter(r->r.factNumbers().contains(n)).toList();
            if(owners.isEmpty()||owners.stream().anyMatch(r->!r.documents()||!r.documentKeys().contains(unit.location().path("objectKey").asString())
                    ||r.factNumbers().stream().anyMatch(i->i<1||i>units.size()||!units.get(i-1).sourceType().equals("DOCUMENT"))))return false;
        }
        return true;
    }
    private static boolean operating(EvidenceUnit unit) {
        return Set.of("LOG","TRACE","GIT").contains(unit.sourceType())
            ||unit.location()!=null&&Set.of("logs.search","trace.search","git.searchCode").contains(unit.location().path("toolId").asString(""));
    }
    private static boolean limited(EvidenceUnit unit) {
        if(!Set.of("SUCCESS","EMPTY").contains(unit.status())||!unit.missingFields().isEmpty()||!unit.warnings().isEmpty())return true;
        var meta=unit.retentionMeta();
        if(meta!=null&&(meta.path("truncated").asBoolean(false)||!meta.path("missingRanges").isEmpty()||!meta.path("unverifiedRanges").isEmpty()))return true;
        if(unit.sourceType().equals("GIT")) {
            var body=SchemaContracts.parse(unit.body());
            return body.path("truncated").asBoolean(false)||!body.path("remainingContext").isEmpty()||!body.path("missingEvidence").isEmpty()
                ||!body.path("codeRefKind").asString("").equals("DEPLOYED_SOURCE_COMMIT");
        }
        return false;
    }
}
