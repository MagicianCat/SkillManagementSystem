package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import static com.company.skillplatform.external.ExternalAutoPublishQueue.limit;
import static com.company.skillplatform.external.ExternalAutoPublishQueue.number;

@Service
class ExternalRoleUpdateBatches {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ExternalAutoPublishQueue queue;
    private final boolean cardEnabled;
    private final int quietSeconds;
    private final int maxSeconds;
    private final int requestLease;
    private final int details;

    ExternalRoleUpdateBatches(JdbcTemplate db, TransactionTemplate tx, ExternalAutoPublishQueue queue,
            @Value("${integration.external.role-update-card.enabled:true}") boolean cardEnabled,
            @Value("${integration.external.role-update-card.quiet-seconds:10}") int quietSeconds,
            @Value("${integration.external.role-update-card.max-window-seconds:30}") int maxSeconds,
            @Value("${integration.external.receive.lease-seconds:600}") int requestLease,
            @Value("${integration.external.role-update-card.max-details:10}") int details) {
        this.db = db;
        this.tx = tx;
        this.queue = queue;
        this.cardEnabled = cardEnabled;
        this.quietSeconds = quietSeconds;
        this.maxSeconds = maxSeconds;
        this.requestLease = requestLease;
        this.details = details;
    }

    long admit(ExternalResourceService.PushRequest request, String requestId, boolean roleChanged) {
        return tx.execute(status -> {
            var role = db.queryForMap("""
                    SELECT * FROM external_role WHERE source_system=? AND external_role_id=? FOR UPDATE
                    """, request.sourceSystem(), request.role().roleId());
            long roleId = number(role, "id");
            var open = db.query("""
                    SELECT id FROM external_role_update_batch WHERE role_id=? AND status='OPEN'
                      AND last_admitted_at>TIMESTAMPADD(SECOND,-?,NOW(3)) AND opened_at>TIMESTAMPADD(SECOND,-?,NOW(3))
                    ORDER BY id DESC LIMIT 1 FOR UPDATE
                    """, (rs, n) -> rs.getLong(1), roleId, quietSeconds, maxSeconds);
            long batchId = open.isEmpty() ? createBatch(role, roleChanged, "OPEN") : open.get(0);
            if (!open.isEmpty()) db.update("""
                    UPDATE external_role_update_batch SET last_admitted_at=NOW(3),role_name=?,role_status=?,
                      role_changed=(role_changed OR ?) WHERE id=?
                    """, role.get("role_name"), role.get("status"), roleChanged, batchId);
            long row = register(batchId, requestId);
            for (int i = 0; i < request.resources().size(); i++) {
                var input = request.resources().get(i);
                db.update("""
                        INSERT INTO external_role_update_item(request_row_id,ordinal,external_resource_id,name,resource_type,external_version)
                        VALUES(?,?,?,?,?,?)
                        """, row, i, input == null ? null : limit(input.resourceId(),255),
                        input == null ? null : limit(input.resourceName(),512),
                        input == null ? null : limit(input.resourceType(),16), input == null ? null : limit(input.version(),128));
            }
            return row;
        });
    }

