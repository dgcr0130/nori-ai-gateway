package com.nori.ai.gateway.integration.tokenizer;

import com.nori.ai.gateway.core.llm.ModelProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 외부 계수 자료를 원격 다운로드 없이 읽고 실제 읽은 바이트를 프로필 해시에 결속합니다. */
final class ProfileAssetLoader {
    private ProfileAssetLoader() {}

    static byte[] read(ModelProfile.Asset asset) {
        final byte[] bytes;
        try { bytes = Files.readAllBytes(Path.of(asset.file())); }
        catch (IOException failure) {
            throw new IllegalStateException("모델 계수 자료를 읽을 수 없습니다", failure);
        }
        try {
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!actual.equals(asset.sha256())) throw new IllegalStateException("모델 계수 자료 해시가 다릅니다");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", impossible);
        }
        return bytes;
    }
}
