package com.company.skillplatform.agent.application;

import com.company.skillplatform.knowledge.application.StructuredCatalogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import com.company.skillplatform.knowledge.application.RoleNameMatcher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RetrievalPlanStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    public RetrievalPlanStore(JdbcTemplate db,ObjectMapper json){this.db=db;this.json=json;}

    Map<String,Object> payload(RetrievalPlanner.Plan plan) {
        boolean general="GENERAL".equals(plan.strategy());
        var capabilities=new ArrayList<>(List.of("user.context.read","knowledge.search","wiki.read","wiki.search","knowledge.catalog.list","retrieval.plan.read","retrieval.task.refine","role.resolve","retrieval.task.propose"));
        boolean recommend=plan.tasks().stream().anyMatch(task->"RECOMMEND".equals(task.resourceKind()));
        if(plan.tasks().stream().anyMatch(task->"SKILL_READ".equals(task.resourceKind())))capabilities.addAll(List.of("skill.detail","skill.file.read"));
        if(recommend)capabilities.addAll(List.of("skill.search","skill.detail","skill.file.read","recommendation.submit"));
        boolean enterprise=plan.tasks().stream().anyMatch(task->"CATEGORY_PREFER".equals(task.resourceKind()));
        if(enterprise)capabilities.addAll(List.of("feishu.search","feishu.read"));
        else if(plan.tasks().stream().anyMatch(task->"FEISHU_READ".equals(task.resourceKind())))capabilities.add("feishu.read");
        if(general)capabilities.clear();
        var result=new LinkedHashMap<String,Object>();
        result.put("schemaVersion",2);
        result.put("status","READY");
        var intents=List.of(general?"GENERAL_CHAT":"ROLE_CONTEXT");
        result.put("intents",intents);
        result.put("constraints",List.of());
        var artifacts=new LinkedHashSet<String>();
        artifacts.add("ANSWER");
        for(var task:plan.tasks())artifacts.add(switch(task.resourceKind()){
            case "SKILL" -> "SKILL_CATALOG";
            case "RECOMMEND" -> "SKILL";
            case "SKILL_READ" -> "SOURCE_LINK";
            case "ASDM-TOOL" -> "ASDM_CATALOG";
            default -> "WIKI_CATALOG";
        });
        result.put("allowedArtifacts",artifacts);
        result.put("allowedCapabilities",capabilities);
        result.put("policyKeys",general?List.of("CHAT"):recommend?List.of("WIKI","SKILL"):enterprise?List.of("KNOWLEDGE"):List.of("WIKI"));
        result.put("recommendSkills",recommend);
        result.put("retrieval",plan);
        return result;
    }

    public Map<String,Object> save(String runKey,RetrievalPlanner.Plan plan) {
        return save(runKey,plan,null);
    }

    public Map<String,Object> save(String runKey,RetrievalPlanner.Plan plan,String route) {
        var result=payload(plan);
        if(route!=null)result.put("route",route);
        insert(runKey,result,2);
        return result;
    }

    @org.springframework.beans.factory.annotation.Value("${agent.retrieval.resource-protocol-v2:true}")
    private boolean resourceProtocolV2;

    public boolean resourceProtocolV2(String run) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_run_intent_plan WHERE run_key=? AND schema_version=4
                AND JSON_EXTRACT(retrieval_plan_json,'$.resourceProtocolVersion')=2)
                """,Boolean.class,run));
    }

    public Map<String,Object> saveDirect(String runKey) {
        var contract=new LinkedHashMap<String,Object>();
        contract.put("schemaVersion",4);
        if(resourceProtocolV2)contract.put("resourceProtocolVersion",2);
        contract.put("route","DSH_DIRECT");
        contract.put("status","READY");
        contract.put("intents",List.of());
        contract.put("constraints",List.of());
        contract.put("policyKeys",List.of());
        contract.put("recommendSkills",false);
        contract.put("allowedArtifacts",List.of("ANSWER","SKILL","SOURCE_LINK"));
        contract.put("allowedCapabilities",List.of("user.context.read","retrieval.plan.read","role.resolve",
                "knowledge.catalog.list","knowledge.search","wiki.search","wiki.read","skill.search","skill.detail",
                "skill.file.read","feishu.search","feishu.read",resourceProtocolV2?"resource.recommendation.submit":"recommendation.submit"));
        contract.put("modelAdvice",Map.of("status","SKIPPED"));
        contract.put("catalogViews",Map.of());
        insert(runKey,contract,4);
        return contract;
    }

    public boolean isDirect(String runKey) {
        if(runKey==null)return false;
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM agent_run_intent_plan WHERE run_key=? AND schema_version=4)",
                Boolean.class,runKey));
    }

    public record CatalogView(String kind,Long roleId,String category,String keyword,int size,Long initialTotal) {}

    public static String catalogUrl(String runKey,String catalogId) {
        return "/agent?catalogRun="+runKey+"&catalogId="+catalogId;
    }

    public String saveCatalogView(String runKey,CatalogView view) {
        String id="c"+java.util.UUID.randomUUID().toString().replace("-","");
        db.update("""
                UPDATE agent_run_intent_plan SET retrieval_plan_json=JSON_SET(
                    retrieval_plan_json, CONCAT('$.catalogViews.',?),CAST(? AS JSON))
                WHERE run_key=? AND schema_version=4
                """,id,encode(view),runKey);
        return id;
    }

    public Map<String,CatalogView> catalogViews(String runKey) {
        return db.query("""
                SELECT JSON_EXTRACT(retrieval_plan_json,'$.catalogViews') FROM agent_run_intent_plan
                WHERE run_key=? AND schema_version=4
                """,(rs,row)->{
            var raw=rs.getString(1);
            if(raw==null)return Map.<String,CatalogView>of();
            var result=new LinkedHashMap<String,CatalogView>();
            decodeMap(raw).forEach((id,view)->result.put(id,json.convertValue(view,CatalogView.class)));
            return result;
        },runKey).stream().findFirst().orElse(Map.of());
    }

    public void recordDirect(String run,String group,String kind,String object,String version,String audience,
                             Map<String,Object> metadata) {
        try{
            db.update("""
                    INSERT INTO agent_run_retrieval_evidence(run_key,task_id,evidence_kind,object_key,version_key,audience,metadata_json)
                    VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE metadata_json=VALUES(metadata_json)
                    """,run,group,"DIRECT_"+kind,object,version,audience,encode(metadata));
        }catch(org.springframework.dao.DataAccessException error){
            org.slf4j.LoggerFactory.getLogger(RetrievalPlanStore.class)
                    .warn("Could not record direct retrieval evidence for run {} ({})",run,kind);
        }
    }

    public void recordDirectCatalog(String runKey,String id,String kind,StructuredCatalogService.Page page) {
        int ordinal=page.page()*page.pageSize();
        for(var item:page.items()){
            var reference=new LinkedHashMap<>(item);
            reference.put("ordinal",++ordinal);
            recordDirect(runKey,id,kind,String.valueOf(item.get("id")),
                    String.valueOf(item.getOrDefault("versionId","")),String.valueOf(item.getOrDefault("audience","")),reference);
        }
    }

    public List<Map<String,Object>> directReferences(String runKey) {
        return db.query("""
                SELECT e.evidence_kind,e.object_key,e.version_key,e.audience,e.metadata_json
                FROM agent_run cur JOIN agent_run prev ON prev.session_id=cur.session_id
                  AND prev.run_no BETWEEN cur.run_no-2 AND cur.run_no-1
                JOIN agent_run_retrieval_evidence e ON e.run_key=prev.run_key
                WHERE cur.run_key=? AND prev.status='SUCCEEDED'
                  AND ((e.evidence_kind LIKE 'DIRECT!_%' ESCAPE '!' AND e.evidence_kind NOT IN ('DIRECT_FEISHU_OFFER','DIRECT_RESOURCE_OFFER','DIRECT_RESOURCE_ITEM','DIRECT_RESOURCE_RESULT')) OR
                       (e.evidence_kind IN ('ASDM-TOOL','DOCUMENT','SKILL')
                        AND JSON_EXTRACT(e.metadata_json,'$.presentedOrdinal') IS NOT NULL))
                ORDER BY prev.run_no DESC,e.id LIMIT 30
                """,(rs,row)->{
            var item=new LinkedHashMap<>(decodeMap(rs.getString(5)));
            item.putIfAbsent("kind",rs.getString(1).replaceFirst("^DIRECT_",""));
            if(item.containsKey("presentedOrdinal"))item.putIfAbsent("ordinal",item.get("presentedOrdinal"));
            item.putIfAbsent("objectKey",rs.getString(2));
            item.putIfAbsent("versionKey",rs.getString(3));
            item.putIfAbsent("audience",rs.getString(4));
            return item;
        },runKey);
    }

    public List<Map<String,Object>> directSources(String runKey) {
        return db.query("""
                SELECT metadata_json FROM agent_run_retrieval_evidence WHERE run_key=?
                  AND evidence_kind IN ('DIRECT_WIKI_READ','DIRECT_SKILL_READ','DIRECT_FEISHU_READ')
                ORDER BY id LIMIT 40
                """,(rs,row)->decodeMap(rs.getString(1)),runKey);
    }

    void insert(String runKey,Map<String,Object> result,int schema) {
        db.update("""
                INSERT INTO agent_run_intent_plan(run_key,status,intents_json,constraints_json,allowed_artifacts_json,
                    allowed_capabilities_json,registry_snapshot_json,model_key,decision_latency_ms,schema_version,
                    retrieval_plan_json,model_advice_json,plan_revision)
                VALUES (?,?,?,?,?,?,'{}','deterministic',0,?,?,
                    '{"status":"SKIPPED"}',1)
                """,runKey,result.get("status"),encode(result.get("intents")),encode(result.get("constraints")),
                encode(result.get("allowedArtifacts")),encode(result.get("allowedCapabilities")),schema,encode(result));
    }

    public Optional<RetrievalPlanner.Plan> find(String runKey) {
        if(runKey==null)return Optional.empty();
        return db.query("""
                SELECT retrieval_plan_json FROM agent_run_intent_plan WHERE run_key=? AND schema_version IN (2,3)
                """,(rs,row)->decode(rs.getString(1)),runKey).stream().filter(Objects::nonNull).findFirst();
    }

    @Transactional
    public Map<String,Object> refine(String runKey,String taskId,int revision,String category,String evidence) {
        if(evidence==null||evidence.isBlank()||evidence.length()>100)
            throw RetrievalScopeGuard.denied();
        var rows=db.query("""
                SELECT p.retrieval_plan_json,m.content FROM agent_run_intent_plan p
                JOIN agent_run r ON r.run_key=p.run_key
                JOIN agent_message m ON m.run_id=r.id AND m.role='USER'
                WHERE p.run_key=? AND p.plan_revision=? AND p.schema_version IN (2,3) AND r.status='RUNNING'
                """,(rs,index)->new String[]{rs.getString(1),rs.getString(2)},runKey,revision);
        if(rows.size()!=1||!rows.get(0)[1].contains(evidence))throw RetrievalScopeGuard.denied();
        String requiredText=switch(category==null?"":category){
            case "PROJECT_CONTEXT" -> "项目上下文";
            case "SKILL_TOOL" -> "Skill 与工具";
            case "FDE_WIKI" -> "FDE";
            case "RULES" -> "规约";
            case "INTERNAL_KNOWLEDGE" -> "内部知识";
            default -> throw RetrievalScopeGuard.denied();
        };
        if(!evidence.toLowerCase(Locale.ROOT).contains(requiredText.toLowerCase(Locale.ROOT)))throw RetrievalScopeGuard.denied();
        var plan=decode(rows.get(0)[0]);
        var task=plan.tasks().stream().filter(item->item.taskId().equals(taskId)&&"DOCUMENT".equals(item.resourceKind()))
                .findFirst().orElseThrow(RetrievalScopeGuard::denied);
        if(task.category()!=null&&!task.category().equals(category))throw RetrievalScopeGuard.denied();
        var narrowed=new RetrievalPlanner.Task(task.taskId(),task.roleId(),task.resourceKind(),category,task.stage(),task.objectId(),task.versionId(),task.skillKey(),task.strategy(),task.audience());
        var tasks=plan.tasks().stream().map(item->item.taskId().equals(taskId)?narrowed:item).toList();
        var updated=new RetrievalPlanner.Plan(plan.strategy(),tasks.get(0),plan.roles(),tasks);
        int count=db.update("""
                UPDATE agent_run_intent_plan SET retrieval_plan_json=JSON_SET(retrieval_plan_json,'$.retrieval',CAST(? AS JSON)),
                    plan_revision=plan_revision+1 WHERE run_key=? AND plan_revision=? AND schema_version IN (2,3)
                """,encode(updated),runKey,revision);
        if(count!=1)throw RetrievalScopeGuard.denied();
        return Map.of("revision",revision+1,"retrieval",updated);
    }

    public int revision(String runKey) {
        return Optional.ofNullable(db.queryForObject("SELECT plan_revision FROM agent_run_intent_plan WHERE run_key=?",
                Integer.class,runKey)).orElse(0);
    }

    public Map<String,Object> scopeHints(String runKey){
        if(runKey==null)return Map.of();
        return db.query("""
                SELECT JSON_EXTRACT(retrieval_plan_json,'$.scopeHints') FROM agent_run_intent_plan
                WHERE run_key=? AND schema_version=3
                """,(rs,row)->rs.getString(1),runKey).stream().filter(Objects::nonNull).findFirst()
                .map(this::decodeMap).orElseGet(Map::of);
    }

    private Map<String,Object> decodeMap(String value){
        try{return json.readValue(value,new com.fasterxml.jackson.core.type.TypeReference<>(){});}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
    }

    public long recordNonRole(String run,String task,String kind,String object,String version,String audience,
                              Map<String,Object> data){
        db.update("""
                INSERT INTO agent_run_retrieval_evidence(run_key,task_id,evidence_kind,object_key,version_key,audience,metadata_json)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE metadata_json=VALUES(metadata_json)
                """,run,task,kind,object,version,audience,encode(data));
        return db.queryForObject("""
                SELECT id FROM agent_run_retrieval_evidence
                WHERE run_key=? AND task_id=? AND evidence_kind=? AND object_key=? AND version_key=? AND audience=?
                """,Long.class,run,task,kind,object,version,audience);
    }

    public boolean hasNonRoleEvidence(String run,String task,String kind,String object,String version){
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_run_retrieval_evidence WHERE run_key=? AND task_id=? AND evidence_kind=?
                  AND (? IS NULL OR object_key=?) AND (? IS NULL OR version_key=?))
                """,Boolean.class,run,task,kind,object,object,version,version));
    }

    public Map<String,Object> nonRoleMetadata(String run,String task,String kind,String object,String version){
        return db.query("""
                SELECT metadata_json FROM agent_run_retrieval_evidence
                WHERE run_key=? AND task_id=? AND evidence_kind=? AND object_key=? AND version_key=? LIMIT 1
                """,(rs,row)->decodeMap(rs.getString(1)),run,task,kind,object,version).stream().findFirst().orElse(Map.of());
    }

    public Map<String,Object> priorFeishuSource(String run,long referenceId){
        return db.query("""
                SELECT e.metadata_json FROM agent_run cur JOIN agent_run prev
                  ON prev.session_id=cur.session_id AND prev.run_no=cur.run_no-1
                JOIN agent_run_retrieval_evidence e ON e.run_key=prev.run_key
                WHERE cur.run_key=? AND prev.status='SUCCEEDED' AND e.id=? AND e.evidence_kind='NON_ROLE_FEISHU_READ'
                """,(rs,row)->decodeMap(rs.getString(1)),run,referenceId).stream().findFirst().orElse(Map.of());
    }

    public boolean hasPriorNonRole(String run){return !priorNonRoleReferences(run).isEmpty();}

    public List<NonRoleReference> priorNonRoleReferences(String run){
        return db.query("""
                SELECT e.id,e.evidence_kind,e.object_key,e.version_key,e.audience,e.metadata_json
                FROM agent_run cur JOIN agent_run prev ON prev.session_id=cur.session_id AND prev.run_no=cur.run_no-1
                JOIN agent_run_retrieval_evidence e ON e.run_key=prev.run_key
                WHERE cur.run_key=? AND prev.status='SUCCEEDED'
                  AND e.evidence_kind IN ('NON_ROLE_WIKI_READ','NON_ROLE_RECOMMENDED','NON_ROLE_SKILL_READ','NON_ROLE_FEISHU_READ')
                ORDER BY e.id LIMIT 40
                """,(rs,row)->reference(rs),run).stream().distinct().toList();
    }

    public NonRoleReference nonRoleCandidate(String run,long id){
        return db.query("""
                SELECT id,evidence_kind,object_key,version_key,audience,metadata_json
                FROM agent_run_retrieval_evidence WHERE run_key=? AND id=? AND evidence_kind='NON_ROLE_SKILL_CANDIDATE'
                  AND JSON_EXTRACT(metadata_json,'$.exact')=true
                """,(rs,row)->reference(rs),run,id).stream().findFirst().orElse(null);
    }

    public NonRoleReference priorNonRoleTarget(String run,Long ref,String question,String kind){
        if(ref==null)return null;
        String text=RoleNameMatcher.normalize(question);
        var ordinal=java.util.regex.Pattern.compile("第\\s*([一二三四五1-5])\\s*[个项篇]").matcher(text);
        String targetKind=switch(kind){
            case "SKILL_READ" -> "SKILL";
            case "FEISHU_READ" -> "FEISHU";
            default -> "WIKI";
        };
        var prior=priorNonRoleReferences(run).stream().filter(r->targetKind.equals(r.kind())).toList();
        if(ordinal.find()){
            String n=ordinal.group(1);
            int number="一二三四五".contains(n)?"一二三四五".indexOf(n)+1:Integer.parseInt(n);
            prior=prior.stream().filter(r->r.ordinal()==number).toList();
        }else if(!text.matches("(?s).*(?:刚才|上面|上一轮|里面|这篇|那篇|这个|那个).*"))return null;
        return prior.size()==1&&prior.get(0).referenceId()==ref?prior.get(0):null;
    }

    private NonRoleReference reference(java.sql.ResultSet rs) throws java.sql.SQLException {
        var m=decodeMap(rs.getString(6));
        if("NON_ROLE_FEISHU_READ".equals(rs.getString(2)))
            return new NonRoleReference(rs.getLong(1),"FEISHU",0,0,null,null,null,null,0,
                    rs.getString(3),rs.getString(4));
        return new NonRoleReference(rs.getLong(1),"NON_ROLE_WIKI_READ".equals(rs.getString(2))?"WIKI":"SKILL",
                rs.getLong(3),rs.getLong(4),rs.getString(5),(String)m.get("title"),(String)m.get("skillKey"),
                (String)m.get("category"),m.get("ordinal") instanceof Number n?n.intValue():0,null,null);
    }

    public List<Map<String,Object>> nonRoleSources(String run){
        return db.query("""
                SELECT metadata_json FROM agent_run_retrieval_evidence
                WHERE run_key=? AND evidence_kind IN ('NON_ROLE_WIKI_READ','NON_ROLE_SKILL_READ','NON_ROLE_FEISHU_READ')
                ORDER BY id LIMIT 12
                """,(rs,row)->decodeMap(rs.getString(1)),run);
    }

    public record NonRoleReference(long referenceId,String kind,long id,long version,String audience,
                                   String title,String skillKey,String category,int ordinal,String docId,String docType){}

    public Optional<RetrievalPlanner.Plan> priorCatalog(String runKey) {
        return db.query("""
                SELECT p.retrieval_plan_json FROM agent_run current_run
                JOIN agent_run prev ON prev.session_id=current_run.session_id AND prev.run_no=current_run.run_no-1
                JOIN agent_run_intent_plan p ON p.run_key=prev.run_key AND p.schema_version IN (2,3)
                WHERE current_run.run_key=? AND prev.status='SUCCEEDED'
                  AND EXISTS (SELECT 1 FROM agent_run_retrieval_evidence evidence WHERE evidence.run_key=prev.run_key)
                """,(rs,row)->decode(rs.getString(1)),runKey).stream().filter(Objects::nonNull).findFirst();
    }

    @Transactional
    public void record(String runKey,RetrievalPlanner.Task task,StructuredCatalogService.Page page) {
        for(var item:page.items())db.update("""
                INSERT INTO agent_run_retrieval_evidence(run_key,task_id,evidence_kind,object_key,version_key,audience,metadata_json)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE metadata_json=JSON_MERGE_PATCH(metadata_json,VALUES(metadata_json))
                """,runKey,task.taskId(),task.resourceKind(),String.valueOf(item.get("id")),String.valueOf(item.get("versionId")),
                String.valueOf(item.getOrDefault("audience","")),encode(item));
    }

    public List<PriorReference> priorReferences(String runKey) {
        return db.query("""
                SELECT e.id,e.task_id,e.evidence_kind,e.object_key,e.version_key,e.audience,
                    e.metadata_json,p.retrieval_plan_json
                FROM agent_run current_run
                JOIN agent_run prev ON prev.session_id=current_run.session_id AND prev.run_no=current_run.run_no-1
                JOIN agent_run_intent_plan p ON p.run_key=prev.run_key AND p.schema_version IN (2,3)
                JOIN agent_run_retrieval_evidence e ON e.run_key=prev.run_key
                WHERE current_run.run_key=? AND prev.status='SUCCEEDED'
                ORDER BY e.id LIMIT 120
                """,(rs,row)->{
            var plan=decode(rs.getString(8));
            if(plan==null)return null;
            String taskId=rs.getString(2);
            var task=plan.tasks().stream().filter(t->t.taskId().equals(taskId)).findFirst().orElse(null);
            if(task==null||task.roleId()==0)return null;
            var meta=metadata(rs.getString(7));
            return new PriorReference(rs.getLong(1),task.roleId(),plan.roleName(task),rs.getString(3),
                    Long.parseLong(rs.getString(4)),Long.parseLong(rs.getString(5)),rs.getString(6),
                    meta.path("title").asText(),meta.path("skillKey").asText(null),
                    meta.path("presentedOrdinal").asInt(0),task.category(),meta.path("accessed").asBoolean());
        },runKey).stream().filter(Objects::nonNull).toList();
    }

    private com.fasterxml.jackson.databind.JsonNode metadata(String value) {
        try{return json.readTree(value);}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
    }

    @Transactional
    public void markPresented(String runKey,RetrievalPlanner.Task task,StructuredCatalogService.Page page) {
        if(page.page()!=0)return;
        for(int index=0;index<page.items().size();index++){
            var item=page.items().get(index);
            db.update("""
                    UPDATE agent_run_retrieval_evidence
                    SET metadata_json=JSON_SET(metadata_json,'$.presentedOrdinal',?)
                    WHERE run_key=? AND task_id=? AND object_key=? AND version_key=?
                    """,index+1,runKey,task.taskId(),String.valueOf(item.get("id")),String.valueOf(item.get("versionId")));
        }
    }

    public record PriorReference(long referenceId,long roleId,String roleName,String kind,long objectId,long versionId,
                                 String audience,String title,String skillKey,int ordinal,String category,boolean accessed){}

    public void recordWikiRead(String runKey,RetrievalPlanner.Task task,long id,long version,String audience,String title) {
        recordRead(runKey,task,"DOCUMENT",id,version,audience,Map.of("title",title,"accessed",true));
    }

    public void recordSkillRead(String runKey,RetrievalPlanner.Task task,String title) {
        recordRead(runKey,task,"SKILL",task.objectId(),task.versionId(),"",
                Map.of("title",title,"skillKey",task.skillKey(),"accessed",true));
    }

    private void recordRead(String runKey,RetrievalPlanner.Task task,String kind,long id,long version,String audience,
                            Map<String,Object> metadata) {
        db.update("""
                INSERT INTO agent_run_retrieval_evidence(run_key,task_id,evidence_kind,object_key,version_key,audience,metadata_json)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE metadata_json=JSON_MERGE_PATCH(metadata_json,VALUES(metadata_json))
                """,runKey,task.taskId(),kind,String.valueOf(id),String.valueOf(version),audience,encode(metadata));
    }

    public Optional<SkillReference> priorSkill(String runKey,int ordinal) {
        if(ordinal<1)return Optional.empty();
        return db.query("""
                SELECT e.object_key,e.version_key,JSON_UNQUOTE(JSON_EXTRACT(e.metadata_json,'$.skillKey'))
                FROM agent_run current_run
                JOIN agent_run prev ON prev.session_id=current_run.session_id AND prev.run_no=current_run.run_no-1
                JOIN agent_run_retrieval_evidence e ON e.run_key=prev.run_key AND e.evidence_kind='SKILL' AND e.task_id='t1'
                WHERE current_run.run_key=? AND prev.status='SUCCEEDED' GROUP BY e.object_key,e.version_key,e.metadata_json
                ORDER BY MIN(e.id) LIMIT 1 OFFSET ?
                """,(rs,row)->new SkillReference(Long.parseLong(rs.getString(1)),Long.parseLong(rs.getString(2)),
                        rs.getString(3)),runKey,ordinal-1).stream().findFirst();
    }

    public List<SkillReference> namedSkills(String normalizedQuery) {
        return db.query("""
                SELECT s.id,sv.id,s.skill_key,LOWER(s.display_name)
                  FROM skill s JOIN skill_version sv ON sv.id=s.latest_published_version_id
                  WHERE s.status='ACTIVE' AND s.scope_type='PLATFORM' AND s.external_source_active=1
                    AND sv.lifecycle_status IN ('PUBLISHED','DEPRECATED')
                    AND (LOCATE(LOWER(s.skill_key),?)>0 OR (CHAR_LENGTH(s.display_name)>=3 AND LOCATE(LOWER(s.display_name),?)>0))
                """,(rs,row)->{
                    var key=rs.getString(3);
                    String pattern="(?<![a-z0-9_.-])"+java.util.regex.Pattern.quote(key.toLowerCase(Locale.ROOT))+"(?![a-z0-9_.-])";
                    if(!java.util.regex.Pattern.compile(pattern).matcher(normalizedQuery).find()
                            &&(rs.getString(4).length()<3||!normalizedQuery.contains(rs.getString(4))))return null;
                    return new SkillReference(rs.getLong(1),rs.getLong(2),key);
                },normalizedQuery,normalizedQuery).stream().filter(Objects::nonNull).toList();
    }

    public record SkillReference(long id,long versionId,String skillKey) {}

    public Map<Long,Long> skillVersions(String runKey,String taskId) {
        Map<Long,Long> result=new LinkedHashMap<>();
        db.query("""
                SELECT object_key,version_key FROM agent_run_retrieval_evidence
                WHERE run_key=? AND task_id=? AND evidence_kind IN ('SKILL','DIRECT_SKILL') ORDER BY id
                """,rs->{result.putIfAbsent(Long.valueOf(rs.getString(1)),Long.valueOf(rs.getString(2)));},runKey,taskId);
        return result;
    }

    private RetrievalPlanner.Plan decode(String value) {
        try{var node=json.readTree(value).path("retrieval");return node.isObject()?json.treeToValue(node,RetrievalPlanner.Plan.class):null;}
        catch(Exception failure){throw new IllegalStateException("Invalid persisted retrieval plan",failure);}
    }

    String encode(Object value) {
        try{return json.writeValueAsString(value);}
        catch(Exception failure){throw new IllegalStateException("Cannot serialize retrieval plan",failure);}
    }
}
