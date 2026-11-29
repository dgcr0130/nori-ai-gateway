package com.nori.ai.gateway.persistence.testing;

import java.sql.Connection;
import java.sql.SQLException;

/** 합성 출처/ACK로 명시적으로 준비하는 격리 DB fixture이며 운영 활성화 경로가 아닙니다. */
public final class RuntimeTestFixture {
    private RuntimeTestFixture() {}
    public static void activate(Connection connection,long jobs,long queued) throws SQLException {
        if(jobs<1||queued<0)throw new IllegalArgumentException();
        long admission=Math.addExact(jobs,queued);
        try(var sql=connection.createStatement()){
            sql.execute("INSERT INTO gw.instance_epoch(id,db_system_identifier,recorded_at) SELECT 1,system_identifier::text,clock_timestamp() FROM pg_control_system() ON CONFLICT DO NOTHING");
            sql.execute("INSERT INTO gw.config_revision(revision,content_sha256,document,state,source_project,source_pipeline,source_job,source_commit,artifact_sha256,relay_sha256,helm_sha256,budget_sha256,schema_version,worker_protocol,relay_protocol,desired_jobs,desired_admission,queue_wait_seconds,job_lifetime_seconds) VALUES('test-runtime',repeat('a',64),'{\"systems\":{\"TC\":{}}}','ACTIVE','fixture-project','fixture-pipeline','fixture-job','fixture-commit',repeat('b',64),repeat('c',64),repeat('d',64),repeat('e',64),9,2,'fixture-v2',"+jobs+","+admission+",60,180)");
            sql.execute("INSERT INTO gw.runtime_operation(operation_id,request_id,source_sha256,target_revision,stage,version,ack_sha256) VALUES('fixture-bootstrap','fixture-request',repeat('a',64),'test-runtime','COMPLETED',1,repeat('f',64))");
            sql.execute("UPDATE gw.capacity_pool SET desired=CASE pool_key WHEN 'ADMISSION' THEN "+admission+" ELSE "+jobs+" END,revision='test-runtime' WHERE pool_key IN ('ADMISSION','JOB')");
            sql.execute("UPDATE gw.runtime_active SET revision='test-runtime',version=1,operation_id='fixture-bootstrap',admission_open=true,limit_epoch=1 WHERE id=1");
        }
    }
}
