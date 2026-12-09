package com.company.skillplatform.external;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import static com.company.skillplatform.external.ExternalAutoPublishQueue.number;

@Service
class ExternalRoleResourceSnapshotService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ExternalRoleResourceSnapshotService.class);
    private final io.micrometer.core.instrument.MeterRegistry metrics;

    record Snapshot(long id, long role, long generation) {}

    private final JdbcTemplate db;
    private final ExternalResourceAvailabilityService availability;
    private final org.springframework.transaction.support.TransactionTemplate transactions;

    ExternalRoleResourceSnapshotService(JdbcTemplate db, ExternalResourceAvailabilityService availability,
            org.springframework.transaction.PlatformTransactionManager manager, io.micrometer.core.instrument.MeterRegistry metrics) {
        this.db = db;
        this.metrics = metrics;
        this.availability = availability;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(manager);
        this.transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    Snapshot begin(ExternalResourceService.PushRequest request, String requestId, Long batchRequest,
            boolean roleChanged) {
        long role = db.queryForObject("SELECT id FROM external_role WHERE source_system=? AND external_role_id=?",
                Long.class, request.sourceSystem(), request.role().roleId());
        db.update("UPDATE external_role SET resource_snapshot_generation=resource_snapshot_generation+1 WHERE id=?", role);
        long generation = generation(role);
        db.update("""
                INSERT INTO external_role_resource_snapshot(role_id,generation,request_id,expected_count,batch_request_id)
                VALUES(?,?,?,?,?)
                """, role, generation, requestId == null ? "external-integration" : requestId,
                request.resources().size(), batchRequest);
        long id = db.queryForObject("SELECT id FROM external_role_resource_snapshot WHERE role_id=? AND generation=?",
                Long.class, role, generation);
        for (int ordinal=0; ordinal<request.resources().size(); ordinal++) {
            var input = request.resources().get(ordinal);
            db.update("INSERT INTO external_role_resource_snapshot_item(snapshot_id,ordinal,external_resource_id) VALUES(?,?,?)",
                    id, ordinal, input == null ? null : input.resourceId());
        }
        if (roleChanged) {
            for (long resource : db.queryForList("""
                    SELECT resource_id FROM external_role_resource WHERE role_id=? AND status='ACTIVE' ORDER BY resource_id
                    """, Long.class, role)) {
                availability.lock(resource);
                availability.recalculate(resource);
                schedule(resource, isDocument(resource));
            }
        }
        log.info("event=external.snapshot.started snapshotId={} roleId={} generation={} requestId={} source={}",
                id,role,generation,requestId,request.sourceSystem());
        return new Snapshot(id, role, generation);
    }

    boolean current(Snapshot snapshot) {
        db.queryForObject("SELECT id FROM external_role WHERE id=? FOR UPDATE", Long.class, snapshot.role());
        return generation(snapshot.role()) == snapshot.generation() && "RECEIVING".equals(
                db.queryForObject("SELECT status FROM external_role_resource_snapshot WHERE id=?",String.class,snapshot.id()));
    }

    void received(Snapshot snapshot, int ordinal, long version) {
        db.update("""
                UPDATE external_role_resource_snapshot_item i JOIN external_resource_version v ON v.id=?
                SET i.resource_id=v.resource_id,i.resource_type=v.resource_type,i.version_id=v.id,i.receive_status='SUCCEEDED'
                WHERE i.snapshot_id=? AND i.ordinal=?
                """, version, snapshot.id(), ordinal);
    }

    void failed(Snapshot snapshot, int ordinal, String code, String message) {
        db.update("""
                UPDATE external_role_resource_snapshot_item SET receive_status='FAILED',error_code=?,error_message=?
                WHERE snapshot_id=? AND ordinal=?
                """, code, message, snapshot.id(), ordinal);
    }

    boolean complete(Snapshot snapshot) {
        boolean current = current(snapshot);
        var row = db.queryForMap("SELECT * FROM external_role_resource_snapshot WHERE id=? FOR UPDATE", snapshot.id());
        if (!"RECEIVING".equals(row.get("status"))) return false;
        var rows = db.queryForList("""
                SELECT resource_id,receive_status FROM external_role_resource_snapshot_item WHERE snapshot_id=? ORDER BY ordinal
                """, snapshot.id());
        var seen = new TreeSet<Long>();
        int success=0;
        boolean duplicate=false;
        for (var item : rows) {
            if ("SUCCEEDED".equals(item.get("receive_status"))) {
                success++;
                if (!seen.add(number(item,"resource_id"))) duplicate=true;
            }
        }
        long expected = number(row,"expected_count");
        db.update("UPDATE external_role_resource_snapshot SET success_count=?,failure_count=?,completed_at=NOW(3) WHERE id=?",
                success, expected-success, snapshot.id());
        if (!current || success != expected || duplicate) {
            String state=current ? "PARTIAL_FAILED" : "SUPERSEDED";
            db.update("UPDATE external_role_resource_snapshot SET status=? WHERE id=?",state,snapshot.id());
            metrics.counter(current?"external.snapshot.partial_failed":"external.snapshot.superseded").increment();
            log.info("event=external.snapshot.not_applied snapshotId={} roleId={} status={} succeeded={} expected={}",
                    snapshot.id(),snapshot.role(),state,success,expected);
            for (long resource : seen) {
                availability.lock(resource);
                availability.recalculate(resource);
            }
            return false;
        }

        Map<Long,String> previous = new LinkedHashMap<>();
        db.query("SELECT resource_id,status FROM external_role_resource WHERE role_id=? ORDER BY resource_id",
                rs -> { previous.put(rs.getLong(1),rs.getString(2)); }, snapshot.role());
        var removed = new TreeSet<Long>();
        previous.forEach((id,state) -> { if ("ACTIVE".equals(state) && !seen.contains(id)) removed.add(id); });
        var affected = new TreeSet<>(seen);
        affected.addAll(removed);
        for (long resource : affected) availability.lock(resource);

        db.update("""
                INSERT INTO external_role_resource(role_id,resource_id,status,last_seen_snapshot_id,last_seen_at)
                SELECT ?,resource_id,'ACTIVE',?,NOW(3)
                FROM external_role_resource_snapshot_item WHERE snapshot_id=? AND receive_status='SUCCEEDED'
                ON DUPLICATE KEY UPDATE status='ACTIVE',last_seen_snapshot_id=VALUES(last_seen_snapshot_id),
                    last_seen_at=VALUES(last_seen_at),inactive_at=NULL
                """, snapshot.role(), snapshot.id(), snapshot.id());
        db.update("""
                UPDATE external_role_resource SET status='INACTIVE',inactive_at=NOW(3)
                WHERE role_id=? AND status='ACTIVE' AND NOT (last_seen_snapshot_id <=> ?)
                """, snapshot.role(), snapshot.id());

        int added=0, restored=0, unchanged=0;
        boolean changedSkill=false;
        for (long resource : affected) {
            String before=previous.get(resource);
            boolean changed=removed.contains(resource) || !"ACTIVE".equals(before);
            if (!removed.contains(resource)) {
                if (before==null) added++;
                else if (changed) restored++;
                else unchanged++;
            }
            availability.recalculate(resource);
            if (changed) {
                schedule(resource,isDocument(resource));
                changedSkill |= "SKILL".equals(type(resource));
            }
        }
        if (changedSkill) {
            for (long document : db.queryForList("""
                    SELECT r.id FROM external_resource r JOIN external_role_resource rr ON rr.resource_id=r.id
                    WHERE rr.role_id=? AND rr.status='ACTIVE' AND r.resource_type='DOCUMENT'
                    """, Long.class, snapshot.role())) schedule(document,true);
        }
        String removedIds=removed.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",","[","]"));
        db.update("""
                UPDATE external_role_resource_snapshot SET status='APPLIED',applied_at=NOW(3),
                  added_count=?,reactivated_count=?,inactivated_count=?,unchanged_count=?,
                  summary_json=JSON_OBJECT('removedResourceIds',CAST(? AS JSON)) WHERE id=?
                """, added,restored,removed.size(),unchanged,removedIds,snapshot.id());
        metrics.counter("external.snapshot.applied").increment();
        if (!removed.isEmpty()) metrics.counter("external.snapshot.inactivated").increment(removed.size());
        if (restored>0) metrics.counter("external.snapshot.reactivated").increment(restored);
        log.info(
                "event=external.snapshot.applied snapshotId={} roleId={} generation={} added={} restored={} removed={}",
                snapshot.id(),snapshot.role(),snapshot.generation(),added,restored,removed.size());
        return added+restored+removed.size()>0;
    }

    void schedule(long resource, boolean document) {
        db.update("""
                INSERT INTO external_role_membership_republish_job(resource_id,republish_document)
                VALUES(?,?) ON DUPLICATE KEY UPDATE republish_document=republish_document OR VALUES(republish_document),
                    scheduled_at=NOW(3),attempts=0,last_error=NULL
                """,resource,document);
    }

    private String type(long resource) {
        return db.queryForObject("SELECT resource_type FROM external_resource WHERE id=?",String.class,resource);
    }

    private boolean isDocument(long resource) { return "DOCUMENT".equals(type(resource)); }

    private long generation(long role) {
        return db.queryForObject("SELECT resource_snapshot_generation FROM external_role WHERE id=?",Long.class,role);
    }

    @Scheduled(fixedDelay=60000)
    public void expireInterrupted() {
        var stale=db.query("""
                SELECT s.id,s.role_id,s.generation FROM external_role_resource_snapshot s
                LEFT JOIN external_role_update_request q ON q.id=s.batch_request_id
                WHERE s.status='RECEIVING' AND
                  (s.started_at<TIMESTAMPADD(HOUR,-2,NOW(3)) OR
                   (q.completed_at IS NOT NULL AND q.expires_at<NOW(3)))
                ORDER BY s.id LIMIT 50
                """,(rs,n)->new Snapshot(rs.getLong(1),rs.getLong(2),rs.getLong(3)));
        for(var snapshot:stale) transactions.executeWithoutResult(tx -> {
            db.queryForObject("SELECT id FROM external_role WHERE id=? FOR UPDATE",Long.class,snapshot.role());
            int updated=db.update("""
                    UPDATE external_role_resource_snapshot SET status='INTERRUPTED',completed_at=NOW(3)
                    WHERE id=? AND status='RECEIVING'
                    """,snapshot.id());
            if(updated==0)return;
            metrics.counter("external.snapshot.interrupted").increment();
            log.warn("event=external.snapshot.interrupted snapshotId={} roleId={}",snapshot.id(),snapshot.role());
            db.update("""
                    UPDATE external_role_resource_snapshot_item SET receive_status='FAILED',error_code='RECEIVE_INTERRUPTED',
                       error_message='接收中断，请从来源平台重推' WHERE snapshot_id=? AND receive_status='PENDING'
                    """,snapshot.id());
            db.update("""
                    UPDATE external_role_resource_snapshot s SET success_count=(
                      SELECT COUNT(*) FROM external_role_resource_snapshot_item i
                      WHERE i.snapshot_id=s.id AND i.receive_status='SUCCEEDED'
                    ), failure_count=(
                      SELECT COUNT(*) FROM external_role_resource_snapshot_item i
                      WHERE i.snapshot_id=s.id AND i.receive_status='FAILED'
                    ) WHERE s.id=?
                    """,snapshot.id());
            var received=db.queryForList("""
                    SELECT DISTINCT resource_id FROM external_role_resource_snapshot_item
                    WHERE snapshot_id=? AND resource_id IS NOT NULL ORDER BY resource_id
                    """,Long.class,snapshot.id());
            for(long resource:received) {
                availability.lock(resource);
                availability.recalculate(resource);
            }
        });
    }
}
