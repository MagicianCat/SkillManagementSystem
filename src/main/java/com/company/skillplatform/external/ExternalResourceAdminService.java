package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.skill.application.SkillService;
import com.company.skillplatform.skill.infrastructure.repository.SkillRepository;
import com.company.skillplatform.storage.domain.ObjectStoragePort;
import com.company.skillplatform.version.application.SkillFileService;
import com.company.skillplatform.version.application.ZipSecurityValidator;
import com.company.skillplatform.wiki.application.WikiDocumentService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ExternalResourceAdminService {
    private final JdbcTemplate db;
    private final ObjectStoragePort storage;
    private final ZipSecurityValidator skillZip;
    private final SkillService skills;
    private final SkillFileService files;
    private final SkillRepository skillRepository;
    private final WikiDocumentService wiki;
    private final TransactionTemplate transactions;

    public ExternalResourceAdminService(JdbcTemplate db, ObjectStoragePort storage, ZipSecurityValidator skillZip,
            SkillService skills, SkillFileService files, SkillRepository skillRepository,
            WikiDocumentService wiki, TransactionTemplate transactions) {
        this.db=db; this.storage=storage; this.skillZip=skillZip; this.skills=skills;
        this.files=files; this.skillRepository=skillRepository; this.wiki=wiki; this.transactions=transactions;
    }

    public void audit(String event, String targetType, Long targetId, Long actorId, String requestId) {
        db.update("INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result) VALUES(NOW(3),NOW(3),?,?,?,?,?,'SUCCESS')",
                event,actorId,targetType,targetId,requestId);
    }

    public List<Map<String,Object>> roles() {
        return db.queryForList("SELECT id,source_system AS sourceSystem,external_role_id AS externalRoleId,role_name AS roleName,status,updated_at AS updatedAt FROM external_role ORDER BY updated_at DESC");
    }

    public List<Map<String,Object>> cardEvents() {
        return db.queryForList("SELECT e.id,e.role_id roleId,e.source_system sourceSystem,e.role_name roleName,e.status,e.attempt_count attemptCount,e.last_error lastError,e.created_at createdAt,e.sent_at sentAt FROM external_role_card_event e ORDER BY e.id DESC LIMIT 100");
    }

    public Map<String,Object> retryCard(long id) {
        int updated=db.update("UPDATE external_role_card_event SET status='PENDING',next_attempt_at=NULL,last_error=NULL WHERE id=? AND status IN ('FAILED','PARTIAL') AND expires_at>NOW(3)",id);
        if(updated!=1)throw bad("EXTERNAL_CARD_RETRY_UNAVAILABLE","卡片事件不可重试或已过期");
        db.update("UPDATE external_role_card_delivery SET status='PENDING',next_attempt_at=NULL WHERE event_id=? AND status IN ('FAILED','RETRY_WAIT')",id);
        return Map.of("eventId",id,"status","PENDING");
    }

    public List<Map<String,Object>> resources(Long roleId, String type, String keyword, int page, int size) {
        return resources(roleId,type,keyword,page,size,null,null);
    }

    public List<Map<String,Object>> resources(Long roleId,String type,String keyword,int page,int size,
            String associationStatus,String availabilityStatus) {
        StringBuilder sql = new StringBuilder("SELECT r.id,r.source_system AS sourceSystem,r.external_resource_id AS externalResourceId,r.resource_type AS resourceType,r.name,r.description,r.development_stage AS developmentStage,r.sub_stage_key AS subStageKey,r.current_version_id AS currentVersionId,r.desired_generation AS desiredGeneration,r.published_generation AS publishedGeneration,                 CASE WHEN r.resource_type IN ('RULES','CONTEXT') THEN 'STORED_ONLY' ELSE COALESCE(j.status,'LEGACY') END AS autoPublishStatus,                 j.id AS autoPublishJobId,j.last_error_code AS lastErrorCode,j.last_error_message AS lastErrorMessage,v.external_version AS externalVersion,v.size_bytes AS sizeBytes,v.received_at AS receivedAt,rr.role_id AS roleId,rr.status AS associationStatus,r.availability_status AS availabilityStatus,rr.last_seen_at AS lastSeenAt,rr.inactive_at AS inactiveAt FROM external_resource r JOIN external_role_resource rr ON rr.resource_id=r.id LEFT JOIN external_resource_version v ON v.id=r.current_version_id LEFT JOIN external_auto_publish_job j ON j.resource_id=r.id AND j.generation=r.desired_generation WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (roleId != null) { sql.append(" AND rr.role_id=?"); args.add(roleId); }
        if (associationStatus!=null && !associationStatus.isBlank()) { sql.append(" AND rr.status=?"); args.add(associationStatus); }
        if (availabilityStatus!=null && !availabilityStatus.isBlank()) { sql.append(" AND r.availability_status=?"); args.add(availabilityStatus); }
        if (type != null && !type.isBlank()) { sql.append(" AND r.resource_type=?"); args.add(type); }
        if (keyword != null && !keyword.isBlank()) { sql.append(" AND (r.name LIKE ? OR r.external_resource_id LIKE ?)"); args.add("%"+keyword+"%"); args.add("%"+keyword+"%"); }
        sql.append(" ORDER BY r.updated_at DESC LIMIT ? OFFSET ?");
        int boundedSize=Math.min(Math.max(size,1),100);
        args.add(boundedSize); args.add(Math.max(page,0)*boundedSize);
        return db.queryForList(sql.toString(), args.toArray());
    }

    public List<Map<String,Object>> versions(Long resourceId) {
        return db.queryForList("SELECT v.id,v.resource_type AS resourceType,v.external_version AS externalVersion,v.file_name AS fileName,v.size_bytes AS sizeBytes,v.sha256,v.storage_status AS storageStatus,v.development_stage AS developmentStage,v.sub_stage_key AS subStageKey,v.received_at AS receivedAt FROM external_resource_version v WHERE v.resource_id=? ORDER BY v.id DESC",resourceId);
    }

    public List<Map<String,Object>> imports(Long versionId) {
        return db.queryForList("SELECT id,external_role_id AS externalRoleId,entry_path AS entryPath,target_type AS targetType,target_id AS targetId,draft_version_id AS draftVersionId,action,result,error_code AS errorCode,operator_id AS operatorId,auto_job_id AS autoJobId,generation,created_at AS createdAt FROM external_import_record WHERE resource_version_id=? ORDER BY id DESC",versionId);
    }

    public Download download(Long versionId) {
        Map<String,Object> v = version(versionId);
        try (InputStream in = storage.get((String)v.get("object_key"))) {
            byte[] bytes=in.readNBytes(50*1024*1024+1);
            if (bytes.length > 50*1024*1024) throw bad("FILE_TOO_LARGE","文件过大");
            return new Download((String)v.get("file_name"), bytes);
        } catch (IOException ex) { throw bad("STORAGE_ERROR","读取原始 ZIP 失败"); }
    }

    public SkillPreparation prepareSkill(Long versionId) {
        return prepareSkill(versionId,null);
    }

    public SkillPreparation prepareSkill(Long versionId,String requestedKey) {
        Map<String,Object> source=versionOfType(versionId,"SKILL");
        try (InputStream in=storage.get((String)source.get("object_key"))) {
            var archive=skillZip.validate(in);
            var bound=db.query("""
                    SELECT s.skill_key FROM external_import_record i
                    JOIN external_resource_version v ON v.id=i.resource_version_id
                    JOIN skill s ON s.id=i.target_id
                    WHERE v.resource_id=? AND v.resource_type='SKILL' AND i.target_type='SKILL' AND i.result='SUCCESS'
                    ORDER BY i.id DESC LIMIT 1
                    """,(rs,index)->rs.getString(1),source.get("resource_id")).stream().findFirst();
            String key=bound.orElseGet(()->{
                var identity=db.queryForMap("SELECT source_system,external_resource_id,name resource_name FROM external_resource WHERE id=?",
                        source.get("resource_id"));
                return newSkillKey(identity,archive.files().get("SKILL.md"));
            });
            if(requestedKey!=null&&!requestedKey.isBlank()&&!key.equals(requestedKey))
                throw bad("SKILL_KEY_MISMATCH","Skill Key 已由来源资源绑定，请重新解析并使用返回的 Key");
            var existing=bound.isEmpty()?null:skillRepository.findBySkillKey(key).orElseThrow();
            return new SkillPreparation(key,archive.files().size(),existing!=null,existing==null?null:existing.getId(),
                    existing==null||existing.getActiveDraftVersion()==null?null:existing.getActiveDraftVersion().getId());
        } catch (IOException ex) { throw bad("STORAGE_ERROR","读取 ZIP 失败"); }
    }

    SkillPreparation prepareSkillForImport(Long versionId) {
        db.queryForObject("""
                SELECT r.id FROM external_resource r JOIN external_resource_version v ON v.resource_id=r.id
                WHERE v.id=? FOR UPDATE
                """,Long.class,versionId);
        return prepareSkill(versionId);
    }

    private String newSkillKey(Map<String,Object> source,byte[] markdown) {
        String base=java.util.Arrays.stream(new String(markdown,StandardCharsets.UTF_8).split("\\R",40))
                .filter(line->line.startsWith("name:")).map(line->line.substring(5).trim().replaceAll("^[\"']|[\"']$",""))
                .filter(name->name.matches("[a-z0-9]+(?:-[a-z0-9]+)*")).findFirst()
                .orElseGet(()->slug((String)source.get("resource_name")));
        String resourceId=(String)source.get("external_resource_id");
        String id=slug(resourceId);
        String identity=source.get("source_system")+"\n"+resourceId;
        String suffix=id.equals(resourceId)&&id.length()<=58?id:
                trimSlug(id,45)+"-"+shortHash(identity);
        String candidate=joinKey(base,suffix);
        if(!skillRepository.existsBySkillKey(candidate))return candidate;
        candidate=joinKey(base,trimSlug(id,45)+"-"+shortHash(identity));
        if(skillRepository.existsBySkillKey(candidate))
            throw bad("SKILL_KEY_EXISTS","外部资源生成的 Skill Key 已占用");
        return candidate;
    }

    private static String slug(String text) {
        String value=text.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("^-|-$","");
        return value.isEmpty()?"skill":value;
    }

    private static String trimSlug(String text,int length) {
        return text.substring(0,Math.min(length,text.length())).replaceAll("-$","");
    }

    private static String joinKey(String base,String suffix) {
        return trimSlug(base,63-suffix.length())+"-"+suffix;
    }

    private static String shortHash(String identity) {
        try {
            var digest=java.security.MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest,0,6);
        } catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    public SkillImportResult importSkill(Long versionId, SkillImportRequest request, Long actorId, String requestId) {
        if(request==null||request.skillKey()==null) throw bad("INVALID_SKILL_KEY","请使用接口返回的 Skill Key");
        return transactions.execute(status -> {
            requireCurrentVersion(versionId,"SKILL");
            var preparation=prepareSkillForImport(versionId);
            if(!preparation.skillKey().equals(request.skillKey()))
                throw bad("SKILL_KEY_MISMATCH","Skill Key 已由来源资源绑定，请重新解析并使用返回的 Key");
            Map<String,Object> sourceVersion=versionOfType(versionId,"SKILL");
            Download raw=download(versionId);
            List<Map<String,Object>> prior=db.queryForList("SELECT target_id FROM external_import_record WHERE resource_version_id=? AND target_type='SKILL' AND result='SUCCESS' ORDER BY id DESC LIMIT 1",versionId);
            if (!prior.isEmpty() && !request.reimport()) throw bad("ALREADY_IMPORTED","该版本已导入；重新导入请明确确认");
            var existing=preparation.exists()?skillRepository.findById(preparation.skillId()).orElseThrow():null;
            if (existing!=null && !request.confirmExisting()) throw bad("SKILL_KEY_EXISTS","该来源资源已绑定 Skill，请确认更新");
            String subStageKey=(String)sourceVersion.get("sub_stage_key");
            Long categoryId=request.categoryId();
            var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            var automatic = auth instanceof ExternalPublicationAuthentication execution ? execution : null;
            if (subStageKey!=null && automatic==null) {
                List<Long> categoryIds=db.query("SELECT id FROM skill_category WHERE category_key=? AND status='ACTIVE'",(rs,n)->rs.getLong(1),subStageKey);
                if (categoryIds.isEmpty()) throw bad("INVALID_SUB_STAGE","推送的二级分类已不可用");
                categoryId=categoryIds.get(0);
            }
            Long resolvedCategoryId=categoryId;
            if (existing==null) {
                if (resolvedCategoryId==null || request.displayName()==null || request.displayName().isBlank() || request.description()==null || request.description().isBlank()) throw bad("METADATA_REQUIRED","请补齐 Skill 元数据");
                skills.create(new SkillService.CreateCommand(request.skillKey(),request.displayName(),request.description(),resolvedCategoryId,List.of(actorId),List.of(),request.teamId(),null),actorId,requestId);
            }
            var uploaded=files.upload(request.skillKey(),new ByteMultipart(raw.fileName(),raw.bytes()),"从外部资源导入",actorId,requestId);
            if (existing!=null) skills.updateExternalMetadata(request.skillKey(),request.displayName(),request.description(),resolvedCategoryId,actorId,requestId);
            Long skillId=skillRepository.findBySkillKey(request.skillKey()).orElseThrow().getId();
            db.update("""
                    INSERT INTO external_import_record(resource_version_id,target_type,target_id,draft_version_id,action,
                      result,operator_id,auto_job_id,generation) VALUES(?,'SKILL',?,?,'IMPORT_DRAFT','SUCCESS',?,?,
                      (SELECT generation FROM external_auto_publish_job WHERE id=?))
                    """,versionId,skillId,uploaded.versionId(),actorId,automatic==null?null:automatic.jobId(),
                    automatic==null?null:automatic.jobId());
            return new SkillImportResult(request.skillKey(),skillId,uploaded.versionId());
        });
    }

    public List<DocumentEntry> documents(Long versionId) {
        versionOfType(versionId,"DOCUMENT");
        return parseDocuments(versionId).entrySet().stream().map(e->new DocumentEntry(e.getKey(),e.getValue().length)).toList();
    }

    public String documentContent(Long versionId,String path) {
        versionOfType(versionId,"DOCUMENT");
        byte[] content=parseDocuments(versionId).get(path);
        if (content==null) throw bad("DOCUMENT_NOT_FOUND","ZIP 中没有该文档");
        return new String(content,StandardCharsets.UTF_8);
    }

    public Map<String,String> documentContents(Long versionId) {
        versionOfType(versionId,"DOCUMENT");
        Map<String,String> result = new LinkedHashMap<>();
        documentBytes(versionId).forEach((path, bytes) -> result.put(path, decodeMarkdown(bytes)));
        return result;
    }

    Map<String,byte[]> documentBytes(long versionId) { return parseDocuments(versionId); }

    static String decodeMarkdown(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); }
        catch (java.nio.charset.CharacterCodingException ex) { throw bad("DOCUMENT_ENCODING_INVALID","Markdown 需要 UTF-8 编码"); }
    }

    public Readiness readiness(Long roleId) {
        List<Map<String,Object>> pending = new ArrayList<>(); Set<Long> ids = new LinkedHashSet<>();
        List<Map<String,Object>> resources=db.queryForList("SELECT r.id,r.name,r.external_resource_id AS externalResourceId,r.current_version_id AS versionId FROM external_role_resource rr JOIN external_resource r ON r.id=rr.resource_id WHERE rr.role_id=? AND rr.status='ACTIVE' AND r.availability_status='ACTIVE' AND r.resource_type='SKILL'",roleId);
        for (Map<String,Object> resource:resources) {
            if(resource.get("versionId")==null){pending.add(withReason(resource,"没有当前版本"));continue;}
            Long versionId=((Number)resource.get("versionId")).longValue();
            List<Long> imported=db.query("SELECT target_id FROM external_import_record WHERE resource_version_id=? AND target_type='SKILL' AND result='SUCCESS' ORDER BY id DESC LIMIT 1",(rs,n)->rs.getLong(1),versionId);
            if(imported.isEmpty()){pending.add(withReason(resource,"当前版本尚未成功导入"));continue;}
            Integer published=db.queryForObject("SELECT COUNT(*) FROM skill s JOIN skill_version v ON v.id=s.latest_platform_approved_version_id WHERE s.id=? AND s.scope_type='PLATFORM' AND v.lifecycle_status='PUBLISHED' AND s.latest_published_version_id=v.id",Integer.class,imported.get(0));
            if(published==null||published==0)pending.add(withReason(resource,"Skill 尚未全平台发布"));
            else ids.add(imported.get(0));
        }
        return new Readiness(!resources.isEmpty() && pending.isEmpty(),pending,List.copyOf(ids));
    }

    private Map<String,Object> withReason(Map<String,Object> resource,String reason){Map<String,Object> row=new LinkedHashMap<>(resource);row.put("reason",reason);return row;}

    public List<DocumentImportResult> importDocuments(Long versionId,DocumentImportRequest request,Long actorId,String requestId) {
        String knowledgeCategory=ExternalBulkImportService.requiredWikiCategory(request==null?null:request.knowledgeCategory());
        Map<String,Object> v=versionOfType(versionId,"DOCUMENT");
        if (request==null || request.externalRoleId()==null || request.paths()==null || request.paths().isEmpty() || request.paths().size()>50) throw bad("INVALID_REQUEST","请选择角色和文档");
        Integer linked=db.queryForObject("SELECT COUNT(*) FROM external_role_resource rr JOIN external_role er ON er.id=rr.role_id WHERE rr.role_id=? AND rr.resource_id=? AND rr.status='ACTIVE' AND er.status='ACTIVE'",Integer.class,request.externalRoleId(),v.get("resource_id"));
        if (linked==null || linked==0) throw bad("ROLE_RESOURCE_MISMATCH","该角色未关联此资源");
        Readiness ready=readiness(request.externalRoleId());
        if (!ready.ready()) throw bad("ROLE_SKILLS_NOT_READY","该角色的全部当前 Skill 须先导入草稿："+ready.pendingSkills());
        if (request.skillIds()!=null) throw bad("SKILL_IDS_FORBIDDEN","Skill 关联只能由服务端确定");
        Map<String,byte[]> docs=parseDocuments(versionId);
        List<DocumentImportResult> results=new ArrayList<>();
        for (String path:new LinkedHashSet<>(request.paths())) {
            try {
                byte[] data=docs.get(path);
                if (data==null) throw bad("DOCUMENT_NOT_FOUND","ZIP 中没有该文档");
                List<Long> prior=db.query("SELECT i.target_id FROM external_import_record i JOIN wiki_document d ON d.id=i.target_id AND d.status='ACTIVE' WHERE i.resource_version_id=? AND i.external_role_id=? AND i.entry_path=? AND i.target_type='WIKI' AND i.result='SUCCESS' ORDER BY i.id DESC LIMIT 1",(rs,n)->rs.getLong(1),versionId,request.externalRoleId(),path);
                if (!prior.isEmpty()) {
                    var current=wiki.get(prior.get(0),actorId);
                    if (knowledgeCategory.equals(current.knowledgeCategory())) {
                        results.add(new DocumentImportResult(path,"UNCHANGED",prior.get(0),null,ready.skillIds()));
                    } else {
                        var updated=wiki.update(current.id(),new WikiDocumentService.UpdateCommand(current.title(),current.markdownContent(),current.versionNo(),null,null,false,knowledgeCategory),actorId,requestId);
                        results.add(new DocumentImportResult(path,"UPDATED",updated.id(),null,ready.skillIds()));
                    }
                    continue;
                }
                Long createdId=transactions.execute(status -> {
                    Readiness latest=readiness(request.externalRoleId());
                    if (!latest.ready()) throw bad("ROLE_SKILLS_NOT_READY","Skill 导入状态已变化，请刷新");
                    var created=wiki.create(new WikiDocumentService.CreateCommand(path.substring(path.lastIndexOf('/')+1).replaceFirst("(?i)\\.md$",""),request.teamId(),latest.skillIds(),new String(data,StandardCharsets.UTF_8),null,knowledgeCategory),actorId,requestId);
                    db.update("INSERT INTO external_import_record(resource_version_id,external_role_id,entry_path,target_type,target_id,action,result,operator_id) VALUES(?,?,?,'WIKI',?,'IMPORT','SUCCESS',?)",versionId,request.externalRoleId(),path,created.id(),actorId);
                    return created.id();
                });
                results.add(new DocumentImportResult(path,"CREATED",createdId,null,ready.skillIds()));
            } catch (RuntimeException ex) { results.add(new DocumentImportResult(path,"FAILED",null,ex instanceof BusinessException be?be.getCode():"IMPORT_ERROR",ready.skillIds())); }
        }
        return results;
    }

    private Map<String,byte[]> parseDocuments(Long versionId) {
        Map<String,Object> v=versionOfType(versionId,"DOCUMENT");
        Path archive=null;
        try {
            archive=Files.createTempFile("external-document-preview-",".zip");
            try (InputStream source=storage.get((String)v.get("object_key")); var sink=Files.newOutputStream(archive)) {
                byte[] chunk=new byte[8192]; long compressed=0; int n;
                while ((n=source.read(chunk))!=-1) {
                    compressed+=n;
                    if (compressed>50L*1024*1024) throw bad("ZIP_COMPRESSED_SIZE_LIMIT","ZIP 文件过大");
                    sink.write(chunk,0,n);
                }
            }
            return parseDocumentArchive(archive);
        } catch (IOException ex) {
            throw bad("ZIP_INVALID","ZIP 内容无法解析");
        } finally {
            if (archive!=null) try { Files.deleteIfExists(archive); } catch (IOException ignored) { }
        }
    }

    static Map<String,byte[]> parseDocumentArchive(Path archive) {
        Map<String,byte[]> result=new LinkedHashMap<>(); Set<String> seen=new LinkedHashSet<>(); long total=0; long started=System.nanoTime();
        try (ZipFile zip=ZipFile.builder().setPath(archive).setCharset(StandardCharsets.UTF_8).get()) {
            var entries=zip.getEntries(); byte[] buffer=new byte[8192]; int count=0;
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry=entries.nextElement();
                if (System.nanoTime()-started>15_000_000_000L) throw bad("ZIP_PARSE_TIMEOUT","ZIP 解析超时");
                if (++count>2000) throw bad("ZIP_FILE_COUNT_LIMIT","ZIP 文件数过多");
                String original=entry.getName();
                if (entry.isUnixSymlink() || original.length()>512 || original.startsWith("/") || original.matches("^[A-Za-z]:.*")
                        || original.contains("\\") || original.codePoints().anyMatch(Character::isISOControl))
                    throw bad("ZIP_PATH_INVALID","ZIP 路径不安全");
                var parts=java.util.Arrays.asList(original.split("/"));
                if (parts.contains("..")) throw bad("ZIP_PATH_INVALID","ZIP 路径不安全");
                String path=String.join("/",parts.stream().filter(part->!part.isEmpty() && !".".equals(part)).toList());
                if (entry.isDirectory()) continue;
                if (path.isEmpty() || !seen.add(path)) throw bad("ZIP_PATH_INVALID","ZIP 路径为空或重复");
                ByteArrayOutputStream out=new ByteArrayOutputStream(); int n;
                try (InputStream content=zip.getInputStream(entry)) { while ((n=content.read(buffer))!=-1) {
                    total+=n;
                    if (total>20*1024*1024 || (path.toLowerCase(java.util.Locale.ROOT).endsWith(".md") && out.size()+n>1024*1024)) throw bad("ZIP_EXPANDED_SIZE_LIMIT","ZIP 解压内容过大");
                    if (System.nanoTime()-started>15_000_000_000L) throw bad("ZIP_PARSE_TIMEOUT","ZIP 解析超时");
                    if (path.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) out.write(buffer,0,n);
                } }
                if (entry.getCompressedSize()>0 && entry.getSize()>0 && entry.getSize()/entry.getCompressedSize()>200) throw bad("ZIP_COMPRESSION_RATIO_LIMIT","ZIP 压缩比过高");
                if (path.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) result.put(path,out.toByteArray());
            }
        } catch (IOException ex) {
            throw bad("ZIP_INVALID","ZIP 内容无法解析");
        }
        return result;
    }

    private Map<String,Object> version(Long versionId) {
        List<Map<String,Object>> rows=db.queryForList("SELECT v.* FROM external_resource_version v WHERE v.id=? AND v.storage_status='AVAILABLE'",versionId);
        if (rows.isEmpty()) throw bad("VERSION_NOT_FOUND","资源版本不存在");
        return rows.get(0);
    }
    String sourceForRole(long role) {
        return db.query("SELECT source_system FROM external_role WHERE id=?",(rs,n)->rs.getString(1),role)
                .stream().findFirst().orElseThrow(()->bad("EXTERNAL_ROLE_NOT_FOUND","外部角色不存在"));
    }

    String sourceForVersion(long version) {
        return db.query("""
                SELECT r.source_system FROM external_resource r JOIN external_resource_version v ON v.resource_id=r.id WHERE v.id=?
                """,(rs,n)->rs.getString(1),version).stream().findFirst().orElseThrow(()->bad("VERSION_NOT_FOUND","资源版本不存在"));
    }

    void requireCurrentVersion(long versionId,String type) {
        var current = db.queryForList("""
                SELECT r.current_version_id,r.resource_type FROM external_resource r
                JOIN external_resource_version v ON v.resource_id=r.id WHERE v.id=? FOR UPDATE
                """,versionId).stream().findFirst().orElseThrow(() -> bad("VERSION_NOT_FOUND","资源版本不存在"));
        if (!(current.get("current_version_id") instanceof Number id) || id.longValue()!=versionId
                || !type.equals(current.get("resource_type")))
            throw new BusinessException("EXTERNAL_VERSION_NOT_CURRENT","只能处理当前外部资源版本",HttpStatus.CONFLICT);
    }

    void requireVersionType(Long id,String type) { versionOfType(id,type); }

    private Map<String,Object> versionOfType(Long id,String type) {
        Map<String,Object> row=version(id);
        if (!type.equals(row.get("resource_type"))) throw bad("RESOURCE_TYPE_MISMATCH","资源类型不匹配");
        return row;
    }
    private static BusinessException bad(String code,String message) { return new BusinessException(code,message,HttpStatus.BAD_REQUEST); }
    public record Download(String fileName,byte[] bytes) {}
    public record SkillPreparation(String skillKey,int fileCount,boolean exists,Long skillId,Long activeDraftVersionId) {}
    public record SkillImportRequest(String skillKey,String displayName,String description,Long categoryId,Long teamId,boolean confirmExisting,boolean reimport) {}
    public record SkillImportResult(String skillKey,Long skillId,Long draftVersionId) {}
    public record DocumentEntry(String path,long sizeBytes) {}
    public record Readiness(boolean ready,List<Map<String,Object>> pendingSkills,List<Long> skillIds) {}
    public record DocumentImportRequest(Long externalRoleId,List<String> paths,Long teamId,List<Long> skillIds,String knowledgeCategory) {}
    public record DocumentImportResult(String path,String status,Long wikiDocumentId,String errorCode,List<Long> linkedSkillIds) {}
    private record ByteMultipart(String filename,byte[] bytes) implements MultipartFile {
        public String getName(){return "file";} public String getOriginalFilename(){return filename;}
        public String getContentType(){return "application/zip";} public boolean isEmpty(){return bytes.length==0;}
        public long getSize(){return bytes.length;} public byte[] getBytes(){return bytes;}
        public InputStream getInputStream(){return new ByteArrayInputStream(bytes);}
        public void transferTo(java.io.File dest)throws IOException{java.nio.file.Files.write(dest.toPath(),bytes);}
    }
}
