package com.nori.ai.gateway.persistence.queue.recovery;

import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class DatabaseEmptinessProbe {
    private static final Set<String> EXCLUDED=Set.of("gw.queue_control","gw.backup_run","gw.instance_epoch");
    private final JdbcClient jdbc;
    public DatabaseEmptinessProbe(JdbcClient jdbc) { this.jdbc=jdbc; }
    public boolean isEmpty() {
        var tables=jdbc.sql("SELECT table_schema,table_name FROM information_schema.tables WHERE table_schema IN ('gw','kn') AND table_type='BASE TABLE' ORDER BY table_schema,table_name")
            .query((rs,n)->new String[]{rs.getString(1),rs.getString(2)}).list();
        for(var table:tables) {
            if(EXCLUDED.contains(table[0]+"."+table[1]))continue;
            if("gw.inference_scheduler".equals(table[0]+"."+table[1])) {
                if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.inference_scheduler WHERE last_purpose IS NOT NULL OR last_endpoint IS NOT NULL)").query(Boolean.class).single())return false;
                continue;
            }
            if("gw.runtime_active".equals(table[0]+"."+table[1])) {
                if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.runtime_active WHERE revision IS NOT NULL OR version<>0 OR operation_id IS NOT NULL OR admission_open OR limit_epoch<>0 OR normalization_pending OR guard_request_id IS NOT NULL)").query(Boolean.class).single())return false;
                continue;
            }
            if("gw.capacity_pool".equals(table[0]+"."+table[1])) {
                if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM gw.capacity_pool WHERE pool_key NOT IN ('ADMISSION','JOB') OR desired<>0 OR held<>0 OR revision IS NOT NULL)").query(Boolean.class).single())return false;
                continue;
            }
            // 식별자는 DB 메타데이터에서만 얻고 따옴표를 이스케이프합니다.
            String qualified="\""+table[0].replace("\"","\"\"")+"\".\""+table[1].replace("\"","\"\"")+"\"";
            if(jdbc.sql("SELECT EXISTS(SELECT 1 FROM "+qualified+")").query(Boolean.class).single())return false;
        }
        return true;
    }
}
