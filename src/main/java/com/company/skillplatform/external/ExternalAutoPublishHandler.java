package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.knowledge.application.KnowledgeRoleMetadataSync;
import com.company.skillplatform.skill.application.SkillService;
import com.company.skillplatform.wiki.application.WikiDocumentService;
import com.company.skillplatform.wiki.domain.WikiKnowledgeCategory;
import com.company.skillplatform.workflow.application.WorkflowService;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.company.skillplatform.external.ExternalAutoPublishQueue.number;

@Service
class ExternalAutoPublishHandler {
    private final JdbcTemplate db;
    @org.springframework.beans.factory.annotation.Autowired private ExternalResourceAvailabilityService availability;
    private final ExternalResourceAdminService imports;
    private final DevelopmentStageCatalogService stages;
    private final SkillService skills;
    private final WorkflowService workflow;
    private final AsdmToolImportService asdm;
    private final WikiDocumentService wiki;
    private final KnowledgeRoleMetadataSync roleMetadata;

    ExternalAutoPublishHandler(JdbcTemplate db, ExternalResourceAdminService imports, DevelopmentStageCatalogService stages,
            SkillService skills, WorkflowService workflow, AsdmToolImportService asdm, WikiDocumentService wiki, KnowledgeRoleMetadataSync roleMetadata) {
        this.db = db;
        this.imports = imports;
        this.stages = stages;
        this.skills = skills;
        this.workflow = workflow;
        this.asdm = asdm;
        this.wiki = wiki;
        this.roleMetadata = roleMetadata;
    }

    Map<String,byte[]> documents(long version) { return imports.documentBytes(version); }

    Target asdm(Map<String,Object> job,long actor) {
        var result=asdm.publishAutomatically(number(job,"version_id"),actor,(String)job.get("request_id"));
        long wikiId=result.wikiDocumentId();
        long revision=db.queryForObject("SELECT approved_revision_id FROM wiki_platform_snapshot WHERE document_id=?",Long.class,wikiId);
        return new Target(wikiId,revision,null);
    }

