package com.company.skillplatform.external;

import com.company.skillplatform.knowledge.application.KnowledgeRoleMetadataSync;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class ExternalResourceAvailabilityService {
    private final JdbcTemplate db;
    private final KnowledgeRoleMetadataSync metadata;
    private final org.springframework.context.ApplicationEventPublisher events;

    ExternalResourceAvailabilityService(JdbcTemplate db, KnowledgeRoleMetadataSync metadata, org.springframework.context.ApplicationEventPublisher events) {
        this.db = db;
        this.metadata = metadata;
        this.events = events;
    }

    void lock(long resource) {
        db.queryForObject("SELECT id FROM external_resource WHERE id=? FOR UPDATE", Long.class, resource);
    }

    void recalculate(long resource) {
        db.update("""
                UPDATE external_resource r SET availability_status=IF(EXISTS(
                    SELECT 1 FROM external_role_resource rr JOIN external_role er ON er.id=rr.role_id
                    WHERE rr.resource_id=r.id AND rr.status='ACTIVE' AND er.status='ACTIVE'
                ),'ACTIVE','INACTIVE') WHERE r.id=?
                """, resource);
        refreshTargets(resource);
        boolean pendingMembership=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM external_role_resource_snapshot_item i
                  JOIN external_role_resource_snapshot s ON s.id=i.snapshot_id AND s.status='RECEIVING'
                  JOIN external_role er ON er.id=s.role_id AND er.status='ACTIVE'
                    AND er.resource_snapshot_generation=s.generation
                  WHERE i.resource_id=? AND i.receive_status='SUCCEEDED')
                """,Boolean.class,resource));
        if (pendingMembership) return;
        db.update("""
                UPDATE external_auto_publish_attempt a JOIN external_auto_publish_job j ON j.id=a.job_id
                JOIN external_resource r ON r.id=j.resource_id
                SET a.status='SUPERSEDED',a.finished_at=NOW(3)
                WHERE r.id=? AND r.availability_status='INACTIVE' AND a.status='RUNNING'
                """, resource);
        db.update("""
                UPDATE external_auto_publish_item i JOIN external_auto_publish_job j ON j.id=i.job_id
                JOIN external_resource r ON r.id=j.resource_id SET i.status='SUPERSEDED'
                WHERE r.id=? AND r.availability_status='INACTIVE' AND j.status IN ('PENDING','RUNNING','RETRY_WAIT')
                  AND i.status IN ('PENDING','RETRY_WAIT')
                """,resource);
        db.update("""
                UPDATE external_auto_publish_job j JOIN external_resource r ON r.id=j.resource_id
                SET j.status='SUPERSEDED',j.finished_at=NOW(3),j.lease_until=NULL
                WHERE r.id=? AND r.availability_status='INACTIVE' AND j.status IN ('PENDING','RUNNING','RETRY_WAIT')
                """, resource);
    }

    @org.springframework.transaction.annotation.Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void repair(long resource,boolean republishDocument, long actor,String requestId) {
        if (db.queryForList("SELECT id FROM external_resource WHERE id=? FOR UPDATE",Long.class,resource).isEmpty())
            throw new com.company.skillplatform.common.application.BusinessException("EXTERNAL_RESOURCE_NOT_FOUND",
                    "外部资源不存在",org.springframework.http.HttpStatus.NOT_FOUND);
        recalculate(resource);
        for (long document : db.queryForList("""
                SELECT DISTINCT d.id FROM wiki_document d JOIN external_resource r
                  ON d.source_system=r.source_system AND d.source_resource_id=r.external_resource_id
                WHERE r.id=? AND d.status='ACTIVE'
                """,Long.class,resource)) {
            events.publishEvent(new com.company.skillplatform.knowledge.application.WikiKnowledgeChangedEvent(
                    document,com.company.skillplatform.knowledge.application.WikiKnowledgeChangedEvent.Operation.UPSERT));
        }
        if(republishDocument) db.update("""
                INSERT INTO external_role_membership_republish_job(resource_id,republish_document)
                SELECT id,TRUE FROM external_resource WHERE id=? AND resource_type='DOCUMENT' AND availability_status='ACTIVE'
                ON DUPLICATE KEY UPDATE republish_document=TRUE,scheduled_at=NOW(3),attempts=0,last_error=NULL
                """,resource);
        db.update("""
                INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result)
                VALUES(NOW(3),NOW(3),'EXTERNAL_RESOURCE_AVAILABILITY_REPAIRED',?,'EXTERNAL_RESOURCE',?,?,'SUCCESS')
                """,actor,resource,requestId);
    }

    void refreshTargets(long resource) {
        for (long skill : targets(resource, "'SKILL'")) {
            db.queryForObject("SELECT id FROM skill WHERE id=? FOR UPDATE",Long.class,skill);
            Boolean active=db.queryForObject("""
                    SELECT EXISTS(
                        SELECT 1 FROM external_import_record i JOIN external_resource_version v ON v.id=i.resource_version_id
                        JOIN external_resource r ON r.id=v.resource_id
                        WHERE i.target_type='SKILL' AND i.result='SUCCESS' AND i.target_id=?
                          AND r.resource_type='SKILL' AND r.availability_status='ACTIVE'
                    )
                    """,Boolean.class,skill);
            db.update("UPDATE skill SET external_source_active=? WHERE id=? AND external_source_active<>?",active,skill,active);
        }
        var wikis=new java.util.TreeSet<>(targets(resource,"'WIKI'"));
        wikis.addAll(db.queryForList("SELECT DISTINCT wiki_document_id FROM external_asdm_tool_asset WHERE resource_id=? AND wiki_document_id IS NOT NULL",
                Long.class, resource));
        for (long wiki : wikis) {
            Boolean previous=db.queryForObject("SELECT external_platform_active FROM wiki_document WHERE id=? FOR UPDATE",Boolean.class,wiki);
            Boolean current=db.queryForObject("""
                    SELECT EXISTS(
                        SELECT 1 FROM external_import_record i JOIN external_resource_version v ON v.id=i.resource_version_id
                        JOIN external_resource r ON r.id=v.resource_id
                        LEFT JOIN external_publish_binding b ON b.resource_id=r.id AND b.target_type='WIKI' AND b.target_id=i.target_id
                        WHERE i.target_type='WIKI' AND i.result='SUCCESS' AND i.target_id=?
                          AND r.resource_type=v.resource_type AND r.availability_status='ACTIVE'
                          AND (b.resource_id IS NULL OR b.sync_status='CURRENT')
                    ) OR EXISTS (
                        SELECT 1 FROM external_asdm_tool_asset a JOIN external_resource r ON r.id=a.resource_id
                        WHERE a.wiki_document_id=? AND a.status='READY'
                          AND r.resource_type='ASDM-TOOL' AND r.availability_status='ACTIVE'
                    )
                    """,Boolean.class,wiki,wiki);
            if (!java.util.Objects.equals(previous,current)) {
                db.update("UPDATE wiki_document SET external_platform_active=? WHERE id=?",current,wiki);
                events.publishEvent(new com.company.skillplatform.knowledge.application.WikiKnowledgeChangedEvent(
                        wiki,com.company.skillplatform.knowledge.application.WikiKnowledgeChangedEvent.Operation.UPSERT));
            }
        }
        metadata.enqueueForResource(resource);
    }

    private List<Long> targets(long resource, String types) {
        return db.queryForList("""
                SELECT DISTINCT i.target_id FROM external_import_record i
                JOIN external_resource_version v ON v.id=i.resource_version_id
                WHERE v.resource_id=? AND i.result='SUCCESS' AND i.target_id IS NOT NULL AND i.target_type IN (
                """ + types + ") ORDER BY i.target_id", Long.class, resource);
    }
}
