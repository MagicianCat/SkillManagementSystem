package com.company.skillplatform.external;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('admin:identity')")
public class ExternalResourceAdminController {
    private final ExternalResourceAdminService service;
    private final ExternalBulkImportService bulk;
    private final AsdmToolImportService asdm;
    private final ExternalRoleWikiParentService roleWikiParents;
    @org.springframework.beans.factory.annotation.Autowired private ExternalAutoPublishQueue autoQueue;
    @org.springframework.beans.factory.annotation.Autowired private ExternalRoleUpdateBatches updates;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ExternalResourceAdminController.class);

    public ExternalResourceAdminController(ExternalResourceAdminService service, ExternalBulkImportService bulk, AsdmToolImportService asdm, ExternalRoleWikiParentService roleWikiParents) { this.service=service; this.bulk=bulk; this.asdm=asdm; this.roleWikiParents=roleWikiParents; }

    @GetMapping("/external-resources/roles") public List<Map<String,Object>> roles(){return service.roles();}
    @GetMapping("/external-resources") public List<Map<String,Object>> resources(@RequestParam(required=false)Long roleId,@RequestParam(required=false)String type,@RequestParam(required=false)String keyword,@RequestParam(defaultValue="0")int page,@RequestParam(defaultValue="50")int size,@RequestParam(required=false)String associationStatus,@RequestParam(required=false)String availabilityStatus){return service.resources(roleId,type,keyword,page,size,associationStatus,availabilityStatus);}
    @GetMapping("/external-resources/{id}/versions") public List<Map<String,Object>> versions(@PathVariable Long id){return service.versions(id);}
    @GetMapping("/external-resource-versions/{id}/imports") public List<Map<String,Object>> imports(@PathVariable Long id){return service.imports(id);}
    @GetMapping("/external-resource-versions/{id}/download") public ResponseEntity<byte[]> download(@PathVariable Long id,Authentication auth,HttpServletRequest request){var raw=service.download(id);service.audit("EXTERNAL_RESOURCE_DOWNLOADED","EXTERNAL_RESOURCE_VERSION",id,(Long)auth.getPrincipal(),request.getRequestId());return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename*=UTF-8''"+URLEncoder.encode(raw.fileName(),StandardCharsets.UTF_8)).body(raw.bytes());}
    @PostMapping("/external-resource-versions/{id}/skill:prepare") public ExternalResourceAdminService.SkillPreparation prepare(@PathVariable Long id,@RequestParam(required=false)String skillKey,Authentication auth,HttpServletRequest request){var result=service.prepareSkill(id,skillKey);service.audit("EXTERNAL_SKILL_PREPARED","EXTERNAL_RESOURCE_VERSION",id,(Long)auth.getPrincipal(),request.getRequestId());return result;}
    @PostMapping("/external-resource-versions/{id}/skill:import-draft") public ExternalResourceAdminService.SkillImportResult importSkill(@PathVariable Long id,@RequestBody ExternalResourceAdminService.SkillImportRequest body,Authentication auth,HttpServletRequest request){service.requireVersionType(id,"SKILL"); autoQueue.requireLegacyMode(service.sourceForVersion(id)); var result=service.importSkill(id,body,(Long)auth.getPrincipal(),request.getRequestId());service.audit("EXTERNAL_SKILL_IMPORTED","EXTERNAL_RESOURCE_VERSION",id,(Long)auth.getPrincipal(),request.getRequestId());return result;}
    @GetMapping("/external-resource-versions/{id}/documents") public List<ExternalResourceAdminService.DocumentEntry> documents(@PathVariable Long id,Authentication auth,HttpServletRequest request){var result=service.documents(id);service.audit("EXTERNAL_DOCUMENTS_LISTED","EXTERNAL_RESOURCE_VERSION",id,(Long)auth.getPrincipal(),request.getRequestId());return result;}
    @GetMapping("/external-resource-versions/{id}/documents/content") public String content(@PathVariable Long id,@RequestParam String path,Authentication auth,HttpServletRequest request){var result=service.documentContent(id,path);service.audit("EXTERNAL_DOCUMENT_PREVIEWED","EXTERNAL_RESOURCE_VERSION",id,(Long)auth.getPrincipal(),request.getRequestId());return result;}
    @GetMapping("/external-resources/roles/{id}/import-readiness") public ExternalResourceAdminService.Readiness readiness(@PathVariable Long id){return service.readiness(id);}
    @GetMapping("/external-resources/roles/{id}/wiki-parent-options") public ExternalRoleWikiParentService.Page wikiParentOptions(@PathVariable Long id,
            @RequestParam(defaultValue="PLATFORM") String scope,@RequestParam(required=false) Long teamId,
            @RequestParam(required=false) String keyword,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="30") int size) {
        if(!"PLATFORM".equals(scope) && !"TEAM".equals(scope) || "PLATFORM".equals(scope) && teamId!=null || "TEAM".equals(scope) && (teamId==null || teamId<=0))
            throw new com.company.skillplatform.common.application.BusinessException("EXTERNAL_WIKI_PARENT_QUERY_INVALID","Wiki 发布范围无效",HttpStatus.BAD_REQUEST);
        return roleWikiParents.list(id,teamId,keyword,page,size);
    }
    @PostMapping("/external-resources/roles/{id}/skills:import-all") public ResponseEntity<Map<String,Long>> importAllSkills(@PathVariable Long id, @RequestBody BulkSkillRequest body, Authentication auth) {
        autoQueue.requireLegacyMode(service.sourceForRole(id));
        return ResponseEntity.accepted().body(Map.of("jobId",bulk.enqueueSkills(id,body.resourceIds(),(Long)auth.getPrincipal())));
    }
    @PreAuthorize("hasAuthority('admin:identity') and hasAuthority('external:resource:skill:publish:direct')")
    @PostMapping("/external-resources/roles/{id}/skills:publish-all") public ResponseEntity<Map<String,Long>> publishAllSkills(@PathVariable Long id, @RequestBody BulkSkillRequest body, Authentication auth) {
        autoQueue.requireLegacyMode(service.sourceForRole(id));
        return ResponseEntity.accepted().body(Map.of("jobId",bulk.enqueueSkillsDirect(id,body.resourceIds(),(Long)auth.getPrincipal())));
    }
    @PostMapping("/external-resources/roles/{id}/wikis:import-all") public ResponseEntity<Map<String,Long>> importAllWikis(@PathVariable Long id, @RequestBody BulkWikiRequest body, Authentication auth) {
        autoQueue.requireLegacyMode(service.sourceForRole(id));
        return ResponseEntity.accepted().body(Map.of("jobId",bulk.enqueueWikis(id,body.teamId(),body.parentWikiId(),body.linkRoleSkills(),body.knowledgeCategory(),body.selections(),(Long)auth.getPrincipal())));
    }
    @GetMapping("/external-import-jobs/{id}") public Map<String,Object> importJob(@PathVariable Long id) { return bulk.job(id); }
    @PreAuthorize("hasAuthority('external:resource:skill:publish:direct')")
    @GetMapping("/external-role-card-events") public List<Map<String,Object>> cardEvents() { return service.cardEvents(); }
    @PreAuthorize("hasAuthority('external:resource:skill:publish:direct')")
    @PostMapping("/external-role-card-events/{id}:retry") public Map<String,Object> retryCard(@PathVariable Long id) { return service.retryCard(id); }
    @GetMapping("/external-resource-versions/{id}/asdm-tool/status") public AsdmToolImportService.Status asdmStatus(@PathVariable Long id) { return asdm.status(id); }
    @GetMapping("/external-resource-versions/{id}/asdm-tool/commands") public List<Map<String,Object>> asdmCommands(@PathVariable Long id, Authentication auth, HttpServletRequest request) { var result=asdm.commands(id); service.audit("EXTERNAL_ASDM_COMMANDS_LISTED","EXTERNAL_RESOURCE_VERSION",id,(Long)auth.getPrincipal(),request.getRequestId()); return result; }
    @PostMapping("/external-resource-versions/{id}/asdm-tool:import-wiki") public AsdmToolImportService.ImportResult importAsdm(@PathVariable Long id, @RequestBody(required=false) AsdmToolImportService.ImportCommand body, @RequestParam(required=false) Long roleId, Authentication auth, HttpServletRequest request) {
        service.requireVersionType(id,"ASDM-TOOL");
        autoQueue.requireLegacyMode(service.sourceForVersion(id));
        return specialized(id,roleId,request.getRequestId(),()->asdm.importWiki(id,body,(Long)auth.getPrincipal(),request.getRequestId()));
    }
    @PostMapping("/external-resource-versions/{id}/asdm-tool:refresh-link") public AsdmToolImportService.ImportResult refreshAsdmLink(@PathVariable Long id, @RequestParam(required=false) Long roleId, Authentication auth, HttpServletRequest request) {
        return specialized(id,roleId,request.getRequestId(),()->asdm.refreshLink(id,(Long)auth.getPrincipal(),request.getRequestId()));
    }
    private AsdmToolImportService.ImportResult specialized(long version,Long role,String request,
            java.util.function.Supplier<AsdmToolImportService.ImportResult> action) {
        try {
            var result=action.get();
            if (!"UNCHANGED".equals(result.status())) captureSpecialized(version,role,request,null,null);
            return result;
        } catch (com.company.skillplatform.common.application.BusinessException ex) {
            captureSpecialized(version,role,request,ex.getCode(),ex.getMessage());
            throw ex;
        }
    }
    private void captureSpecialized(long version,Long role,String request,String error,String message) {
        try { updates.recordSpecialized(version,role,request,error,message); }
        catch (RuntimeException ex) { log.warn("event=external.asdm.summary_failed versionId={} requestId={}",version,request,ex); }
    }
    public record BulkSkillRequest(List<Long> resourceIds) {}
    public record BulkWikiRequest(Long teamId,Long parentWikiId,boolean linkRoleSkills,String knowledgeCategory,List<ExternalBulkImportService.WikiSelection> selections) {}
}
