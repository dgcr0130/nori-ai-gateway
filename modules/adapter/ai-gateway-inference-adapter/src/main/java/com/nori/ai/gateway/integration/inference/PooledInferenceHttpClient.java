package com.nori.ai.gateway.integration.inference;

import com.openai.core.RequestOptions;
import com.openai.core.http.*;
import java.io.*;
import java.time.Duration;
import java.util.concurrent.*;
import okhttp3.*;

/** HTTP 연결은 재사용하되 전송 계층 retry·redirect·인증 재요청은 모두 차단합니다. */
final class PooledInferenceHttpClient implements HttpClient {
    private final OkHttpClient client;
    PooledInferenceHttpClient(InferenceEndpointConfig endpoint,int connections){
        var builder=new OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .proxy(java.net.Proxy.NO_PROXY)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(InferenceModelConfiguration.CONNECT_TIMEOUT).readTimeout(endpoint.settings().requestTimeout())
            .writeTimeout(endpoint.settings().requestTimeout()).callTimeout(endpoint.settings().requestTimeout())
            .connectionPool(new ConnectionPool(connections,5,TimeUnit.MINUTES));
        if(endpoint.tls()!=null)builder.sslSocketFactory(endpoint.tls().socketFactory(),endpoint.tls().trustManager());
        client=builder.build();
    }
    @Override public HttpResponse execute(HttpRequest request,RequestOptions options){return execute(request,options,null,null);}
    HttpResponse execute(HttpRequest request,RequestOptions options,InferenceCallHandle handle){return execute(request,options,handle,null);}
    HttpResponse executeMetadata(HttpRequest request,RequestOptions options,com.nori.ai.gateway.core.job.CancellationToken operation){return execute(request,options,null,operation);}
    private HttpResponse execute(HttpRequest request,RequestOptions options,InferenceCallHandle handle,com.nori.ai.gateway.core.job.CancellationToken operation){
        HttpRequestBody original=request.body();
        RequestBody body=original==null?null:new RequestBody(){
            @Override public MediaType contentType(){return MediaType.parse(original.contentType());}
            @Override public long contentLength(){return original.contentLength();}
            @Override public boolean isOneShot(){return true;}
            @Override public void writeTo(okio.BufferedSink sink){if(handle!=null)handle.writer();try{original.writeTo(sink.outputStream());}finally{if(handle!=null)handle.writerDone();}}
        };
        var builder=new Request.Builder().url(request.url()).method(request.method().name(),body);
        for(String name:request.headers().names())for(String value:request.headers().values(name))builder.addHeader(name,value);
        // 408/503 등의 내부 follow-up도 두 번째 HTTP 헤더에 도달하기 전에 차단합니다.
        var attempted=new java.util.concurrent.atomic.AtomicBoolean();
        var call=client.newBuilder().addNetworkInterceptor(chain->{if(!attempted.compareAndSet(false,true))throw new IOException("자동 HTTP 재송신을 거절했습니다");if(handle!=null)handle.httpPossible();return chain.proceed(chain.request());}).build().newCall(builder.build());
        var ended=new CountDownLatch(1);var metadataCall=new com.nori.ai.gateway.core.job.CancellationToken.InFlightCall(){public void abort(){call.cancel();}public boolean awaitTermination(Duration limit)throws InterruptedException{return ended.await(limit.toNanos(),TimeUnit.NANOSECONDS);}};
        if(operation!=null)operation.register(metadataCall);
        Duration timeout=options.getTimeout()==null?null:options.getTimeout().request();if(handle!=null)timeout=handle.remaining(timeout==null?Duration.ofDays(36500):timeout);if(timeout!=null)call.timeout().timeout(timeout.toNanos(),TimeUnit.NANOSECONDS);
        if(handle!=null){handle.abortWith(call::cancel);handle.enterExecute();}
        try(var response=call.execute()){
            // 정상 비스트리밍 응답을 끝까지 소유한 뒤 SDK에 넘겨 residual reader/sender를 남기지 않습니다.
            byte[] bytes=response.body()==null?new byte[0]:response.body().byteStream().readNBytes(16*1024*1024+1);
            if(bytes.length>16*1024*1024)throw new IllegalStateException("추론 응답 상한을 넘었습니다");
            int code=response.code();var headers=com.openai.core.http.Headers.builder().putAll(response.headers().toMultimap()).build();
            if(handle!=null&&code>=200&&code<300)completeResponse(handle,bytes);
            return new HttpResponse(){public int statusCode(){return code;}public com.openai.core.http.Headers headers(){return headers;}public InputStream body(){return new ByteArrayInputStream(bytes);}public void close(){}};
        }catch(IOException failure){throw new UncheckedIOException(failure);}finally{if(handle!=null)handle.executeEnded();ended.countDown();if(operation!=null)operation.completed(metadataCall);}
    }
    private static void completeResponse(InferenceCallHandle handle,byte[] bytes){
        try{var json=com.nori.ai.gateway.core.registry.SchemaContracts.JSON.readTree(bytes);
            if(json.path("choices").isArray()&&!json.path("choices").isEmpty()&&json.path("choices").valueStream().allMatch(value->java.util.Set.of("stop","length","content_filter").contains(value.path("finish_reason").asText())))handle.responseEnded();
            // 완결된 embedding envelope는 원격 종료 근거입니다. 차원/입력 수/모델 적합성의 채택 판정과 구분합니다.
            if("list".equals(json.path("object").asText())&&json.path("model").isString()&&json.path("data").isArray()
                &&json.path("usage").isObject()&&json.path("usage").path("prompt_tokens").isIntegralNumber()
                &&json.path("data").valueStream().allMatch(value->"embedding".equals(value.path("object").asText())&&value.path("index").isIntegralNumber()&&value.path("embedding").isArray()))handle.responseEnded();
        }catch(RuntimeException malformed){com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(PooledInferenceHttpClient.class.getName()),System.Logger.Level.WARNING,"INFERENCE_COMPLETION_UNCONFIRMED","reason","INVALID_RESPONSE");}
    }
    @Override public CompletableFuture<HttpResponse> executeAsync(HttpRequest request,RequestOptions options){throw new UnsupportedOperationException("추론은 명시적 동기 일회성 호출만 지원합니다");}
    @Override public void close(){client.dispatcher().cancelAll();client.connectionPool().evictAll();client.dispatcher().executorService().shutdown();}
}
