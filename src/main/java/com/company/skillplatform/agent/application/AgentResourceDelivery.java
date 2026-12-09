package com.company.skillplatform.agent.application;

import com.company.skillplatform.agent.domain.AgentRun;
import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.external.AsdmToolImportService;
import com.company.skillplatform.knowledge.application.StructuredCatalogService;
import com.company.skillplatform.storage.domain.ObjectStoragePort;
import com.company.skillplatform.wiki.application.WikiDocumentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentResourceDelivery {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final StructuredCatalogService catalog;
    private final WikiDocumentService wiki;
    private final ObjectStoragePort storage;
    private final AsdmToolImportService asdm;
    private final RetrievalPlanStore plans;
    private final com.company.skillplatform.knowledge.application.ExternalWikiRoleResolver wikiRoles;

    AgentResourceDelivery(JdbcTemplate db,ObjectMapper json,StructuredCatalogService catalog,WikiDocumentService wiki,
            ObjectStoragePort storage,AsdmToolImportService asdm,RetrievalPlanStore plans,
            com.company.skillplatform.knowledge.application.ExternalWikiRoleResolver wikiRoles) {
        this.db=db;this.json=json;this.catalog=catalog;this.wiki=wiki;this.storage=storage;this.asdm=asdm;this.plans=plans;this.wikiRoles=wikiRoles;
    }

    public String offer(String run,String kind,long id,long version,String audience,Long role,String title,String url,boolean read) {
        String ref=UUID.randomUUID().toString();
        write(run,ref,"DIRECT_RESOURCE_OFFER",new Candidate(kind,id,version,audience,role,title,url,read));
        return ref;
    }

    @Transactional
    public Map<String,Object> submit(AgentRun run,String mode,List<Selection> selections,List<String> requiredKinds,
            List<Unavailable> unavailable,List<String> catalogRefs) {
        if(requiredKinds==null || unavailable==null || catalogRefs==null || requiredKinds.size()>5 || unavailable.size()>5
                || !Set.of("ANSWER_ONLY","RESOURCES","NO_AVAILABLE_RESOURCE","CLARIFICATION").contains(mode)
                || selections==null || selections.size()>20 || "RESOURCES".equals(mode)!=!selections.isEmpty())
            throw new IllegalArgumentException("Invalid delivery declaration or selection");
        if(db.queryForList("SELECT id FROM agent_run WHERE run_key=? AND status='RUNNING' FOR UPDATE",run.runRef()).isEmpty())
            throw new BusinessException("RESOURCE_RUN_INACTIVE","本轮已结束",HttpStatus.CONFLICT);
        Map<ResourceKey,Map<String,Object>> delivered=new LinkedHashMap<>();
        for(Selection selection:selections) {
            if(selection==null || !Set.of("RESOURCE","REFERENCE").contains(Objects.toString(selection.purpose(),"")))
                throw new IllegalArgumentException("Invalid resource purpose");
            Candidate candidate=read(run.runRef(),selection.candidateRef(),"DIRECT_RESOURCE_OFFER",Candidate.class)
                    .orElseThrow(()->new IllegalArgumentException("Unknown candidateRef for this run"));
            if("REFERENCE".equals(selection.purpose()) && (!"DOCUMENT".equals(candidate.kind()) || !candidate.read()))
                throw new IllegalArgumentException("Reference Wiki requires a current-run document read");
            validate(candidate,run.userId(),run.knowledgeScope());
            var key=new ResourceKey(candidate.kind(),candidate.id(),candidate.version(),candidate.audience());
            var previous=delivered.get(key);
            if(previous!=null && ("RESOURCE".equals(previous.get("purpose")) || "REFERENCE".equals(selection.purpose()))) continue;
            String itemId=UUID.randomUUID().toString();
            String href="SKILL".equals(candidate.kind())?candidate.url():
                    "/api/v1/agent/runs/"+run.runRef()+"/resource-downloads/"+itemId;
            var card=new LinkedHashMap<String,Object>();
            card.put("itemId",itemId);
            card.put("type",candidate.kind());
            if("ASDM-TOOL".equals(candidate.kind())) card.put("assetId",candidate.id());
            card.put("title",candidate.title());
            card.put("versionId",candidate.version());
            card.put("purpose",selection.purpose());
            card.put("downloadUrl",href);
            if(candidate.url()!=null) card.put("sourceUrl",candidate.url());
            if(candidate.role()!=null) card.put("roleIds",List.of(candidate.role()));
            write(run.runRef(),itemId,"DIRECT_RESOURCE_ITEM",candidate);
            delivered.put(key,card);
        }
        var missing=new HashSet<String>();
        var validKinds=Set.of("SKILL","DOCUMENT","ASDM-TOOL","RULES","CONTEXT");
        for(var entry:unavailable){
            if(entry==null || !validKinds.contains(Objects.toString(entry.kind(),"")) ||
                    entry.reason()==null || entry.reason().isBlank() || entry.reason().length()>500)
                throw new IllegalArgumentException("Invalid unavailable resource");
            missing.add(entry.kind());
        }
        var available=delivered.keySet().stream().map(ResourceKey::kind).collect(java.util.stream.Collectors.toSet());
        if(requiredKinds.stream().anyMatch(kind->!available.contains(kind) && !missing.contains(kind)))
            throw new BusinessException("DELIVERY_INCOMPLETE","所需资源类型必须交付或明确说明不可用",HttpStatus.CONFLICT);
        if(catalogRefs.size()>8 || !catalogRefs.isEmpty() && !"RESOURCES".equals(mode))
            throw new IllegalArgumentException("Invalid selected catalogs");
        var visibleCatalogs=catalogRefs.isEmpty()?Map.<String,RetrievalPlanStore.CatalogView>of():plans.catalogViews(run.runRef());
        if(!visibleCatalogs.keySet().containsAll(catalogRefs)) throw new IllegalArgumentException("Unknown catalog for this run");
        var selectedCatalogs=catalogRefs.stream().distinct().map(id->Map.of("id",id,"type",visibleCatalogs.get(id).kind(),
                "url",RetrievalPlanStore.catalogUrl(run.runRef(),id))).toList();
        Map<String,Object> result=Map.of("deliveryMode",mode,"status",delivered.isEmpty()?"EMPTY":missing.isEmpty()?"VALID":"PARTIALLY_VALID",
                "items",delivered.values().stream().toList(),"catalogs",selectedCatalogs,"unavailable",unavailable);
        write(run.runRef(),"delivery","DIRECT_RESOURCE_RESULT",result);
        return result;
    }

    public List<Map<String,Object>> recentDelivered(String run,long user,String scope) {
        var previous=db.query("""
                SELECT prev.run_key FROM agent_run cur JOIN agent_run prev ON prev.session_id=cur.session_id
                WHERE cur.run_key=? AND prev.run_no<cur.run_no AND prev.status='SUCCEEDED'
                ORDER BY prev.run_no DESC LIMIT 2
                """,(rs,n)->rs.getString(1),run);
        List<Map<String,Object>> references=new ArrayList<>();
        for(int turn=0;turn<previous.size();turn++){
            String prior=previous.get(turn);
            var delivery=result(prior).orElse(Map.of());
            if(!(delivery.get("items") instanceof List<?> items)) continue;
            int ordinal=0;
            int skillOrdinal=0;
            for(Object row:items){
                ordinal++;
                if(!(row instanceof Map<?,?> item) || !(item.get("itemId") instanceof String id)) continue;
                var candidate=read(prior,id,"DIRECT_RESOURCE_ITEM",Candidate.class).orElse(null);
                if(candidate==null) continue;
                if("SKILL".equals(candidate.kind())) skillOrdinal++;
                try { validate(candidate,user,scope); }
                catch(BusinessException|org.springframework.security.access.AccessDeniedException ex){ continue; }
                var ref=new LinkedHashMap<String,Object>();
                ref.put("turnsAgo",turn+1);
                ref.put("displayedOrdinal",ordinal);
                ref.put("resourceKind",candidate.kind());
                ref.put("title",candidate.title());
                ref.put("versionId",candidate.version());
                if(candidate.role()!=null) ref.put("roleId",candidate.role());
                if("SKILL".equals(candidate.kind())){
                    ref.put("displayedSkillOrdinal",skillOrdinal);
                    String path=candidate.url();
                    if(path!=null && path.startsWith("/skills/"))ref.put("skillKey",path.substring(8).split("[?#]",2)[0]);
                }
                references.add(ref);
                if(references.size()==30)return references;
            }
        }
        return references;
    }

    public Optional<Map> result(String run) {
        return read(run,"delivery","DIRECT_RESOURCE_RESULT",Map.class).map(result -> {
            if (result.get("items") instanceof List<?> items) {
                for (Object item : items) {
                    if (item instanceof Map<?,?> card && "ASDM-TOOL".equals(card.get("type"))
                            && !card.containsKey("assetId") && card.get("itemId") instanceof String itemId) {
                        restoreAsdmAssetId(run,itemId,card);
                    }
                }
            }
            return result;
        });
    }

    @SuppressWarnings("unchecked")
    private void restoreAsdmAssetId(String run,String itemId,Map<?,?> card) {
        read(run,itemId,"DIRECT_RESOURCE_ITEM",Candidate.class)
                .filter(candidate -> "ASDM-TOOL".equals(candidate.kind()))
                .ifPresent(candidate -> ((Map<String,Object>) card).put("assetId",candidate.id()));
    }

    List<Map<String,Object>> skillRecommendations(String run) {
        var cards=new ArrayList<Map<String,Object>>();
        for(var entry:deliveredSkillItems(run).entrySet()) {
            var candidate=entry.getValue();
            db.query("""
                    SELECT s.skill_key,s.description,v.version FROM skill s JOIN skill_version v ON v.skill_id=s.id
                    WHERE s.id=? AND v.id=?
                    """,(rs,n)->{
                var card=new LinkedHashMap<String,Object>();
                card.put("skillKey",rs.getString("skill_key"));
                card.put("displayName",candidate.title());
                card.put("description",Objects.toString(rs.getString("description"),""));
                card.put("version",rs.getString("version"));
                card.put("versionId",candidate.version());
                card.put("detailPath",candidate.url());
                if(candidate.role()!=null) card.put("resourceAccessPath",
                        "/agent/runs/"+run+"/resource-access/"+entry.getKey());
                card.put("priority","RECOMMENDED");
                return AgentAnswerPresentation.recommendationItem(card);
            },candidate.id(),candidate.version()).forEach(cards::add);
        }
        return cards;
    }

    Map<String,Long> downloadableSkills(String run,long user,String scope) {
        var versions=new LinkedHashMap<String,Long>();
        for(var candidate:deliveredSkills(run)) {
            validate(candidate,user,scope);
            String key=db.queryForObject("SELECT skill_key FROM skill WHERE id=?",String.class,candidate.id());
            versions.putIfAbsent(key,candidate.version());
        }
        return versions;
    }

    void scopeDeliveredBundle(String run, com.company.skillplatform.bundle.application.BundleService.BundleView bundle,String scope) {
        var roots=bundle.items().stream().filter(item -> item.root()).map(item -> item.versionId())
                .collect(java.util.stream.Collectors.toSet());
        for(var candidate:deliveredSkills(run)) {
            if(candidate.role()!=null && roots.contains(candidate.version()))
                scopeBundle(bundle.id(),candidate.role(),candidate.id(),candidate.version(),scope,candidate.audience());
        }
    }

    void scopeBundle(long bundle,long role,long skill,long version,String scope,String audience) {
        db.update("""
                INSERT IGNORE INTO external_agent_bundle_scope(bundle_id,role_id,skill_id,version_id,knowledge_scope,audience)
                VALUES(?,?,?,?,?,?)
                """,bundle,role,skill,version,Objects.toString(scope,""),Objects.toString(audience,""));
    }

    private List<Candidate> deliveredSkills(String run) { return List.copyOf(deliveredSkillItems(run).values()); }

    private Map<String,Candidate> deliveredSkillItems(String run) {
        var result=result(run).orElse(Map.of());
        if(!(result.get("items") instanceof List<?> items)) return Map.of();
        var candidates=new LinkedHashMap<String,Candidate>();
        for(Object row:items) {
            if(row instanceof Map<?,?> item && "SKILL".equals(item.get("type")) && item.get("itemId") instanceof String id)
                read(run,id,"DIRECT_RESOURCE_ITEM",Candidate.class).ifPresent(candidate -> candidates.put(id,candidate));
        }
        return candidates;
    }

    public void assertResourceAccess(String run,String item,long user) {
        String scope=ownedRunScope(run,user);
        validate(deliveredCandidate(run,item),user,scope);
    }

    private String ownedRunScope(String run,long user) {
        return db.query("""
                SELECT s.knowledge_scope FROM agent_run r JOIN agent_session s ON s.id=r.session_id
                WHERE r.run_key=? AND r.status='SUCCEEDED' AND s.owner_user_id=? AND s.status='ACTIVE'
                """,(rs,n)->rs.getString(1),run,user).stream().findFirst().orElseThrow(AgentResourceDelivery::unavailable);
    }

    private Candidate deliveredCandidate(String run,String item) {
        var result=result(run).orElseThrow(AgentResourceDelivery::unavailable);
        if(!(result.get("items") instanceof List<?> items) || items.stream().noneMatch(row->
                row instanceof Map<?,?> map && item.equals(map.get("itemId")))) throw unavailable();
        return read(run,item,"DIRECT_RESOURCE_ITEM",Candidate.class).orElseThrow(AgentResourceDelivery::unavailable);
    }

    public Download download(String run,String item,long user) {
        String scope=ownedRunScope(run,user);
        Candidate c=deliveredCandidate(run,item);
        var document=validate(c,user,scope);
        return switch(c.kind()) {
            case "DOCUMENT" -> new Download(c.title()+".md","text/markdown",
                    ()->new ByteArrayInputStream(document.markdownContent().getBytes(StandardCharsets.UTF_8)));
            case "ASDM-TOOL" -> {
                var asset=asdm.asset(c.id());
                yield new Download((String)asset.get("filename"),"application/zip",()->asdm.open((String)asset.get("objectKey")));
            }
            case "RULES","CONTEXT" -> {
                var asset=catalog.rawArchive(user,scope,c.role(),c.kind(),c.id(),c.version());
                yield new Download((String)asset.get("file_name"),"application/zip",()->storage.get((String)asset.get("object_key")));
            }
            default -> throw unavailable();
        };
    }

    public List<Download> wikiDownloads(String run,List<String> items,long user) {
        return new LinkedHashSet<>(items).stream().map(item->{
            var file=download(run,item,user);
            if(!"text/markdown".equals(file.contentType())) throw unavailable();
            return file;
        }).toList();
    }

    private WikiDocumentService.DocumentView validate(Candidate c,long user,String scope) {
        if(c.role()!=null && !"DOCUMENT".equals(c.kind()) && !catalog.currentDirect(user,scope,c.role(),c.kind(),c.id(),c.version(),c.audience()))
            throw unavailable();
        if("RULES".equals(c.kind()) || "CONTEXT".equals(c.kind())) {
            if(c.role()==null) throw unavailable();
        } else if("DOCUMENT".equals(c.kind())) {
            boolean platform="PLATFORM".equals(c.audience());
            if(!platform && "PLATFORM_PUBLIC_ONLY".equals(scope)) throw unavailable();
            var doc=wiki.get(c.id(),user,platform);
            if(c.role()!=null && wikiRoles.resolve(c.id()).roles().stream().noneMatch(role->role.id()==c.role()))
                throw unavailable();
            if(!doc.active() || !Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM wiki_document_revision WHERE document_id=? AND revision_no=? AND id=?)
                    """,Boolean.class,doc.id(),doc.revisionNo(),c.version()))) throw unavailable();
            return doc;
        } else if("SKILL".equals(c.kind())) {
            if(c.role()==null && !Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM skill s JOIN skill_artifact a ON a.skill_version_id=s.latest_platform_approved_version_id
                    WHERE s.id=? AND s.status='ACTIVE' AND s.scope_type='PLATFORM' AND s.external_source_active=1
                      AND a.status='AVAILABLE' AND a.skill_version_id=?)
                    """,Boolean.class,c.id(),c.version()))) throw unavailable();
        } else if("ASDM-TOOL".equals(c.kind())) {
            asdm.asset(c.id());
            if(!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM external_asdm_tool_asset a JOIN external_resource r ON r.id=a.resource_id
                    JOIN wiki_platform_snapshot ps ON ps.document_id=a.wiki_document_id
                    JOIN wiki_document_revision rev ON rev.id=ps.approved_revision_id
                    WHERE a.id=? AND a.resource_version_id=? AND r.resource_type='ASDM-TOOL'
                    AND REGEXP_LIKE(rev.markdown_content,CONCAT('/asdm-tools/download/',a.id,'([^0-9]|$)')))
                    """,Boolean.class,c.id(),c.version()))) throw unavailable();
        } else throw unavailable();
        return null;
    }

    private void write(String run,String ref,String kind,Object value) {
        try {
            db.update("""
                    INSERT INTO agent_run_retrieval_evidence(run_key,task_id,evidence_kind,object_key,version_key,audience,metadata_json)
                    VALUES(?,'resource-v2',?,?,'','',?) ON DUPLICATE KEY UPDATE metadata_json=VALUES(metadata_json)
                    """,run,kind,ref,json.writeValueAsString(value));
        } catch(com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    private <T> Optional<T> read(String run,String ref,String kind,Class<T> type) {
        return db.query("""
                SELECT metadata_json FROM agent_run_retrieval_evidence
                WHERE run_key=? AND task_id='resource-v2' AND evidence_kind=? AND object_key=?
                """,(rs,n)->{
            try { return json.readValue(rs.getString(1),type); }
            catch(com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalStateException(ex); }
        },run,kind,ref).stream().findFirst();
    }

    private static BusinessException unavailable() {
        return new BusinessException("RESOURCE_NOT_AVAILABLE","资源不可访问或版本已变化，请重新查询",HttpStatus.NOT_FOUND);
    }

    private record ResourceKey(String kind,long id,long version,String audience) {}
    record Candidate(String kind,long id,long version,String audience,Long role,String title,String url,boolean read) {}
    public record Selection(String candidateRef,String purpose) {}
    public record Unavailable(String kind,String reason) {}
    public record Download(String filename,String contentType,java.util.function.Supplier<InputStream> stream) {}
}
