-- legacy 벡터에는 새 공간 식별자를 추정해서 붙이지 않습니다.
ALTER TABLE kn.index_set ADD COLUMN embedding_space jsonb;
ALTER TABLE kn.index_set ADD COLUMN synchronization_attempt bigint;
ALTER TABLE kn.index_set ADD COLUMN prepared_answer_ids jsonb;
ALTER TABLE kn.verified_answer ADD COLUMN embedding_space jsonb;
ALTER TABLE kn.verified_answer ADD COLUMN vector_key text;
ALTER TABLE kn.child_chunk ADD COLUMN vector_key text;
ALTER TABLE kn.index_set DROP CONSTRAINT index_set_state_check;
ALTER TABLE kn.index_set ADD CONSTRAINT index_set_state_check CHECK(state IN ('BUILDING','PREPARED','ACTIVE','INACTIVE'));
CREATE TABLE kn.index_active (
    system_id text PRIMARY KEY,index_set_id uuid NOT NULL,epoch bigint NOT NULL CHECK(epoch>0),
    FOREIGN KEY(system_id,index_set_id) REFERENCES kn.index_set(system_id,id)
);
INSERT INTO kn.index_active SELECT system_id,id,1 FROM kn.index_set WHERE state='ACTIVE';
ALTER TABLE kn.index_set ADD CONSTRAINT index_space_object CHECK(embedding_space IS NULL OR jsonb_typeof(embedding_space)='object');
CREATE TABLE kn.vector_cache (
    system_id text NOT NULL, vector_key text NOT NULL CHECK(vector_key ~ '^[0-9a-f]{64}$'),
    embedding_space jsonb NOT NULL CHECK(jsonb_typeof(embedding_space)='object'),
    dimension integer NOT NULL CHECK(dimension>0), embedding vector NOT NULL,
    PRIMARY KEY(system_id,vector_key), CHECK(vector_dims(embedding)=dimension)
);
CREATE TABLE kn.index_answer (
    system_id text NOT NULL,index_set_id uuid NOT NULL,answer_id uuid NOT NULL,
    question_masked text NOT NULL,locations jsonb NOT NULL,permissions jsonb NOT NULL,embedding vector NOT NULL,vector_key text,
    PRIMARY KEY(system_id,index_set_id,answer_id),
    FOREIGN KEY(system_id,index_set_id) REFERENCES kn.index_set(system_id,id) ON DELETE CASCADE,
    FOREIGN KEY(system_id,answer_id) REFERENCES kn.verified_answer(system_id,id)
);
CREATE TABLE kn.synchronization_lease (
    system_id text PRIMARY KEY, config_revision text REFERENCES gw.config_revision(revision),target text NOT NULL,owner_token uuid,attempt bigint NOT NULL CHECK(attempt>0),lease_until timestamptz,
    completed_target text,completed_index uuid,completed_at timestamptz,
    CHECK((owner_token IS NULL)=(lease_until IS NULL)),
    FOREIGN KEY(system_id,completed_index) REFERENCES kn.index_set(system_id,id)
);
CREATE TABLE kn.revision_index (
    system_id text NOT NULL,config_revision text NOT NULL REFERENCES gw.config_revision(revision),index_set_id uuid NOT NULL,
    PRIMARY KEY(system_id,config_revision),FOREIGN KEY(system_id,index_set_id) REFERENCES kn.index_set(system_id,id)
);
CREATE TABLE kn.projection_version (system_id text PRIMARY KEY,version bigint NOT NULL DEFAULT 0 CHECK(version>=0));
INSERT INTO kn.projection_version(system_id) SELECT DISTINCT system_id FROM kn.glossary UNION SELECT DISTINCT system_id FROM kn.feedback;
ALTER TABLE gw.job_runtime ADD COLUMN projection_version bigint CHECK(projection_version>=0);
ALTER TABLE gw.job_runtime ADD COLUMN glossary_snapshot jsonb CHECK(glossary_snapshot IS NULL OR jsonb_typeof(glossary_snapshot)='object');
ALTER TABLE gw.job_runtime ADD CONSTRAINT projection_binding_complete CHECK((projection_version IS NULL)=(glossary_snapshot IS NULL));
CREATE FUNCTION kn.advance_projection() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO kn.projection_version(system_id,version) VALUES(NEW.system_id,1)
    ON CONFLICT(system_id) DO UPDATE SET version=kn.projection_version.version+1;
    PERFORM pg_notify('aigw_projection',NEW.system_id);
    RETURN NEW;
END $$;
-- 기존 검토·재개방 TX에 포함합니다. 알림 유실은 version 대조로 복구합니다.
CREATE TRIGGER feedback_projection AFTER INSERT OR UPDATE ON kn.feedback FOR EACH ROW EXECUTE FUNCTION kn.advance_projection();
