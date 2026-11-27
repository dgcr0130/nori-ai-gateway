-- 공개 Job 상태와 기존 자료를 바꾸지 않고 새 실행 형식만 추가합니다.
CREATE TABLE gw.config_revision (
    revision text PRIMARY KEY, content_sha256 text NOT NULL CHECK(content_sha256 ~ '^[0-9a-f]{64}$'),
    document jsonb NOT NULL CHECK(jsonb_typeof(document)='object'),
    state text NOT NULL CHECK(state IN ('PREPARING','PREPARED','ACTIVE','FAILED')),
    source_project text NOT NULL, source_pipeline text NOT NULL, source_job text NOT NULL, source_commit text NOT NULL,
    artifact_sha256 text NOT NULL CHECK(artifact_sha256 ~ '^[0-9a-f]{64}$'),
    relay_sha256 text NOT NULL CHECK(relay_sha256 ~ '^[0-9a-f]{64}$'),
    helm_sha256 text NOT NULL CHECK(helm_sha256 ~ '^[0-9a-f]{64}$'),
    budget_sha256 text NOT NULL CHECK(budget_sha256 ~ '^[0-9a-f]{64}$'),
    schema_version integer NOT NULL CHECK(schema_version=9), worker_protocol integer NOT NULL CHECK(worker_protocol=2),
    relay_protocol text NOT NULL, desired_jobs bigint NOT NULL CHECK(desired_jobs>0),
    desired_admission bigint NOT NULL CHECK(desired_admission>=desired_jobs),
    queue_wait_seconds bigint NOT NULL CHECK(queue_wait_seconds>0), job_lifetime_seconds bigint NOT NULL CHECK(job_lifetime_seconds>0),
    resource_limits jsonb NOT NULL DEFAULT '{}' CHECK(jsonb_typeof(resource_limits)='object'),
    preparation_reason text, created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE FUNCTION gw.protect_revision_input() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (to_jsonb(NEW)-'state'-'preparation_reason') IS DISTINCT FROM (to_jsonb(OLD)-'state'-'preparation_reason') THEN
        RAISE EXCEPTION '불변 설정 입력을 변경할 수 없습니다';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER config_revision_immutable BEFORE UPDATE ON gw.config_revision FOR EACH ROW EXECUTE FUNCTION gw.protect_revision_input();

CREATE TABLE gw.runtime_operation (
    operation_id text PRIMARY KEY, request_id text NOT NULL UNIQUE,
    source_sha256 text NOT NULL CHECK(source_sha256 ~ '^[0-9a-f]{64}$'),
    base_revision text REFERENCES gw.config_revision(revision), limit_revision text REFERENCES gw.config_revision(revision),
    target_revision text NOT NULL REFERENCES gw.config_revision(revision),
    stage text NOT NULL CHECK(stage IN ('PREPARE_REQUESTED','LIMIT_REQUESTED','LIMIT_ACTIVE_DRAINING','GATEWAY_DRAINED','TC_APPLY_PENDING','COMPLETED','FAILED')),
    version bigint NOT NULL DEFAULT 0 CHECK(version>=0),
    ack_sha256 text CHECK(ack_sha256 ~ '^[0-9a-f]{64}$'), drain_sha256 text CHECK(drain_sha256 ~ '^[0-9a-f]{64}$'),
    limit_ack_sha256 text CHECK(limit_ack_sha256 ~ '^[0-9a-f]{64}$'), target_ack_sha256 text CHECK(target_ack_sha256 ~ '^[0-9a-f]{64}$'),
    failure_reason text, created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
ALTER TABLE gw.runtime_operation ADD COLUMN legacy_queue_wait_seconds bigint CHECK(legacy_queue_wait_seconds>0),
    ADD COLUMN legacy_job_lifetime_seconds bigint CHECK(legacy_job_lifetime_seconds>0),
    ADD COLUMN legacy_policy_sha256 text CHECK(legacy_policy_sha256 ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT legacy_policy_complete CHECK((legacy_policy_sha256 IS NULL AND legacy_queue_wait_seconds IS NULL AND legacy_job_lifetime_seconds IS NULL)
        OR (legacy_policy_sha256 IS NOT NULL AND legacy_queue_wait_seconds IS NOT NULL AND legacy_job_lifetime_seconds IS NOT NULL));
CREATE TABLE gw.tc_deployment_guard (
    request_id text PRIMARY KEY, version bigint NOT NULL CHECK(version>0),
    active_revision text NOT NULL REFERENCES gw.config_revision(revision), active_version bigint NOT NULL,
    operation_version bigint NOT NULL, relay_sha256 text NOT NULL CHECK(relay_sha256 ~ '^[0-9a-f]{64}$'),
    image_digest text NOT NULL CHECK(image_digest ~ '^sha256:[0-9a-f]{64}$'),
    execution_request text NOT NULL, state text NOT NULL CHECK(state IN ('APPLYING','COMPLETED')),
    ack_sha256 text CHECK(ack_sha256 ~ '^[0-9a-f]{64}$'), created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK((state='COMPLETED')=(ack_sha256 IS NOT NULL))
);
CREATE TABLE gw.runtime_active (
    id integer PRIMARY KEY CHECK(id=1), revision text REFERENCES gw.config_revision(revision),
    version bigint NOT NULL DEFAULT 0 CHECK(version>=0), operation_id text REFERENCES gw.runtime_operation(operation_id),
    admission_open boolean NOT NULL DEFAULT false, limit_epoch bigint NOT NULL DEFAULT 0 CHECK(limit_epoch>=0),
    normalization_pending boolean NOT NULL DEFAULT false, guard_request_id text REFERENCES gw.tc_deployment_guard(request_id),
    worker_protocol integer NOT NULL DEFAULT 2 CHECK(worker_protocol=2),
    CHECK(revision IS NOT NULL OR NOT admission_open)
);
INSERT INTO gw.runtime_active(id) VALUES(1);
CREATE TABLE gw.capacity_pool (
    pool_key text PRIMARY KEY, desired bigint NOT NULL CHECK(desired>=0), held bigint NOT NULL DEFAULT 0 CHECK(held>=0),
    revision text REFERENCES gw.config_revision(revision), updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
INSERT INTO gw.capacity_pool(pool_key,desired) VALUES('ADMISSION',0),('JOB',0);

ALTER TABLE gw.job ADD CONSTRAINT job_runtime_scope UNIQUE(id,owner_system,actor_ref,conversation_id);
ALTER TABLE gw.conversation ADD CONSTRAINT conversation_execution_scope UNIQUE(id,owner_system,owner_actor_ref);
CREATE TABLE gw.job_runtime (
    job_id text PRIMARY KEY, owner_system text NOT NULL, actor_ref text NOT NULL, conversation_id text NOT NULL,
    config_revision text NOT NULL REFERENCES gw.config_revision(revision),
    reservation_kind text NOT NULL CHECK(reservation_kind IN ('RUN_RESERVED','WAIT_RESERVED')),
    limit_epoch bigint NOT NULL CHECK(limit_epoch>=0), admission_held boolean NOT NULL DEFAULT true, job_held boolean NOT NULL,
    owner_instance text, attempt bigint NOT NULL DEFAULT 0 CHECK(attempt>=0), lease_until timestamptz,
    queue_deadline timestamptz NOT NULL, job_deadline timestamptz NOT NULL, index_reference jsonb,
    released_at timestamptz,
    FOREIGN KEY(job_id,owner_system,actor_ref,conversation_id) REFERENCES gw.job(id,owner_system,actor_ref,conversation_id) ON DELETE CASCADE,
    FOREIGN KEY(conversation_id,owner_system,actor_ref) REFERENCES gw.conversation(id,owner_system,owner_actor_ref) ON DELETE CASCADE,
    CHECK((owner_instance IS NULL AND lease_until IS NULL AND attempt=0) OR (owner_instance IS NOT NULL AND lease_until IS NOT NULL AND attempt>0)),
    CHECK(NOT job_held OR (admission_held AND reservation_kind='RUN_RESERVED')),
    CHECK((released_at IS NULL)=admission_held)
);
CREATE INDEX job_runtime_epoch_idx ON gw.job_runtime(limit_epoch,job_id) WHERE job_held AND owner_instance IS NULL;
CREATE TABLE gw.conversation_execution (
    owner_system text NOT NULL, actor_ref text NOT NULL, conversation_id text NOT NULL,
    job_id text NOT NULL UNIQUE, attempt bigint NOT NULL CHECK(attempt>=0),
    PRIMARY KEY(owner_system,actor_ref,conversation_id),
    FOREIGN KEY(conversation_id,owner_system,actor_ref) REFERENCES gw.conversation(id,owner_system,owner_actor_ref) ON DELETE CASCADE,
    FOREIGN KEY(job_id,owner_system,actor_ref,conversation_id) REFERENCES gw.job(id,owner_system,actor_ref,conversation_id) ON DELETE CASCADE
);
CREATE TABLE gw.dispatch_actor (
    owner_system text NOT NULL, actor_ref text NOT NULL, last_dispatch_seq bigint NOT NULL DEFAULT 0 CHECK(last_dispatch_seq>=0),
    PRIMARY KEY(owner_system,actor_ref)
);
CREATE TABLE gw.inference_call (
    call_id uuid PRIMARY KEY, job_id text, owner_system text NOT NULL, owner_key text NOT NULL,
    owner_kind text NOT NULL CHECK(owner_kind IN ('JOB','REVIEW','INDEX','READINESS')),
    instance_id text NOT NULL, attempt bigint NOT NULL CHECK(attempt>=0), endpoint_key text NOT NULL, physical_group text NOT NULL,
    endpoint_pool text GENERATED ALWAYS AS ('ENDPOINT:'||endpoint_key) STORED REFERENCES gw.capacity_pool(pool_key),
    physical_pool text GENERATED ALWAYS AS ('GROUP:'||physical_group) STORED REFERENCES gw.capacity_pool(pool_key),
    config_revision text NOT NULL REFERENCES gw.config_revision(revision), model_revision text NOT NULL, purpose text NOT NULL,
    state text NOT NULL CHECK(state IN ('RESERVED','ARMED','COMPLETED','HELD_UNKNOWN','RELEASED')),
    held_count integer NOT NULL CHECK(held_count IN (0,1)), send_evidence jsonb, response_evidence jsonb,
    sender_fenced_evidence jsonb, remote_ended_evidence jsonb, created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY(job_id,owner_system) REFERENCES gw.job(id,owner_system) ON DELETE SET NULL (job_id),
    CHECK((state='RELEASED')=(held_count=0))
);
CREATE INDEX inference_call_held_idx ON gw.inference_call(physical_group,config_revision) WHERE held_count=1;

-- 모든 이벤트 생산자(직접 INSERT 포함)가 동일 Job 행에서 순번을 배정받습니다.
ALTER TABLE gw.job ADD COLUMN last_event_seq bigint NOT NULL DEFAULT 0 CHECK(last_event_seq>=0);
ALTER TABLE gw.job_event ADD COLUMN event_seq bigint;
WITH ordered AS (SELECT id,row_number() OVER(PARTITION BY job_id ORDER BY id) AS n FROM gw.job_event)
UPDATE gw.job_event e SET event_seq=o.n FROM ordered o WHERE o.id=e.id;
UPDATE gw.job j SET last_event_seq=(SELECT coalesce(max(e.event_seq),0) FROM gw.job_event e WHERE e.job_id=j.id);
ALTER TABLE gw.job_event ALTER COLUMN event_seq SET NOT NULL;
ALTER TABLE gw.job_event ADD CONSTRAINT job_event_sequence UNIQUE(job_id,event_seq);
CREATE FUNCTION gw.assign_job_event_seq() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE gw.job SET last_event_seq=last_event_seq+1 WHERE id=NEW.job_id AND owner_system=NEW.owner_system RETURNING last_event_seq INTO NEW.event_seq;
    IF NOT FOUND THEN RAISE EXCEPTION '이벤트 Job 범위가 일치하지 않습니다'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER job_event_sequence BEFORE INSERT ON gw.job_event FOR EACH ROW EXECUTE FUNCTION gw.assign_job_event_seq();

-- 최초 전환은 자동 활성화하지 않습니다. 보존 대기는 명시한 전환 revision으로 별도 결속합니다.
CREATE VIEW gw.legacy_runtime_jobs AS SELECT j.id,j.status,j.created_at FROM gw.job j
WHERE j.status IN ('QUEUED','RUNNING') AND NOT EXISTS(SELECT 1 FROM gw.job_runtime r WHERE r.job_id=j.id);
