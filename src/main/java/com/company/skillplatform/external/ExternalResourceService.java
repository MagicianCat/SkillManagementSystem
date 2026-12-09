package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.storage.domain.ObjectStoragePort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.MultiValueMap;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ExternalResourceService {
    private static final Logger log = LoggerFactory.getLogger(ExternalResourceService.class);
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectStoragePort storage;
    private final DevelopmentStageCatalogService stages;
    private final ObjectMapper mapper;
    private final long maxBytes;
    private final long maxInnerBytes;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.knowledge.application.KnowledgeRoleMetadataSync roleMetadataSync;
    @org.springframework.beans.factory.annotation.Autowired private ExternalRoleResourceSnapshotService snapshots;
    @org.springframework.beans.factory.annotation.Autowired private io.micrometer.core.instrument.MeterRegistry metrics;
    @org.springframework.beans.factory.annotation.Autowired private com.company.skillplatform.version.application.ZipSecurityValidator skillZip;
    private ExternalRoleCardOutbox cards;
    private ExternalAutoPublishQueue autoQueue;
    private ExternalRoleUpdateBatches batches;
    @org.springframework.beans.factory.annotation.Autowired
    void setAutomation(ExternalAutoPublishQueue queue, ExternalRoleUpdateBatches updates) {
        this.autoQueue = queue;
        this.batches = updates;
    }
    @org.springframework.beans.factory.annotation.Autowired public void setCards(ExternalRoleCardOutbox value) { cards=value; }

    @org.springframework.beans.factory.annotation.Autowired
    public ExternalResourceService(JdbcTemplate db, org.springframework.transaction.PlatformTransactionManager manager,
            ObjectStoragePort storage, DevelopmentStageCatalogService stages, ObjectMapper mapper,
            @Value("${integration.external.max-file-bytes:52428800}") long maxBytes,
            @Value("${integration.external.asdm-tool.max-inner-zip-bytes:52428800}") long maxInnerBytes) {
        this(db, new TransactionTemplate(manager), storage, stages, mapper, maxBytes, maxInnerBytes);
        this.transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private ExternalResourceService(JdbcTemplate db, TransactionTemplate transactions, ObjectStoragePort storage,
            DevelopmentStageCatalogService stages, ObjectMapper mapper, long maxBytes, long maxInnerBytes) {
        this.db = db;
        this.transactions = transactions;
        this.storage = storage;
        this.stages = stages;
        this.mapper = mapper;
        this.maxBytes = maxBytes;
        this.maxInnerBytes = maxInnerBytes;
    }
    ExternalResourceService(JdbcTemplate db, TransactionTemplate transactions, ObjectStoragePort storage,
            DevelopmentStageCatalogService stages, long maxBytes) {
        this(db, transactions, storage, stages, new ObjectMapper(), maxBytes, 50L * 1024 * 1024);
    }

    public PushResult push(PushRequest request, MultiValueMap<String, MultipartFile> files, String requestId) {
        int created = 0, updated = 0, unchanged = 0;
        List<Failure> failures = new ArrayList<>();
        List<Success> successes = new ArrayList<>();
        // Role state is committed independently from resource processing, so partial resource
        // failures (or a state-only request with resources=[]) cannot roll it back.
        RoleReceipt role = roleMetadataSync == null ? new RoleReceipt(persistRole(request),null,null) : transactions.execute(status -> {
            boolean changed = persistRole(request);
            if (changed) roleMetadataSync.enqueueForRole(request.sourceSystem(), request.role().roleId());
            Long batchRequest = batches != null && autoQueue.enabledFor(request.sourceSystem()) ? batches.admit(request,requestId,changed) : null;
            return new RoleReceipt(changed,batchRequest,snapshots.begin(request,requestId,batchRequest,changed));
        });
        Long batchRequest = role.batchRequest();
        var ids = new java.util.HashSet<String>();
        for (int index = 0; index < request.resources().size(); index++) {
            ResourceInput input = request.resources().get(index);
            if (batchRequest != null) batches.keepRequest(batchRequest);
            String resourceId = input == null ? null : input.resourceId();
            String fileKey = input == null ? null : input.fileKey();
            try {
                if (role.snapshot()!=null && resourceId!=null && !ids.add(resourceId))
                    throw new ResourceFailure("DUPLICATE_RESOURCE_ID","角色资源快照包含重复的 resourceId");
                Receipt receipt = receive(request, input, files == null ? null : files.getFirst(fileKey), requestId, batchRequest, index, role.snapshot());
                switch (receipt.status()) {
                    case "CREATED" -> created++;
                    case "UPDATED" -> updated++;
                    default -> unchanged++;
                }
                successes.add(new Success(resourceId, receipt.versionId(), receipt.status()));
            } catch (ResourceFailure ex) {
                failures.add(new Failure(resourceId, fileKey, ex.code, ex.getMessage()));
                recordFailure(batchRequest, index, ex.code, ex.getMessage());
                if (role.snapshot()!=null) snapshots.failed(role.snapshot(),index,ex.code,ex.getMessage());
            } catch (Exception ex) {
                log.error("event=external.resource.push.failed requestId={} source={} resourceId={}", requestId, request.sourceSystem(), resourceId, ex);
                failures.add(new Failure(resourceId, fileKey, "STORAGE_ERROR", "资源保存失败，请重试"));
                recordFailure(batchRequest, index, "STORAGE_ERROR", "资源保存失败，请重试");
                if (role.snapshot()!=null) snapshots.failed(role.snapshot(),index,"STORAGE_ERROR","资源保存失败，请重试");
            }
        }
        boolean membershipChanged = role.snapshot()!=null && Boolean.TRUE.equals(transactions.execute(tx -> snapshots.complete(role.snapshot())));
        PushResult result=new PushResult(request.resources().size(), created, updated, unchanged, failures.size(), failures, successes, requestId);
        if (batchRequest != null) {
            try { batches.completeRequest(batchRequest); }
            catch (RuntimeException ex) { log.error("event=external.receive.complete_failed requestRow={}",batchRequest,ex); }
        }
        if(cards!=null && (autoQueue == null || !autoQueue.enabledFor(request.sourceSystem())) && (role.changed() || membershipChanged || created>0 || updated>0)) {
            try { cards.capture(request,result); }
            catch(RuntimeException ex) { log.error("event=external.role.card.capture_failed requestId={}",requestId,ex); }
        }
        return result;
    }

    private void recordFailure(Long batchRequest, int ordinal, String code, String message) {
        if (batchRequest == null) return;
        try { batches.failed(batchRequest, ordinal, code, message); }
        catch (RuntimeException ex) { log.error("event=external.receive.failure_audit_failed requestRow={} ordinal={}", batchRequest, ordinal, ex); }
    }

    private Receipt receive(PushRequest request, ResourceInput input, MultipartFile file, String requestId,
            Long batchRequest, int ordinal, ExternalRoleResourceSnapshotService.Snapshot snapshot) throws Exception {
        String resourceType = normalizeResourceType(input == null ? null : input.resourceType());
        if (input == null || blank(input.resourceId()) || blank(input.resourceName()) || blank(input.fileKey())
                || resourceType == null || !List.of("SKILL","DOCUMENT","ASDM-TOOL","RULES","CONTEXT").contains(resourceType)
                || input.resourceId().length() > 255 || input.resourceName().length() > 512 || input.fileKey().length() > 128
                || (input.description() != null && input.description().length() > 10000)
                || (input.version() != null && input.version().length() > 128)) {
            throw new ResourceFailure("INVALID_RESOURCE", "资源字段无效");
        }
        // ASDM_TOOL 仅是接收别名；入库与后续判断统一使用 ASDM-TOOL。
        JsonNode commands = input.asdmCommandsProvided() && input.asdmCommands() != null && !input.asdmCommands().isNull()
                ? input.asdmCommands() : null;
        if (commands != null && !"ASDM-TOOL".equals(resourceType))
            throw new ResourceFailure("INVALID_RESOURCE", "仅 ASDM-TOOL 可携带 asdmCommands");
        if (commands != null) {
            try {
                // 只做结构、工具集目录名格式与同数组去重；不查分类树，不展开内层 ZIP。
                AsdmCommandSupport.validateIncomingToolsets(commands);
            } catch (BusinessException badMetadata) {
                throw new ResourceFailure(badMetadata.getCode(), badMetadata.getMessage());
            }
        }
        DevelopmentStageCatalogService.ResolvedStage stage;
        try {
            if (!"SKILL".equals(resourceType) && (input.developmentStageProvided() || input.subStageKeyProvided()))
                throw new ResourceFailure("INVALID_RESOURCE", "该资源类型不允许携带研发阶段字段");
            stage = "SKILL".equals(resourceType)
                    ? stages.resolve(input.developmentStage(), input.subStageKey())
                    : new DevelopmentStageCatalogService.ResolvedStage(null, null);
        } catch (DevelopmentStageCatalogService.StageValidationException invalid) {
            throw new ResourceFailure(invalid.errorCode(), "研发阶段或细分类无效");
        }
        if (file == null || file.isEmpty()) throw new ResourceFailure("FILE_MISSING", "未找到对应上传文件");
        if (file.getSize() > maxBytes) throw new ResourceFailure("FILE_TOO_LARGE", "文件超过上传大小限制");
        String filename = file.getOriginalFilename();
        if (filename == null || !filename.toLowerCase(java.util.Locale.ROOT).endsWith(".zip") || filename.length() > 512)
            throw new ResourceFailure("INVALID_FILE_TYPE", "仅支持 ZIP 文件");
        String normalizedFilename = filename.replace('\\','/');
        String safeFilename = normalizedFilename.substring(normalizedFilename.lastIndexOf('/') + 1);
        if (safeFilename.isBlank() || safeFilename.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
            throw new ResourceFailure("INVALID_FILE_TYPE", "文件名无效");
        Path temp = Files.createTempFile("external-resource-", ".zip");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(file.getInputStream(), digest)) { Files.copy(in, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            long size = Files.size(temp);
            if (size < 4 || size > maxBytes) throw new ResourceFailure("FILE_TOO_LARGE", "文件大小无效");
            try (InputStream in = Files.newInputStream(temp)) {
                byte[] header = in.readNBytes(4);
                if (header[0] != 'P' || header[1] != 'K' || !((header[2] == 3 && header[3] == 4) || (header[2] == 5 && header[3] == 6)))
                    throw new ResourceFailure("INVALID_FILE_TYPE", "文件不是 ZIP");
            }
            try {
                if ("ASDM-TOOL".equals(resourceType)) AsdmOuterArchive.inspect(temp,maxInnerBytes);
                else if (snapshot!=null) validateArchive(temp,resourceType);
            } catch (BusinessException ex) {
                throw new ResourceFailure(ex.getCode(),ex.getMessage());
            }
            // 接收端只保留完整 JSON 与语义哈希，不解析命令或校验一级分类。
            String commandJson = null, commandHash = null;
            int commandCount = 0;
            if (commands != null) {
                commandJson = AsdmCommandSupport.canonicalJson(mapper, commands);
                if (commandJson.getBytes(StandardCharsets.UTF_8).length > AsdmCommandSupport.MAX_PAYLOAD_BYTES)
                    throw new ResourceFailure("INVALID_RESOURCE", "asdmCommands 元数据过大");
                commandHash = AsdmCommandSupport.sha256Hex(commandJson);
                commandCount = commands.size();
            }
            String sha = HexFormat.of().formatHex(digest.digest());
            final String persistedCommandJson = commandJson;
            final String persistedCommandHash = commandHash;
            final int persistedCommandCount = commandCount;
            boolean reuse = snapshot!=null && existingArchive(request,input,resourceType,sha);
            if (reuse) {
                String source=request.sourceSystem();
                metrics.counter("external.resource.dedup.hit","source",source,"type",resourceType).increment();
                metrics.counter("external.resource.storage.put.skipped","source",source,"type",resourceType).increment();
                log.debug("event=external.resource.deduplicated requestId={} source={} resourceId={} type={}",
                        requestId,source,input.resourceId(),resourceType);
            }
            String objectKey = reuse ? null : "external-resources/raw/" + UUID.randomUUID() + ".zip";
            boolean uploaded = false;
            if (!reuse) db.update("INSERT INTO external_resource_object_lease(object_key) VALUES(?)",objectKey);
            try {
                if (!reuse) {
                    uploaded = true;
                    try (InputStream in = Files.newInputStream(temp)) { storage.put(objectKey,in,size,"application/zip"); }
                }
                return transactions.execute(status -> {
                    if (snapshot!=null && !snapshots.current(snapshot))
                        throw new ResourceFailure("SNAPSHOT_SUPERSEDED","角色资源快照已被较新的请求取代");
                    Receipt receipt=persist(request,input,resourceType,safeFilename,size,sha,objectKey,stage,
                            persistedCommandJson,persistedCommandHash,persistedCommandCount,requestId,batchRequest,ordinal);
                    if (snapshot!=null) snapshots.received(snapshot,ordinal,receipt.versionId());
                    return receipt;
                });
            } finally {
                // An unchanged or rejected upload never becomes an orphan; a failed DB transaction is compensated.
                if (!reuse) try {
                    Integer referenced = db.queryForObject("SELECT COUNT(*) FROM external_resource_version WHERE object_key=?", Integer.class, objectKey);
                    if (uploaded && (referenced == null || referenced == 0)) storage.delete(objectKey);
                    db.update("DELETE FROM external_resource_object_lease WHERE object_key=?",objectKey);
                } catch (Exception ex) { log.warn("event=external.resource.compensation.pending key={}", objectKey, ex); }
            }
        } finally { Files.deleteIfExists(temp); }
    }

    private void validateArchive(Path archive,String type) {
        try {
            if ("SKILL".equals(type)) {
                skillZip.validate(Files.newInputStream(archive));
            } else if ("DOCUMENT".equals(type)) {
                var documents=ExternalResourceAdminService.parseDocumentArchive(archive);
                if (documents.isEmpty()) throw new ResourceFailure("EMPTY_DOCUMENT_PACKAGE","文档 ZIP 中没有 Markdown");
                for (byte[] markdown:documents.values()) ExternalResourceAdminService.decodeMarkdown(markdown);
            } else {
                try (var zip=org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(archive).get()) {
                    var entries=zip.getEntries();
                    int count=0;
                    long expanded=0;
                    while (entries.hasMoreElements()) {
                        var entry=entries.nextElement();
                        String name=entry.getName();
                        if (entry.isUnixSymlink() || name.startsWith("/") || name.contains("\\") ||
                                name.matches("^[A-Za-z]:.*") || java.util.List.of(name.split("/")).contains("..") ||
                                name.codePoints().anyMatch(Character::isISOControl))
                            throw new ResourceFailure("ZIP_PATH_INVALID","ZIP 路径不安全");
                        if (!zip.canReadEntryData(entry))
                            throw new ResourceFailure("ZIP_INVALID","ZIP 包含不受支持的条目");
                        if (++count>2000 || entry.getSize()<0 || (expanded+=entry.getSize())>200L*1024*1024)
                            throw new ResourceFailure("ZIP_EXPANDED_SIZE_LIMIT","ZIP 条目数量或解压体积超出限制");
                    }
                }
            }
        } catch (java.io.IOException ex) {
            throw new ResourceFailure("ZIP_INVALID","ZIP 内容无法解析");
        }
    }

    private boolean existingArchive(PushRequest request,ResourceInput input,String type,String hash) {
        var versions=db.queryForList("""
                SELECT l.external_version,v.sha256 FROM external_resource r JOIN external_resource_version v ON v.resource_id=r.id
                LEFT JOIN external_resource_version_label l ON l.version_id=v.id AND l.external_version=?
                WHERE r.source_system=? AND r.external_resource_id=? AND v.resource_type=?
                  AND (v.sha256=? OR l.version_id IS NOT NULL)
                """,input.version(),request.sourceSystem(),input.resourceId(),type,hash);
        checkVersionConflict(input,hash,versions);
        return versions.stream().anyMatch(row -> hash.equals(row.get("sha256")));
    }

    private void checkVersionConflict(ResourceInput input,String sha,List<Map<String,Object>> versions) {
        for(var version:versions) {
            if (!blank(input.version()) && input.version().equals(version.get("external_version")) && !sha.equals(version.get("sha256")))
                throw new ResourceFailure("VERSION_CONTENT_CONFLICT", "同一版本号对应不同文件内容");
        }
    }

    private Receipt persist(PushRequest request, ResourceInput input, String resourceType, String filename, long size, String sha,
            String objectKey, DevelopmentStageCatalogService.ResolvedStage stage, String commandJson, String commandHash,
            int commandCount, String requestId, Long batchRequest, int ordinal) {
        Long roleId = db.queryForObject("SELECT id FROM external_role WHERE source_system=? AND external_role_id=?", Long.class, request.sourceSystem(), request.role().roleId());
        db.update("""
                INSERT INTO external_resource(source_system,external_resource_id,resource_type,name)
                VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE id=id
                """, request.sourceSystem(), input.resourceId(), resourceType, input.resourceName());
        Map<String,Object> current = db.queryForMap("""
                SELECT id,resource_type,current_version_id,development_stage,sub_stage_key,name,description
                FROM external_resource WHERE source_system=? AND external_resource_id=? FOR UPDATE
                """, request.sourceSystem(), input.resourceId());
        long resourceId = ((Number)current.get("id")).longValue();
        boolean isNew = current.get("current_version_id") == null;
        String previousType = (String)current.get("resource_type");
        boolean typeChanged = !previousType.equals(resourceType);
        if (typeChanged && autoQueue != null && !autoQueue.typeChangeEnabled())
            throw new ResourceFailure("RESOURCE_TYPE_CONFLICT", "当前部署暂未开放资源类型变更");
        boolean metadataChanged = !java.util.Objects.equals(current.get("name"),input.resourceName())
                || !java.util.Objects.equals(current.get("description"),input.description());
        List<Map<String,Object>> versions = db.queryForList("""
                SELECT id,sha256,external_version,development_stage,sub_stage_key,asdm_commands_payload_sha256
                FROM external_resource_version WHERE resource_id=? AND resource_type=? ORDER BY id DESC
                """, resourceId, resourceType);
        DevelopmentStageCatalogService.ResolvedStage effectiveStage = stage;
        if ("SKILL".equals(resourceType) && stage.developmentStage() == null && stage.subStageKey() == null && !isNew) {
            List<Map<String,Object>> previousSkillStage = typeChanged ? versions.stream()
                    .filter(version -> version.get("sub_stage_key") != null).limit(1).toList() : List.of(current);
            if (!previousSkillStage.isEmpty()) {
                var previous = previousSkillStage.get(0);
                effectiveStage = new DevelopmentStageCatalogService.ResolvedStage(
                        (String)previous.get("development_stage"), (String)previous.get("sub_stage_key"));
            }
        }
        checkVersionConflict(input,sha,versions);
        if(snapshots!=null && !blank(input.version())) checkVersionConflict(input,sha,db.queryForList("""
                SELECT l.external_version,v.sha256 FROM external_resource_version_label l
                JOIN external_resource_version v ON v.id=l.version_id
                WHERE l.resource_id=? AND l.resource_type=? AND l.external_version=?
                """,resourceId,resourceType,input.version()));
        boolean linkChanged = snapshots==null && db.update("INSERT IGNORE INTO external_role_resource(role_id,resource_id) VALUES(?,?)", roleId, resourceId)>0;
        for (Map<String,Object> version : versions) {
            if (sha.equals(version.get("sha256"))) {
                Long existingVersionId = ((Number)version.get("id")).longValue();
                if (snapshots!=null) {
                    rememberLabel(resourceId,resourceType,input.version(),existingVersionId);
                    db.update("UPDATE external_resource_version SET file_name=?,external_version=COALESCE(NULLIF(?,''),external_version) WHERE id=?",
                            filename,input.version(),existingVersionId);
                }
                boolean sameMetadata = java.util.Objects.equals(effectiveStage.developmentStage(), version.get("development_stage"))
                        && java.util.Objects.equals(effectiveStage.subStageKey(), version.get("sub_stage_key"));
                if (!sameMetadata) {
                    db.update("UPDATE external_resource_version SET development_stage=?,sub_stage_key=? WHERE id=?",
                            effectiveStage.developmentStage(), effectiveStage.subStageKey(), existingVersionId);
                    db.update("INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result,before_json,after_json) " +
                                    "VALUES(NOW(3),NOW(3),'EXTERNAL_RESOURCE_STAGE_METADATA_UPDATED',NULL,'EXTERNAL_RESOURCE',?,?,'SUCCESS'," +
                                    "JSON_OBJECT('developmentStage',?,'subStageKey',?),JSON_OBJECT('developmentStage',?,'subStageKey',?))",
                            resourceId, requestId == null || requestId.isBlank() ? "external-integration" : requestId,
                            version.get("development_stage"), version.get("sub_stage_key"),
                            effectiveStage.developmentStage(), effectiveStage.subStageKey());
                }
                // 未携带 asdmCommands 时保留既有 JSON；显式 [] 或新数组则按哈希判断是否变化。
                String previousHash = version.get("asdm_commands_payload_sha256") == null ? null
                        : String.valueOf(version.get("asdm_commands_payload_sha256"));
                boolean commandsChanged = commandHash != null && !commandHash.equals(previousHash);
                if (commandsChanged) {
                    db.update("UPDATE external_resource_version SET asdm_commands_raw_json=?,asdm_commands_payload_sha256=? WHERE id=?",
                            commandJson, commandHash, existingVersionId);
                    db.update("INSERT INTO audit_log(time_created,time_updated,event_type,actor_user_id,target_type,target_id,request_id,result,before_json,after_json) " +
                                    "VALUES(NOW(3),NOW(3),'EXTERNAL_ASDM_COMMAND_METADATA_UPDATED',NULL,'EXTERNAL_RESOURCE_VERSION',?,?,'SUCCESS'," +
                                    "JSON_OBJECT('sha256',?),JSON_OBJECT('sha256',?, 'count',?))",
                            existingVersionId, requestId == null || requestId.isBlank() ? "external-integration" : requestId,
                            previousHash, commandHash, commandCount);
                }
                boolean changed = typeChanged || !existingVersionId.equals(current.get("current_version_id"))
                        || !sameMetadata || commandsChanged || metadataChanged;
                return accept(request, input, resourceType, previousType, effectiveStage, sha, resourceId, roleId,
                        existingVersionId, isNew, changed, linkChanged, requestId, batchRequest, ordinal);
            }
        }
        db.update("""
                INSERT INTO external_resource_version(resource_id,resource_type,external_version,file_name,size_bytes,
                  sha256,object_key,storage_status,development_stage,sub_stage_key,asdm_commands_raw_json,asdm_commands_payload_sha256)
                VALUES(?,?,?,?,?,?,?,'AVAILABLE',?,?,?,?)
                """, resourceId, resourceType, input.version(), filename, size, sha, objectKey,
                effectiveStage.developmentStage(), effectiveStage.subStageKey(), commandJson, commandHash);
        Long versionId = db.queryForObject("SELECT id FROM external_resource_version WHERE object_key=?", Long.class, objectKey);
        if(snapshots!=null) rememberLabel(resourceId,resourceType,input.version(),versionId);
        return accept(request, input, resourceType, previousType, effectiveStage, sha, resourceId, roleId,
                versionId, isNew, true, linkChanged, requestId, batchRequest, ordinal);
    }

    private void rememberLabel(long resource,String type,String label,long version) {
        if (!blank(label)) db.update("""
                INSERT INTO external_resource_version_label(resource_id,resource_type,external_version,version_id)
                VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE version_id=external_resource_version_label.version_id
                """,resource,type,label,version);
    }

    private Receipt accept(PushRequest request, ResourceInput input, String type, String previousType,
            DevelopmentStageCatalogService.ResolvedStage stage, String hash, long resourceId, long roleId,
            long versionId, boolean isNew, boolean changed, boolean linkChanged, String requestId, Long batchRequest, int ordinal) {
        Long jobId = null;
        // Each shared Wiki uses the Skills of its linked roles, so adding a role changes its publication inputs.
        changed = changed || linkChanged && "DOCUMENT".equals(type) && autoQueue!=null
                && autoQueue.enabledFor(request.sourceSystem());
        boolean queueExisting = !changed && "ASDM-TOOL".equals(type) && autoQueue!=null
                && autoQueue.enabledFor(request.sourceSystem()) && autoQueue.currentJob(resourceId)==null;
        if (changed) {
            db.update("""
                    UPDATE external_resource SET resource_type=?,current_version_id=?,name=?,description=?,
                      development_stage=?,sub_stage_key=?,desired_generation=desired_generation+1 WHERE id=?
                    """, type, versionId, input.resourceName(), input.description(), stage.developmentStage(), stage.subStageKey(), resourceId);
            if (!type.equals(previousType))
                db.update("UPDATE external_publish_binding SET sync_status='HISTORICAL' WHERE resource_id=?", resourceId);
        }
        if ((changed || queueExisting) && autoQueue != null) {
            try {
                jobId = autoQueue.changed(resourceId, versionId, roleId, requestId, request.sourceSystem(),
                        input, type, stage, hash);
            } catch (ExternalAutoPublishQueue.QueueFull ex) {
                throw new ResourceFailure("PUBLISH_QUEUE_FULL", "自动发布队列繁忙，请稍后重试");
            }
        } else if (linkChanged && autoQueue != null) {
            jobId = autoQueue.currentJob(resourceId);
        }
        if ((linkChanged || !type.equals(previousType)) && roleMetadataSync != null)
            roleMetadataSync.enqueueForResource(resourceId);
        String result = isNew ? "CREATED" : changed || linkChanged ? "UPDATED" : "UNCHANGED";
        if (batchRequest != null)
            batches.received(batchRequest, ordinal, queueExisting && !linkChanged ? "COMPENSATE" : result,
                    type, previousType, versionId, jobId);
        return new Receipt(result, versionId);
    }

    private boolean persistRole(PushRequest request) {
        RoleInput role = request.role();
        List<Map<String,Object>> before=db.queryForList("SELECT role_name,status FROM external_role WHERE source_system=? AND external_role_id=?",request.sourceSystem(),role.roleId());
        if (role.status() == null) {
            // On insert the DB default initializes ACTIVE; on update an omitted status is preserved.
            db.update("INSERT INTO external_role(source_system,external_role_id,role_name) VALUES(?,?,?) " +
                            "ON DUPLICATE KEY UPDATE role_name=VALUES(role_name)",
                    request.sourceSystem(), role.roleId(), role.roleName());
        } else {
            db.update("INSERT INTO external_role(source_system,external_role_id,role_name,status) VALUES(?,?,?,?) " +
                            "ON DUPLICATE KEY UPDATE role_name=VALUES(role_name),status=VALUES(status),updated_at=CURRENT_TIMESTAMP",
                    request.sourceSystem(), role.roleId(), role.roleName(), role.status());
        }
        return before.isEmpty() || !java.util.Objects.equals(before.get(0).get("role_name"),role.roleName()) ||
                role.status()!=null && !java.util.Objects.equals(before.get(0).get("status"),role.status());
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private static String normalizeResourceType(String value) {
        return "ASDM_TOOL".equals(value) ? "ASDM-TOOL" : value;
    }

    /** Recovers objects left behind when the process exits between MinIO and the database commit. */
    @Scheduled(fixedDelayString="${integration.external.orphan-sweep-ms:3600000}")
    public void removeStaleOrphans() {
        for (String objectKey: db.query("SELECT object_key FROM external_resource_object_lease WHERE created_at < DATE_SUB(NOW(), INTERVAL 1 HOUR) LIMIT 100",(rs,n)->rs.getString(1))) {
            try {
                Integer referenced=db.queryForObject("SELECT COUNT(*) FROM external_resource_version WHERE object_key=?",Integer.class,objectKey);
                if (referenced==null || referenced==0) storage.delete(objectKey);
                db.update("DELETE FROM external_resource_object_lease WHERE object_key=?",objectKey);
            } catch (Exception ex) { log.warn("event=external.resource.orphan.cleanup_failed key={}",objectKey,ex); }
        }
    }
    private record RoleReceipt(boolean changed, Long batchRequest, ExternalRoleResourceSnapshotService.Snapshot snapshot) {}
    private record Receipt(String status, Long versionId) {}
    public record RoleInput(String roleId, String roleName, String status) {}
    public static final class ResourceInput {
        private String resourceId;
        private String resourceName;
        private String resourceType;
        private String version;
        private String description;
        private String developmentStage;
        private String subStageKey;
        private String fileKey;
        private JsonNode asdmCommands;
        private boolean developmentStageProvided;
        private boolean subStageKeyProvided;
        private boolean asdmCommandsProvided;

        public ResourceInput() {}
        public ResourceInput(String resourceId, String resourceName, String resourceType, String version, String description, String fileKey) {
            this.resourceId=resourceId; this.resourceName=resourceName; this.resourceType=resourceType;
            this.version=version; this.description=description; this.fileKey=fileKey;
        }
        @com.fasterxml.jackson.annotation.JsonProperty public void setResourceId(String value) { resourceId=value; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setResourceName(String value) { resourceName=value; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setResourceType(String value) { resourceType=value; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setVersion(String value) { version=value; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setDescription(String value) { description=value; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setDevelopmentStage(String value) { developmentStage=value; developmentStageProvided=true; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setSubStageKey(String value) { subStageKey=value; subStageKeyProvided=true; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setFileKey(String value) { fileKey=value; }
        @com.fasterxml.jackson.annotation.JsonProperty public void setAsdmCommands(JsonNode value) { asdmCommands=value; asdmCommandsProvided=true; }
        public String resourceId(){return resourceId;} public String resourceName(){return resourceName;}
        public String resourceType(){return resourceType;} public String version(){return version;}
        public String description(){return description;} public String developmentStage(){return developmentStage;}
        public String subStageKey(){return subStageKey;} public String fileKey(){return fileKey;}
        public JsonNode asdmCommands(){return asdmCommands;}
        public boolean developmentStageProvided(){return developmentStageProvided;}
        public boolean subStageKeyProvided(){return subStageKeyProvided;}
        public boolean asdmCommandsProvided(){return asdmCommandsProvided;}
    }
    public record PushRequest(String sourceSystem, RoleInput role, List<ResourceInput> resources) {}
    public record Failure(String resourceId, String fileKey, String errorCode, String reason) {}
    public record Success(String resourceId, Long receivedVersionId, String status) {}
    public record PushResult(int total, int created, int updated, int unchanged, int failed, List<Failure> failures, List<Success> successes, String requestId) {}
    private static class ResourceFailure extends RuntimeException {
        final String code;
        ResourceFailure(String code, String message) { super(message); this.code = code; }
    }
}
