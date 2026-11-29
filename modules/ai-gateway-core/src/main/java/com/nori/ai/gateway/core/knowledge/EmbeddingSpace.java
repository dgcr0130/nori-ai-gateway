package com.nori.ai.gateway.core.knowledge;

import com.nori.ai.gateway.core.llm.EmbeddingProfile;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** 주소·생성 설정과 독립적인 벡터 재사용 계약입니다. legacy 자료에는 임의 identity를 부여하지 않습니다. */
public record EmbeddingSpace(String id,String modelRevision,String preprocessingVersion,String chunkVersion,int dimension) {
    public EmbeddingSpace {
        if(id==null||id.isBlank()||modelRevision==null||!modelRevision.matches("[0-9a-f]{64}")||preprocessingVersion==null||preprocessingVersion.isBlank()||chunkVersion==null||chunkVersion.isBlank()||dimension<1)
            throw new IllegalArgumentException("벡터 공간 식별자가 잘못되었습니다");
    }
    public static EmbeddingSpace of(EmbeddingProfile profile){return new EmbeddingSpace(profile.embeddingSpaceId(),profile.revision(),profile.preprocessingVersion(),"markdown-mask-v1",profile.dimensions());}
    public String key(String text){return digest(com.nori.ai.gateway.core.registry.SchemaContracts.JSON.writeValueAsString(List.of(id,modelRevision,preprocessingVersion,chunkVersion,dimension,digest(text))));}
    public static String digest(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
}
