package com.nori.ai.gateway.integration.inference;

import static org.assertj.core.api.Assertions.*;

import com.nori.ai.gateway.integration.testing.InferenceFixtures;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InferenceTlsContractTest {
    @TempDir Path directory;

    @Test void referencedTrustStorePreservesHostnameChecksAndTheConfiguredBasePath() throws Exception {
        // 이 비밀이 아닌 시험 값은 JUnit 소유의 일회성 인증서에만 사용합니다.
        String password=" fixture-password ";Path keys=directory.resolve("server.p12"),trust=directory.resolve("trust.p12"),passwordFile=directory.resolve("trust-password");
        String keytool=System.getProperty("os.name").startsWith("Windows")?"keytool.exe":"keytool";
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",keytool).toString(),"-genkeypair","-alias","server","-keyalg","RSA","-keysize","2048","-validity","1","-dname","CN=localhost","-ext","SAN=dns:localhost","-storetype","PKCS12","-keystore",keys.toString(),"-storepass",password,"-keypass",password,"-noprompt").redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor()).isZero();
        var store=KeyStore.getInstance(keys.toFile(),password.toCharArray());var anchors=KeyStore.getInstance("PKCS12");anchors.load(null,password.toCharArray());anchors.setCertificateEntry("server",store.getCertificate("server"));
        try(var output=Files.newOutputStream(trust)){anchors.store(output,password.toCharArray());}Files.writeString(passwordFile,password+"\r\n");
        var managers=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());managers.init(store,password.toCharArray());var ssl=SSLContext.getInstance("TLS");ssl.init(managers.getKeyManagers(),null,null);
        var server=HttpsServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/custom/embeddings",exchange->{try(exchange){exchange.getRequestBody().readAllBytes();byte[] body="{\"object\":\"list\",\"model\":\"fixture\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[1.0,2.0,3.0]}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);}});server.start();
        var configuration=new InferenceModelConfiguration();
        try {
            String url="https://localhost:"+server.getAddress().getPort()+"/custom";
            var settings=InferenceFixtures.settings(url);var plain=new InferenceEndpointConfig(settings);
            assertThatThrownBy(()->configuration.openAiEmbeddingModel(configuration.inferenceOpenAiClient(plain),plain).embed(List.of("x"))).isInstanceOf(RuntimeException.class);
            var reference=new ModelProfileSettings.Endpoint("tls",url,"gpu",1,null,trust.toString(),passwordFile.toString());
            var endpoint=InferenceEndpointConfig.fromSettings(settings,reference);
            assertThat(configuration.openAiEmbeddingModel(configuration.inferenceOpenAiClient(endpoint),endpoint).embed(List.of("x")).getFirst()).containsExactly(1,2,3);
            var wrongHost=InferenceEndpointConfig.fromSettings(InferenceFixtures.settings(url.replace("localhost","127.0.0.1")),reference);
            assertThatThrownBy(()->configuration.openAiEmbeddingModel(configuration.inferenceOpenAiClient(wrongHost),wrongHost).embed(List.of("x"))).isInstanceOf(RuntimeException.class);
            Files.writeString(passwordFile,"wrong-fixture-password");assertThatThrownBy(()->InferenceEndpointConfig.fromSettings(settings,reference)).isInstanceOf(IllegalStateException.class);
        } finally {configuration.destroy();server.stop(0);}
    }
}
