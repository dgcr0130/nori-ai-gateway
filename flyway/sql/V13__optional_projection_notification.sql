-- projectionVersion은 검토 TX에서 확정하고 선택적 알림은 commit 뒤의 bounded sender가 소유합니다.
-- NOTIFY의 호출/commit 실패가 검토 원장을 되돌리지 않도록 V12의 함수 본문만 전진 교정합니다.
CREATE OR REPLACE FUNCTION kn.advance_projection() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO kn.projection_version(system_id,version) VALUES(NEW.system_id,1)
    ON CONFLICT(system_id) DO UPDATE SET version=kn.projection_version.version+1;
    RETURN NEW;
END $$;
