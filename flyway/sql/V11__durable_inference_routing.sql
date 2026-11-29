-- 준비 호출도 숨은 슬롯 없이 같은 endpoint/물리 pool을 사용합니다. 기존 V9/V10은 변경하지 않습니다.
CREATE TABLE gw.inference_operation (
    operation_id text PRIMARY KEY, config_revision text NOT NULL REFERENCES gw.config_revision(revision),
    instance_id text NOT NULL, owner_kind text NOT NULL CHECK(owner_kind IN ('REVIEW','INDEX','READINESS')),
    lease_until timestamptz NOT NULL, deadline timestamptz NOT NULL, closed_at timestamptz
);
CREATE TABLE gw.inference_waiter (
    call_id uuid PRIMARY KEY, seq bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    instance_id text NOT NULL, config_revision text NOT NULL REFERENCES gw.config_revision(revision),
    purpose text NOT NULL, endpoints jsonb NOT NULL CHECK(jsonb_typeof(endpoints)='array'),
    deadline timestamptz NOT NULL, operation_id text REFERENCES gw.inference_operation(operation_id),
    job_id text, attempt bigint NOT NULL
);
CREATE INDEX inference_waiter_order_idx ON gw.inference_waiter(seq);
CREATE TABLE gw.inference_scheduler (
    id integer PRIMARY KEY CHECK(id=1), last_purpose text, last_endpoint text
);
INSERT INTO gw.inference_scheduler(id) VALUES(1);
CREATE TABLE gw.inference_route_cursor (
    routing_key text PRIMARY KEY, last_endpoint text
);
CREATE TABLE gw.inference_group_identity (
    group_key text PRIMARY KEY, physical_resource text NOT NULL UNIQUE
);
CREATE TABLE gw.inference_destination_identity (
    address text PRIMARY KEY, physical_resource text NOT NULL
);
ALTER TABLE gw.inference_call ADD COLUMN operation_id text REFERENCES gw.inference_operation(operation_id);
ALTER TABLE gw.inference_call ADD COLUMN updated_at timestamptz NOT NULL DEFAULT clock_timestamp();