    private long createBatch(Map<String,Object> role, boolean changed, String status) {
        db.update("""
                INSERT INTO external_role_update_batch(role_id,source_system,external_role_id,role_name,role_status,
                  role_changed,status,sealed_at) VALUES(?,?,?,?,?,?,?,IF(?='SEALED',NOW(3),NULL))
                """, role.get("id"), role.get("source_system"), role.get("external_role_id"), role.get("role_name"),
                role.get("status"), changed, status, status);
        return db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private long register(long batch, String requestId) {
        db.update("INSERT INTO external_role_update_request(batch_id,request_id,expires_at) VALUES(?,?,TIMESTAMPADD(SECOND,?,NOW(3)))",
                batch, limit(Objects.toString(requestId, UUID.randomUUID().toString()),128), requestLease);
        return db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    void keepRequest(long row) {
        if (db.update("""
                UPDATE external_role_update_request SET expires_at=TIMESTAMPADD(SECOND,?,NOW(3))
                WHERE id=? AND completed_at IS NULL AND expires_at>NOW(3)
                """, requestLease, row) != 1) throw new IllegalStateException("External receive lease expired");
    }

    void received(long row, int index, String status, String type, String previousType, long version, Long job) {
        keepRequest(row);
        if (db.update("""
                UPDATE external_role_update_item SET receive_status=?,resource_type=?,previous_type=?,version_id=?,job_id=?
                WHERE request_row_id=? AND ordinal=? AND receive_status='PENDING'
                """, status, type, previousType, version, "UNCHANGED".equals(status) ? null : job, row, index) != 1)
            throw new IllegalStateException("External receive result was already finalized");
    }

    void failed(long row, int index, String code, String message) {
        db.update("""
                UPDATE external_role_update_item SET receive_status='FAILED',error_code=?,error_message=?
                WHERE request_row_id=? AND ordinal=? AND receive_status='PENDING'
                """, code, limit(message,2048),row,index);
    }

    void completeRequest(long row) {
        db.update("""
                UPDATE external_role_update_request q SET completed_at=NOW(3) WHERE id=? AND completed_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM external_role_update_item i WHERE i.request_row_id=q.id AND i.receive_status='PENDING')
                """, row);
    }

    void beforeRetry(Map<String,Object> job, long operator) {
        long jobId = number(job,"id");
        db.update("""
                INSERT INTO external_auto_publish_attempt(job_id,retry_epoch,operator_id,status)
                VALUES(?,? ,?,'MANUAL_RETRY')
                """, jobId, number(job,"retry_epoch")+1, operator);
        var pending = db.query("""
                SELECT b.id FROM external_role_update_item i JOIN external_role_update_request q ON q.id=i.request_row_id
                JOIN external_role_update_batch b ON b.id=q.batch_id WHERE i.job_id=? AND b.status IN ('OPEN','SEALED')
                ORDER BY b.id FOR UPDATE OF b
                """, (rs,n)->rs.getLong(1), jobId);
        if (!pending.isEmpty()) return;
        appendCompensation(job,"RETRY",number(job,"retry_epoch")+1);
    }

    void recordCompensation(Map<String,Object> job,long operator) {
        db.update("INSERT INTO external_auto_publish_attempt(job_id,retry_epoch,operator_id,status) VALUES(?,0,?,'COMPENSATION')",
                job.get("id"),operator);
        appendCompensation(job,"COMPENSATE",0);
    }

    private void appendCompensation(Map<String,Object> job,String kind,long epoch) {
        long jobId=number(job,"id");
        long batch = createBatch(db.queryForMap("SELECT * FROM external_role WHERE id=?", job.get("trigger_role_id")), false, "SEALED");
        long row = register(batch, "auto-compensation-"+jobId+"-"+epoch);
        var snapshot = queue.snapshot(job);
        db.update("""
                INSERT INTO external_role_update_item(request_row_id,ordinal,external_resource_id,name,resource_type,
                  external_version,receive_status,version_id,job_id) VALUES(?,0,?,?,?,?,?,?,?)
                """, row, job.get("source_resource_id"), snapshot.name(), job.get("resource_type"),
                snapshot.versionLabel(),kind,job.get("version_id"),jobId);
        completeRequest(row);
    }

    void recordSpecialized(long version, Long roleId, String requestId, String errorCode, String errorMessage) {
        if (!queue.enabled()) return;
        tx.executeWithoutResult(status -> {
            var sources=db.queryForList("""
                    SELECT er.*,r.external_resource_id,r.name,v.external_version
                    FROM external_resource_version v JOIN external_resource r ON r.id=v.resource_id
                    JOIN external_role_resource rr ON rr.resource_id=r.id JOIN external_role er ON er.id=rr.role_id
                    WHERE v.id=? AND v.resource_type='ASDM-TOOL' AND (? IS NULL OR er.id=?)
                    ORDER BY er.status='ACTIVE' DESC,er.id LIMIT 1
                    """,version,roleId,roleId);
            if (sources.isEmpty()) return;
            var source=sources.get(0);
            if (!queue.enabledFor((String)source.get("source_system"))) return;
            long batch=createBatch(source,false,"SEALED");
            long row=register(batch,requestId);
            db.update("""
                    INSERT INTO external_role_update_item(request_row_id,ordinal,external_resource_id,name,resource_type,
                      external_version,receive_status,version_id,error_code,error_message)
                    VALUES(?,0,?,?,'ASDM-TOOL',?,?,?,?,?)
                    """,row,source.get("external_resource_id"),source.get("name"),source.get("external_version"),
                    errorCode==null?"SPECIALIZED":"SPECIALIZED_FAILED",version,errorCode,limit(errorMessage,2048));
            completeRequest(row);
        });
    }

    @Scheduled(fixedDelayString="${integration.external.role-update-card.poll-ms:3000}")
    public void poll() {
        db.update("""
                UPDATE external_role_update_batch SET status='SEALED',sealed_at=NOW(3) WHERE status='OPEN'
                  AND (last_admitted_at<=TIMESTAMPADD(SECOND,-?,NOW(3)) OR opened_at<=TIMESTAMPADD(SECOND,-?,NOW(3)))
                """, quietSeconds,maxSeconds);
        tx.executeWithoutResult(status -> {
            var expired = db.query("""
                    SELECT id FROM external_role_update_request WHERE completed_at IS NULL AND expires_at<=NOW(3)
                    ORDER BY id LIMIT 50 FOR UPDATE SKIP LOCKED
                    """, (rs,n)->rs.getLong(1));
            for (long row : expired) {
                db.update("""
                        UPDATE external_role_update_item SET receive_status='FAILED',error_code='RECEIVE_INTERRUPTED',
                          error_message='接收中断，请从来源平台重推' WHERE request_row_id=? AND receive_status='PENDING'
                        """, row);
                completeRequest(row);
            }
        });
        var ready = db.query("""
                SELECT b.id FROM external_role_update_batch b WHERE b.status='SEALED'
                  AND NOT EXISTS (SELECT 1 FROM external_role_update_request q WHERE q.batch_id=b.id AND q.completed_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM external_role_update_request q JOIN external_role_update_item i ON i.request_row_id=q.id
                    JOIN external_auto_publish_job j ON j.id=i.job_id WHERE q.batch_id=b.id AND j.status IN
                """ + ExternalAutoPublishQueue.ACTIVE + ") ORDER BY b.id LIMIT 20", (rs,n)->rs.getLong(1));
        for (long id : ready) tx.executeWithoutResult(status -> freeze(id));
    }

    private void freeze(long id) {
        var batch = db.queryForMap("SELECT * FROM external_role_update_batch WHERE id=? FOR UPDATE",id);
        if (!"SEALED".equals(batch.get("status"))) return;
        var snapshots = db.queryForList("""
                SELECT s.* FROM external_role_resource_snapshot s JOIN external_role_update_request q ON q.id=s.batch_request_id
                WHERE q.batch_id=? ORDER BY s.id
                """,id);
        if (snapshots.stream().anyMatch(row -> "RECEIVING".equals(row.get("status")))) return;
        var applied=snapshots.stream().filter(row -> "APPLIED".equals(row.get("status"))).toList();
        long added=applied.stream().mapToLong(row -> number(row,"added_count")).sum();
        long restored=applied.stream().mapToLong(row -> number(row,"reactivated_count")).sum();
        long removed=applied.stream().mapToLong(row -> number(row,"inactivated_count")).sum();
        var rows = items(id);
        if (rows.stream().anyMatch(r -> "PENDING".equals(r.get("receiveStatus")) ||
                List.of("PENDING","RUNNING","RETRY_WAIT").contains(Objects.toString(r.get("publishStatus"),"")))) return;
        var changed = rows.stream().filter(r -> !"UNCHANGED".equals(r.get("receiveStatus"))).toList();
        if (changed.isEmpty() && added+restored+removed==0 && !Boolean.TRUE.equals(batch.get("role_changed"))) {
            db.update("UPDATE external_role_update_batch SET status='SKIPPED',completed_at=NOW(3) WHERE id=?", id);
            return;
        }
        Map<String,Map<String,Object>> latest = new LinkedHashMap<>();
        for (var row : changed) {
            var key = Objects.toString(row.get("externalResourceId"),row.get("requestRowId")+":"+row.get("ordinal"));
            if (!List.of("FAILED","SPECIALIZED_FAILED").contains(row.get("receiveStatus")) || !latest.containsKey(key)) latest.put(key,row);
        }
        var failures = changed.stream().filter(ExternalRoleUpdateBatches::hasFailure).toList();
        var display = new ArrayList<Map<String,Object>>(failures);
        for (var row : latest.values()) if (!display.contains(row)) display.add(row);
        Map<String,Long> counts = new LinkedHashMap<>();
        for (var row : latest.values()) counts.merge(Objects.toString(row.get("type"),"UNKNOWN"),1L,Long::sum);
        for (var row : display) {
            if (row.get("jobId") != null && hasFailure(row))
                row.put("failedItems",db.queryForList("""
                        SELECT entry_path AS path,error_code AS errorCode,error_message AS errorMessage
                        FROM external_auto_publish_item WHERE job_id=? AND status='FAILED' ORDER BY item_key LIMIT 3
                        """,row.get("jobId")));
        }
        long failedResources=latest.values().stream().filter(ExternalRoleUpdateBatches::hasFailure).count();
        String outcome=failedResources==latest.size() && !latest.isEmpty() && latest.values().stream()
                .noneMatch(row->"PARTIAL".equals(row.get("publishStatus"))) ? "FAILED"
                : failures.isEmpty() ? "SUCCEEDED" : "PARTIAL";
        if (failures.isEmpty() && !latest.isEmpty() && latest.values().stream()
                .allMatch(row->"SUPERSEDED".equals(row.get("publishStatus")))) outcome="SUPERSEDED";
        Map<String,Object> summary = new LinkedHashMap<>(Map.of("batchId",id,"total",latest.size(),"failures",failures.size(),
                "failedResources",failedResources,"outcome",outcome,"counts",counts,
                "details",display.stream().limit(details).toList(),"roleChanged",Boolean.TRUE.equals(batch.get("role_changed")),
                "remaining",Math.max(0,display.size()-details)));
        summary.put("associationAdded",added);
        summary.put("associationRestored",restored);
        summary.put("associationRemoved",removed);
        summary.put("contentUpdated",rows.stream().filter(row -> "UPDATED".equals(row.get("receiveStatus"))).count());
        summary.put("contentUnchanged",rows.stream().filter(row -> "UNCHANGED".equals(row.get("receiveStatus"))).count());
        db.update("UPDATE external_role_update_batch SET status='READY',summary_json=?,completed_at=NOW(3) WHERE id=?",
                queue.encode(Map.of("overview",summary,"items",rows)),id);
        if (cardEnabled) db.update("""
                INSERT INTO external_role_card_event(role_id,source_system,external_role_id,role_name,role_status,request_id,
                  change_summary_json,resource_snapshot_json,expires_at,update_batch_id)
                VALUES(?,?,?,?,?,?,?,JSON_OBJECT('updateBatchId',?),TIMESTAMPADD(DAY,14,NOW(3)),?)
                """,batch.get("role_id"),batch.get("source_system"),batch.get("external_role_id"),batch.get("role_name"),
                batch.get("role_status"),"update-batch:"+id,queue.encode(summary),id,id);
    }

    private static boolean hasFailure(Map<String,Object> row) {
        return List.of("FAILED","SPECIALIZED_FAILED").contains(row.get("receiveStatus")) ||
                List.of("FAILED","PARTIAL").contains(Objects.toString(row.get("publishStatus"),""));
    }

    List<Map<String,Object>> items(long id) {
        return db.queryForList("""
                SELECT q.id AS requestRowId,q.request_id AS requestId,i.ordinal,
                  i.external_resource_id AS externalResourceId,i.name,i.resource_type AS type,i.previous_type AS previousType,
                  i.external_version AS version,i.receive_status AS receiveStatus,i.version_id AS versionId,i.job_id AS jobId,
                  j.generation,j.status AS publishStatus,j.success_count AS successCount,j.failure_count AS failureCount,
                  COALESCE(i.error_code,j.last_error_code) AS errorCode,
                  COALESCE(i.error_message,j.last_error_message) AS errorMessage
                FROM external_role_update_request q JOIN external_role_update_item i ON i.request_row_id=q.id
                LEFT JOIN external_auto_publish_job j ON j.id=i.job_id WHERE q.batch_id=? ORDER BY q.id,i.ordinal
                """,id);
    }

    Map<String,Object> detail(long id) {
        var batch = db.queryForList("SELECT * FROM external_role_update_batch WHERE id=?",id).stream().findFirst()
                .orElseThrow(() -> new BusinessException("EXTERNAL_BATCH_NOT_FOUND","外部资源更新批次不存在",HttpStatus.NOT_FOUND));
        Object stored=batch.remove("summary_json");
        Map<String,Object> frozen=stored==null ? Map.of() : queue.decode(String.valueOf(stored));
        return Map.of("batch",batch,"summary",frozen.getOrDefault("overview",Map.of()),
                "items",frozen.containsKey("items")?frozen.get("items"):items(id),"deliveries",db.queryForList("""
                SELECT d.id,d.recipient_user_id,d.status,d.attempt_count,d.last_error,d.sent_at
                FROM external_role_card_event e JOIN external_role_card_delivery d ON d.event_id=e.id
                WHERE e.update_batch_id=? ORDER BY d.id
                """,id));
    }
}
