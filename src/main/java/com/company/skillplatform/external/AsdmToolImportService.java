package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.skill.domain.DevelopmentStage;
import com.company.skillplatform.storage.domain.ObjectStoragePort;
import com.company.skillplatform.wiki.application.WikiDocumentService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AsdmToolImportService {
    private static final String SOURCE_PATH = "ASDM-TOOL";
    private static final String BEGIN = "<!-- YANTU_ASDM_DOWNLOAD_BEGIN -->";
    private static final String END = "<!-- YANTU_ASDM_DOWNLOAD_END -->";
    private final JdbcTemplate db;
    private final ObjectStoragePort storage;
    private final WikiDocumentService wiki;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final long maxInnerBytes;
    private final long maxOuterBytes;
    @org.springframework.beans.factory.annotation.Autowired private ExternalPublicationStorage publicationStorage;

    public AsdmToolImportService(JdbcTemplate db, ObjectStoragePort storage, WikiDocumentService wiki, TransactionTemplate transactions,
            ObjectMapper mapper,
            @Value("${integration.external.asdm-tool.download-base-url:}") String baseUrl,
            @Value("${integration.external.asdm-tool.max-inner-zip-bytes:52428800}") long maxInnerBytes,
            @Value("${integration.external.max-file-bytes:52428800}") long maxOuterBytes) {
        this.db=db; this.storage=storage; this.wiki=wiki; this.transactions=transactions; this.mapper=mapper; this.baseUrl=baseUrl; this.maxInnerBytes=maxInnerBytes; this.maxOuterBytes=maxOuterBytes;
    }

    public record ImportCommand(boolean confirmUpdate, Integer expectedWikiVersionNo) {}
    public record ImportResult(String status, Long resourceVersionId, Long assetId, Long wikiDocumentId, String wikiTitle,
            String toolFilename, long toolSizeBytes, String downloadUrl, String wikiUrl,
            String commandMappingStatus, int commandMappingCount) {}
    public record Status(boolean imported, Long resourceVersionId, Long assetId, Long wikiDocumentId, boolean wikiActive,
            String toolFilename, String downloadUrl, Instant importedAt, Integer wikiVersionNo,
            String commandMappingStatus, int commandMappingCount) {}

    public Status status(long versionId) {
        Map<String,Object> source=source(versionId);
        String rawHash=text(source.get("asdmCommandsPayloadSha256"));
        List<Map<String,Object>> rows=db.queryForList("SELECT a.id assetId,a.wiki_document_id wikiId,a.filename,a.created_at,a.command_mapping_applied_sha256 appliedHash,d.status wikiStatus,d.version_no wikiVersionNo FROM external_asdm_tool_asset a LEFT JOIN wiki_document d ON d.id=a.wiki_document_id WHERE a.resource_version_id=? AND a.status='READY'", versionId);
        if (rows.isEmpty()) {
            List<Map<String,Object>> existing=db.queryForList("SELECT id,status,version_no FROM wiki_document WHERE source_system=? AND source_resource_id=? AND source_entry_path=? AND team_id IS NULL AND status='ACTIVE' ORDER BY id DESC LIMIT 1",source.get("source_system"),source.get("external_resource_id"),SOURCE_PATH);
            if (existing.isEmpty()) return new Status(false,versionId,null,null,false,null,null,null,null,mappingStatus(rawHash,null,0),0);
            var wiki=existing.get(0);
            return new Status(false,versionId,null,((Number)wiki.get("id")).longValue(),"ACTIVE".equals(wiki.get("status")),null,null,null,((Number)wiki.get("version_no")).intValue(),mappingStatus(rawHash,null,0),0);
        }
        var row=rows.get(0); long id=((Number)row.get("assetId")).longValue();
        int mappingCount=db.queryForObject("SELECT COUNT(*) FROM external_asdm_command_category WHERE asset_id=? AND mapping_status='ACTIVE'",Integer.class,id);
        return new Status(true,versionId,id,((Number)row.get("wikiId")).longValue(),"ACTIVE".equals(row.get("wikiStatus")),(String)row.get("filename"),statusDownloadUrl(id),((java.sql.Timestamp)row.get("created_at")).toInstant(),((Number)row.get("wikiVersionNo")).intValue(),mappingStatus(rawHash,text(row.get("appliedHash")),mappingCount),mappingCount);
    }

    /** 当前版本已入库的工具集分类映射，可按管理端需要展示来源与状态。 */
    public List<Map<String,Object>> commands(long versionId) {
        source(versionId);
        return db.queryForList("SELECT c.id,c.tool_name AS toolName,c.first_category_code AS firstCategoryCode," +
                "c.development_stage AS developmentStage,c.mapping_status AS status,c.source_kind AS sourceKind," +
                "c.source_system AS sourceSystem,c.external_resource_id AS externalResourceId," +
                "c.resource_version_id AS resourceVersionId,c.asset_id AS assetId,c.imported_at AS importedAt " +
                "FROM external_asdm_command_category c JOIN external_asdm_tool_asset a ON a.id=c.asset_id " +
                "WHERE a.resource_version_id=? AND c.mapping_status IN ('ACTIVE','SUPERSEDED') " +
                "ORDER BY CASE c.mapping_status WHEN 'ACTIVE' THEN 0 ELSE 1 END, c.tool_name",versionId);
    }

    public ImportResult importWiki(long versionId, ImportCommand command, long actor, String requestId) {
        return importWiki(versionId,command,actor,requestId,false);
    }

    ImportResult publishAutomatically(long versionId,long actor,String requestId) {
        var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof ExternalPublicationAuthentication) || !Objects.equals(actor,auth.getPrincipal()))
            throw new org.springframework.security.access.AccessDeniedException("External automation identity required");
        return importWiki(versionId,null,actor,requestId,true);
    }

    private ImportResult importWiki(long versionId, ImportCommand command, long actor, String requestId, boolean automatic) {
        Map<String,Object> source=source(versionId);
        requireCurrent(source,versionId,false);
        Status prior=status(versionId);
        String rawJson=text(source.get("asdmCommandsRawJson"));
        String rawHash=text(source.get("asdmCommandsPayloadSha256"));
        if (!automatic && prior.imported() && prior.wikiActive()) {
            var currentWiki=wiki.get(prior.wikiDocumentId(),actor);
            boolean categoryNeedsFix=!"SKILL_TOOL".equals(currentWiki.knowledgeCategory());
            String appliedHash=prior.assetId()==null?null:db.queryForObject("SELECT command_mapping_applied_sha256 FROM external_asdm_tool_asset WHERE id=?",String.class,prior.assetId());
            // 同一版本重复点击：仅在工具集映射或 Wiki 分类确有变化时更新。
            if (Objects.equals(rawHash,appliedHash)) {
                if (categoryNeedsFix) transactions.executeWithoutResult(tx -> { requireCurrent(source,versionId,true); wiki.update(currentWiki.id(),new WikiDocumentService.UpdateCommand(currentWiki.title(),currentWiki.markdownContent(),currentWiki.versionNo(),null,null,false,"SKILL_TOOL"),actor,requestId); });
                return result(categoryNeedsFix?"UPDATED":"UNCHANGED",source,prior.assetId(),prior.wikiDocumentId(),prior.toolFilename());
            }
            if (!versionIdEquals(source.get("current_version_id"),versionId)) throw error("ASDM_OLD_VERSION_NOT_CURRENT","只能导入当前外部资源版本",HttpStatus.CONFLICT);
            List<AsdmCommandSupport.ToolsetCategory> toolsets=parseToolsetCategories(rawJson);
            requireToolsetsInAsset(prior.assetId(),toolsets);
            transactions.execute(tx -> {
                requireCurrent(source,versionId,true);
                db.queryForObject("SELECT id FROM external_asdm_tool_asset WHERE id=? FOR UPDATE",Long.class,prior.assetId());
                applyMappings(prior.assetId(),((Number)source.get("resource_id")).longValue(),versionId,source,toolsets,rawHash,actor);
                if (categoryNeedsFix) wiki.update(currentWiki.id(),new WikiDocumentService.UpdateCommand(currentWiki.title(),currentWiki.markdownContent(),currentWiki.versionNo(),null,null,false,"SKILL_TOOL"),actor,requestId);
                db.update("UPDATE external_asdm_tool_asset SET command_mapping_applied_sha256=?,command_mapping_applied_at=NOW(3) WHERE id=?",rawHash,prior.assetId());
                db.update("INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result) VALUES(NOW(3),NOW(3),'EXTERNAL_ASDM_COMMAND_MAPPING_SYNCED',?, 'EXTERNAL_RESOURCE_VERSION',?,?,'SUCCESS')",actor,versionId,requestId(requestId));
                return null;
            });
            return result("UPDATED",source,prior.assetId(),prior.wikiDocumentId(),prior.toolFilename());
        }
        if (!versionIdEquals(source.get("current_version_id"),versionId)) throw error("ASDM_OLD_VERSION_NOT_CURRENT","只能导入当前外部资源版本",HttpStatus.CONFLICT);
        validatedBaseUrl();
        // 先校验工具集分类声明；真实目录存在性在解出内层 ZIP 后、创建资产/Wiki 之前校验。
        List<AsdmCommandSupport.ToolsetCategory> toolsets=parseToolsetCategories(rawJson);
        Path outer=null, inner=null;
        Long assetId=null; String objectKey=null;
        try {
            outer=Files.createTempFile("asdm-outer-", ".zip");
            copyOuter(source,outer);
            var entries=AsdmOuterArchive.inspect(outer,maxInnerBytes);
            String markdown=decode(AsdmOuterArchive.readMarkdown(outer,entries.markdownPath()));
            if (markdown.contains(BEGIN) || markdown.contains(END)) throw error("ASDM_MD_MARKER_CONFLICT","原始 Markdown 包含系统保留标记",HttpStatus.UNPROCESSABLE_ENTITY);
            inner=AsdmOuterArchive.extractTool(outer,entries.packagePath(),maxInnerBytes);
            // 在创建资产、上传 MinIO、创建 Wiki 之前校验工具集目录真实性。
            // 未声明工具集分类时不做目录扫描，保持历史工具包可直接导入的行为。
            if (!toolsets.isEmpty())
                AsdmToolsetArchiveInspector.requireToolsetsPresent(
                        AsdmToolsetArchiveInspector.inspectToolsets(inner),toolsets);
            String sha=sha256(inner); long size=Files.size(inner);
            if (prior.imported() && (automatic || !prior.wikiActive())) {
                assetId=prior.assetId();
            } else {
                String pendingKey="external-resources/asdm-tool-assets/pending/"+java.util.UUID.randomUUID()+".zip";
                final String candidateKey;
                if (automatic) {
                    try (InputStream in=Files.newInputStream(inner)) {
                        candidateKey=publicationStorage.put(pendingKey,in,size,"application/zip");
                    }
                } else candidateKey=pendingKey;
                GeneratedKeyHolder holder=new GeneratedKeyHolder();
                db.update(connection -> {
                    var ps=connection.prepareStatement("INSERT INTO external_asdm_tool_asset(resource_id,resource_version_id,inner_entry_path,filename,object_key,sha256,size_bytes,status,created_by) VALUES(?,?,?,?,?,?,?,'STAGING',?)",Statement.RETURN_GENERATED_KEYS);
                    ps.setLong(1,((Number)source.get("resource_id")).longValue()); ps.setLong(2,versionId); ps.setString(3,entries.packagePath()); ps.setString(4,entries.packageFilename()); ps.setString(5,candidateKey); ps.setString(6,sha); ps.setLong(7,size); ps.setLong(8,actor); return ps;
                },holder);
                assetId=holder.getKey().longValue();
                if (!automatic) {
                    objectKey=candidateKey;
                    try (InputStream in=Files.newInputStream(inner)) { storage.put(objectKey,in,size,"application/zip"); }
                }
            }
            long finalAssetId=assetId;
            String content=publicationBody(markdown,entries.packageFilename(),urlFor(assetId));
            var saved=transactions.execute(tx -> {
                requireCurrent(source,versionId,true);
                List<Long> existing=db.query("SELECT id FROM wiki_document WHERE source_system=? AND source_resource_id=? AND source_entry_path=? AND team_id IS NULL AND status='ACTIVE' FOR UPDATE",(rs,n)->rs.getLong(1),source.get("source_system"),source.get("external_resource_id"),SOURCE_PATH);
                if (automatic) verifyAutomaticTarget(source,existing);
                WikiDocumentService.DocumentView document;
                if (existing.isEmpty()) {
                    document=wiki.create(new WikiDocumentService.CreateCommand((String)source.get("name"),null,List.of(),content,null,"SKILL_TOOL"),actor,requestId);
                    wiki.markExternalSource(document.id(),(String)source.get("source_system"),(String)source.get("external_resource_id"),SOURCE_PATH);
                } else {
                    var current=wiki.get(existing.get(0),actor);
                    if (automatic) {
                        requireManagedContent(source,current);
                    } else {
                        if (command==null || !command.confirmUpdate()) throw error("ASDM_WIKI_UPDATE_CONFIRM_REQUIRED","更新平台 Wiki 前需确认覆盖",HttpStatus.CONFLICT);
                        if (command.expectedWikiVersionNo()==null || command.expectedWikiVersionNo()!=current.versionNo()) throw error("OPTIMISTIC_LOCK_CONFLICT","Wiki 版本已变化，请刷新后重试",HttpStatus.CONFLICT);
                    }
                    boolean unchanged=automatic && content.equals(current.markdownContent());
                    document=unchanged ? current : wiki.update(current.id(),new WikiDocumentService.UpdateCommand(
                            automatic?current.title():(String)source.get("name"),content,current.versionNo(),automatic?null:List.of(),null,false,
                            automatic?null:"SKILL_TOOL"),actor,requestId);
                }
                db.update("UPDATE external_asdm_tool_asset SET wiki_document_id=?,status='READY' WHERE id=?",document.id(),finalAssetId);
                applyMappings(finalAssetId,((Number)source.get("resource_id")).longValue(),versionId,source,toolsets,rawHash,actor);
                db.update("UPDATE external_asdm_tool_asset SET command_mapping_applied_sha256=?,command_mapping_applied_at=NOW(3) WHERE id=?",rawHash,finalAssetId);
                if (rawHash!=null) db.update("INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result,metadata_json) VALUES(NOW(3),NOW(3),'EXTERNAL_ASDM_COMMAND_MAPPING_IMPORTED',?, 'EXTERNAL_RESOURCE_VERSION',?,?,'SUCCESS',JSON_OBJECT('count',?))",actor,versionId,requestId(requestId),toolsets.size());
                if (automatic) saveManagedContent(source,document);
                var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
                Long jobId=automatic && auth instanceof ExternalPublicationAuthentication execution ? execution.jobId() : null;
                db.update("""
                        INSERT INTO external_import_record(resource_version_id,entry_path,target_type,target_id,action,result,
                          operator_id,auto_job_id,generation) VALUES(?,?,'ASDM_TOOL',?,?,'SUCCESS',?,?,?)
                        """,versionId,SOURCE_PATH,finalAssetId,existing.isEmpty()?"IMPORT":"UPDATE",actor,jobId,
                        automatic?source.get("desired_generation"):null);
                return document;
            });
            db.update("INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result) VALUES(NOW(3),NOW(3),?,?,?,?,?,'SUCCESS')",prior.wikiActive()?"EXTERNAL_ASDM_WIKI_UPDATED":"EXTERNAL_ASDM_IMPORTED",actor,"WIKI_DOCUMENT",saved.id(),requestId);
            return result(prior.wikiActive()?"UPDATED":"CREATED",source,assetId,saved.id(),entries.packageFilename());
        } catch (DuplicateKeyException duplicate) {
            if (automatic) throw error("ASDM_IMPORT_IN_PROGRESS","该版本已有暂存任务，请稍后重试",HttpStatus.CONFLICT);
            Status raced=status(versionId);
            if (raced.imported()) return result("UNCHANGED",source,raced.assetId(),raced.wikiDocumentId(),raced.toolFilename());
            throw error("ASDM_IMPORT_IN_PROGRESS","该版本正在导入，请稍后重试",HttpStatus.CONFLICT);
        } catch (BusinessException ex) { throw ex; }
        catch (org.springframework.dao.DataAccessException ex) { throw ex; }
        catch (Exception ex) { throw error("ASDM_ASSET_STORAGE_ERROR","ASDM 工具包导入失败",HttpStatus.INTERNAL_SERVER_ERROR); }
        finally {
            if (!automatic && assetId!=null) {
                Integer ready=db.queryForObject("SELECT COUNT(*) FROM external_asdm_tool_asset WHERE id=? AND status='READY'",Integer.class,assetId);
                if (ready==null || ready==0) { if (objectKey!=null) storage.delete(objectKey); db.update("DELETE FROM external_asdm_tool_asset WHERE id=? AND status='STAGING'",assetId); }
            }
            try { if (outer!=null) Files.deleteIfExists(outer); if (inner!=null) Files.deleteIfExists(inner); } catch (Exception ignored) {}
        }
    }

    public ImportResult refreshLink(long versionId, long actor, String requestId) {
        Map<String,Object> source=source(versionId);
        requireCurrent(source,versionId,false);
        Status current=status(versionId);
        if (!current.imported() || !current.wikiActive()) throw error("ASDM_ASSET_NOT_FOUND","该版本没有可更新的 Wiki",HttpStatus.NOT_FOUND);
        var document=wiki.get(current.wikiDocumentId(),actor);
        String text=document.markdownContent();
        int begin=text.indexOf(BEGIN), end=text.indexOf(END);
        if (begin<0 || end<begin) throw error("ASDM_MD_MARKER_CONFLICT","Wiki 中缺少系统下载链接标记",HttpStatus.CONFLICT);
        String block=downloadBlock(current.toolFilename(),urlFor(current.assetId()));
        String replaced=text.substring(0,begin)+block+text.substring(end+END.length());
        boolean changed=!replaced.equals(text) || !"SKILL_TOOL".equals(document.knowledgeCategory());
        if (changed) transactions.executeWithoutResult(tx -> {
            requireCurrent(source,versionId,true);
            var saved=wiki.update(document.id(),new WikiDocumentService.UpdateCommand(document.title(),replaced,
                    document.versionNo(),null,null,false,"SKILL_TOOL"),actor,requestId);
            var binding=managedBinding(source);
            if (binding!=null && Objects.equals(binding.get("last_published_digest"),AsdmCommandSupport.sha256Hex(text))) {
                Long revision=db.queryForObject("SELECT approved_revision_id FROM wiki_platform_snapshot WHERE document_id=?",Long.class,saved.id());
                db.update("""
                        UPDATE external_publish_binding SET last_published_digest=?,last_published_target_revision=?
                        WHERE resource_id=? AND target_type='ASDM_TOOL' AND item_key=? AND target_id=?
                        """,AsdmCommandSupport.sha256Hex(saved.markdownContent()),revision,source.get("resource_id"),SOURCE_PATH,saved.id());
            }
        });
        return result(changed?"UPDATED":"UNCHANGED",source,current.assetId(),document.id(),current.toolFilename());
    }

    private void verifyAutomaticTarget(Map<String,Object> source,List<Long> active) {
        var binding=managedBinding(source);
        if (active.size()>1 || binding!=null && !active.contains(((Number)binding.get("target_id")).longValue()))
            throw editConflict("ASDM Wiki 来源绑定冲突或原 Wiki 已归档");
        if (active.isEmpty() && db.queryForObject("""
                 SELECT COUNT(*) FROM wiki_document WHERE source_system=? AND source_resource_id=?
                   AND source_entry_path=? AND team_id IS NULL
                 """,Integer.class,source.get("source_system"),source.get("external_resource_id"),SOURCE_PATH)>0)
            throw editConflict("原 ASDM Wiki 已归档");
    }

    private void requireManagedContent(Map<String,Object> source,WikiDocumentService.DocumentView document) {
        if (!document.platformVisible() || document.parentId()!=null)
            throw editConflict("原 ASDM Wiki 的发布范围或目录已被修改");
        var binding=managedBinding(source);
        String body=document.markdownContent();
        if (binding!=null) {
            if (!AsdmCommandSupport.sha256Hex(body).equals(binding.get("last_published_digest")))
                throw editConflict("ASDM Wiki 正文存在人工修订，请处理冲突后重试");
        } else if (!matchesLegacyPublication(source,document)) {
            throw editConflict("无法确认旧 ASDM Wiki 正文来自已发布工具包，请处理冲突后重试");
        }
    }

    private boolean matchesLegacyPublication(Map<String,Object> source,WikiDocumentService.DocumentView document) {
        String body=document.markdownContent();
        int marker=body.lastIndexOf(BEGIN);
        if (marker<0) return false;
        var link=java.util.regex.Pattern.compile("\\]\\((https?://[^\\r\\n]+/asdm-tools/download/(\\d{1,18}))\\)")
                .matcher(body.substring(marker));
        if (!link.find()) return false;
        var assets=db.queryForList("""
                SELECT a.filename,v.object_key FROM external_asdm_tool_asset a JOIN external_resource_version v ON v.id=a.resource_version_id
                WHERE a.id=? AND a.wiki_document_id=? AND a.resource_id=? AND a.status='READY'
                """,Long.parseLong(link.group(2)),document.id(),source.get("resource_id"));
        if (assets.isEmpty()) return false;
        var asset=assets.get(0);
        Path raw=null;
        try {
            raw=Files.createTempFile("asdm-previous-",".zip");
            copyOuter(asset,raw);
            var entries=AsdmOuterArchive.inspect(raw,maxInnerBytes);
            String previous=decode(AsdmOuterArchive.readMarkdown(raw,entries.markdownPath()));
            return body.equals(publicationBody(previous,(String)asset.get("filename"),link.group(1)));
        } catch (java.io.IOException ex) {
            throw error("ASDM_ASSET_STORAGE_ERROR","读取历史 ASDM 原包失败",HttpStatus.INTERNAL_SERVER_ERROR);
        } finally {
            if (raw!=null) try { Files.deleteIfExists(raw); } catch (java.io.IOException ignored) {}
        }
    }

    private Map<String,Object> managedBinding(Map<String,Object> source) {
        return db.queryForList("""
                SELECT target_id,last_published_digest FROM external_publish_binding
                WHERE resource_id=? AND target_type='ASDM_TOOL' AND item_key=?
                """,source.get("resource_id"),SOURCE_PATH).stream().findFirst().orElse(null);
    }

    private void saveManagedContent(Map<String,Object> source,WikiDocumentService.DocumentView document) {
        Long revision=db.queryForObject("SELECT approved_revision_id FROM wiki_platform_snapshot WHERE document_id=?",Long.class,document.id());
        String hash=AsdmCommandSupport.sha256Hex(document.markdownContent());
        if (managedBinding(source)==null) db.update("""
                INSERT INTO external_publish_binding(resource_id,target_type,item_key,target_id,last_success_generation,
                  last_published_digest,last_published_target_revision,sync_status) VALUES(?,'ASDM_TOOL',?,?,?,?,?,'CURRENT')
                """,source.get("resource_id"),SOURCE_PATH,document.id(),source.get("desired_generation"),hash,revision);
        else db.update("""
                UPDATE external_publish_binding SET last_success_generation=?,last_published_digest=?,
                  last_published_target_revision=?,sync_status='CURRENT' WHERE resource_id=?
                  AND target_type='ASDM_TOOL' AND item_key=? AND target_id=?
                """,source.get("desired_generation"),hash,revision,source.get("resource_id"),SOURCE_PATH,document.id());
    }

    private void copyOuter(Map<String,Object> source,Path target) throws java.io.IOException {
        try (InputStream in=storage.get((String)source.get("object_key")); var out=Files.newOutputStream(target)) {
            byte[] buffer=new byte[8192]; long count=0; int n;
            while ((n=in.read(buffer))!=-1) {
                count+=n;
                if (count>maxOuterBytes) throw error("ASDM_ARCHIVE_INVALID","ASDM 外层 ZIP 超过大小限制",HttpStatus.UNPROCESSABLE_ENTITY);
                out.write(buffer,0,n);
            }
        }
    }

    private static String publicationBody(String markdown,String filename,String url) {
        return markdown.stripTrailing()+"\n\n---\n\n"+downloadBlock(filename,url)+"\n";
    }

    private static String downloadBlock(String filename,String url) {
        return BEGIN+"\n## ASDM 工具包下载\n\n[下载 ASDM 工具包（"+escape(filename)+"）]("+url+")\n\n> 下载需要登录研途助手；下载文件为 ASDM 完整工具压缩包。\n"+END;
    }

    private static BusinessException editConflict(String message) {
        return error("EXTERNAL_TARGET_EDIT_CONFLICT",message,HttpStatus.CONFLICT);
    }

    public Map<String,Object> asset(long id) {
        List<Map<String,Object>> rows=db.queryForList("SELECT a.id,a.filename,a.size_bytes sizeBytes,a.object_key objectKey,a.status,d.title wikiTitle,d.status wikiStatus,d.platform_visible platformVisible FROM external_asdm_tool_asset a JOIN wiki_document d ON d.id=a.wiki_document_id JOIN external_resource r ON r.id=a.resource_id AND r.availability_status='ACTIVE' AND r.resource_type='ASDM-TOOL' WHERE d.external_platform_active=1 AND a.id=?",id);
        if (rows.isEmpty() || !"READY".equals(rows.get(0).get("status")) || !"ACTIVE".equals(rows.get(0).get("wikiStatus")) || !Boolean.TRUE.equals(rows.get(0).get("platformVisible")))
            throw error("ASDM_ASSET_NOT_FOUND","ASDM 工具包不可用",HttpStatus.NOT_FOUND);
        return rows.get(0);
    }
    public InputStream open(String key) { return storage.get(key); }
    @Scheduled(fixedDelayString="${integration.external.asdm-tool.orphan-sweep-ms:3600000}")
    public void removeStaleStagingAssets() {
        for (Map<String,Object> row:db.queryForList("SELECT id,object_key FROM external_asdm_tool_asset WHERE status='STAGING' AND created_at < DATE_SUB(NOW(3), INTERVAL 1 HOUR) LIMIT 100")) {
            storage.delete((String)row.get("object_key"));
            db.update("DELETE FROM external_asdm_tool_asset WHERE id=? AND status='STAGING'",row.get("id"));
        }
    }
    private void requireCurrent(Map<String,Object> source,long versionId,boolean lock) {
        var current=db.queryForMap("SELECT resource_type,current_version_id,desired_generation,availability_status FROM external_resource WHERE id=?"
                +(lock?" FOR UPDATE":""),source.get("resource_id"));
        if (!"ACTIVE".equals(current.get("availability_status")))
            throw error("EXTERNAL_RESOURCE_WITHDRAWN","ASDM 资源已下架",HttpStatus.CONFLICT);
        if (!"ASDM-TOOL".equals(current.get("resource_type")) || !versionIdEquals(current.get("current_version_id"),versionId)
                || !Objects.equals(current.get("desired_generation"),source.get("desired_generation")))
            throw error("ASDM_OLD_VERSION_NOT_CURRENT","只能处理当前外部资源版本，请刷新",HttpStatus.CONFLICT);
    }

    private Map<String,Object> source(long id) {
        List<Map<String,Object>> rows=db.queryForList("SELECT v.id,v.resource_id,v.object_key,v.storage_status,v.asdm_commands_raw_json AS asdmCommandsRawJson,v.asdm_commands_payload_sha256 AS asdmCommandsPayloadSha256,r.current_version_id,r.desired_generation,r.source_system,r.external_resource_id,r.name,v.resource_type FROM external_resource_version v JOIN external_resource r ON r.id=v.resource_id WHERE v.id=?",id);
        if (rows.isEmpty()) throw error("EXTERNAL_VERSION_NOT_FOUND","外部资源版本不存在",HttpStatus.NOT_FOUND);
        if (!"AVAILABLE".equals(rows.get(0).get("storage_status"))) throw error("EXTERNAL_VERSION_NOT_FOUND","外部资源版本不可读",HttpStatus.NOT_FOUND);
        if (!"ASDM-TOOL".equals(rows.get(0).get("resource_type"))) throw error("ASDM_RESOURCE_TYPE_MISMATCH","资源不是 ASDM-TOOL",HttpStatus.BAD_REQUEST);
        return rows.get(0);
    }
    private ImportResult result(String status,Map<String,Object> source,long assetId,long wikiId,String filename) {
        long size=db.queryForObject("SELECT size_bytes FROM external_asdm_tool_asset WHERE id=?",Long.class,assetId);
        Status current=status(((Number)source.get("id")).longValue());
        return new ImportResult(status,((Number)source.get("id")).longValue(),assetId,wikiId,(String)source.get("name"),filename,size,urlFor(assetId),"/wiki?documentId="+wikiId,current.commandMappingStatus(),current.commandMappingCount());
    }
    private String statusDownloadUrl(long assetId) {
        try { return urlFor(assetId); }
        catch (BusinessException ex) { return null; }
    }
    public String urlFor(long assetId) { return validatedBaseUrl()+"/asdm-tools/download/"+assetId; }
    private String validatedBaseUrl() {
        try {
            String value=baseUrl.strip(); URI uri=URI.create(value);
            if (!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null || value.contains("\\") || value.indexOf("//",value.indexOf("://")+3)>=0) throw new IllegalArgumentException();
            return value.replaceAll("/+$", "");
        } catch (Exception ex) { throw error("ASDM_DOWNLOAD_BASE_URL_INVALID","ASDM_TOOL_DOWNLOAD_BASE_URL 未配置或无效",HttpStatus.INTERNAL_SERVER_ERROR); }
    }
    private static boolean versionIdEquals(Object value,long id) { return value instanceof Number number && number.longValue()==id; }

    private List<AsdmCommandSupport.ToolsetCategory> parseToolsetCategories(String rawJson) {
        if (rawJson==null) return List.of();
        JsonNode root;
        try { root=mapper.readTree(rawJson); }
        catch (Exception ex) { throw error("ASDM_TOOLSET_METADATA_INVALID","工具集分类元数据无法解析",HttpStatus.UNPROCESSABLE_ENTITY); }
        return AsdmCommandSupport.parse(root, code -> {
            if (code==null || code.isBlank()) return null;
            List<String> roots=db.query("SELECT category_key FROM skill_category WHERE category_key=? AND parent_id IS NULL AND status='ACTIVE'",(rs,n)->rs.getString(1),code);
            if (roots.isEmpty()) return null;
            try { return DevelopmentStage.fromRootCategoryKey(code).name(); }
            catch (RuntimeException invalid) { return null; }
        });
    }

    /** 同版本 JSON 更新时，从已就绪资产的内层 ZIP 重新校验工具集目录。 */
    private void requireToolsetsInAsset(long assetId,List<AsdmCommandSupport.ToolsetCategory> toolsets) {
        if (toolsets.isEmpty()) return;
        Path archive=null;
        try {
            String objectKey=db.queryForObject("SELECT object_key FROM external_asdm_tool_asset WHERE id=?",String.class,assetId);
            if (objectKey==null) throw error("ASDM_TOOLSET_ARCHIVE_INVALID","ASDM 工具包资产不存在",HttpStatus.UNPROCESSABLE_ENTITY);
            archive=Files.createTempFile("asdm-asset-inspect-", ".zip");
            try (InputStream in=storage.get(objectKey); var out=Files.newOutputStream(archive)) {
                byte[] buffer=new byte[8192]; long count=0; int n;
                while ((n=in.read(buffer))!=-1) {
                    count+=n;
                    if (count>maxInnerBytes) throw error("ASDM_TOOLSET_ARCHIVE_INVALID","ASDM 工具包超过大小限制",HttpStatus.UNPROCESSABLE_ENTITY);
                    out.write(buffer,0,n);
                }
                if (count==0) throw error("ASDM_TOOLSET_ARCHIVE_INVALID","ASDM 工具包为空",HttpStatus.UNPROCESSABLE_ENTITY);
            }
            AsdmToolsetArchiveInspector.requireToolsetsPresent(
                    AsdmToolsetArchiveInspector.inspectToolsets(archive),toolsets);
        } catch (BusinessException ex) { throw ex; }
        catch (Exception ex) { throw error("ASDM_TOOLSET_ARCHIVE_INVALID","ASDM 工具包无法读取",HttpStatus.UNPROCESSABLE_ENTITY); }
        finally { if (archive!=null) try { Files.deleteIfExists(archive); } catch (Exception ignored) {} }
    }

    /** 在一个数据库事务内重建当前资产的 ACTIVE 映射；旧行保留为 SUPERSEDED 以便追溯。 */
    private int applyMappings(long assetId,long resourceId,long versionId,Map<String,Object> source,
            List<AsdmCommandSupport.ToolsetCategory> toolsets,String payloadHash,long actor) {
        try {
            db.update("UPDATE external_asdm_command_category SET mapping_status='SUPERSEDED' WHERE resource_id=? AND asset_id<>? AND mapping_status='ACTIVE'",resourceId,assetId);
            Map<String,Map<String,Object>> existing=new LinkedHashMap<>();
            for (Map<String,Object> row:db.queryForList("SELECT id,tool_name toolName,mapping_status mappingStatus FROM external_asdm_command_category WHERE asset_id=?",assetId))
                existing.put((String)row.get("toolName"),row);
            Set<String> desired=new LinkedHashSet<>();
            for (AsdmCommandSupport.ToolsetCategory toolset:toolsets) {
                desired.add(toolset.toolsetName());
                Map<String,Object> row=existing.get(toolset.toolsetName());
                if (row!=null) {
                    db.update("UPDATE external_asdm_command_category SET source_kind='EXTERNAL_ASDM_PACKAGE',source_system=?,external_resource_id=?," +
                            "first_category_code=?,development_stage=?,mapping_payload_sha256=?,mapping_status='ACTIVE',imported_by=?,imported_at=NOW(3) WHERE id=?",
                            source.get("source_system"),source.get("external_resource_id"),toolset.firstCategoryCode(),toolset.developmentStage(),payloadHash,actor,row.get("id"));
                } else {
                    db.update("INSERT INTO external_asdm_command_category(asset_id,resource_id,resource_version_id,source_kind,source_system," +
                            "external_resource_id,tool_name,first_category_code,development_stage,mapping_payload_sha256,mapping_status,imported_by) " +
                            "VALUES(?,?,?,'EXTERNAL_ASDM_PACKAGE',?,?,?,?,?,?,'ACTIVE',?)",
                            assetId,resourceId,versionId,source.get("source_system"),source.get("external_resource_id"),
                            toolset.toolsetName(),toolset.firstCategoryCode(),toolset.developmentStage(),payloadHash,actor);
                }
            }
            for (Map<String,Object> row:existing.values())
                if (!desired.contains((String)row.get("toolName")) && "ACTIVE".equals(row.get("mappingStatus")))
                    db.update("UPDATE external_asdm_command_category SET mapping_status='SUPERSEDED' WHERE id=?",row.get("id"));
            db.update("UPDATE external_asdm_command_category SET resource_version_id=? WHERE asset_id=?",versionId,assetId);
            return toolsets.size();
        } catch (BusinessException ex) { throw ex; }
        catch (org.springframework.dao.DataAccessException ex) { throw ex; }
        catch (Exception ex) { throw error("ASDM_TOOLSET_MAPPING_IMPORT_FAILED","工具集分类映射写入失败",HttpStatus.INTERNAL_SERVER_ERROR); }
    }

    private static String mappingStatus(String rawHash,String appliedHash,int count) {
        if (rawHash==null) return appliedHash==null?"NOT_PROVIDED":(count>0?"SYNCED":"OUTDATED");
        if (appliedHash==null) return "PENDING";
        return rawHash.equals(appliedHash)?"SYNCED":"OUTDATED";
    }

    private static String text(Object value) { return value==null?null:String.valueOf(value); }
    private static String requestId(String value) { return value==null||value.isBlank()?"external-integration":value; }
    private static String decode(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException ex) { throw error("ASDM_MD_INVALID","Markdown 不是有效 UTF-8",HttpStatus.UNPROCESSABLE_ENTITY); }
    }
    private static String sha256(Path path) throws Exception { MessageDigest digest=MessageDigest.getInstance("SHA-256"); try(InputStream in=Files.newInputStream(path)){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)digest.update(b,0,n);}return HexFormat.of().formatHex(digest.digest()); }
    private static String escape(String s) { return s.replace("\\","\\\\").replace("[","\\[").replace("]","\\]").replace("(","\\(").replace(")","\\)"); }
    private static BusinessException error(String code,String message,HttpStatus status) { return new BusinessException(code,message,status); }
}