    @org.springframework.transaction.annotation.Transactional
    public ExternalResourceAdminService.SkillImportResult publishSkillManually(long version,long actor,String requestId) {
        imports.requireCurrentVersion(version,"SKILL");
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM external_resource WHERE current_version_id=? AND availability_status='ACTIVE')
                """,Boolean.class,version))) throw conflict("该 Skill 没有关联启用的角色，不能发布");
        var resource=db.queryForMap("""
                SELECT r.id AS resource_id,r.desired_generation AS generation,r.name,r.description,r.development_stage,
                       r.sub_stage_key,v.sha256,v.external_version
                FROM external_resource r JOIN external_resource_version v ON v.id=r.current_version_id WHERE v.id=?
                """,version);
        int active=db.queryForObject("SELECT COUNT(*) FROM external_auto_publish_job WHERE resource_id=? AND status IN "
                +ExternalAutoPublishQueue.ACTIVE,Integer.class,resource.get("resource_id"));
        if(active>0) throw conflict("该 Skill 正在自动发布，请等待任务结束后再手动重推");

        var preparation=imports.prepareSkillForImport(version);
        String boundCategory=null;
        if(preparation.exists()) {
            var current=db.queryForMap("""
                    SELECT s.scope_type,s.status,s.active_draft_version_id,c.category_key FROM skill s
                    LEFT JOIN skill_category c ON c.id=s.category_id WHERE s.id=? FOR UPDATE
                    """,preparation.skillId());
            if(!"PLATFORM".equals(current.get("scope_type")) || !"ACTIVE".equals(current.get("status")))
                throw conflict("已绑定的 Skill 无法发布到全平台");
            boundCategory=(String)current.get("category_key");
            if(current.get("active_draft_version_id") instanceof Number id) {
                var draft=skills.version(id.longValue());
                switch(draft.getLifecycleStatus()) {
                    case REVIEWING -> workflow.cancelPendingExternal(draft.getId(),actor,requestId);
                    case APPROVED -> workflow.withdraw(draft.getId(),draft.getVersionNo(),"管理员手动重推外部 Skill",actor,requestId);
                    default -> { }
                }
            }
        }
        String name=(String)resource.get("name");
        String description=Objects.toString(resource.get("description"),"");
        String subStage=(String)resource.get("sub_stage_key");
        String digest=(String)resource.get("sha256");
        var snapshot=new ExternalAutoPublishQueue.Snapshot(name,description,(String)resource.get("development_stage"),
                subStage,digest,(String)resource.get("external_version"),subStage!=null);
        Long categoryId=category(snapshot,boundCategory,preparation.exists());
        var imported=imports.importSkill(version,new ExternalResourceAdminService.SkillImportRequest(
                preparation.skillKey(),name,description.isBlank()?name:description,categoryId,null,true,true),actor,requestId);
        workflow.publishExternalDirect(imported.draftVersionId(),"external-manual-"+imported.draftVersionId(),actor,requestId);
        boolean ownedByAnotherResource=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM external_publish_binding
                    WHERE target_type='SKILL' AND target_id=? AND resource_id<>?)
                """,Boolean.class,imported.skillId(),resource.get("resource_id")));
        if(!ownedByAnotherResource)
            bind(resource,"SKILL","@skill",imported.skillId(),digest,imported.draftVersionId());
        db.update("""
                UPDATE external_import_record SET action='MANUAL_PUBLISH',generation=?
                WHERE resource_version_id=? AND draft_version_id=? AND operator_id=? AND action='IMPORT_DRAFT'
                """,resource.get("generation"),version,imported.draftVersionId(),actor);
        db.update("UPDATE external_resource SET published_generation=? WHERE id=?",resource.get("generation"),resource.get("resource_id"));
        imports.audit("EXTERNAL_SKILL_MANUALLY_REPUBLISHED","EXTERNAL_RESOURCE_VERSION",version,actor,requestId);
        return imported;
    }

    Target skill(Map<String,Object> job, ExternalAutoPublishQueue.Snapshot snapshot, long actor) {
        long jobId = number(job,"id");
        long resource = number(job,"resource_id");
        long version = number(job,"version_id");
        var preparation = imports.prepareSkillForImport(version);
        Long skillId = preparation.skillId();
        Long published = null;
        String boundCategory = null;
        String priorDigest = null;
        if (skillId != null) {
            int competing = db.queryForObject("""
                    SELECT COUNT(*) FROM external_import_record i
                    JOIN external_resource_version v ON v.id=i.resource_version_id
                    WHERE i.target_type='SKILL' AND i.result='SUCCESS' AND i.target_id=? AND v.resource_id<>?
                    """,Integer.class,skillId,resource);
            if (competing>0) throw conflict("Skill 存在多个外部来源绑定，请先处理");
            var current = db.queryForMap("""
                    SELECT s.*,c.category_key,d.lifecycle_status AS draft_status
                    FROM skill s LEFT JOIN skill_category c ON c.id=s.category_id
                    LEFT JOIN skill_version d ON d.id=s.active_draft_version_id WHERE s.id=? FOR UPDATE
                    """,skillId);
            if (!"PLATFORM".equals(current.get("scope_type")) || !"ACTIVE".equals(current.get("status")))
                throw conflict("已绑定的 Skill 无法自动发布到全平台");
            if (List.of("DRAFT","REVIEWING","APPROVED").contains(Objects.toString(current.get("draft_status"),"")))
                throw conflict("Skill 存在活动草稿或审核，请先处理");
            boundCategory = (String)current.get("category_key");
            if (current.get("latest_published_version_id") instanceof Number latest) {
                published = latest.longValue();
                var baseline = binding(resource,"SKILL","@skill");
                if (baseline != null && (!Objects.equals(skillId,number(baseline,"target_id"))
                        || published != number(baseline,"last_published_target_revision")))
                    throw conflict("Skill 发布版本已被人工修改");
                if (baseline != null && Objects.equals(current.get("latest_platform_approved_version_id"),published))
                    priorDigest = (String)baseline.get("last_published_digest");
                if (baseline == null) {
                    var hashes = db.query("""
                            SELECT v.sha256 FROM external_import_record i JOIN external_resource_version v ON v.id=i.resource_version_id
                            WHERE i.target_type='SKILL' AND i.result='SUCCESS' AND i.target_id=? AND i.draft_version_id=?
                              AND v.resource_id=? AND v.resource_type='SKILL' ORDER BY i.id DESC LIMIT 1
                            """,(rs,n)->rs.getString(1),skillId,published,resource);
                    if (hashes.isEmpty()) throw conflict("无法确认已发布 Skill 的外部来源");
                    if (Objects.equals(current.get("latest_platform_approved_version_id"),published)) priorDigest=hashes.get(0);
                }
            }
        }
        Long category = category(snapshot,boundCategory,skillId != null);
        String description = snapshot.description()==null || snapshot.description().isBlank() ? snapshot.name() : snapshot.description();
        String request = (String)job.get("request_id");
        Long buildId = null;
        if (published != null && snapshot.hash().equals(priorDigest)) {
            skills.updateExternalMetadata(preparation.skillKey(),snapshot.name(),description,category,actor,request);
            db.update("""
                    INSERT INTO external_import_record(resource_version_id,target_type,target_id,draft_version_id,action,result,operator_id,auto_job_id,generation)
                    VALUES(?,'SKILL',?,?,'METADATA_UPDATE','SUCCESS',?,?,?)
                    """,version,skillId,published,actor,jobId,job.get("generation"));
        } else {
            var result = imports.importSkill(version, new ExternalResourceAdminService.SkillImportRequest(
                    preparation.skillKey(),snapshot.name(),description,category,null,true,true),actor,request);
            var build = workflow.publishExternalAutomation(result.draftVersionId(),
                    "external-auto-"+jobId+"-"+result.draftVersionId()+"-"+job.get("lease_token"),actor,request);
            buildId = build.taskId();
            skillId = result.skillId();
            published = result.draftVersionId();
        }
        int verified = db.queryForObject("""
                SELECT COUNT(*) FROM skill s JOIN skill_version v ON v.id=s.latest_published_version_id
                WHERE s.id=? AND v.id=? AND s.scope_type='PLATFORM' AND s.latest_platform_approved_version_id=v.id
                  AND v.lifecycle_status='PUBLISHED'
                """,Integer.class,skillId,published);
        if (verified!=1) throw conflict("Skill 未生成有效的全平台发布版本");
        bind(job,"SKILL","@skill",skillId,snapshot.hash(),published);
        return new Target(skillId,published,buildId);
    }

    private Long category(ExternalAutoPublishQueue.Snapshot snapshot, String boundCategory, boolean existing) {
        String key = existing && !snapshot.categoryProvided() ? boundCategory : snapshot.subStage();
        if (existing && !snapshot.categoryProvided() && key==null)
            throw error("INVALID_SUB_STAGE","绑定的 Skill 没有可用二级分类");
        if (key == null && snapshot.stage() != null) {
            var leaves = stages.list().stages().stream().filter(stage -> snapshot.stage().equals(stage.developmentStage()))
                    .flatMap(stage -> stage.subStages().stream()).toList();
            if (leaves.size()!=1) throw error("MISSING_SUB_STAGE","该研发阶段需要明确指定 subStageKey");
            key = leaves.get(0).subStageKey();
        }
        if (key == null) key = existing ? boundCategory : "other.general";
        if (key == null) throw error("INVALID_SUB_STAGE","绑定的 Skill 没有可用二级分类");
        try { stages.resolve(null,key); }
        catch (DevelopmentStageCatalogService.StageValidationException ex) { throw error(ex.errorCode(),"Skill 二级分类已不可用"); }
        return db.queryForObject("SELECT id FROM skill_category WHERE category_key=? AND status='ACTIVE'",Long.class,key);
    }

    Target document(Map<String,Object> job, String path, byte[] markdown, long actor) {
        String content = ExternalResourceAdminService.decodeMarkdown(markdown);
        long resource = number(job,"resource_id");
        long version = number(job,"version_id");
        String source = (String)job.get("source_system");
        String sourceId = (String)job.get("source_resource_id");
        String request = (String)job.get("request_id");
        String key = "md:"+path;
        String filename = path.substring(path.lastIndexOf('/')+1);
        String title = filename.substring(0,filename.length()-3);
        WikiKnowledgeCategory category = categoryForFile(filename);
        List<Long> skillIds = switch (category) {
            case SKILL_TOOL -> publishedRoleSkills(job);
            case PROJECT_CONTEXT, RULES -> List.of();
            default -> null;
        };
        String digest = digest(content);
        var baseline = binding(resource,"WIKI",key);
        var ids = db.query("""
                SELECT id FROM wiki_document WHERE source_system=? AND source_resource_id=?
                  AND source_entry_path=? AND team_id IS NULL ORDER BY id FOR UPDATE
                """,(rs,n)->rs.getLong(1),source,sourceId,path);
        if (ids.size()>1 || baseline!=null && !ids.contains(number(baseline,"target_id")))
            throw conflict("Wiki 来源绑定存在冲突");
        WikiDocumentService.DocumentView document;
        if (ids.isEmpty()) {
            document = wiki.create(new WikiDocumentService.CreateCommand(title,null,skillIds==null?List.of():skillIds,
                    content,null,category.name()),actor,request);
            wiki.markExternalSource(document.id(),source,sourceId,path);
        } else {
            document = wiki.get(ids.get(0),actor);
            if (!document.active() || !document.platformVisible() || document.parentId()!=null || !title.equals(document.title()))
                throw conflict("外部 Wiki 已归档、移动或改名，请处理冲突后重试");
            String currentDigest=digest(document.markdownContent());
            boolean contentChanged=!digest.equals(currentDigest);
            if (contentChanged) {
                String previous = baseline == null || number(baseline,"last_success_generation")==0 ? historicalWikiDigest(resource,document.id(),path)
                        : (String)baseline.get("last_published_digest");
                if (!Objects.equals(previous,currentDigest))
                    throw conflict("目标 Wiki 存在人工修订，请处理冲突后重试");
            }
            boolean linksChanged=skillIds!=null && !skillIds.equals(document.skills().stream()
                    .map(WikiDocumentService.SkillLinkView::id).sorted().toList());
            boolean categoryChanged=!category.name().equals(document.knowledgeCategory());
            if (contentChanged || categoryChanged || linksChanged)
                document = wiki.update(document.id(),new WikiDocumentService.UpdateCommand(title,content,document.versionNo(),
                        linksChanged?skillIds:null,null,true,categoryChanged?category.name():null),actor,request);
        }
        Long revision = db.queryForList("SELECT approved_revision_id FROM wiki_platform_snapshot WHERE document_id=?",Long.class,document.id())
                .stream().findFirst().orElseThrow(() -> conflict("Wiki 未生成平台发布快照"));
        bind(job,"WIKI",key,document.id(),digest,revision);
        db.update("""
                INSERT INTO external_import_record(resource_version_id,entry_path,target_type,target_id,
                  action,result,operator_id,auto_job_id,generation) VALUES(?,?,'WIKI',?,'AUTO_PUBLISH','SUCCESS',?,?,?)
                """,version,path,document.id(),actor,job.get("id"),job.get("generation"));
        if (baseline!=null && !"CURRENT".equals(baseline.get("sync_status"))) roleMetadata.enqueueDocument(document.id());
        return new Target(document.id(),revision,null);
    }

    private List<Long> publishedRoleSkills(Map<String,Object> job) {
        int receiving=db.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM external_role_update_item i
                    JOIN external_role_update_request q ON q.id=i.request_row_id
                    JOIN external_role_update_batch b ON b.id=q.batch_id
                    WHERE i.job_id=? AND (b.status='OPEN' OR EXISTS (
                      SELECT 1 FROM external_role_update_request admitted
                      WHERE admitted.batch_id=b.id AND admitted.completed_at IS NULL))
                )
                """,Integer.class,job.get("id"));
        if (receiving!=0) throw new RoleSkillsPending();

        var resources=db.queryForList("""
                SELECT r.id,r.name,j.status,MIN(s.id) AS skill_id
                FROM external_role_resource document_role
                JOIN external_role role ON role.id=document_role.role_id AND role.status='ACTIVE'
                JOIN external_role_resource skill_role ON skill_role.role_id=role.id AND skill_role.status='ACTIVE'
                JOIN external_resource r ON r.id=skill_role.resource_id AND r.resource_type='SKILL' AND r.availability_status='ACTIVE'
                LEFT JOIN external_auto_publish_job j ON j.resource_id=r.id AND j.generation=r.desired_generation
                LEFT JOIN external_import_record i ON i.resource_version_id=r.current_version_id
                  AND i.target_type='SKILL' AND i.result='SUCCESS'
                LEFT JOIN skill_version v ON v.id=i.draft_version_id AND v.lifecycle_status='PUBLISHED'
                LEFT JOIN skill s ON s.id=i.target_id AND s.latest_published_version_id=v.id
                  AND s.latest_platform_approved_version_id=v.id AND s.scope_type='PLATFORM' AND s.status='ACTIVE'
                WHERE document_role.resource_id=? AND document_role.status='ACTIVE'
                GROUP BY r.id,r.name,j.status ORDER BY r.id
                """,job.get("resource_id"));
        if (resources.stream().anyMatch(row->List.of("PENDING","RUNNING","RETRY_WAIT")
                .contains(Objects.toString(row.get("status"),""))))
            throw new RoleSkillsPending();
        var unpublished=resources.stream().filter(row->row.get("skill_id")==null).toList();
        if (!unpublished.isEmpty()) {
            String names=unpublished.stream().limit(5).map(row->Objects.toString(row.get("name")))
                    .collect(java.util.stream.Collectors.joining("、"));
            throw error("ROLE_SKILLS_NOT_READY","角色 Skill 尚未成功发布到全平台："+names);
        }
        return resources.stream().map(row->number(row,"skill_id")).distinct().sorted().toList();
    }

    static final class RoleSkillsPending extends RuntimeException {}

    void markMissing(long resource, long jobId) {
        int inserted = db.update("""
                INSERT INTO external_publish_binding(resource_id,target_type,item_key,target_id,last_success_generation,
                    last_published_digest,last_published_target_revision,sync_status)
                SELECT r.id,'WIKI',CONCAT('md:',d.source_entry_path),d.id,0,REPEAT('0',64),ps.approved_revision_id,'MISSING_IN_PACKAGE'
                FROM external_resource r JOIN wiki_document d ON d.source_system=r.source_system AND d.source_resource_id=r.external_resource_id
                JOIN wiki_platform_snapshot ps ON ps.document_id=d.id
                WHERE r.id=? AND d.team_id IS NULL AND d.source_entry_path IS NOT NULL AND d.source_entry_path<>'ASDM-TOOL'
                  AND NOT EXISTS (SELECT 1 FROM external_auto_publish_item i WHERE i.job_id=? AND i.item_key=CONCAT('md:',d.source_entry_path))
                ON DUPLICATE KEY UPDATE resource_id=external_publish_binding.resource_id
                """,resource,jobId);
        int updated = db.update("""
                UPDATE external_publish_binding b SET b.sync_status='MISSING_IN_PACKAGE'
                WHERE b.resource_id=? AND b.target_type='WIKI' AND b.sync_status<>'MISSING_IN_PACKAGE'
                  AND NOT EXISTS (SELECT 1 FROM external_auto_publish_item i WHERE i.job_id=? AND i.item_key=b.item_key)
                """,resource,jobId);
        if (updated>0 || inserted>0) availability.refreshTargets(resource);
    }

    private String historicalWikiDigest(long resource, long wikiId, String path) {
        var versions = db.query("""
                SELECT v.id FROM external_import_record i JOIN external_resource_version v ON v.id=i.resource_version_id
                WHERE i.target_type='WIKI' AND i.target_id=? AND i.result='SUCCESS' AND i.entry_path=?
                  AND v.resource_id=? AND v.resource_type='DOCUMENT' ORDER BY i.id DESC LIMIT 1
                """,(rs,n)->rs.getLong(1),wikiId,path,resource);
        if (versions.isEmpty()) return null;
        byte[] content=documents(versions.get(0)).get(path);
        return content==null ? null : digest(ExternalResourceAdminService.decodeMarkdown(content));
    }

    private Map<String,Object> binding(long resource, String type, String item) {
        return db.queryForList("SELECT * FROM external_publish_binding WHERE resource_id=? AND target_type=? AND item_key=?",
                resource,type,item).stream().findFirst().orElse(null);
    }

    private void bind(Map<String,Object> job, String type, String item, long target, String digest, long revision) {
        Map<String,Object> existing=binding(number(job,"resource_id"),type,item);
        if (existing!=null && number(existing,"target_id")!=target) throw conflict("来源已绑定其他目标");
        if (existing!=null) db.update("""
                UPDATE external_publish_binding SET last_success_generation=?,last_published_digest=?,
                  last_published_target_revision=?,sync_status='CURRENT' WHERE resource_id=? AND target_type=? AND item_key=? AND target_id=?
                """,job.get("generation"),digest,revision,job.get("resource_id"),type,item,target);
        else db.update("""
                    INSERT INTO external_publish_binding(resource_id,target_type,item_key,target_id,last_success_generation,
                      last_published_digest,last_published_target_revision,sync_status) VALUES(?,?,?,?,?,?,?,'CURRENT')
                    """,job.get("resource_id"),type,item,target,job.get("generation"),digest,revision);
    }

    private static String digest(String value) {
        return AsdmCommandSupport.sha256Hex(value);
    }

    static WikiKnowledgeCategory categoryForFile(String filename) {
        if (filename.contains("技能使用文档")) return WikiKnowledgeCategory.SKILL_TOOL;
        String upper=filename.toUpperCase(Locale.ROOT);
        if (upper.contains("CONTEXT")) return WikiKnowledgeCategory.PROJECT_CONTEXT;
        if (upper.contains("RULES")) return WikiKnowledgeCategory.RULES;
        return WikiKnowledgeCategory.INTERNAL_KNOWLEDGE;
    }

    private static BusinessException conflict(String message) {
        return new BusinessException("EXTERNAL_TARGET_EDIT_CONFLICT",message,HttpStatus.CONFLICT);
    }
    private static BusinessException error(String code,String message) {
        return new BusinessException(code,message,HttpStatus.UNPROCESSABLE_ENTITY);
    }

    record Target(long id,long revision,Long buildId) {}
}
