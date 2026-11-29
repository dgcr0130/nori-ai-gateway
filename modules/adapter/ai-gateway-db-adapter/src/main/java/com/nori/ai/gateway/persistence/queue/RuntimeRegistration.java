package com.nori.ai.gateway.persistence.queue;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 준비중 revision이나 replica의 부트 설정 대신 활성 정본의 등록 집합을 확인합니다. */
final class RuntimeRegistration {
    private RuntimeRegistration(){}
    public static boolean current(JdbcClient jdbc,String system,boolean lock){
        if(lock&&!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("등록 판정 트랜잭션이 필요합니다");
        if(lock)jdbc.sql("SELECT id FROM gw.runtime_active WHERE id=1 FOR UPDATE").query(Integer.class).single();
        return jdbc.sql("SELECT coalesce(jsonb_typeof(c.document->'systems')='object' AND jsonb_exists(c.document->'systems',:system),false) FROM gw.runtime_active a LEFT JOIN gw.config_revision c ON c.revision=a.revision WHERE a.id=1")
            .param("system",system).query(Boolean.class).single();
    }
}
