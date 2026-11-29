-- 정본 gateway 내용 지문을 변경하지 않고 코드 자원의 실행 입력을 revision에 결속합니다.
CREATE TABLE gw.runtime_execution_bundle (
    config_revision text PRIMARY KEY REFERENCES gw.config_revision(revision),
    payload jsonb NOT NULL CHECK(jsonb_typeof(payload)='object'),
    payload_sha256 text NOT NULL CHECK(payload_sha256 ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE FUNCTION gw.protect_execution_bundle() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '불변 실행 묶음을 변경할 수 없습니다';
END $$;
CREATE TRIGGER execution_bundle_immutable BEFORE UPDATE ON gw.runtime_execution_bundle
    FOR EACH ROW EXECUTE FUNCTION gw.protect_execution_bundle();
