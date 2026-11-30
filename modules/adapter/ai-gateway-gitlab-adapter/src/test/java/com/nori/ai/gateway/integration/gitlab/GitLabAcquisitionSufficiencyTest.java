package com.nori.ai.gateway.integration.gitlab;

import com.nori.ai.gateway.core.result.ResultStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.nio.charset.StandardCharsets;
import com.nori.ai.gateway.integration.source.*;
import static com.nori.ai.gateway.integration.ConnectorTestSupport.*;
import static com.nori.ai.gateway.integration.gitlab.GitLabFixture.*;
import static org.assertj.core.api.Assertions.*;

class GitLabAcquisitionSufficiencyTest {
    @TempDir Path directory;
    @Test void clippedSearchCannotReportUnqualifiedSuccess() throws Exception {
        try(var fixture=new GitLabFixture(directory)) {
            fixture.stub.responder=req->new Response(200,"[{\"path\":\"src/main/A.java\",\"startline\":81,\"data\":\""+"🙂".repeat(2100)+"METHOD_CONTEXT\"}]");
            var result=new GitLabCodeConnector(fixture.stub.http("gitlab"),access(),fixture.policy,fixture.tokenFile)
                .searchCode(request("sources://TC/git.searchCode"),"query",new GitLabCodeConnector.CodeScope(REPO,"src/main"),"main");
            assertThat(result.status()).isEqualTo(ResultStatus.PARTIAL);
        }
    }
    private static final GitLabCodeConnector.CodeScope SCOPE=new GitLabCodeConnector.CodeScope(REPO,"src/main");
    static String file(String text,String commit){return "{\"file_path\":\"src/main/A.java\",\"commit_id\":\""+commit+"\",\"encoding\":\"base64\",\"content\":\""+Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8))+"\",\"size\":"+text.getBytes(StandardCharsets.UTF_8).length+"}";}
    static GitLabCodeConnector connector(GitLabFixture f){return new GitLabCodeConnector(f.stub.http("gitlab"),access(),f.policy,f.tokenFile);}
    @Test void actualFileLinesAndUnicodeAfterOldPrefixArePinnedAndExact() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            String text="🙂".repeat(2100)+"\nvoid neededMethod() {}\ncaller();\nconfig=true;\n";
            f.stub.responder=req->new Response(200,req.path().contains("/commits/")?"{\"id\":\""+FULL_SHA+"\"}":file(text,FULL_SHA));
            var read=connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",2,4,0,Optional.empty(),null);
            assertThat(read.status()).isEqualTo(ResultStatus.SUCCESS);assertThat(read.snippets()).singleElement().satisfies(v->{
                assertThat(v.text()).isEqualTo("void neededMethod() {}\ncaller();\nconfig=true;\n");assertThat(v.startLine()).isEqualTo(2);assertThat(v.endLine()).isEqualTo(4);
                assertThat(v.requestedRef()).isEqualTo("main");assertThat(v.resolvedCommit()).isEqualTo(FULL_SHA);assertThat(v.remainingContext()).contains("CALLERS_CONFIG_RUNTIME_UNVERIFIED","OUTSIDE_LINE_WINDOW");
            });
            assertThat(f.stub.requests.getLast().query()).containsEntry("ref",FULL_SHA);
        }
    }
    @Test void continuationUsesCodepointsAndExplicitRemainingRange() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            String text="🙂".repeat(8100)+"methodTail";
            f.stub.responder=req->new Response(200,req.path().contains("/commits/")?"{\"id\":\""+FULL_SHA+"\"}":file(text,FULL_SHA));
            var first=connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,1,0,Optional.empty(),null).snippets().getFirst();
            var second=connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,1,first.nextCodepoint(),Optional.empty(),first.resolvedCommit()).snippets().getFirst();
            assertThat(first.text()+second.text()).isEqualTo(text);assertThat(first.endCodepoint()).isEqualTo(8000);assertThat(first.truncated()).isTrue();assertThat(second.nextCodepoint()).isEqualTo(-1);assertThat(second.startLine()).isEqualTo(1);
            assertThatThrownBy(()->connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,121,0,Optional.empty(),null)).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void addedReadDeniesUnapprovedRepoRefPathAndRevocationBeforeEachNetworkAttempt() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            for(var scope:List.of(new GitLabCodeConnector.CodeScope("foreign","src/main"),new GitLabCodeConnector.CodeScope(REPO,"private")))
                assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),scope,"main","src/main/A.java",1,2,0,Optional.empty(),null).status()).isEqualTo(ResultStatus.DENIED);
            for(String path:List.of("private/A","src/main/../private/A","src/main%2fprivate/A"))
                assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main",path,1,2,0,Optional.empty(),null).status()).isEqualTo(ResultStatus.DENIED);
            assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"other","src/main/A.java",1,2,0,Optional.empty(),null).status()).isEqualTo(ResultStatus.DENIED);
            assertThat(connector(f).readLines(request("sources://WM/git"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null).status()).isEqualTo(ResultStatus.DENIED);
            assertThat(f.stub.requests).isEmpty();
            f.stub.responder=req->new Response(200,"{\"id\":\""+FULL_SHA+"\"}");
            var guarded=new GitLabCodeConnector(f.stub.http("gitlab"),access((call,required)->f.stub.requests.isEmpty()?new PermissionSnapshot(required,"b".repeat(64)):new Revoked()),f.policy,f.tokenFile);
            assertThat(guarded.readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null).status()).isEqualTo(ResultStatus.DENIED);
            assertThat(f.stub.requests).hasSize(1);
        }
    }
    @Test void missingUnresolvedChangedAndOversizeSourcesRemainExplicit() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            f.stub.responder=req->new Response(200,"{\"id\":\"unknown\"}");
            assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null).limitations()).contains("UNRESOLVED_REF");
            f.stub.responder=req->new Response(200,"{\"id\":\""+FULL_SHA+"\"}");
            assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),"c".repeat(40)).limitations()).contains("REF_CHANGED");
            f.stub.responder=req->req.path().contains("/commits/")?new Response(200,"{\"id\":\""+FULL_SHA+"\"}"):new Response(404,"{}");
            assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null).limitations()).contains("FILE_OR_REF_MISSING");
            f.stub.responder=req->req.path().contains("/commits/")?new Response(200,"{\"id\":\""+FULL_SHA+"\"}"):new Response(200,file("x",FULL_SHA).replace("\"size\":1","\"size\":1048577"));
            assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null).limitations()).contains("OVERSIZE_FILE");
            f.stub.responder=req->req.path().contains("/commits/")?new Response(200,"{\"id\":\""+FULL_SHA+"\"}"):new Response(200,file("x","d".repeat(40)));
            assertThat(connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null).limitations()).contains("FILE_COMMIT_UNVERIFIED");
        }
    }
    @Test void reachableSearchContextObtainsBeyondPrefixAndPreservesSnippetOnContextFailure() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            String full="// prefix\n".repeat(100)+"void neededMethod() {}\n";
            f.stub.responder=req->req.path().endsWith("/search")?new Response(200,"[{\"path\":\"src/main/A.java\",\"startline\":101,\"data\":\"needle\"}]"):
                new Response(200,req.path().contains("/commits/")?"{\"id\":\""+FULL_SHA+"\"}":file(full,FULL_SHA));
            var result=connector(f).searchWithContext(request("sources://TC/git.searchCode"),"needle",SCOPE,"main",Optional.empty());
            assertThat(result.snippets()).hasSize(2);assertThat(result.snippets().getLast().text()).contains("neededMethod");assertThat(result.snippets().getLast().startLine()).isEqualTo(81);
            f.stub.responder=req->req.path().endsWith("/search")?new Response(200,"[{\"path\":\"src/main/A.java\",\"data\":\"confirmed snippet\"}]"):new Response(400,"{}");
            var failed=connector(f).searchWithContext(request("sources://TC/git.searchCode"),"needle",SCOPE,"main",Optional.empty());
            assertThat(failed.status()).isEqualTo(ResultStatus.PARTIAL);assertThat(failed.snippets()).singleElement().satisfies(v->assertThat(v.text()).isEqualTo("confirmed snippet"));assertThat(failed.limitations()).contains("CONTEXT_SOURCE_FAILURE");
        }
    }
    @Test void verifiedDeployedCommitReadsAreDistinctFromCurrentApprovedRef() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            var lineage=f.reader().siblingCommits(request("sources://TC/git.searchCode"),ENTRY,123);
            f.stub.responder=req->new Response(200,file("deployed context",FULL_SHA));int before=f.stub.requests.size();
            var read=connector(f).readLines(request("sources://TC/git.searchCode"),SCOPE,FULL_SHA,"src/main/A.java",1,2,0,Optional.of(lineage),FULL_SHA);
            assertThat(read.snippets()).singleElement().satisfies(v->{assertThat(v.ref()).isEqualTo(FULL_SHA);assertThat(v.resolvedCommit()).isEqualTo(FULL_SHA);});
            assertThat(f.stub.requests).hasSize(before+1);
        }
    }
    @Test void laterSearchPageFailureDoesNotErasePriorAuthorizedHit() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            f.stub.responder=req->req.query().get("page").equals("1")?new Response(200,"[{\"path\":\"src/main/A.java\",\"data\":\"confirmed\"}]",Map.of("X-Next-Page","2")):new Response(400,"{}");
            var result=connector(f).searchCode(request("sources://TC/git.searchCode"),"needle",SCOPE,"main");
            assertThat(result.status()).isEqualTo(ResultStatus.PARTIAL);assertThat(result.snippets()).hasSize(1);assertThat(result.limitations()).contains("SOURCE_FAILURE");
        }
    }

    @Test void reachableContextStopsAtFourWindowsAndReportsRemainingText() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            f.stub.responder=req->req.path().endsWith("/search")?new Response(200,"[{\"path\":\"src/main/A.java\",\"startline\":1,\"data\":\"needle\"}]"):new Response(200,req.path().contains("/commits/")?"{\"id\":\""+FULL_SHA+"\"}":file("x".repeat(40000),FULL_SHA));
            var result=connector(f).searchWithContext(request("sources://TC/git.searchCode"),"needle",SCOPE,"main",Optional.empty());
            assertThat(result.snippets()).hasSize(5);assertThat(result.limitations()).contains("CONTEXT_TRUNCATED");assertThat(result.status()).isEqualTo(ResultStatus.PARTIAL);
            assertThat(result.snippets().getLast().nextCodepoint()).isEqualTo(32000);assertThat(f.stub.requests).hasSize(9);
        }
    }

    @Test void addedReadDeadlineDoesNotBecomeEmptyOrStartAnotherRequest() throws Exception {
        try(var f=new GitLabFixture(directory)) {
            var elapsed=new java.util.concurrent.atomic.AtomicLong();
            f.stub.responder=req->{elapsed.set(java.time.Duration.ofSeconds(31).toNanos());return new Response(200,"{\"id\":\""+FULL_SHA+"\"}");};
            var connector=new GitLabCodeConnector(new SourceHttpClient(f.stub.base(),"gitlab",SourceObservability.noop(),elapsed::get),access(),f.policy,f.tokenFile);
            var result=connector.readLines(request("sources://TC/git.searchCode"),SCOPE,"main","src/main/A.java",1,2,0,Optional.empty(),null);
            assertThat(result.status()).isEqualTo(ResultStatus.SOURCE_UNAVAILABLE);assertThat(result.limitations()).contains("DEADLINE");assertThat(f.stub.requests).hasSize(1);
        }
    }

}
