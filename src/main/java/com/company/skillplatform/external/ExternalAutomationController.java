package com.company.skillplatform.external;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('admin:identity')")
class ExternalAutomationController {
    private final JdbcTemplate db;
    private final ExternalAutoPublishQueue queue;
    private final ExternalRoleUpdateBatches batches;
    private final ExternalResourceAdminService admin;

    ExternalAutomationController(JdbcTemplate db,ExternalAutoPublishQueue queue,ExternalRoleUpdateBatches batches,
            ExternalResourceAdminService admin) {
        this.db=db;this.queue=queue;this.batches=batches;this.admin=admin;
    }

    @org.springframework.beans.factory.annotation.Autowired private ExternalResourceAvailabilityService availability;

    @PostMapping("/external-resources/{id}:reconcile")
    public Map<String,Object> reconcile(@PathVariable long id,@RequestParam(defaultValue="false") boolean republishDocument,
            Authentication auth,jakarta.servlet.http.HttpServletRequest request) {
        long actor=(Long)auth.getPrincipal();
        queue.requireHumanSuperAdmin(actor);
        availability.repair(id,republishDocument,actor,request.getRequestId());
        return Map.of("resourceId",id,"status","ACCEPTED");
    }

    @GetMapping("/external-role-resource-snapshots")
    public List<Map<String,Object>> snapshots(@RequestParam long roleId,@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="30") int size) {
        int limit=Math.max(1,Math.min(size,100));
        return db.queryForList("""
                SELECT * FROM external_role_resource_snapshot
                WHERE role_id=? ORDER BY generation DESC LIMIT ? OFFSET ?
                """,roleId,limit,(long)Math.max(page,0)*limit);
    }

    @GetMapping("/external-role-resource-snapshots/{id}")
    public Map<String,Object> snapshot(@PathVariable long id) {
        var snapshot=db.queryForList("SELECT * FROM external_role_resource_snapshot WHERE id=?",id).stream().findFirst()
                .orElseThrow(() -> new com.company.skillplatform.common.application.BusinessException(
                        "EXTERNAL_SNAPSHOT_NOT_FOUND","角色资源快照不存在",org.springframework.http.HttpStatus.NOT_FOUND));
        return Map.of("snapshot",snapshot,"items",db.queryForList(
                "SELECT * FROM external_role_resource_snapshot_item WHERE snapshot_id=? ORDER BY ordinal",id));
    }

    @GetMapping("/external-auto-publish-jobs")
    public List<Map<String,Object>> jobs(@RequestParam(required=false) String sourceSystem,
            @RequestParam(required=false) Long roleId,@RequestParam(required=false) String type,
            @RequestParam(required=false) String status,@RequestParam(required=false) LocalDateTime from,
            @RequestParam(required=false) LocalDateTime to,@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="30") int size) {
        return page("""
                SELECT j.* FROM external_auto_publish_job j WHERE (? IS NULL OR j.source_system=?)
                  AND (? IS NULL OR EXISTS (SELECT 1 FROM external_role_resource rr WHERE rr.resource_id=j.resource_id AND rr.role_id=?))
                  AND (? IS NULL OR j.resource_type=?) AND (? IS NULL OR j.status=?)
                  AND (? IS NULL OR j.created_at>=?) AND (? IS NULL OR j.created_at<=?) ORDER BY j.id DESC
                """,page,size,sourceSystem,roleId,type,status,from,to);
    }

    @GetMapping("/external-auto-publish-jobs/{id}")
    public Map<String,Object> job(@PathVariable long id) { return queue.detail(id); }

    @PostMapping("/external-auto-publish-jobs/{id}:retry")
    @PreAuthorize("hasAuthority('admin:identity') and hasAuthority('external:resource:skill:publish:direct')")
    public Map<String,Object> retry(@PathVariable long id, Authentication auth) {
        queue.retry(id,(Long)auth.getPrincipal(),batches);
        return queue.detail(id);
    }

    @org.springframework.beans.factory.annotation.Autowired private ExternalAutoPublishHandler publication;

    @PostMapping("/external-resource-versions/{id}/skill:republish")
    @PreAuthorize("hasAuthority('admin:identity') and hasAuthority('external:resource:skill:publish:direct')")
    public ExternalResourceAdminService.SkillImportResult republishSkill(@PathVariable long id, Authentication auth,
            jakarta.servlet.http.HttpServletRequest request) {
        long actor=(Long)auth.getPrincipal();
        queue.requireHumanSuperAdmin(actor);
        return publication.publishSkillManually(id,actor,request.getRequestId());
    }

    @GetMapping("/external-auto-publish-failures")
    public List<Map<String,Object>> failures(@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="30") int size) {
        int limit=Math.max(1,Math.min(size,100));
        return db.queryForList("""
                SELECT * FROM (
                  SELECT 'RECEIVE' AS phase,b.id AS batchId,q.request_id AS requestId,i.external_resource_id AS resourceId,
                    NULL AS jobId,i.error_code AS errorCode,i.error_message AS errorMessage,b.opened_at AS eventTime
                  FROM external_role_update_item i JOIN external_role_update_request q ON q.id=i.request_row_id
                  JOIN external_role_update_batch b ON b.id=q.batch_id WHERE i.receive_status='FAILED'
                  UNION ALL
                  SELECT 'PUBLISH',NULL,j.request_id,j.source_resource_id,j.id,a.error_code,a.error_message,a.finished_at
                  FROM external_auto_publish_attempt a JOIN external_auto_publish_job j ON j.id=a.job_id
                  WHERE a.status IN ('FAILED','PARTIAL')
                ) failures ORDER BY eventTime DESC,jobId DESC LIMIT ? OFFSET ?
                """,limit,(long)Math.max(page,0)*limit);
    }

    @GetMapping("/external-role-update-batches")
    public List<Map<String,Object>> batches(@RequestParam(required=false) String sourceSystem,
            @RequestParam(required=false) Long roleId,@RequestParam(required=false) String status,
            @RequestParam(required=false) LocalDateTime from,@RequestParam(required=false) LocalDateTime to,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="30") int size) {
        return page("""
                SELECT b.id,b.role_id,b.source_system,b.external_role_id,b.role_name,b.role_status,
                  b.status,b.opened_at,b.completed_at,e.id AS cardId,e.status AS cardStatus
                FROM external_role_update_batch b LEFT JOIN external_role_card_event e ON e.update_batch_id=b.id
                WHERE (? IS NULL OR b.source_system=?) AND (? IS NULL OR b.role_id=?) AND (? IS NULL OR b.status=?)
                  AND (? IS NULL OR b.opened_at>=?) AND (? IS NULL OR b.opened_at<=?) ORDER BY b.id DESC
                """,page,size,sourceSystem,roleId,status,from,to);
    }

    @GetMapping("/external-role-update-batches/{id}")
    public Map<String,Object> batch(@PathVariable long id) { return batches.detail(id); }

    @PostMapping("/external-role-update-cards/{id}:retry")
    @PreAuthorize("hasAuthority('admin:identity') and hasAuthority('external:resource:skill:publish:direct')")
    public Map<String,Object> retryCard(@PathVariable long id, Authentication auth) {
        queue.requireHumanSuperAdmin((Long)auth.getPrincipal());
        Integer count=db.queryForObject("SELECT COUNT(*) FROM external_role_card_event WHERE id=? AND update_batch_id IS NOT NULL",Integer.class,id);
        if (count==null || count==0) throw new com.company.skillplatform.common.application.BusinessException(
                "EXTERNAL_CARD_NOT_FOUND","角色更新结果卡片不存在",org.springframework.http.HttpStatus.NOT_FOUND);
        return admin.retryCard(id);
    }

    @GetMapping("/external-auto-publish-compensation")
    @PreAuthorize("hasAuthority('admin:identity') and hasAuthority('external:resource:skill:publish:direct')")
    public List<Map<String,Object>> compensationPlan(@RequestParam String sourceSystem,
            @RequestParam(defaultValue="50") int size) {
        return queue.compensationPlan(sourceSystem,size);
    }

    @PostMapping("/external-auto-publish-compensation")
    @PreAuthorize("hasAuthority('admin:identity') and hasAuthority('external:resource:skill:publish:direct')")
    public Map<String,List<Long>> compensate(@org.springframework.web.bind.annotation.RequestBody Compensation request, Authentication auth) {
        return Map.of("jobIds",queue.compensate(request.sourceSystem(),request.resourceIds(),(Long)auth.getPrincipal(),batches));
    }

    record Compensation(String sourceSystem,List<Long> resourceIds) {}

    private List<Map<String,Object>> page(String sql,int page,int size,Object... filters) {
        List<Object> parameters=new ArrayList<>();
        for (Object filter : filters) { parameters.add(filter); parameters.add(filter); }
        int limit=Math.max(1,Math.min(size,100));
        parameters.add(limit);
        parameters.add((long)Math.max(page,0)*limit);
        return db.queryForList(sql+" LIMIT ? OFFSET ?",parameters.toArray());
    }
}
