package com.company.skillplatform.knowledge.application;

import com.company.skillplatform.external.AsdmToolImportService;
import com.company.skillplatform.wiki.application.WikiDocumentService;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class StructuredCatalogService {
    static final String RESOURCES = """
            FROM external_role er JOIN external_role_resource rr ON rr.role_id=er.id AND rr.status='ACTIVE'
            JOIN external_resource r ON r.id=rr.resource_id AND r.availability_status='ACTIVE'
            """;
    static final String WIKI = " JOIN wiki_document d ON "+ExternalWikiRoleResolver.SOURCE_MATCH;
    static final String PLATFORM = """
            JOIN wiki_platform_snapshot ps ON ps.document_id=d.id
            JOIN wiki_document_revision rev ON rev.id=ps.approved_revision_id AND rev.document_id=d.id
            """;
    static final String SKILL = """
            JOIN external_resource_version ev ON ev.resource_id=r.id
            JOIN external_import_record ir ON ir.resource_version_id=ev.id AND ir.target_type='SKILL' AND ir.result='SUCCESS'
            JOIN skill s ON s.id=ir.target_id AND s.latest_published_version_id=ir.draft_version_id
            JOIN skill_version sv ON sv.id=s.latest_published_version_id
            """;
    static final String SKILL_VISIBLE = """
            r.resource_type='SKILL' AND s.status='ACTIVE' AND s.scope_type='PLATFORM' AND s.external_source_active=1
            AND sv.lifecycle_status IN ('PUBLISHED','DEPRECATED')
            AND NOT EXISTS (SELECT 1 FROM external_publish_binding b WHERE b.resource_id=r.id
              AND b.target_type='SKILL' AND (b.sync_status<>'CURRENT' OR b.target_id<>s.id))
            AND EXISTS (SELECT 1 FROM skill_artifact artifact WHERE artifact.skill_version_id=sv.id AND artifact.status='AVAILABLE')
            """;
    private static final String DIRECT_SKILL = """
            JOIN external_resource_version ev ON ev.resource_id=r.id
            JOIN external_import_record ir ON ir.resource_version_id=ev.id AND ir.target_type='SKILL' AND ir.result='SUCCESS'
            JOIN skill s ON s.id=ir.target_id
            JOIN skill_version sv ON sv.id=ir.draft_version_id AND sv.id=
                CASE WHEN s.origin_team_id IN (:teams) THEN s.latest_published_version_id ELSE s.latest_platform_approved_version_id END
            """;
    static final String ASDM = """
            JOIN external_asdm_tool_asset a ON a.resource_id=r.id AND a.wiki_document_id=d.id
            """;
    static final String ASDM_VISIBLE = """
            r.resource_type='ASDM-TOOL' AND a.status='READY' AND d.status='ACTIVE' AND d.platform_visible=1 AND d.external_platform_active=1
            AND REGEXP_LIKE(rev.markdown_content,CONCAT('/asdm-tools/download/',a.id,'([^0-9]|$)'))
            """;
    private final NamedParameterJdbcTemplate db;
    private final WikiDocumentService wiki;
    private final AsdmToolImportService asdm;
    public StructuredCatalogService(NamedParameterJdbcTemplate db, WikiDocumentService wiki, AsdmToolImportService asdm) {
        this.db=db; this.wiki=wiki; this.asdm=asdm;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.skill.application.SkillService skills;

    static boolean archiveKind(String kind) { return "RULES".equals(kind) || "CONTEXT".equals(kind); }

    static final String ARCHIVE = """
            JOIN external_resource_version raw ON raw.id=r.current_version_id AND raw.resource_type=r.resource_type
            AND raw.storage_status='AVAILABLE'
            """;
    static final String ARCHIVE_VISIBLE = "r.resource_type IN ('RULES','CONTEXT')";

    @org.springframework.transaction.annotation.Transactional(readOnly=true)
    public Page listDirect(long user,String scope,Long roleId,String kind,String category,int page,int size,String keyword) {
        if(page<0||page>10000||size<1||size>50)throw new IllegalArgumentException("Invalid catalog pagination");
        if(!Set.of("DOCUMENT","SKILL","ASDM-TOOL","RULES","CONTEXT").contains(kind))throw new IllegalArgumentException("Invalid catalog resourceKind");
        if(category!=null){
            if(!"DOCUMENT".equals(kind))throw new IllegalArgumentException("category is only supported for DOCUMENT");
            com.company.skillplatform.wiki.domain.WikiKnowledgeCategory.parse(category,null);
        }
        if(roleId!=null)return list(user,scope,roleId,kind,category,page,size,keyword,null,null,true);
        if(archiveKind(kind))throw new IllegalArgumentException("RULES and CONTEXT require roleId");
        if("ASDM-TOOL".equals(kind))return listPlatformAsdm(user,scope,keyword,page,size);
        var paging=org.springframework.data.domain.PageRequest.of(page,size,org.springframework.data.domain.Sort.by("id"));
        if("SKILL".equals(kind)){
            var results=skills.searchAssistantSkills(keyword,null,null,null,false,"PLATFORM_PUBLIC_ONLY".equals(scope),paging);
            var items=results.stream().<Map<String,Object>>map(entry->Map.of("id",entry.skill().id(),
                    "title",entry.skill().displayName(),"skillKey",entry.skill().skillKey(),"versionId",entry.versionId(),
                    "sourceUrl","/skills/"+entry.skill().skillKey())).toList();
            return new Page(results.getTotalElements(),page,size,items);
        }
        boolean platformOnly="PLATFORM_PUBLIC_ONLY".equals(scope);
        var results=wiki.searchCatalogDocuments(user,keyword,category,platformOnly,paging);
        if(results.items().isEmpty())return new Page(results.totalElements(),page,size,List.of());
        var documentIds=results.items().stream().map(WikiDocumentService.DocumentView::id).toList();
        var revisions=db.queryForList("""
                SELECT rev.id,rev.document_id documentId,rev.revision_no revisionNo,
                       CASE WHEN ps.approved_revision_id=rev.id THEN 'PLATFORM' ELSE 'TEAM' END audience
                FROM wiki_document d LEFT JOIN wiki_platform_snapshot ps ON ps.document_id=d.id
                JOIN wiki_document_revision rev ON rev.document_id=d.id
                   AND (rev.id=d.current_revision_id OR rev.id=ps.approved_revision_id)
                WHERE d.id IN (:ids)
                """,Map.of("ids",documentIds));
        var byDocument=revisions.stream().collect(java.util.stream.Collectors.groupingBy(row->((Number)row.get("documentId")).longValue()));
        var items=new ArrayList<Map<String,Object>>();
        for(var doc:results.items()){
            var revision=byDocument.getOrDefault(doc.id(),List.of()).stream()
                    .filter(row->((Number)row.get("revisionNo")).intValue()==doc.revisionNo()).findFirst().orElse(null);
            if(revision==null)continue;
            String audience=(String)revision.get("audience");
            items.add(Map.of("id",doc.id(),"title",doc.title(),"sourceUrl",wikiUrl(doc.id(),"PLATFORM".equals(audience)),
                    "category",doc.knowledgeCategory(),"versionId",revision.get("id"),"audience",audience));
        }
        return new Page(results.totalElements(),page,size,items);
    }

    @org.springframework.transaction.annotation.Transactional(readOnly=true)
    public Page listPlatformAsdm(long user,String scope,String keyword,int page,int size) {
        if(page<0||page>10000||size<1||size>50)throw new IllegalArgumentException("Invalid catalog pagination");
        var term=keyword==null?"":keyword.strip();
        if(term.length()>200)throw new IllegalArgumentException("Catalog keyword too long");
        var args=new HashMap<String,Object>();
        args.put("keyword",term.isEmpty()?null:"%"+term.replace("!","!!").replace("%","!%").replace("_","!_")+"%");
        args.put("exact",term);
        args.put("limit",size);
        args.put("offset",(long)page*size);
        String query="SELECT DISTINCT a.id,ps.approved_title title,a.resource_version_id versionId,d.id wikiId,a.filename,a.size_bytes sizeBytes "
                +"FROM external_resource r"+WIKI+ASDM+PLATFORM+" WHERE r.availability_status='ACTIVE' AND "+ASDM_VISIBLE+"""
                AND (:keyword IS NULL OR r.name LIKE :keyword ESCAPE '!' OR ps.approved_title LIKE :keyword ESCAPE '!'
                     OR EXISTS(SELECT 1 FROM external_asdm_command_category cm WHERE cm.asset_id=a.id
                               AND cm.mapping_status='ACTIVE' AND cm.tool_name=:exact))
                """;
        long total=Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM ("+query+") catalog",args,Long.class));
        var rows=db.queryForList(query+" ORDER BY id LIMIT :limit OFFSET :offset",args);
        if(rows.isEmpty())return new Page(total,page,size,rows);
        args.put("assets",rows.stream().map(row->row.get("id")).toList());
        var labels=new HashMap<Long,List<String>>();
        db.query("""
                SELECT DISTINCT a.id,er.role_name FROM external_asdm_tool_asset a
                JOIN external_role_resource rr ON rr.resource_id=a.resource_id AND rr.status='ACTIVE'
                JOIN external_role er ON er.id=rr.role_id AND er.status='ACTIVE'
                WHERE a.id IN (:assets) ORDER BY a.id,er.role_name
                """,args,(rs,row)->Map.entry(rs.getLong(1),rs.getString(2)))
                .forEach(entry->labels.computeIfAbsent(entry.getKey(),id->new ArrayList<>()).add(entry.getValue()));
        for(var row:rows){
            long id=((Number)row.get("id")).longValue();
            row.put("roleNames",labels.getOrDefault(id,List.of()));
            row.put("audience","PLATFORM");
            row.put("sourceUrl",wikiUrl(((Number)row.get("wikiId")).longValue(),true));
            row.put("downloadUrl",asdm.urlFor(id));
        }
        return new Page(total,page,size,rows);
    }

    public Page list(long user,String scope,long roleId,String kind,String category,int page,int size) {
        return list(user,scope,roleId,kind,category,page,size,null,null);
    }

    public Page list(long user,String scope,long roleId,String kind,String category,int page,int size,String keyword,Long parentId) {
        return list(user,scope,roleId,kind,category,page,size,keyword,parentId,null);
    }

    public boolean hasVersion(long user,String scope,long roleId,String kind,String category,long objectId,long versionId,String audience) {
        String effectiveScope="PLATFORM".equals(audience)?"PLATFORM_PUBLIC_ONLY":scope;
        return list(user,effectiveScope,roleId,kind,category,0,1,null,null,objectId).items().stream().anyMatch(row->
                ((Number)row.get("versionId")).longValue()==versionId &&
                Objects.equals(Objects.toString(row.get("audience"),""),audience));
    }

    private Page list(long user,String scope,long roleId,String kind,String category,int page,int size,String keyword,Long parentId,Long objectId) {
        return list(user,scope,roleId,kind,category,page,size,keyword,parentId,objectId,false);
    }

    private Page list(long user,String scope,long roleId,String kind,String category,int page,int size,String keyword,
                      Long parentId,Long objectId,boolean direct) {
        int limit=Math.min(50,Math.max(1,size));
        if(page<0)throw new IllegalArgumentException("Invalid catalog page");
        List<Long> teamIds=teams(user,scope);
        var args=new HashMap<String,Object>();
        args.put("role",roleId); args.put("category",category); args.put("kind",kind); args.put("teams",teamIds);
        String term=keyword==null?"":keyword.strip();
        if(term.length()>200)throw new IllegalArgumentException("Catalog keyword too long");
        args.put("keyword",term.isEmpty()?null:"%"+term.replace("!","!!").replace("%","!%").replace("_","!_")+"%");
        args.put("parent",parentId);
        args.put("exact",term);
        args.put("limit",limit); args.put("offset",(long)page*limit);
        String where=" WHERE er.status='ACTIVE' AND er.id=:role AND ";
        String query=switch(kind) {
            case "DOCUMENT" -> """
                    SELECT id,title,versionId,audience,category,revisionNo FROM (
                      SELECT entries.*, ROW_NUMBER() OVER(PARTITION BY id ORDER BY audience DESC) rn FROM (
                    """+"SELECT DISTINCT d.id,ps.approved_title title,ps.approved_revision_id versionId,'PLATFORM' audience,ps.approved_knowledge_category category,rev.revision_no revisionNo "
                    +RESOURCES+WIKI+PLATFORM+where+"r.resource_type='DOCUMENT' AND d.status='ACTIVE' AND d.platform_visible=1 AND d.external_platform_active=1 AND (:category IS NULL OR ps.approved_knowledge_category=:category) AND (:parent IS NULL OR ps.approved_parent_id=:parent) AND (:keyword IS NULL OR ps.approved_title LIKE :keyword ESCAPE '!')"
                    +" UNION ALL SELECT DISTINCT d.id,d.title,d.current_revision_id versionId,'TEAM' audience,d.knowledge_category category,rev.revision_no revisionNo "
                    +RESOURCES+WIKI+" JOIN wiki_document_revision rev ON rev.id=d.current_revision_id AND rev.document_id=d.id "
                    +where+"r.resource_type='DOCUMENT' AND d.status='ACTIVE' AND d.team_id IN (:teams) AND (:category IS NULL OR d.knowledge_category=:category) AND (:parent IS NULL OR d.parent_id=:parent) AND (:keyword IS NULL OR d.title LIKE :keyword ESCAPE '!')"
                    +") entries) ranked WHERE rn=1";
            case "SKILL" -> "SELECT DISTINCT s.id,s.display_name title,sv.id versionId,s.skill_key skillKey,sv.version version,LEFT(s.description,240) description "
                    +RESOURCES+(direct?DIRECT_SKILL:SKILL)
                    +where+SKILL_VISIBLE+(direct?" AND (:keyword IS NULL OR s.display_name LIKE :keyword ESCAPE '!' OR s.skill_key LIKE :keyword ESCAPE '!')":"");
            case "ASDM-TOOL" -> "SELECT DISTINCT a.id,ps.approved_title title,a.resource_version_id versionId,d.id wikiId "
                    +RESOURCES+WIKI+ASDM+PLATFORM+where+ASDM_VISIBLE+"""
                    AND (:keyword IS NULL OR r.name LIKE :keyword ESCAPE '!' OR ps.approved_title LIKE :keyword ESCAPE '!'
                          OR EXISTS (SELECT 1 FROM external_asdm_command_category cm WHERE cm.asset_id=a.id
                                      AND cm.mapping_status='ACTIVE' AND cm.tool_name=:exact))
                    """;
            case "RULES","CONTEXT" -> "SELECT DISTINCT r.id,r.name title,raw.id versionId,raw.external_version version,"
                    +"raw.file_name fileName,LEFT(r.description,240) description,rb.role_name roleName "
                    +"FROM external_role rb JOIN external_role_resource rr ON rr.role_id=rb.id AND rr.status='ACTIVE' "
                    +"JOIN external_resource r ON r.id=rr.resource_id AND r.availability_status='ACTIVE' "+ARCHIVE
                    +" WHERE rb.status='ACTIVE' AND rb.id=:role AND r.resource_type=:kind AND "+ARCHIVE_VISIBLE
                    +" AND (:keyword IS NULL OR r.name LIKE :keyword ESCAPE '!' OR raw.file_name LIKE :keyword ESCAPE '!')";
            default -> throw new IllegalArgumentException("Unsupported catalog kind");
        };
        if(objectId!=null){
            args.put("objectId",objectId);
            query="SELECT * FROM ("+query+") selected WHERE id=:objectId";
        }
        long total=Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM ("+query+") catalog",args,Long.class));
        var rows=db.queryForList(query+" ORDER BY id LIMIT :limit OFFSET :offset",args);
        for(var row:rows){
            long id=((Number)row.get("id")).longValue();
            if (archiveKind(kind)) { row.put("resourceType",kind); row.put("roleId",roleId); continue; }
            String url=switch(kind){
                case "DOCUMENT" -> wikiUrl(id,"PLATFORM".equals(row.get("audience")));
                case "SKILL" -> "/skills/"+row.get("skillKey");
                default -> wikiUrl(((Number)row.get("wikiId")).longValue(),true);
            };
            row.put("sourceUrl",url);
            if("ASDM-TOOL".equals(kind))row.put("downloadUrl",asdm.urlFor(id));
        }
        return new Page(total,page,limit,rows);
    }

    public boolean currentDirect(long user,String scope,long role,String kind,long id,long version,String audience) {
        String effectiveScope="PLATFORM".equals(audience)?"PLATFORM_PUBLIC_ONLY":scope;
        return list(user,effectiveScope,role,kind,null,0,1,null,null,id,true).items().stream().anyMatch(row->
                ((Number)row.get("versionId")).longValue()==version &&
                Objects.equals(Objects.toString(row.get("audience"),""),audience));
    }

    public Map<String,Object> rawArchive(long user,String scope,long role,String kind,long id,long version) {
        if(!archiveKind(kind) || !currentDirect(user,scope,role,kind,id,version,""))
            throw new com.company.skillplatform.common.application.BusinessException("RESOURCE_VERSION_CHANGED",
                    "原始资源已变化或不可访问，请重新查询",org.springframework.http.HttpStatus.CONFLICT);
        return db.queryForList("""
                SELECT raw.object_key,raw.file_name FROM external_role er JOIN external_role_resource rr ON er.id=rr.role_id
                JOIN external_resource r ON r.id=rr.resource_id AND r.availability_status='ACTIVE'
                """+ARCHIVE+" WHERE er.id=:role AND er.status='ACTIVE' AND r.id=:id AND raw.id=:version AND r.resource_type=:kind AND "+ARCHIVE_VISIBLE,
                Map.of("role",role,"id",id,"version",version,"kind",kind)).stream()
                .findFirst().orElseThrow(()->new com.company.skillplatform.common.application.BusinessException(
                        "RESOURCE_VERSION_CHANGED","原始资源已变化，请重新查询",org.springframework.http.HttpStatus.CONFLICT));
    }

    public Map<Long,List<Map<String,Object>>> asdmCommands(Page assets) {
        if(assets.items().isEmpty())return Map.of();
        var ids=assets.items().stream().map(row->row.get("id")).toList();
        var commands=new LinkedHashMap<Long,List<Map<String,Object>>>();
        db.query("""
                SELECT asset_id,tool_name,first_category_code,development_stage,total FROM (
                    SELECT cm.*,ROW_NUMBER() OVER(PARTITION BY asset_id ORDER BY tool_name,id) rn,
                           COUNT(*) OVER(PARTITION BY asset_id) total
                    FROM external_asdm_command_category cm WHERE asset_id IN (:assets) AND mapping_status='ACTIVE'
                ) ranked WHERE rn<=20 ORDER BY asset_id,rn
                """,Map.of("assets",ids),(rs,row)->Map.entry(rs.getLong(1),Map.<String,Object>of("toolName",rs.getString(2),
                "category",rs.getString(3),"developmentStage",rs.getString(4),"totalMappings",rs.getInt(5))))
                .forEach(entry->commands.computeIfAbsent(entry.getKey(),id->new ArrayList<>()).add(entry.getValue()));
        return commands;
    }

    List<Long> teams(long user,String scope){
        if("PLATFORM_PUBLIC_ONLY".equals(scope))return List.of(-1L);
        var ids=wiki.visibleTeams(user).stream().map(WikiDocumentService.TeamView::id).toList();
        return ids.isEmpty()?List.of(-1L):ids;
    }

    private String wikiUrl(long id,boolean platform){return "/wiki?documentId="+id+(platform?"&audience=PLATFORM":"");}
    public record Page(long total,int page,int pageSize,List<Map<String,Object>> items) {}
}
