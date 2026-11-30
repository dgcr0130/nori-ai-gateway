package com.nori.ai.gateway.integration.loki;

import com.nori.ai.gateway.integration.ConnectorTestSupport;
import com.nori.ai.gateway.core.result.ResultStatus;
import com.nori.ai.gateway.core.retention.TimeWindow;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;
import static com.nori.ai.gateway.integration.ConnectorTestSupport.*;
import static org.assertj.core.api.Assertions.*;

class LokiAcquisitionSufficiencyTest {
    private LokiLogConnector connector(ConnectorTestSupport stub) {
        return new LokiLogConnector(stub.http("loki"),access(),ignored->Optional.empty(),new LokiProperties(),CLOCK);
    }
    @Test void identicalTimestampAtLowerBoundaryCannotBeComplete() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            Instant start=NOW.minusNanos(1);
            stub.responder=req->new Response(200,selectedApp(req).equals("tc-gateway")?loki("tc-gateway","tc",Collections.nCopies(500,start)):emptyLoki());
            var result=connector(stub).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(start,NOW),List.of(),1000));
            assertThat(result.status()).isEqualTo(ResultStatus.PARTIAL);
        }
    }
    @Test void recoverableCapRetrievesOlderRowsWithinUnchangedBudget() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            var times=IntStream.rangeClosed(1,600).mapToObj(i->NOW.minusSeconds(i)).toList();
            stub.responder=req->{
                if(!selectedApp(req).equals("tc-gateway"))return new Response(200,emptyLoki());
                var from=new java.math.BigInteger(req.query().get("start"));var to=new java.math.BigInteger(req.query().get("end"));
                var selected=times.stream().filter(t->{var n=new java.math.BigInteger(com.nori.ai.gateway.integration.source.SourceHttpClient.nanos(t));return n.compareTo(from)>=0&&n.compareTo(to)<0;}).limit(Integer.parseInt(req.query().get("limit"))).toList();
                return new Response(200,loki("tc-gateway","tc",selected));
            };
            var result=connector(stub).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(601),NOW),List.of(),1000));
            assertThat(result.items()).hasSize(600);assertThat(result.missingRanges()).isEmpty();
            assertThat(result.warnings()).contains(com.nori.ai.gateway.core.result.Warning.RETENTION_UNVERIFIED);
        }
    }
    static List<Instant> inWindow(Request req,List<Instant> times) {
        var from=new java.math.BigInteger(req.query().get("start"));var to=new java.math.BigInteger(req.query().get("end"));
        return times.stream().filter(t->{var n=new java.math.BigInteger(com.nori.ai.gateway.integration.source.SourceHttpClient.nanos(t));return n.compareTo(from)>=0&&n.compareTo(to)<0;}).limit(Integer.parseInt(req.query().get("limit"))).toList();
    }
    @Test void saturationAtEitherBoundaryRetainsPositiveNanosecondRangesAndOtherApps() throws Exception {
        for(var at:List.of(NOW.minusSeconds(60),NOW.minusNanos(1)))try(var stub=new ConnectorTestSupport()) {
            stub.responder=req->new Response(200,selectedApp(req).equals("tc-gateway")?loki("tc-gateway","tc",inWindow(req,Collections.nCopies(500,at))):emptyLoki());
            var result=connector(stub).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(60),NOW),List.of(),1000));
            assertThat(result.status()).isEqualTo(ResultStatus.PARTIAL);assertThat(result.items()).hasSize(500);
            assertThat(result.sourceCoverage()).hasSize(4);
            assertThat(result.sourceCoverage().getFirst().limitations()).contains("SAME_TIMESTAMP_SATURATION");
            assertThat(result.sourceCoverage().getFirst().issues()).anySatisfy(issue->{assertThat(issue.reason()).isEqualTo("SAME_TIMESTAMP_SATURATION");assertThat(issue.range()).isEqualTo(new TimeWindow(at,at.plusNanos(1)));});
            assertThat(result.sourceCoverage().getFirst().unverifiedRanges()).allSatisfy(r->assertThat(r.endAt()).isAfter(r.startAt()));
            assertThat(stub.requests.subList(0,4)).extracting(ConnectorTestSupport::selectedApp).containsExactlyElementsOf(TEST_APPS);
        }
    }
    @Test void globalCapKeepsEveryAppRequestedAndUnvisitedCoverage() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            stub.responder=req->new Response(200,loki(selectedApp(req),"tc",Collections.nCopies(500,NOW.minusNanos(1))));
            var result=connector(stub).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(60),NOW),List.of(),1000));
            assertThat(result.items()).hasSize(1000);assertThat(result.sourceCoverage()).hasSize(4);
            assertThat(result.sourceCoverage().get(2).missingRanges()).containsExactly(new TimeWindow(NOW.minusSeconds(60),NOW));
            assertThat(result.sourceCoverage().get(2).limitations()).contains("TOTAL_LIMIT");
        }
    }
    @Test void unrelatedSourceFailureKeepsConfirmedRowsAndMarksEveryRemainingApp() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            stub.responder=req->selectedApp(req).equals("tc-gateway")?new Response(200,loki("tc-gateway","tc",List.of(NOW.minusSeconds(1)))):new Response(400,"오류");
            var result=connector(stub).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(60),NOW),List.of(),1000));
            assertThat(result.status()).isEqualTo(ResultStatus.PARTIAL);assertThat(result.items()).hasSize(1);
            assertThat(result.sourceCoverage().get(1).limitations()).contains("SOURCE_FAILURE");
            assertThat(result.sourceCoverage().get(3).missingRanges()).containsExactly(new TimeWindow(NOW.minusSeconds(60),NOW));
        }
    }
    @Test void recoveredQueryRechecksRevocationAndNeverReturnsHeldRows() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            stub.responder=req->new Response(200,selectedApp(req).equals("tc-gateway")?loki("tc-gateway","tc",inWindow(req,IntStream.rangeClosed(1,600).mapToObj(i->NOW.minusSeconds(i)).toList())):emptyLoki());
            var guard=access((call,required)->stub.requests.size()>=4?new Revoked():new PermissionSnapshot(required,"b".repeat(64)));
            var result=new LokiLogConnector(stub.http("loki"),guard,ignored->Optional.empty(),new LokiProperties(),CLOCK).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(601),NOW),List.of(),1000));
            assertThat(result.status()).isEqualTo(ResultStatus.DENIED);assertThat(result.items()).isEmpty();assertThat(stub.requests).hasSize(4);
        }
    }

    @Test void retentionStoreFailureStillPreservesEveryRequestedServiceRange() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            var result=new LokiLogConnector(stub.http("loki"),access(),ignored->{throw new IllegalStateException("보관 정보 실패");},new LokiProperties(),CLOCK).search(request("sources://TC/logs.search"),new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(60),NOW),List.of(),1000));
            assertThat(result.status()).isEqualTo(ResultStatus.SOURCE_UNAVAILABLE);assertThat(result.sourceCoverage()).hasSize(4);assertThat(stub.requests).isEmpty();
            assertThat(result.sourceCoverage()).allSatisfy(scope->{assertThat(scope.missingRanges()).contains(new TimeWindow(NOW.minusSeconds(60),NOW));assertThat(scope.limitations()).contains("RETENTION_SOURCE_FAILURE");});
        }
    }

    @Test void unavailableRetentionNeverDisclosesAnotherAppsDeniedScope() throws Exception {
        try(var stub=new ConnectorTestSupport()) {
            var base=request("sources://TC/logs.search");var reads=new java.util.concurrent.atomic.AtomicInteger();
            var locations=new com.nori.ai.gateway.integration.source.SystemSourceScope(List.of(new com.nori.ai.gateway.integration.source.SystemSourceScope.App("tc-gateway","tc",List.of("AI_LOG_READ")),new com.nori.ai.gateway.integration.source.SystemSourceScope.App("private","tc",List.of("PRIVATE_READ"))),base.locations().traces(),base.locations().repositories());
            var scoped=new com.nori.ai.gateway.integration.source.SourceReadAccess.Request(base.scope(),base.delegatedCall(),base.sourceAllowlistRef(),base.beforeRead(),locations);
            var result=new LokiLogConnector(stub.http("loki"),access(),ignored->{reads.incrementAndGet();throw new IllegalStateException();},new LokiProperties(),CLOCK).search(scoped,new LokiLogConnector.LogQuery(new TimeWindow(NOW.minusSeconds(60),NOW),List.of(),1000));
            assertThat(result.status()).isEqualTo(ResultStatus.DENIED);assertThat(result.sourceCoverage()).isEmpty();assertThat(reads).hasValue(0);assertThat(stub.requests).isEmpty();
        }
    }

}
