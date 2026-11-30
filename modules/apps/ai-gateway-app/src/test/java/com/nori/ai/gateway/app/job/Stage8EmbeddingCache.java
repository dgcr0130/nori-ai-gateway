package com.nori.ai.gateway.app.job;

import com.nori.ai.gateway.core.port.InferenceClient;
import com.nori.ai.gateway.core.budget.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import com.nori.ai.gateway.core.result.AnswerSnapshot;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** 검색 계산은 제품에 맡기고, 같은 모델·정확한 내용의 임베딩 호출만 재사용합니다. */
final class Stage8EmbeddingCache implements InferenceClient {
    private final InferenceClient actual;
    private final Path out;
    private final Map<String,float[]> cache=new LinkedHashMap<>();
    private final List<Object> invocations=new ArrayList<>();
    final String model,digest,identitySha;
    int dimension,actualPortCalls,portCalls,cacheHits;
    String phase="corpus";
    Stage8EmbeddingCache(InferenceClient actual,Path out,Path identity) throws java.io.IOException {
        this.actual=actual;this.out=out;Files.createDirectories(out);
        var node=SchemaContracts.JSON.readTree(Files.readString(identity));model=node.path("embeddingModel").asString();digest=node.path("embeddingDigest").asString();identitySha=AnswerSnapshot.sha(Files.readString(identity));
        var tags=SchemaContracts.JSON.readTree(Files.readString(identity.resolveSibling("model-tags.json")));
        boolean matched=false;for(var tag:tags)if(tag.path("name").asString().equals(model)&&tag.path("digest").asString().equals(digest))matched=true;
        if(!matched)throw new AssertionError("실제 임베딩 모델 정체성 불일치");
    }
    public ChatOutcome chat(CallType type,List<ChatMessage> messages,int max){throw new AssertionError("임베딩 전용 캐시");}
    public synchronized List<float[]> embed(List<String> inputs) {
        int invocation=++portCalls;long started=System.nanoTime();
        var missing=new LinkedHashMap<String,String>();var keys=new ArrayList<String>();
        for(String text:inputs){String key=AnswerSnapshot.sha(model+"\n"+digest+"\n"+text);keys.add(key);if(cache.containsKey(key))cacheHits++;else missing.putIfAbsent(key,text);}
        var row=new LinkedHashMap<String,Object>();row.put("invocation",invocation);row.put("phase",phase);row.put("model",model);row.put("digest",digest);row.put("inputKeys",keys);row.put("batchInputSha256",AnswerSnapshot.sha(SchemaContracts.JSON.writeValueAsString(inputs)));row.put("missingInputs",missing.size());
        try{
            if(!missing.isEmpty()){
                actualPortCalls++;row.put("actualPortInvocation",actualPortCalls);
                var values=actual.embed(List.copyOf(missing.values()));
                if(values==null||values.size()!=missing.size())throw new AssertionError("실제 임베딩 개수 불일치");
                int i=0;for(var entry:missing.entrySet()){
                    float[] vector=values.get(i++);if(vector==null||vector.length==0)throw new AssertionError("실제 벡터 누락");
                    if(dimension==0)dimension=vector.length;if(vector.length!=dimension)throw new AssertionError("실제 벡터 차원 불일치");
                    double norm=0;var bytes=ByteBuffer.allocate(vector.length*4).order(ByteOrder.BIG_ENDIAN);
                    for(float value:vector){if(!Float.isFinite(value))throw new AssertionError("비유한 벡터");norm+=(double)value*value;bytes.putFloat(value);}
                    if(norm<=0)throw new AssertionError("영 벡터");
                    String vectorSha=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes.array()));
                    var record=Map.of("key",entry.getKey(),"model",model,"digest",digest,"input",entry.getValue(),"inputSha256",AnswerSnapshot.sha(entry.getValue()),"dimension",dimension,"norm",Math.sqrt(norm),"float32BigEndianSha256",vectorSha,"vector",vector);
                    Files.writeString(out.resolve(entry.getKey()+".json"),SchemaContracts.JSON.writeValueAsString(record)+"\n",StandardOpenOption.CREATE_NEW);
                    cache.put(entry.getKey(),vector.clone());
                }
            }
            row.put("dimension",dimension);row.put("vectorKeys",keys);return keys.stream().map(k->cache.get(k).clone()).toList();
        }catch(Exception failure){row.put("error",failure.getClass().getName());if(failure instanceof EmbeddingFailed e){row.put("reason",e.reason());row.put("errorClass",Objects.toString(e.errorClass(),""));}throw new AssertionError("실제 임베딩 경계 실패",failure);}
        finally{row.put("wallMillis",(System.nanoTime()-started)/1000000);invocations.add(row);persist();}
    }
    private void persist(){try{
        var record=Map.ofEntries(Map.entry("identitySha256",identitySha),Map.entry("model",model),Map.entry("digest",digest),Map.entry("dimension",dimension),Map.entry("portInvocations",portCalls),Map.entry("actualDelegatePortInvocations",actualPortCalls),Map.entry("cachedInputHits",cacheHits),Map.entry("uniqueVectors",cache.size()),Map.entry("underlyingHttpCount","UNOBSERVED"),Map.entry("embeddingUsage","UNOBSERVED"),Map.entry("invocations",invocations));
        Files.writeString(out.resolve("manifest.json"),SchemaContracts.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(record)+"\n");
    }catch(Exception failure){throw new AssertionError(failure);}}
}
