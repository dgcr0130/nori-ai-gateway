package com.nori.ai.gateway.persistence.repository;

import com.nori.ai.gateway.core.knowledge.*;
import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import com.nori.ai.gateway.core.registry.SchemaContracts;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import static com.nori.ai.gateway.core.knowledge.DocumentCorpus.*;

public final class DocumentIndexRepository implements DocumentIndexStore {
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    public DocumentIndexRepository(JdbcClient jdbc, TransactionTemplate tx, Clock clock) { this.jdbc=jdbc;this.tx=tx;this.clock=clock; }
    private JdbcClient.StatementSpec sql(VerifiedSystemScope scope,String sql) { return jdbc.sql(sql).param("system",Objects.requireNonNull(scope).boundSystem().name()); }
    @Override public boolean hasActiveIndex(VerifiedSystemScope scope) { return sql(scope,"SELECT EXISTS(SELECT 1 FROM kn.index_set WHERE system_id=:system AND state='ACTIVE')").query(Boolean.class).single(); }
    /** 현재 활성 여부와 설정 지문을 매 질문에 확인하여 검토 취소·구 설정 답변을 배제합니다. */
    public Optional<Bundle> searchState(VerifiedSystemScope scope) {
        var current=sql(scope,"SELECT id,embedding_model,embedding_dimension,config_sha256,embedding_space::text FROM kn.index_set WHERE system_id=:system AND state='ACTIVE'")
            .query((rs,n)->new Bundle(rs.getObject(1,UUID.class),rs.getString(2),rs.getInt(3),rs.getString(4),List.of(),List.of(),space(rs.getString(5)))).optional();
        return current.map(bundle->{
            var answers=sql(scope,"SELECT id,question_masked,locations::text,permissions::text,embedding::text FROM kn.verified_answer WHERE system_id=:system AND active AND embedding_model=:model AND embedding_dimension=:dimension AND config_sha256=:sha ORDER BY id")
                .param("model",bundle.embeddingModel()).param("dimension",bundle.dimension()).param("sha",bundle.configSha256())
                .query((rs,n)->new Answer(rs.getObject(1,UUID.class),rs.getString(2),locations(rs.getString(3)),strings(rs.getString(4)),vector(rs.getString(5)))).list();
            return new Bundle(bundle.id(),bundle.embeddingModel(),bundle.dimension(),bundle.configSha256(),bundle.space()==null?List.of():documentStates(scope,bundle.id()),bundle.space()==null?answers:answersFor(scope,bundle),bundle.space());
        });
    }
    @Override public void cleanNonActive(VerifiedSystemScope scope) { sql(scope,"""
            DELETE FROM kn.index_set s WHERE s.system_id=:system AND s.state IN ('INACTIVE','BUILDING','PREPARED')
            AND NOT EXISTS(SELECT 1 FROM kn.synchronization_lease l WHERE l.system_id=s.system_id AND (l.completed_index=s.id OR (s.state='BUILDING' AND l.owner_token IS NOT NULL AND l.lease_until>clock_timestamp() AND s.synchronization_attempt=l.attempt)))
            AND NOT EXISTS(SELECT 1 FROM kn.revision_index ri JOIN gw.config_revision c ON c.revision=ri.config_revision WHERE ri.system_id=s.system_id AND ri.index_set_id=s.id AND (c.state IN ('PREPARING','PREPARED','ACTIVE') OR EXISTS(SELECT 1 FROM gw.inference_call ic WHERE ic.config_revision=c.revision AND ic.held_count=1)))
            AND NOT EXISTS(SELECT 1 FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.owner_system=s.system_id AND r.index_reference->>'id'=s.id::text AND (j.status IN ('QUEUED','RUNNING') OR EXISTS(SELECT 1 FROM gw.inference_call ic WHERE ic.job_id=j.id AND ic.held_count=1)))
            AND NOT EXISTS(SELECT 1 FROM kn.revision_index ri WHERE ri.system_id=s.system_id AND ri.index_set_id=s.id)
            """).update(); }
    @Override public List<Answer> activeAnswers(VerifiedSystemScope scope) {
        return sql(scope,"SELECT id,question_masked,locations::text,permissions::text,embedding::text FROM kn.verified_answer WHERE system_id=:system AND active ORDER BY id")
            .query((rs,n)->new Answer(rs.getObject(1,UUID.class),rs.getString(2),locations(rs.getString(3)),strings(rs.getString(4)),vector(rs.getString(5)))).list();
    }
    @Override public void saveBuilding(VerifiedSystemScope scope,Bundle bundle) {
        tx.executeWithoutResult(status->{
            sql(scope,"INSERT INTO kn.index_set(system_id,id,embedding_model,embedding_dimension,config_sha256,embedding_space,state,created_at) VALUES(:system,:id,:model,:dimension,:sha,CAST(:space AS jsonb),'BUILDING',:now)")
                .param("id",bundle.id()).param("model",bundle.embeddingModel()).param("dimension",bundle.dimension()).param("sha",bundle.configSha256()).param("space",bundle.space()==null?null:json(bundle.space())).param("now",Timestamp.from(clock.instant())).update();
            for(var document:bundle.documents()) {
                sql(scope,"INSERT INTO kn.document(system_id,id,index_set_id,bucket,object_key,revision,title,permissions,extraction_issues) VALUES(:system,:id,:set,:bucket,:key,:revision,:title,CAST(:permissions AS jsonb),CAST(:issues AS jsonb))")
                    .param("id",document.id()).param("set",bundle.id()).param("bucket",document.bucket()).param("key",document.objectKey()).param("revision",document.revision()).param("title",document.title())
                    .param("permissions",json(ordered(document.permissions()))).param("issues",json(document.issues())).update();
                for(var parent:document.parents()) {
                    sql(scope,"INSERT INTO kn.parent_chunk(system_id,id,document_id,location,header,body_masked,body_sha256) VALUES(:system,:id,:document,CAST(:location AS jsonb),:header,:body,:sha)")
                        .param("id",parent.id()).param("document",document.id()).param("location",json(parent.location())).param("header",parent.header()).param("body",parent.bodyMasked()).param("sha",parent.bodySha256()).update();
                    for(var child:parent.children()) {
                        validateVector(child.embedding(),bundle.dimension());
                        sql(scope,"INSERT INTO kn.child_chunk(system_id,id,parent_id,ordinal,location,header,body_masked,identifiers,embedding,vector_key) VALUES(:system,:id,:parent,:ordinal,CAST(:location AS jsonb),:header,:body,CAST(:identifiers AS jsonb),CAST(:embedding AS vector),:vectorKey)")
                            .param("id",child.id()).param("parent",parent.id()).param("ordinal",child.ordinal()).param("location",json(child.location())).param("header",child.header()).param("body",child.bodyMasked())
                            .param("vectorKey",bundle.space()==null?null:bundle.space().key(child.header()+"\n"+child.bodyMasked())).param("identifiers",json(child.identifiers())).param("embedding",json(child.embedding())).update();
                    }
                }
            }
            for(var answer:bundle.answers())sql(scope,"INSERT INTO kn.index_answer(system_id,index_set_id,answer_id,question_masked,locations,permissions,embedding,vector_key) VALUES(:system,:set,:answer,:question,CAST(:locations AS jsonb),CAST(:permissions AS jsonb),CAST(:embedding AS vector),:vectorKey)")
                .param("vectorKey",bundle.space()==null?null:bundle.space().key(answer.questionMasked())).param("set",bundle.id()).param("answer",answer.id()).param("question",answer.questionMasked()).param("locations",json(answer.locations())).param("permissions",json(answer.permissions())).param("embedding",json(answer.embedding())).update();
        });
    }
    @Override public Bundle load(VerifiedSystemScope scope,UUID bundleId) {
        var settings=sql(scope,"SELECT embedding_model,embedding_dimension,config_sha256,embedding_space::text FROM kn.index_set WHERE system_id=:system AND id=:id")
            .param("id",bundleId).query((rs,n)->new Bundle(bundleId,rs.getString(1),rs.getInt(2),rs.getString(3),List.of(),List.of(),space(rs.getString(4)))).single();
        var documents=sql(scope,"SELECT id,bucket,object_key,revision,title,permissions::text,extraction_issues::text FROM kn.document WHERE system_id=:system AND index_set_id=:id ORDER BY bucket COLLATE \"C\",object_key COLLATE \"C\"")
            .param("id",bundleId).query((rs,n)->new DocumentCorpus.Document(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),strings(rs.getString(6)),issues(rs.getString(7)),List.of())).list();
        var complete=new ArrayList<DocumentCorpus.Document>();
        for(var document:documents) {
            var parents=sql(scope,"SELECT id,location::text,header,body_masked,body_sha256 FROM kn.parent_chunk WHERE system_id=:system AND document_id=:id ORDER BY (location->>'lineFrom')::integer")
                .param("id",document.id()).query((rs,n)->new Parent(rs.getObject(1,UUID.class),location(rs.getString(2)),rs.getString(3),rs.getString(4),rs.getString(5),List.of())).list();
            var completeParents=new ArrayList<Parent>();
            for(var parent:parents) {
                var children=sql(scope,"SELECT id,ordinal,location::text,header,body_masked,identifiers::text,embedding::text FROM kn.child_chunk WHERE system_id=:system AND parent_id=:id ORDER BY ordinal")
                    .param("id",parent.id()).query((rs,n)->new Child(rs.getObject(1,UUID.class),rs.getInt(2),location(rs.getString(3)),rs.getString(4),rs.getString(5),new ArrayList<>(strings(rs.getString(6))),vector(rs.getString(7)))).list();
                completeParents.add(new Parent(parent.id(),parent.location(),parent.header(),parent.bodyMasked(),parent.bodySha256(),children));
            }
            complete.add(new DocumentCorpus.Document(document.id(),document.bucket(),document.objectKey(),document.revision(),document.title(),document.permissions(),document.issues(),completeParents));
        }
        return new Bundle(bundleId,settings.embeddingModel(),settings.dimension(),settings.configSha256(),complete,answersFor(scope,settings),settings.space());
    }
    @Override public void activate(VerifiedSystemScope scope,Bundle bundle) {
        activate(scope,bundle,null);
    }
    @Override public void activate(VerifiedSystemScope scope,Bundle bundle,Set<UUID> preparedAnswerIds) {
        var removed=new ArrayList<Map<String,String>>();
        tx.executeWithoutResult(status->{
            sql(scope,"SELECT pg_advisory_xact_lock(hashtextextended(:system,806008))").query((rs,n)->true).single();
            var current=new HashSet<>(sql(scope,"SELECT id FROM kn.verified_answer WHERE system_id=:system AND active FOR UPDATE").query(UUID.class).list());
            if(preparedAnswerIds!=null&&!preparedAnswerIds.containsAll(current))throw new IllegalStateException("색인 준비 중 새 검토 답변이 확정되었습니다");
            var state=sql(scope,"SELECT state FROM kn.index_set WHERE system_id=:system AND id=:id AND embedding_model=:model AND embedding_dimension=:dimension AND config_sha256=:sha FOR UPDATE")
                .param("id",bundle.id()).param("model",bundle.embeddingModel()).param("dimension",bundle.dimension()).param("sha",bundle.configSha256()).query(String.class).single();
            if(state.equals("ACTIVE"))return;
            if(!Set.of("BUILDING","PREPARED","INACTIVE").contains(state)) throw new IllegalStateException("준비 중인 색인 묶음이 아닙니다");
            removed.addAll(sql(scope,"SELECT d.bucket,d.object_key,d.revision FROM kn.document d JOIN kn.index_set old ON old.system_id=d.system_id AND old.id=d.index_set_id AND old.state='ACTIVE' WHERE d.system_id=:system AND NOT EXISTS (SELECT 1 FROM kn.document fresh WHERE fresh.system_id=d.system_id AND fresh.index_set_id=:id AND fresh.bucket=d.bucket AND fresh.object_key=d.object_key)")
                .param("id",bundle.id()).query((rs,n)->Map.of("bucket",rs.getString(1),"objectKey",rs.getString(2),"revision",rs.getString(3))).list());
            sql(scope,"UPDATE kn.index_set SET state='INACTIVE' WHERE system_id=:system AND state='ACTIVE'").update();
            sql(scope,"UPDATE kn.verified_answer SET active=false WHERE system_id=:system AND active").update();
            for(var answer:bundle.answers()) {
                // 준비 후 재개방된 답변을 다시 활성화하지 않습니다.
                if(!current.contains(answer.id()))continue;
                validateVector(answer.embedding(),bundle.dimension());
                if(sql(scope,"UPDATE kn.verified_answer SET active=true,embedding_model=:model,embedding_dimension=:dimension,config_sha256=:sha,embedding_space=CAST(:space AS jsonb),vector_key=:vectorKey,embedding=CAST(:embedding AS vector),permissions=CAST(:permissions AS jsonb) WHERE system_id=:system AND id=:id AND question_masked=:question")
                        .param("vectorKey",bundle.space()==null?null:bundle.space().key(answer.questionMasked())).param("space",bundle.space()==null?null:json(bundle.space())).param("id",answer.id()).param("question",answer.questionMasked()).param("model",bundle.embeddingModel()).param("dimension",bundle.dimension()).param("sha",bundle.configSha256()).param("embedding",json(answer.embedding())).param("permissions",json(ordered(answer.permissions()))).update()!=1)
                    throw new IllegalStateException("검증 답변이 변경되었습니다");
            }
            // DOCUMENT 문항은 정답 위치 대신 보완 대상 revision을 비교합니다. 영구 스냅샷은 손대지 않습니다.
            sql(scope,"""
                UPDATE kn.question_case q SET active=false WHERE q.system_id=:system AND q.active
                AND EXISTS (SELECT 1 FROM kn.review r WHERE r.system_id=q.system_id AND r.feedback_id=q.feedback_id
                  AND r.feedback_version=q.review_version AND r.cause='DOCUMENT')
                AND jsonb_typeof(q.payload->'documentTargets')='array'
                AND EXISTS (SELECT 1 FROM jsonb_array_elements(q.payload->'documentTargets') target
                  WHERE NOT EXISTS (SELECT 1 FROM kn.document d WHERE d.system_id=q.system_id AND d.index_set_id=:id
                    AND d.bucket=target->>'bucket' AND d.object_key=target->>'objectKey' AND d.revision=target->>'revision'))
                """).param("id",bundle.id()).update();
            if(sql(scope,"UPDATE kn.index_set SET state='ACTIVE' WHERE system_id=:system AND id=:id AND state IN ('BUILDING','PREPARED','INACTIVE')").param("id",bundle.id()).update()!=1) throw new IllegalStateException("색인 묶음을 활성화할 수 없습니다");
            sql(scope,"INSERT INTO kn.index_active(system_id,index_set_id,epoch) VALUES(:system,:id,1) ON CONFLICT(system_id) DO UPDATE SET index_set_id=EXCLUDED.index_set_id,epoch=kn.index_active.epoch+1").param("id",bundle.id()).update();
        });
        for(var value:removed)com.nori.ai.gateway.core.logging.DiagnosticLog.event(System.getLogger(getClass().getName()),System.Logger.Level.INFO,"DOCUMENT_SYNC_OBJECT","system",scope.boundSystem(),"bucket",value.get("bucket"),"objectKey",value.get("objectKey"),"revision",value.get("revision"),"operation","DELETED");
    }
    @Override public Optional<String> currentRevision(VerifiedSystemScope scope,String bucket,String objectKey) {
        return sql(scope,"SELECT d.revision FROM kn.document d JOIN kn.index_set s ON s.system_id=d.system_id AND s.id=d.index_set_id WHERE d.system_id=:system AND s.state='ACTIVE' AND d.bucket=:bucket AND d.object_key=:key AND d.extraction_issues='[]'::jsonb")
            .param("bucket",bucket).param("key",objectKey).query(String.class).optional();
    }
    @Override public Optional<DocumentKeywordIndex.Active> activeIdentity(VerifiedSystemScope scope){return sql(scope,"SELECT a.index_set_id,a.epoch FROM kn.index_active a JOIN kn.index_set s ON s.system_id=a.system_id AND s.id=a.index_set_id WHERE a.system_id=:system AND s.state='ACTIVE'").query((rs,n)->new DocumentKeywordIndex.Active(rs.getObject(1,UUID.class),rs.getLong(2))).optional();}
    private List<DocumentCorpus.Document> documentStates(VerifiedSystemScope scope,UUID id){return sql(scope,"SELECT id,bucket,object_key,revision,title,permissions::text,extraction_issues::text FROM kn.document WHERE system_id=:system AND index_set_id=:id")
        .param("id",id).query((rs,n)->new DocumentCorpus.Document(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),strings(rs.getString(6)),issues(rs.getString(7)),List.of())).list();}
    private Bundle settings(VerifiedSystemScope scope,UUID id){return sql(scope,"SELECT embedding_model,embedding_dimension,config_sha256,embedding_space::text FROM kn.index_set WHERE system_id=:system AND id=:id")
        .param("id",id).query((rs,n)->new Bundle(id,rs.getString(1),rs.getInt(2),rs.getString(3),List.of(),List.of(),space(rs.getString(4)))).single();}
    private static EmbeddingSpace space(String value){return value==null?null:SchemaContracts.JSON.readValue(value,EmbeddingSpace.class);}
    private List<Answer> answersFor(VerifiedSystemScope scope,Bundle bundle){
        if(bundle.space()==null)return List.of();
        return sql(scope,"""
            SELECT a.id,a.question_masked,a.locations::text,a.permissions::text,coalesce(ia.embedding,a.embedding)::text
            FROM kn.verified_answer a LEFT JOIN kn.index_answer ia ON ia.system_id=a.system_id AND ia.answer_id=a.id AND ia.index_set_id=:id
            WHERE a.system_id=:system AND a.active AND (ia.answer_id IS NOT NULL OR a.embedding_space=CAST(:space AS jsonb)) ORDER BY a.id
            """).param("id",bundle.id()).param("space",json(bundle.space())).query((rs,n)->new Answer(rs.getObject(1,UUID.class),rs.getString(2),locations(rs.getString(3)),strings(rs.getString(4)),vector(rs.getString(5)))).list();
    }
    /** Job의 불변 색인과 현재 자료 가용성을 분리합니다. 현재 ACTIVE가 없으면 옛 자료를 노출하지 않습니다. */
    public Optional<Bundle> searchState(VerifiedSystemScope scope,EmbeddingSpace expected){
        var current=searchState(scope);if(current.isEmpty())return Optional.empty();
        UUID id=scope.execution()==null?current.get().id():sql(scope,"SELECT (index_reference->>'id')::uuid FROM gw.job_runtime WHERE owner_system=:system AND job_id=:job")
            .param("job",scope.execution().jobId()).query(UUID.class).optional().orElse(current.get().id());
        var bound=settings(scope,id);if(!Objects.equals(expected,bound.space()))throw new IllegalStateException("작업 색인과 임베딩 공간이 다릅니다");
        return Optional.of(new Bundle(id,bound.embeddingModel(),bound.dimension(),bound.configSha256(),current.get().documents(),answersFor(scope,bound),bound.space()));
    }
    public Optional<Bundle> bindJob(VerifiedSystemScope scope,EmbeddingSpace expected){
        if(expected==null)return searchState(scope);
        Optional<UUID> bound=tx.execute(status->{
            new com.nori.ai.gateway.persistence.queue.WorkerLeaseRepository(jdbc).assertCurrent(scope.execution(),clock);
            var selected=sql(scope,"SELECT index_set_id FROM kn.revision_index WHERE system_id=:system AND config_revision=:revision")
                .param("revision",scope.execution().configRevision()).query(UUID.class).optional();
            if(selected.isEmpty()){if(hasActiveIndex(scope))throw new IllegalStateException("저장 revision의 색인이 준비되지 않았습니다");return Optional.empty();}
            var bundle=settings(scope,selected.get());if(!expected.equals(bundle.space()))throw new IllegalStateException("색인 공간이 다릅니다");
            if(sql(scope,"UPDATE gw.job_runtime SET index_reference=coalesce(index_reference,CAST(:reference AS jsonb)) WHERE owner_system=:system AND job_id=:job AND owner_instance=:owner AND attempt=:attempt AND lease_until>clock_timestamp()")
                .param("reference",json(Map.of("id",bundle.id(),"space",expected))).param("job",scope.execution().jobId()).param("owner",scope.execution().instanceId()).param("attempt",scope.execution().attempt()).update()!=1)throw new IllegalStateException("색인 결속 실행권이 없습니다");
            return Optional.of(sql(scope,"SELECT (index_reference->>'id')::uuid FROM gw.job_runtime WHERE owner_system=:system AND job_id=:job").param("job",scope.execution().jobId()).query(UUID.class).single());
        });
        return bound.map(id->settings(scope,id));
    }
    @Override public void bindRevision(VerifiedSystemScope scope,String revision,UUID id){
        sql(scope,"INSERT INTO kn.revision_index(system_id,config_revision,index_set_id) VALUES(:system,:revision,:id) ON CONFLICT(system_id,config_revision) DO UPDATE SET index_set_id=EXCLUDED.index_set_id")
            .param("revision",revision).param("id",id).update();
    }
    @Override public Optional<float[]> reusableVector(VerifiedSystemScope scope,EmbeddingSpace space,String text){
        return sql(scope,"""
            SELECT embedding FROM (
              SELECT embedding::text,0 AS priority FROM kn.vector_cache WHERE system_id=:system AND vector_key=:key AND embedding_space=CAST(:space AS jsonb) AND dimension=:dimension
              UNION ALL SELECT embedding::text,1 FROM kn.verified_answer WHERE system_id=:system AND active AND vector_key=:key AND embedding_space=CAST(:space AS jsonb) AND embedding_dimension=:dimension AND question_masked=:text
            ) reusable ORDER BY priority LIMIT 1
            """).param("text",text).param("key",space.key(text)).param("space",json(space)).param("dimension",space.dimension()).query(String.class).optional().map(DocumentIndexRepository::vector);
    }
    @Override public void rememberVector(VerifiedSystemScope scope,EmbeddingSpace space,String text,float[] vector){
        validateVector(vector,space.dimension());sql(scope,"INSERT INTO kn.vector_cache(system_id,vector_key,embedding_space,dimension,embedding) VALUES(:system,:key,CAST(:space AS jsonb),:dimension,CAST(:embedding AS vector)) ON CONFLICT DO NOTHING")
            .param("key",space.key(text)).param("space",json(space)).param("dimension",space.dimension()).param("embedding",json(vector)).update();
    }
    private final class Lease implements SynchronizationLease {
        final VerifiedSystemScope scope;final String target;final UUID token;final long fence;final UUID completed;volatile boolean lost;
        Lease(VerifiedSystemScope scope,String target,UUID token,long fence,UUID completed){this.scope=scope;this.target=target;this.token=token;this.fence=fence;this.completed=completed;}
        public Optional<UUID> completed(){return Optional.ofNullable(completed);}
        public long attempt(){return fence;}
        public void assertLive(){if(lost)throw new IllegalStateException("색인 동기화 실행권을 잃었습니다");}
        public void renew(){if(token==null)return;if(sql(scope,"UPDATE kn.synchronization_lease SET lease_until=clock_timestamp()+interval '45 seconds' WHERE system_id=:system AND owner_token=:token AND attempt=:attempt AND lease_until>clock_timestamp()")
            .param("token",token).param("attempt",fence).update()!=1){lost=true;assertLive();}}
        void lock(){assertLive();if(token!=null&&sql(scope,"SELECT count(*) FROM (SELECT system_id FROM kn.synchronization_lease WHERE system_id=:system AND owner_token=:token AND attempt=:attempt AND lease_until>clock_timestamp() FOR UPDATE) held").param("token",token).param("attempt",fence).query(Integer.class).single()!=1){lost=true;assertLive();}}
        public void complete(UUID id){if(token!=null&&sql(scope,"UPDATE kn.synchronization_lease SET completed_target=:target,completed_index=:id,completed_at=clock_timestamp(),owner_token=NULL,lease_until=NULL WHERE system_id=:system AND owner_token=:token AND attempt=:attempt AND lease_until>clock_timestamp()")
            .param("target",target).param("id",id).param("token",token).param("attempt",fence).update()!=1){lost=true;assertLive();}}
        public void close(){if(token!=null)sql(scope,"UPDATE kn.synchronization_lease SET owner_token=NULL,lease_until=NULL WHERE system_id=:system AND owner_token=:token AND attempt=:attempt").param("token",token).param("attempt",fence).update();}
    }
    @Override public SynchronizationLease beginSynchronization(VerifiedSystemScope scope,String target){return beginSynchronization(scope,target,null);}
    @Override public SynchronizationLease beginSynchronization(VerifiedSystemScope scope,String target,String revision){
        var started=jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single();var token=UUID.randomUUID();
        long waitUntil=System.nanoTime()+java.time.Duration.ofMinutes(10).toNanos();int delay=50;
        for(;;){
            if(System.nanoTime()>=waitUntil)throw new IllegalStateException("색인 동기화 대기 기한을 초과했습니다");
            var lease=tx.execute(status->{
                sql(scope,"INSERT INTO kn.synchronization_lease(system_id,target,attempt) VALUES(:system,:target,1) ON CONFLICT DO NOTHING").param("target",target).update();
                var row=sql(scope,"SELECT target,owner_token,attempt,lease_until,completed_target,completed_index,completed_at,clock_timestamp() AS now FROM kn.synchronization_lease WHERE system_id=:system FOR UPDATE").query().singleRow();
                if(target.equals(row.get("completed_target"))&&row.get("completed_at") instanceof java.sql.Timestamp time&&!time.toInstant().isBefore(started.toInstant()))return new Lease(scope,target,null,((Number)row.get("attempt")).longValue(),(UUID)row.get("completed_index"));
                boolean free=row.get("owner_token")==null||((java.sql.Timestamp)row.get("lease_until")).before((java.sql.Timestamp)row.get("now"));
                if(!free)return null;
                long fence=((Number)row.get("attempt")).longValue()+1;
                sql(scope,"UPDATE kn.synchronization_lease SET config_revision=:revision,target=:target,owner_token=:token,attempt=:attempt,lease_until=clock_timestamp()+interval '45 seconds' WHERE system_id=:system").param("revision",revision).param("target",target).param("token",token).param("attempt",fence).update();return new Lease(scope,target,token,fence,null);
            });
            if(lease!=null)return lease;
            try{Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextInt(delay,delay+Math.max(1,delay/2)));delay=Math.min(1000,delay*2);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("색인 동기화 대기가 중단되었습니다",interrupted);}
        }
    }
    @Override public void saveBuilding(VerifiedSystemScope scope,Bundle bundle,SynchronizationLease lease){tx.executeWithoutResult(status->{((Lease)lease).lock();saveBuilding(scope,bundle);sql(scope,"UPDATE kn.index_set SET synchronization_attempt=:attempt WHERE system_id=:system AND id=:id").param("id",bundle.id()).param("attempt",lease.attempt()).update();});}
    @Override public void activate(VerifiedSystemScope scope,Bundle bundle,Set<UUID> answers,SynchronizationLease lease){tx.executeWithoutResult(status->{((Lease)lease).lock();activate(scope,bundle,answers);lease.complete(bundle.id());});}
    /** PREPARE는 현재 ACTIVE/권한 정본을 바꾸지 않습니다. P08의 active CAS TX가 activatePrepared를 호출합니다. */
    @Override public void finish(VerifiedSystemScope scope,Bundle bundle,Set<UUID> answers,SynchronizationLease lease,String revision,boolean activate){
        tx.executeWithoutResult(status->{((Lease)lease).lock();
            sql(scope,"UPDATE kn.index_set SET prepared_answer_ids=CAST(:answers AS jsonb) WHERE system_id=:system AND id=:id").param("answers",json(answers)).param("id",bundle.id()).update();
            boolean current=revision==null||revision.equals(jdbc.sql("SELECT revision FROM gw.runtime_active WHERE id=1 FOR SHARE").query(String.class).optional().orElse(null));
            if(activate&&current)activate(scope,bundle,answers);
            else if(sql(scope,"UPDATE kn.index_set SET state='PREPARED' WHERE system_id=:system AND id=:id AND state='BUILDING' AND synchronization_attempt=:attempt").param("id",bundle.id()).param("attempt",lease.attempt()).update()!=1)throw new IllegalStateException("준비 묶음 실행권이 다릅니다");
            if(revision!=null)bindRevision(scope,revision,bundle.id());lease.complete(bundle.id());
        });
    }
    public void activatePrepared(VerifiedSystemScope scope,String revision){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("설정 활성 CAS와 같은 트랜잭션이어야 합니다");
        if(!revision.equals(jdbc.sql("SELECT revision FROM gw.runtime_active WHERE id=1 FOR SHARE").query(String.class).optional().orElse(null)))throw new IllegalStateException("현재 설정 활성 CAS와 색인 revision이 다릅니다");
        UUID id=sql(scope,"SELECT index_set_id FROM kn.revision_index WHERE system_id=:system AND config_revision=:revision").param("revision",revision).query(UUID.class).single();
        if(searchState(scope).map(Bundle::id).filter(id::equals).isPresent())return;
        var bundle=load(scope,id);var prepared=sql(scope,"SELECT prepared_answer_ids::text FROM kn.index_set WHERE system_id=:system AND id=:id").param("id",id).query(String.class).single();
        activate(scope,bundle,SchemaContracts.JSON.readValue(prepared,new tools.jackson.core.type.TypeReference<Set<UUID>>(){}));
    }
    @Override public void collectUnused(VerifiedSystemScope scope){tx.executeWithoutResult(status->{
        sql(scope,"""
            DELETE FROM kn.revision_index ri WHERE ri.system_id=:system
            AND NOT EXISTS(SELECT 1 FROM gw.runtime_active a WHERE a.revision=ri.config_revision)
            AND NOT EXISTS(SELECT 1 FROM gw.config_revision c WHERE c.revision=ri.config_revision AND c.state IN ('PREPARING','PREPARED'))
            AND NOT EXISTS(SELECT 1 FROM gw.runtime_operation o WHERE o.stage NOT IN ('COMPLETED','FAILED') AND ri.config_revision IN (o.base_revision,o.limit_revision,o.target_revision))
            AND NOT EXISTS(SELECT 1 FROM gw.job_runtime r JOIN gw.job j ON j.id=r.job_id WHERE r.config_revision=ri.config_revision AND j.status IN ('QUEUED','RUNNING'))
            AND NOT EXISTS(SELECT 1 FROM gw.inference_call c WHERE c.config_revision=ri.config_revision AND c.held_count=1)
            AND NOT EXISTS(SELECT 1 FROM kn.synchronization_lease l WHERE l.config_revision=ri.config_revision AND l.owner_token IS NOT NULL AND l.lease_until>clock_timestamp())
            """).update();
        cleanNonActive(scope);
        sql(scope,"""
            DELETE FROM kn.vector_cache v WHERE v.system_id=:system
            AND NOT EXISTS(SELECT 1 FROM kn.child_chunk c WHERE c.system_id=v.system_id AND c.vector_key=v.vector_key)
            AND NOT EXISTS(SELECT 1 FROM kn.index_answer a WHERE a.system_id=v.system_id AND a.vector_key=v.vector_key)
            AND NOT EXISTS(SELECT 1 FROM kn.verified_answer a WHERE a.system_id=v.system_id AND a.active AND a.vector_key=v.vector_key)
            """).update();
    });}
    private static void validateVector(float[] vector,int dimension) { if(vector.length!=dimension)throw new IllegalArgumentException("벡터 차원이 다릅니다");for(float value:vector)if(!Float.isFinite(value))throw new IllegalArgumentException("벡터 값이 잘못되었습니다"); }
    private static String json(Object value) { return SchemaContracts.JSON.writeValueAsString(value); }
    private static List<String> ordered(Set<String> values){return values.stream().sorted((a,b)->Arrays.compareUnsigned(a.getBytes(java.nio.charset.StandardCharsets.UTF_8),b.getBytes(java.nio.charset.StandardCharsets.UTF_8))).toList();}
    private static float[] vector(String value) { return SchemaContracts.JSON.readValue(value,float[].class); }
    private static DocumentLocation location(String value) { return SchemaContracts.JSON.readValue(value,DocumentLocation.class); }
    private static List<DocumentLocation> locations(String value) { return SchemaContracts.JSON.readValue(value,new tools.jackson.core.type.TypeReference<List<DocumentLocation>>(){}); }
    private static Set<String> strings(String value) { return SchemaContracts.JSON.readValue(value,new tools.jackson.core.type.TypeReference<LinkedHashSet<String>>(){}); }
    private static List<Issue> issues(String value) { return SchemaContracts.JSON.readValue(value,new tools.jackson.core.type.TypeReference<List<Issue>>(){}); }
}
