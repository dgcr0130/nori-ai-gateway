package com.nori.ai.gateway.persistence.knowledge;

import com.nori.ai.gateway.core.result.*;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 다른 replica가 확정한 삭제·권한 변경도 현재 DB 정본으로 검사합니다. 로컬 reader의 존재는 가용성 증거가 아닙니다. */
public final class DatabaseDocumentStateReader implements KnowledgeDocumentStateReader {
    private final JdbcClient jdbc;
    public DatabaseDocumentStateReader(JdbcClient jdbc){this.jdbc=jdbc;}
    @Override public Map<ResultSourceDeps.DocKey,State> states(Set<String> permissions,Set<ResultSourceDeps.DocKey> keys){
        var result=new HashMap<ResultSourceDeps.DocKey,State>();
        for(var key:keys){
            try{
                String prefix="knowledge://"+key.ownerSystem()+"/documents/";if(!key.sourceRef().startsWith(prefix)){result.put(key,State.UNKNOWN);continue;}
                String[] parts=key.sourceRef().substring(prefix.length()).split("/",2);if(parts.length!=2){result.put(key,State.UNKNOWN);continue;}
                String bucket=URLDecoder.decode(parts[0],StandardCharsets.UTF_8),object=URLDecoder.decode(parts[1],StandardCharsets.UTF_8);
                String state=jdbc.sql("""
                    SELECT CASE WHEN NOT EXISTS(SELECT 1 FROM kn.index_set WHERE system_id=:system AND state='ACTIVE') THEN 'UNKNOWN'
                    WHEN EXISTS(SELECT 1 FROM kn.index_set s JOIN kn.document d ON d.system_id=s.system_id AND d.index_set_id=s.id
                      WHERE s.system_id=:system AND s.state='ACTIVE' AND d.bucket=:bucket AND d.object_key=:key AND d.revision=:revision
                      AND d.extraction_issues='[]'::jsonb AND d.permissions <@ CAST(:permissions AS jsonb)) THEN 'AVAILABLE' ELSE 'UNAVAILABLE' END
                    """).param("system",key.ownerSystem()).param("bucket",bucket).param("key",object).param("revision",key.revision()).param("permissions",SchemaContracts.JSON.writeValueAsString(new TreeSet<>(permissions))).query(String.class).single();
                result.put(key,State.valueOf(state));
            }catch(RuntimeException unavailable){com.nori.ai.gateway.core.logging.DiagnosticLog.failure(System.getLogger(getClass().getName()),"DOCUMENT_STATE_UNKNOWN",unavailable);result.put(key,State.UNKNOWN);}
        }
        return Map.copyOf(result);
    }
}
