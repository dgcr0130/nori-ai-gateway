package com.nori.ai.gateway.integration.gitlab;

import com.nori.ai.gateway.integration.source.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.nori.ai.gateway.core.result.ResultStatus;
import java.time.Duration;
import java.util.*;

public final class GitLabCodeConnector {
    public static final int MAX_SNIPPET_CODEPOINTS = 2000;
    public record CodeScope(String sourceRepo, String pathPrefix) {}
    public record Snippet(String sourceRepo, String path, String ref, String text, String requestedRef,
            String resolvedCommit, int startLine, int endLine, int startCodepoint, int endCodepoint,
            int nextCodepoint, boolean truncated, List<String> remainingContext, String readKind) {
        public Snippet(String repo,String path,String ref,String text){this(repo,path,ref,text,ref,"UNKNOWN",0,0,0,text.codePointCount(0,text.length()),-1,false,List.of("LINE_RANGE_UNVERIFIED","CALLERS_CONFIG_RUNTIME_UNVERIFIED"),"SEARCH_SNIPPET");}
        public Snippet { remainingContext=List.copyOf(remainingContext); }
        @Override public String toString() { return "Snippet[보호됨]"; }
    }
    public record CodeResult(ResultStatus status, List<Snippet> snippets, List<String> limitations) {
        public CodeResult(ResultStatus status,List<Snippet> snippets){this(status,snippets,List.of());}
        public CodeResult { snippets = List.copyOf(snippets); limitations=List.copyOf(limitations); }
    }
    private final SourceHttpClient http;
    private final SourceReadAccess access;
    private final GitLabSourcePolicy policy;
    private final GitLabReadTokenFile tokenFile;
    public GitLabCodeConnector(SourceHttpClient http, SourceReadAccess access, GitLabSourcePolicy policy, GitLabReadTokenFile tokenFile) {
        this.http = Objects.requireNonNull(http); this.access = Objects.requireNonNull(access); this.policy = Objects.requireNonNull(policy); this.tokenFile = Objects.requireNonNull(tokenFile);
    }
    public CodeResult searchCode(SourceReadAccess.Request request, String term, CodeScope scope, String ref) {
        return searchCode(request, term, scope, ref, Optional.empty());
    }
    public CodeResult searchCode(SourceReadAccess.Request request,String term,CodeScope scope,String ref,Optional<GitLabPipelineLineageReader.Lineage> lineage) {
        try{return searchGuarded(request,term,scope,ref,lineage);}
        catch(SourceReadAccess.GuardStopped stopped){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(GitLabCodeConnector.class.getName()),"GIT_LAB_CODE_CONNECTOR_FAILED",stopped);throw stopped.rethrow();}
        catch(SourceReadAccess.Rejected rejected){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(GitLabCodeConnector.class.getName()),"GIT_LAB_CODE_CONNECTOR_FAILED",rejected);return result(rejected.status());}
    }
    private CodeResult searchGuarded(SourceReadAccess.Request request,String term,CodeScope scope,String ref,Optional<GitLabPipelineLineageReader.Lineage> lineage) {
        Objects.requireNonNull(scope); Objects.requireNonNull(lineage);
        var repo = policy.repository(scope.sourceRepo()).orElse(null);
        if (repo == null || request.locations().repositories().stream().noneMatch(location -> location.projectId().equals(repo.projectId()) && (location.ref().equals(ref)||lineage.filter(value->value.status()==GitLabPipelineLineageReader.Status.VERIFIED&&value.sourceRepo().equals(repo.sourceRepo())&&ref.equals(value.commitSha())&&repo.refs().contains(location.ref())).isPresent()) && (location.pathPrefix().isEmpty() || scope.pathPrefix().equals(location.pathPrefix()) || scope.pathPrefix().startsWith(location.pathPrefix()+"/")) && request.scope().perm().containsAll(location.requiredPermissions())) || !GitLabSourcePolicy.pathAllowed(repo, scope.pathPrefix()) || ref == null
                || !(repo.refs().contains(ref) || lineage.filter(value -> value.status() == GitLabPipelineLineageReader.Status.VERIFIED
                    && value.sourceRepo().equals(scope.sourceRepo()) && ref.equals(value.commitSha())).isPresent())) return result(ResultStatus.DENIED);
        boolean browse = term == null || term.isBlank();
        ResultStatus authorized = access.check(request, request.sourceAllowlistRef());
        if (authorized != ResultStatus.SUCCESS) return result(authorized);
        long deadline = http.deadline(Duration.ofSeconds(30));
        List<Snippet> snippets=new ArrayList<>();
        try {
            String token = tokenFile.read(); int page = 1;
            snippets = new ArrayList<>();
            do {
                authorized = access.check(request, request.sourceAllowlistRef());
                if (authorized != ResultStatus.SUCCESS) return result(authorized);
                var response = http.json(browse
                    ? http.uri(List.of("api","v4","projects",repo.projectId(),"repository","tree"),Map.of("path",scope.pathPrefix(),"ref",ref,"recursive",true,"per_page",100,"page",page))
                    : http.uri(List.of("api", "v4", "projects", repo.projectId(), "search"),Map.of("scope", "blobs", "search", term, "ref", ref, "per_page", 100, "page", page)), token, deadline,()->access.require(request,request.sourceAllowlistRef()));
                if (!response.body().isArray()) throw new SourceHttpClient.Failure(false, false);
                for (JsonNode hit : response.body()) {
                    String path = hit.path("path").asText();
                    if (!GitLabSourcePolicy.pathAllowed(repo, path) || !(scope.pathPrefix().isEmpty() || path.equals(scope.pathPrefix()) || path.startsWith(scope.pathPrefix().endsWith("/") ? scope.pathPrefix() : scope.pathPrefix() + "/"))) continue;
                    if(browse&&!hit.path("type").asText().equals("blob"))continue;
                    String text;
                    if(browse){var file=http.json(http.uri(List.of("api","v4","projects",repo.projectId(),"repository","files",path),Map.of("ref",ref)),token,deadline,()->access.require(request,request.sourceAllowlistRef())).body();
                        if(!file.path("file_path").asText().equals(path)||!file.path("encoding").asText().equals("base64")||!file.path("content").isTextual())throw new SourceHttpClient.Failure(false,false);
                        text=new String(Base64.getMimeDecoder().decode(file.path("content").asText()),java.nio.charset.StandardCharsets.UTF_8);
                    }else{if (!hit.path("data").isTextual()) throw new SourceHttpClient.Failure(false, false);text=hit.path("data").asText();}
                    int count=text.codePointCount(0,text.length());boolean clipped=count>MAX_SNIPPET_CODEPOINTS;
                    if(clipped)text=text.substring(0,text.offsetByCodePoints(0,MAX_SNIPPET_CODEPOINTS));
                    int from=browse?1:hit.path("startline").asInt(0);
                    int to=from>0?Math.max(from,from+(int)text.chars().filter(c->c=='\n').count()-(text.endsWith("\n")?1:0)):0;
                    var remaining=new ArrayList<String>();remaining.add("CALLERS_CONFIG_RUNTIME_UNVERIFIED");
                    if(clipped)remaining.add("TEXT_TRUNCATED");if(from==0)remaining.add("LINE_RANGE_UNVERIFIED");
                    snippets.add(new Snippet(repo.sourceRepo(),path,ref,text,ref,ref.matches("[0-9a-f]{40}|[0-9a-f]{64}")?ref:"UNKNOWN",from,to,0,Math.min(count,MAX_SNIPPET_CODEPOINTS),clipped?MAX_SNIPPET_CODEPOINTS:-1,clipped,remaining,browse?"FILE_PREFIX":"SEARCH_SNIPPET"));
                }
                String next = response.nextPage();
                if (next == null && response.body().size() == 100) throw new SourceHttpClient.Failure(false, false);
                if (next == null || next.isBlank()) break;
                if (!next.equals(Integer.toString(page + 1))) throw new SourceHttpClient.Failure(false, false);
                page++;
            } while (true);
            return new CodeResult(snippets.isEmpty()?ResultStatus.EMPTY:snippets.stream().anyMatch(Snippet::truncated)?ResultStatus.PARTIAL:ResultStatus.SUCCESS,snippets);
        } catch(SourceReadAccess.GuardStopped | SourceReadAccess.Rejected guarded){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(GitLabCodeConnector.class.getName()),"GIT_LAB_CODE_CONNECTOR_FAILED",guarded);throw guarded;}
        catch (RuntimeException failure) {com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(GitLabCodeConnector.class.getName()),"GIT_LAB_CODE_CONNECTOR_FAILED",failure); return snippets.isEmpty()?result(ResultStatus.SOURCE_UNAVAILABLE):new CodeResult(ResultStatus.PARTIAL,snippets,List.of(failureReason(failure))); }
    }
    /** 검색으로 허용된 파일의 추가 문맥만 같은 마감·고정 읽기 상한 안에서 확보합니다. */
    public CodeResult searchWithContext(SourceReadAccess.Request request,String term,CodeScope scope,String ref,Optional<GitLabPipelineLineageReader.Lineage> lineage) {
        long deadline=http.deadline(Duration.ofSeconds(30));var search=searchCode(request,term,scope,ref,lineage);
        if(!Set.of(ResultStatus.SUCCESS,ResultStatus.PARTIAL).contains(search.status()))return search;
        var snippets=new ArrayList<>(search.snippets());var limitations=new LinkedHashSet<>(search.limitations());int reads=0;
        for(var hit:search.snippets()) {
            if(reads>=4||http.expired(deadline)){limitations.add(reads>=4?"CONTEXT_READ_LIMIT":"DEADLINE");break;}
            int from=Math.max(1,hit.startLine()>0?hit.startLine()-20:1),to=from+MAX_CONTEXT_LINES-1,offset=0;String expected=hit.resolvedCommit();
            do {
                var context=readLines(request,scope,ref,hit.path(),from,to,offset,lineage,expected,deadline);reads++;
                if(context.status()==ResultStatus.DENIED)return context;
                snippets.addAll(context.snippets());limitations.addAll(context.limitations());
                if(context.status()==ResultStatus.SOURCE_UNAVAILABLE)limitations.add("CONTEXT_SOURCE_FAILURE");
                if(context.snippets().isEmpty())break;
                var last=context.snippets().getLast();expected=last.resolvedCommit();offset=last.nextCodepoint();
            }while(offset>=0&&reads<4&&!http.expired(deadline));
            if(offset>=0)limitations.add("CONTEXT_TRUNCATED");
        }
        return new CodeResult(!limitations.isEmpty()||snippets.stream().anyMatch(Snippet::truncated)?ResultStatus.PARTIAL:ResultStatus.SUCCESS,snippets,List.copyOf(limitations));
    }
    public static final int MAX_CONTEXT_LINES=120, MAX_CONTEXT_CODEPOINTS=8000, MAX_FILE_BYTES=1024*1024;
    /** 승인 ref를 실제 commit으로 고정한 파일만 읽으며 continuation도 같은 허가를 재확인합니다. */
    public CodeResult readLines(SourceReadAccess.Request request,CodeScope scope,String ref,String path,
            int fromLine,int toLine,int offset,Optional<GitLabPipelineLineageReader.Lineage> lineage,String expectedCommit) {
        return readLines(request,scope,ref,path,fromLine,toLine,offset,lineage,expectedCommit,http.deadline(Duration.ofSeconds(30)));
    }
    private CodeResult readLines(SourceReadAccess.Request request,CodeScope scope,String ref,String path,int fromLine,int toLine,int offset,Optional<GitLabPipelineLineageReader.Lineage> lineage,String expectedCommit,long deadline) {
        var repo=policy.repository(scope.sourceRepo()).orElse(null);
        if(repo==null||!allowed(request,scope,ref,lineage)||!GitLabSourcePolicy.pathAllowed(repo,path)
                ||!(scope.pathPrefix().isEmpty()||path.equals(scope.pathPrefix())||path.startsWith(scope.pathPrefix()+"/")))return result(ResultStatus.DENIED);
        if(fromLine<1||toLine<fromLine||toLine-fromLine>=MAX_CONTEXT_LINES||offset<0||offset>MAX_FILE_BYTES)
            throw new IllegalArgumentException("코드 줄 조회 범위가 잘못되었습니다");
        try {
            var granted=access.check(request,request.sourceAllowlistRef());if(granted!=ResultStatus.SUCCESS)return result(granted);
            String token=tokenFile.read();String commit=ref;
            if(!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}")) {
                var resolved=http.json(http.uri(List.of("api","v4","projects",repo.projectId(),"repository","commits",ref),Map.of()),token,deadline,()->access.require(request,request.sourceAllowlistRef())).body();
                commit=resolved.path("id").asText();
            }
            if(!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}"))return new CodeResult(ResultStatus.SOURCE_UNAVAILABLE,List.of(),List.of("UNRESOLVED_REF"));
            if(expectedCommit!=null&&!expectedCommit.equals("UNKNOWN")&&!expectedCommit.equals(commit))return new CodeResult(ResultStatus.PARTIAL,List.of(),List.of("REF_CHANGED"));
            final String pinned=commit;
            var file=http.json(http.uri(List.of("api","v4","projects",repo.projectId(),"repository","files",path),Map.of("ref",pinned)),token,deadline,()->access.require(request,request.sourceAllowlistRef())).body();
            if(!path.equals(file.path("file_path").asText())||!pinned.equals(file.path("commit_id").asText())||!file.path("encoding").asText().equals("base64")||!file.path("content").isTextual())
                return new CodeResult(ResultStatus.SOURCE_UNAVAILABLE,List.of(),List.of("FILE_COMMIT_UNVERIFIED"));
            if(file.path("size").asLong(0)>MAX_FILE_BYTES||file.path("content").asText().length()>((MAX_FILE_BYTES+2)/3)*4+1024)
                return new CodeResult(ResultStatus.PARTIAL,List.of(),List.of("OVERSIZE_FILE"));
            byte[] bytes=Base64.getDecoder().decode(file.path("content").asText().replace("\r","").replace("\n",""));
            if(bytes.length>MAX_FILE_BYTES)return new CodeResult(ResultStatus.PARTIAL,List.of(),List.of("OVERSIZE_FILE"));
            String full=java.nio.charset.StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            String[] lines=full.split("(?<=\n)",-1);int lineCount=lines.length-(lines.length>1&&lines[lines.length-1].isEmpty()?1:0);
            if(fromLine>lineCount)return new CodeResult(ResultStatus.EMPTY,List.of(),List.of("LINE_OUTSIDE_FILE"));
            int actualTo=Math.min(toLine,lineCount);String window=String.join("",Arrays.copyOfRange(lines,fromLine-1,actualTo));
            int total=window.codePointCount(0,window.length());if(offset==total)return new CodeResult(ResultStatus.EMPTY,List.of(),List.of("CONTEXT_END"));if(offset>total)throw new IllegalArgumentException("코드 continuation 범위가 잘못되었습니다");
            int end=Math.min(total,offset+MAX_CONTEXT_CODEPOINTS),a=window.offsetByCodePoints(0,offset),z=window.offsetByCodePoints(0,end);
            String text=window.substring(a,z);int first=fromLine+(int)window.substring(0,a).chars().filter(c->c=='\n').count();
            int last=first+(int)text.chars().filter(c->c=='\n').count()-(text.endsWith("\n")?1:0);last=Math.max(first,last);
            var remaining=new ArrayList<String>();remaining.add("CALLERS_CONFIG_RUNTIME_UNVERIFIED");
            if(fromLine>1||actualTo<lineCount)remaining.add("OUTSIDE_LINE_WINDOW");if(end<total)remaining.add("TEXT_TRUNCATED");
            var snippet=new Snippet(repo.sourceRepo(),path,ref,text,ref,pinned,first,last,offset,end,end<total?end:-1,end<total,remaining,"FILE_LINE_WINDOW");
            return new CodeResult(end<total?ResultStatus.PARTIAL:ResultStatus.SUCCESS,List.of(snippet));
        } catch(SourceReadAccess.GuardStopped stopped){throw stopped.rethrow();}
        catch(SourceReadAccess.Rejected rejected){return result(rejected.status());}
        catch(java.nio.charset.CharacterCodingException|RuntimeException failure){return new CodeResult(ResultStatus.SOURCE_UNAVAILABLE,List.of(),List.of(failureReason(failure)));}
    }
    private boolean allowed(SourceReadAccess.Request request,CodeScope scope,String ref,Optional<GitLabPipelineLineageReader.Lineage> lineage) {
        var repo=policy.repository(scope.sourceRepo()).orElse(null);if(repo==null||ref==null||!GitLabSourcePolicy.pathAllowed(repo,scope.pathPrefix()))return false;
        boolean deployed=lineage.filter(v->v.status()==GitLabPipelineLineageReader.Status.VERIFIED&&v.sourceRepo().equals(scope.sourceRepo())&&ref.equals(v.commitSha())).isPresent();
        return (repo.refs().contains(ref)||deployed)&&request.locations().repositories().stream().anyMatch(v->v.projectId().equals(repo.projectId())&&(v.ref().equals(ref)||deployed&&repo.refs().contains(v.ref()))&&(v.pathPrefix().isEmpty()||scope.pathPrefix().equals(v.pathPrefix())||scope.pathPrefix().startsWith(v.pathPrefix()+"/"))&&request.scope().perm().containsAll(v.requiredPermissions()));
    }
    private static String failureReason(Throwable failure) {
        return failure instanceof SourceHttpClient.Failure source?(source.deadline()?"DEADLINE":source.httpNotFound()?"FILE_OR_REF_MISSING":"SOURCE_FAILURE"):"SOURCE_FAILURE";
    }
    private static CodeResult result(ResultStatus status) { return new CodeResult(status, List.of()); }
}
