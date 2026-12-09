package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ExternalAutoPublishQueue {
    static final String ACTIVE = "('PENDING','RUNNING','RETRY_WAIT')";
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final boolean enabled;
    private final boolean knowledgeEnabled;
    private final boolean typeChange;
    private final java.util.Set<String> sourceScope;
    private final int capacity;
    private final int sourceCapacity;

    ExternalAutoPublishQueue(JdbcTemplate db, TransactionTemplate transactions, ObjectMapper json,
            @Value("${integration.external.auto-publish.enabled:true}") boolean enabled,
            @Value("${knowledge.enabled:true}") boolean knowledgeEnabled,
            @Value("${integration.external.type-change.enabled:true}") boolean typeChange,
            @Value("${integration.external.auto-publish.source-systems:}") String sourceScope,
            @Value("${integration.external.auto-publish.queue-high-watermark:5000}") int capacity,
            @Value("${integration.external.auto-publish.source-high-watermark:1000}") int sourceCapacity) {
        this.db = db;
        this.transactions = new TransactionTemplate(transactions.getTransactionManager());
        this.transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
        this.enabled = enabled;
        this.knowledgeEnabled = knowledgeEnabled;
        this.typeChange = typeChange;
        this.sourceScope = java.util.Arrays.stream(sourceScope.split(",")).map(String::trim)
                .filter(value->!value.isEmpty()).collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.capacity = capacity;
        this.sourceCapacity = sourceCapacity;
    }

    boolean enabled() { return enabled; }
    boolean typeChangeEnabled() { return typeChange; }

    boolean enabledFor(String source) { return enabled && (sourceScope.isEmpty() || sourceScope.contains(source)); }

    void requireLegacyMode(String source) {
        int pending=db.queryForObject("SELECT COUNT(*) FROM external_auto_publish_job WHERE source_system=? AND status IN "+ACTIVE,
                Integer.class,source);
        if (enabledFor(source) || pending>0) throw new BusinessException("AUTO_PUBLICATION_ENABLED", "外部资源已启用自动发布，请查看自动发布结果", HttpStatus.CONFLICT);
    }

    Long changed(long resource, long version, long role, String requestId, String source,
            ExternalResourceService.ResourceInput input, String type, DevelopmentStageCatalogService.ResolvedStage stage, String hash) {
        db.update("UPDATE external_auto_publish_job SET status='SUPERSEDED',finished_at=NOW(3),lease_until=NULL WHERE resource_id=? AND status IN " + ACTIVE, resource);
        db.update("UPDATE external_auto_publish_attempt a JOIN external_auto_publish_job j ON j.id=a.job_id"
                +" SET a.status='SUPERSEDED',a.finished_at=NOW(3) WHERE j.resource_id=? AND j.status='SUPERSEDED' AND a.status='RUNNING'",resource);
        db.update("UPDATE external_auto_publish_item i JOIN external_auto_publish_job j ON j.id=i.job_id"
                +" SET i.status='SUPERSEDED' WHERE j.resource_id=? AND j.status='SUPERSEDED' AND i.status IN ('PENDING','RETRY_WAIT')",resource);
        if (!enabledFor(source) || !publishes(type)) return null;
        long generation = db.queryForObject("SELECT desired_generation FROM external_resource WHERE id=?", Long.class, resource);
        reserve(source);
        Snapshot snapshot = new Snapshot(input.resourceName(), input.description(), stage.developmentStage(),
                stage.subStageKey(), hash, input.version(), input.developmentStage()!=null || input.subStageKey()!=null);
        return insert(resource, version, generation, type, source, input.resourceId(), role, requestId, snapshot);
    }

    Long currentJob(long resource) {
        return db.query("""
                SELECT j.id FROM external_auto_publish_job j JOIN external_resource r
                  ON r.id=j.resource_id AND r.desired_generation=j.generation WHERE r.id=?
                """, (rs, row) -> rs.getLong(1), resource).stream().findFirst().orElse(null);
    }

    private void reserve(String source) {
        db.queryForObject("SELECT id FROM external_auto_publish_gate WHERE id=1 FOR UPDATE", Integer.class);
        int size = db.queryForObject("SELECT COUNT(*) FROM external_auto_publish_job WHERE status IN " + ACTIVE, Integer.class);
        int sourceSize = db.queryForObject("SELECT COUNT(*) FROM external_auto_publish_job WHERE source_system=? AND status IN " + ACTIVE, Integer.class, source);
        if (size >= capacity || sourceSize >= sourceCapacity) throw new QueueFull();
    }

    private long insert(long resource, long version, long generation, String type, String source,
            String externalId, long role, String requestId, Snapshot snapshot) {
        db.update("""
                INSERT INTO external_auto_publish_job(resource_id,version_id,generation,resource_type,
                  source_system,source_resource_id,trigger_role_id,request_id,snapshot_json)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, resource, version, generation, type, source, externalId, role,
                limit(requestId == null ? "external-integration" : requestId, 128), encode(snapshot));
        return db.queryForObject("SELECT id FROM external_auto_publish_job WHERE resource_id=? AND generation=?",
                Long.class, resource, generation);
    }

    Map<String,Object> job(long id) {
        return db.queryForList("SELECT * FROM external_auto_publish_job WHERE id=?", id).stream().findFirst()
                .orElseThrow(() -> new BusinessException("AUTO_JOB_NOT_FOUND", "自动发布任务不存在", HttpStatus.NOT_FOUND));
    }

    Map<String,Object> detail(long id) {
        var task=job(id);
        var resource=db.queryForMap("SELECT desired_generation,current_version_id,resource_type FROM external_resource WHERE id=?",task.get("resource_id"));
        return Map.of("job",task,"current",sameGeneration(resource,task),"items",db.queryForList("""
                SELECT i.*,CASE WHEN i.entry_path IS NULL OR i.status<>'SUCCEEDED' THEN NULL
                  WHEN NOT ? THEN 'INDEX_DISABLED' WHEN s.status='SUCCEEDED' THEN 'INDEXED'
                  WHEN s.status='EXHAUSTED' THEN 'INDEX_FAILED' ELSE 'INDEX_PENDING' END AS indexStatus
                FROM external_auto_publish_item i LEFT JOIN ops_index_state s ON s.document_id=i.target_id AND i.entry_path IS NOT NULL
                WHERE i.job_id=? ORDER BY i.item_key
                """,knowledgeEnabled,id),
                "attempts", db.queryForList("SELECT * FROM external_auto_publish_attempt WHERE job_id=? ORDER BY id", id));
    }

    void requireHumanSuperAdmin(long actor) {
        int count=db.queryForObject("""
                SELECT COUNT(*) FROM iam_user u JOIN iam_user_role ur ON ur.user_id=u.id JOIN iam_role r ON r.id=ur.role_id
                WHERE u.id=? AND u.status='ACTIVE' AND u.identity_provider<>'SYSTEM' AND r.role_key='ADMIN' AND r.status='ACTIVE'
                """,Integer.class,actor);
        if (count==0) throw new org.springframework.security.access.AccessDeniedException("Active super administrator required");
    }

    void retry(long id, long operator, ExternalRoleUpdateBatches batches) {
        requireHumanSuperAdmin(operator);
        transactions.executeWithoutResult(tx -> {
            var previous = job(id);
            long resource = number(previous, "resource_id");
            var current = lockResource(resource);
            var failed = job(id);
            if (!"ACTIVE".equals(current.get("availability_status")) || !sameGeneration(current, failed) || !List.of("FAILED","PARTIAL").contains(failed.get("status")))
                throw new BusinessException("AUTO_JOB_RETRY_CONFLICT", "只能重试当前代次中失败或部分失败的任务", HttpStatus.CONFLICT);
            try { reserve((String)failed.get("source_system")); }
            catch (QueueFull ex) { throw new BusinessException("PUBLISH_QUEUE_FULL", "自动发布队列繁忙，请稍后重试", HttpStatus.TOO_MANY_REQUESTS); }
            batches.beforeRetry(failed, operator);
            db.update("""
                    UPDATE external_auto_publish_job SET status='PENDING', attempt_count=0,retry_epoch=retry_epoch+1,
                      next_attempt_at=NOW(3),finished_at=NULL,last_error_code=NULL,last_error_message=NULL WHERE id=?
                    """, id);
            db.update("UPDATE external_auto_publish_item SET status='PENDING' WHERE job_id=? AND status<>'SUCCEEDED'", id);
        });
    }

    List<Map<String,Object>> compensationPlan(String source,int size) {
        return db.queryForList("""
                SELECT r.id,r.source_system AS sourceSystem,r.external_resource_id AS resourceId,r.resource_type AS type,
                  r.name,r.desired_generation AS generation,v.id AS versionId,
                  EXISTS (SELECT 1 FROM external_import_record i WHERE i.resource_version_id=v.id
                    AND i.result='SUCCESS') AS hasImportHistory,
                  EXISTS (SELECT 1 FROM external_role_resource rr JOIN external_role er ON er.id=rr.role_id
                    WHERE rr.resource_id=r.id AND rr.status='ACTIVE' AND er.status='ACTIVE') AS hasActiveRole
                FROM external_resource r JOIN external_resource_version v ON v.id=r.current_version_id
                WHERE r.source_system=? AND r.availability_status='ACTIVE' AND r.resource_type IN ('SKILL','DOCUMENT','ASDM-TOOL') AND v.storage_status='AVAILABLE'
                  AND NOT EXISTS (SELECT 1 FROM external_auto_publish_job j WHERE j.resource_id=r.id AND j.generation=r.desired_generation)
                ORDER BY r.id LIMIT ?
                """,source,Math.max(1,Math.min(size,100)));
    }

    List<Long> compensate(String source,List<Long> resourceIds,long operator,ExternalRoleUpdateBatches batches) {
        requireHumanSuperAdmin(operator);
        if (source==null || source.isBlank() || resourceIds==null || resourceIds.isEmpty() || resourceIds.size()>100 || resourceIds.stream().anyMatch(java.util.Objects::isNull))
            throw new BusinessException("EXTERNAL_COMPENSATION_INVALID","请明确选择来源和 1 至 100 个资源",HttpStatus.BAD_REQUEST);
        if (!enabledFor(source)) throw new BusinessException("AUTO_PUBLICATION_DISABLED","请启用自动发布后提交补偿",HttpStatus.CONFLICT);
        return transactions.execute(tx -> {
            List<Long> jobs = new java.util.ArrayList<>();
            for (Long resource : resourceIds.stream().distinct().sorted().toList()) {
                var current = db.queryForList("SELECT * FROM external_resource WHERE id=? AND source_system=? FOR UPDATE",resource,source)
                        .stream().findFirst().orElseThrow(() -> new BusinessException("EXTERNAL_COMPENSATION_INVALID","资源不属于所选来源",HttpStatus.BAD_REQUEST));
                String type=(String)current.get("resource_type");
                if (!publishes(type) || current.get("current_version_id")==null || currentJob(resource)!=null)
                    throw new BusinessException("EXTERNAL_COMPENSATION_CONFLICT","资源已存在当前代次任务或无需补发",HttpStatus.CONFLICT);
                long version=number(current,"current_version_id");
                var role=db.query("""
                        SELECT er.id FROM external_role_resource rr JOIN external_role er ON er.id=rr.role_id
                        WHERE rr.resource_id=? AND rr.status='ACTIVE' AND er.status='ACTIVE' ORDER BY er.id LIMIT 1
                        """,(rs,n)->rs.getLong(1),resource).stream().findFirst()
                        .orElseThrow(() -> new BusinessException("EXTERNAL_COMPENSATION_CONFLICT","资源没有启用的来源角色",HttpStatus.CONFLICT));
                var stored=db.queryForMap("SELECT sha256,external_version FROM external_resource_version WHERE id=? AND storage_status='AVAILABLE'",version);
                try { reserve(source); }
                catch (QueueFull ex) { throw new BusinessException("PUBLISH_QUEUE_FULL","自动发布队列繁忙，请稍后重试",HttpStatus.TOO_MANY_REQUESTS); }
                Snapshot snapshot=new Snapshot((String)current.get("name"),(String)current.get("description"),
                        (String)current.get("development_stage"),(String)current.get("sub_stage_key"),
                        (String)stored.get("sha256"),(String)stored.get("external_version"),false);
                long id=insert(resource,version,number(current,"desired_generation"),type,source,
                        (String)current.get("external_resource_id"),role,"external-compensation-"+resource,snapshot);
                batches.recordCompensation(job(id),operator);
                jobs.add(id);
            }
            return List.copyOf(jobs);
        });
    }

    boolean reconcileMembership(Map<String,Object> current,boolean republishDocument) {
        String source=(String)current.get("source_system");
        String type=(String)current.get("resource_type");
        if (!"ACTIVE".equals(current.get("availability_status")) || !enabledFor(source)
                || !publishes(type) || current.get("current_version_id")==null) return true;
        long resource=number(current,"id");
        long generation=number(current,"desired_generation");
        Long currentId=currentJob(resource);
        if (currentId!=null) {
            String status=(String)job(currentId).get("status");
            if ("RUNNING".equals(status)) return false;
            if (List.of("PENDING","RETRY_WAIT").contains(status)) return true;
        }
        boolean published=current.get("published_generation") instanceof Number value && value.longValue()==generation;
        if (published && !(republishDocument && "DOCUMENT".equals(type))) return true;
        long version=number(current,"current_version_id");
        var roles=db.queryForList("""
                SELECT er.id FROM external_role_resource rr JOIN external_role er ON er.id=rr.role_id
                WHERE rr.resource_id=? AND rr.status='ACTIVE' AND er.status='ACTIVE' ORDER BY er.id LIMIT 1
                """,Long.class,resource);
        if (roles.isEmpty()) return true;
        var stored=db.queryForMap("SELECT sha256,external_version FROM external_resource_version WHERE id=?",version);
        reserve(source);
        if (currentId!=null) {
            db.update("UPDATE external_resource SET desired_generation=desired_generation+1 WHERE id=?",resource);
            generation++;
        }
        var snapshot=new Snapshot((String)current.get("name"),(String)current.get("description"),
                (String)current.get("development_stage"),(String)current.get("sub_stage_key"),
                (String)stored.get("sha256"),(String)stored.get("external_version"),false);
        insert(resource,version,generation,type,source,(String)current.get("external_resource_id"),roles.get(0),
                "external-membership-"+resource+"-"+generation,snapshot);
        return true;
    }

    Map<String,Object> lockResource(long resource) {
        return db.queryForMap("SELECT * FROM external_resource WHERE id=? FOR UPDATE", resource);
    }

    Snapshot snapshot(Map<String,Object> job) {
        try { return json.readValue(String.valueOf(job.get("snapshot_json")), Snapshot.class); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Invalid external task snapshot", ex); }
    }

    Map<String,Object> decode(String value) {
        try { return json.readValue(value,new com.fasterxml.jackson.core.type.TypeReference<>(){}); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Invalid external result data", ex); }
    }

    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Cannot encode external task data", ex); }
    }

    static boolean publishes(String type) { return "SKILL".equals(type) || "DOCUMENT".equals(type) || "ASDM-TOOL".equals(type); }
    static long number(Map<String,Object> row, String key) { return ((Number)row.get(key)).longValue(); }
    static String limit(String value, int size) {
        if (value == null) return null;
        return value.substring(0, value.offsetByCodePoints(0, Math.min(value.codePointCount(0, value.length()), size)));
    }

    static boolean sameGeneration(Map<String,Object> resource, Map<String,Object> job) {
        return number(resource,"desired_generation") == number(job,"generation")
                && number(resource,"current_version_id") == number(job,"version_id")
                && resource.get("resource_type").equals(job.get("resource_type"));
    }

    record Snapshot(String name, String description, String stage, String subStage, String hash, String versionLabel, boolean categoryProvided) {}
    static final class QueueFull extends RuntimeException {}
}
