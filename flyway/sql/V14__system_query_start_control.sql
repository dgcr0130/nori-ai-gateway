-- START 허용은 Job 취소와 같은 행 잠금으로 순서화하고 실제 TC handler 종료와 구별합니다.
CREATE TABLE gw.system_query_call (
    call_id uuid PRIMARY KEY,
    job_id text NOT NULL REFERENCES gw.job(id) ON DELETE CASCADE,
    owner_system text NOT NULL,
    actor_ref text NOT NULL,
    owner_instance text NOT NULL,
    attempt bigint NOT NULL CHECK(attempt>0),
    ticket_sha256 text NOT NULL CHECK(ticket_sha256 ~ '^[0-9a-f]{64}$'),
    credential_sha256 text NOT NULL CHECK(credential_sha256 ~ '^[0-9a-f]{64}$'),
    body_sha256 text NOT NULL CHECK(body_sha256 ~ '^[0-9a-f]{64}$'),
    deadline timestamptz NOT NULL,
    started_claim uuid,
    started_at timestamptz,
    start_valid_until timestamptz,
    caller_closed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK((started_claim IS NULL)=(started_at IS NULL)),
    CHECK((started_claim IS NULL)=(start_valid_until IS NULL))
);
CREATE INDEX system_query_call_job_idx ON gw.system_query_call(job_id);
