package com.company.skillplatform.agent.infrastructure;

import com.company.skillplatform.agent.application.AgentRunService;
import com.company.skillplatform.agent.domain.AgentRun;
import com.company.skillplatform.agent.application.AgentFeishuCallGuard;
import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.skill.application.SkillService;
import com.company.skillplatform.skill.domain.DevelopmentStage;
import com.company.skillplatform.storage.domain.ObjectStoragePort;
import com.company.skillplatform.version.domain.LifecycleStatus;
import com.company.skillplatform.version.infrastructure.entity.SkillVersionEntity;
import com.company.skillplatform.version.infrastructure.repository.SkillVersionRepository;
import com.company.skillplatform.agent.infrastructure.repository.AgentRecommendationRepository;
import com.company.skillplatform.agent.infrastructure.entity.AgentRecommendationEntity;
import com.company.skillplatform.agent.infrastructure.repository.AgentRunRepository;
import com.company.skillplatform.agent.application.AgentEventHub;
import com.company.skillplatform.project.application.ProjectControlService;
import com.company.skillplatform.project.application.DocumentAgentSessionService;
import com.company.skillplatform.wiki.application.WikiDocumentService;
import com.company.skillplatform.knowledge.application.KnowledgeSearchService;
import com.company.skillplatform.codegraph.application.CodeGraphToolPolicyGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

@Configuration
public class AgentMcpConfiguration {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AgentMcpConfiguration.class);
    private static final int MAX_BYTES = 64 * 1024;
    private final ObjectMapper objectMapper;
    private final SkillService skills;
    private final SkillVersionRepository versions;
    private final ObjectStoragePort storage;
    private final AgentRunService runs;
    private final AgentRecommendationRepository recommendations;
    private final AgentRunRepository persistentRuns;
    private final AgentEventHub events;
    private final WikiDocumentService wiki;
    private final FeishuDocumentMcpProxy feishu;
    private final AgentFeishuCallGuard feishuGuard;
    private final String webBaseUrl;
    private final ProjectControlService projectControl;
    private final DocumentAgentSessionService documentAgents;
    private final JdbcTemplate jdbc;
    private final com.company.skillplatform.agentworkflow.application.WorkflowRuntimeEventService workflowEvents;
    private final com.company.skillplatform.agentworkflow.application.WorkflowSseService workflowSse;
    private final RestClient workflowGateway;
    private final String workflowServiceToken;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.agent.application.AgentRetrievalDiscovery discovery;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.agent.application.IntentPlanService intentPlans;
    private final KnowledgeSearchService knowledge;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.agent.application.RetrievalScopeGuard retrievalGuard;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.knowledge.application.StructuredCatalogService structuredCatalog;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.agent.application.AgentResourceDelivery resourceDelivery;

    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.agent.application.RetrievalPlanStore retrievalPlans;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.knowledge.application.ExternalRoleLookupService externalRoles;
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.knowledge.application.ExternalWikiRoleResolver wikiRoles;
    private final CodeGraphToolPolicyGuard codeGraphPolicy;

    public AgentMcpConfiguration(ObjectMapper objectMapper, SkillService skills, SkillVersionRepository versions,
                                 ObjectStoragePort storage, AgentRunService runs, AgentRecommendationRepository recommendations,
                                 AgentRunRepository persistentRuns, AgentEventHub events, WikiDocumentService wiki, FeishuDocumentMcpProxy feishu,
                                 AgentFeishuCallGuard feishuGuard, ProjectControlService projectControl, DocumentAgentSessionService documentAgents,
                                 JdbcTemplate jdbc, com.company.skillplatform.agentworkflow.application.WorkflowRuntimeEventService workflowEvents,
                                 com.company.skillplatform.agentworkflow.application.WorkflowSseService workflowSse,
                                 RestClient.Builder restClientBuilder, KnowledgeSearchService knowledge,
                                 CodeGraphToolPolicyGuard codeGraphPolicy,
                                 @Value("${skill-platform.agent-runtime.gateway-url:http://127.0.0.1:18080}") String gatewayUrl,
                                 @Value("${skill-platform.internal-service-token:${SMS_SERVICE_TOKEN:local-sms-service-token}}") String workflowServiceToken,
                                 @Value("${skill-platform.agent-web-base-url:${skill-platform.feishu.bot-web-base-url:http://127.0.0.1:5173}}") String webBaseUrl) {
        this.objectMapper = objectMapper; this.skills = skills; this.versions = versions; this.storage = storage; this.runs = runs; this.recommendations = recommendations;this.persistentRuns=persistentRuns;this.events=events; this.wiki=wiki; this.feishu=feishu; this.feishuGuard=feishuGuard; this.projectControl=projectControl; this.documentAgents=documentAgents; this.jdbc=jdbc; this.workflowEvents=workflowEvents; this.workflowSse=workflowSse; this.workflowGateway=restClientBuilder.baseUrl(gatewayUrl).build(); this.workflowServiceToken=workflowServiceToken; this.webBaseUrl=webBaseUrl.replaceAll("/$", ""); this.knowledge=knowledge; this.codeGraphPolicy=codeGraphPolicy;
    }

    @Bean
    public ServletRegistrationBean<HttpServletStreamableServerTransportProvider> agentMcpServlet() {
        return agentMcpServlet("/internal/mcp",false);
    }

    @Bean
    public ServletRegistrationBean<HttpServletStreamableServerTransportProvider> directAgentMcpServlet() {
        return agentMcpServlet("/internal/mcp/direct",true);
    }

    private ServletRegistrationBean<HttpServletStreamableServerTransportProvider> agentMcpServlet(String endpoint,boolean direct) {
        var mapper = new JacksonMcpJsonMapper(objectMapper);
        var transport = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(mapper).mcpEndpoint(endpoint)
                .contextExtractor(req -> io.modelcontextprotocol.common.McpTransportContext.create(Map.of("request", req)))
                .maxRequestSize(256 * 1024).build();
        String instructions=direct?"Query authorized resources directly and use the returned versions and links.":"Use the current run's retrieval policy. On schema 3, read get_retrieval_plan; resolve external roles, use the resolutionId to confirm tasks with propose_retrieval_tasks, then retrieve using the returned taskId. On legacy plans preserve the confirmed scope. Cite readable titles and actual links. Never invent links or widen an authorized scope.";
        var tools=List.of(tool("get_current_user_context", "Get the current user's visible teams before recommending skills.",
                        schema("object", List.of()), this::currentUserContext),
                        tool("search_skills", "Search published skills by development stage, platform and OS.",
                        schema("object", List.of()), this::search),
                        tool("get_skill_detail", "Get metadata and a segment of the root skill.md.",
                                schema("object", List.of("skillKey")), this::detail),
                        tool("search_wiki_documents", "Search Wiki documents visible to the current user, or only the selected job whitelist for a document-agent run. Normal user results include sourceUrl, downloadUrl and a bounded childDocuments directory.",
                                schema("object", List.of()), this::searchWiki),
                        tool("get_wiki_document", "Read a bounded segment of a visible Wiki Markdown document. When following a search_knowledge PLATFORM result, pass audience=PLATFORM to read the approved version. Results include sourceUrl, downloadUrl and a bounded childDocuments directory.",
                                wikiReadSchema(), this::wikiDocument),
                        tool("list_wiki_children", "List direct child Wiki documents of a visible parent. Call again with a returned child documentId to drill down one level. Results include sourceUrl and downloadUrl.",
                                schema("object", List.of("documentId")), this::wikiChildren),
                        tool("get_retrieval_plan", "Read runtime information and trusted prior resource references.",
                                schema("object",List.of()),this::getRetrievalPlan),
                        tool("refine_retrieval_task","Narrow a document task category using an exact quote from the current user message. Never changes role or capabilities.",
                                new McpSchema.JsonSchema("object",Map.of("taskId",Map.of("type","string"),
                                        "category",Map.of("type","string"),"revision",Map.of("type","integer","minimum",1),
                                        "evidence",Map.of("type","string","maxLength",100)),
                                        List.of("taskId","category","revision","evidence"),false,Map.of(),Map.of()),this::refineRetrievalTask),
                        tool("list_knowledge_catalog", "List visible DOCUMENT, SKILL, ASDM-TOOL, RULES and CONTEXT resources. RULES and CONTEXT are original ZIPs and require roleId.",
                                new McpSchema.JsonSchema("object",Map.of("taskId",Map.of("type","string"),
                                        "resourceKind",Map.of("type","string","enum",List.of("DOCUMENT","SKILL","ASDM-TOOL","RULES","CONTEXT")),
                                        "roleId",Map.of("type","integer","minimum",1),
                                        "includeCommands",Map.of("type","boolean","description","Include available command mappings for ASDM packages"),
                                        "category",Map.of("type","string"),
                                        "page",Map.of("type","integer","minimum",0),
                                        "pageSize",Map.of("type","integer","minimum",1,"maximum",50),"keyword",Map.of("type","string","maxLength",200)),
                                        List.of(),false,Map.of(),Map.of()),this::listKnowledgeCatalog),
                        tool("propose_retrieval_tasks","Confirm discovery tasks before retrieval. Supply revision and tasks with taskId, roleId, resolutionId, resourceKind, category, strategy and verbatim roleEvidence, actionEvidence, categoryEvidence; stage for RECOMMEND.",
                                retrievalProposalSchema(), this::proposeRetrievalTasks),
                        tool("resolve_external_roles", "Find visible external roles by exact or fuzzy name. In discovery, use the returned resolutionId and only auto-confirm an entry marked canAutoConfirm.",
                                new McpSchema.JsonSchema("object",Map.of("name",Map.of("type","string"),
                                        "sourceSystem",Map.of("type","string"),"limit",Map.of("type","integer","maximum",10),
                                        "queryContext",Map.of("type","string"),"matchMode",Map.of("type","string","enum",List.of("EXACT_ONLY","EXACT_OR_FUZZY")),
                                        "resourceHint",Map.of("type","string")),
                                        List.of("name"),false,Map.of(),Map.of()), this::resolveExternalRoles),
                        tool("search_knowledge", "Semantically search authorized Wiki snippets and linked Skills. Pass confirmed externalRoleIds with roleMode STRICT for explicit role limits or PREFER for role results with clearly labeled general fallback. Optional knowledgeCategory: SKILL_TOOL (Skill, ASDM tools, commands), PROJECT_CONTEXT (project background), RULES (rules and conventions), INTERNAL_KNOWLEDGE (company knowledge), FDE_WIKI (FDE area), OTHER. Use PREFER for a confident single-topic hint; it falls back across categories. Use STRICT only when the user explicitly asks to limit the category. Omit the category for mixed or uncertain questions. Category never grants access. Cite the actual Wiki title and sourceUrl. Results include sourceUrl, downloadUrl, childDocuments and childrenTruncated, plus asdmToolDownloadUrl when present.",
                                knowledgeSearchSchema(), this::searchKnowledge),
                        tool("search_feishu_documents", "Search documents visible to the current Feishu user.",
                                schema("object", List.of("query")), this::searchFeishu),
                        tool("get_feishu_document", "Read a readable Feishu Docs document. Use docType from search results; never call this for readable=false.",
                                schema("object", List.of("docId", "docType")), this::getFeishu),
                        tool("get_project_context", "Read the current virtual project and its visible document context.",
                                schema("object", List.of()), this::projectContext),
                        tool("list_project_artifacts", "List documents available in the current virtual project.",
                                schema("object", List.of()), this::projectArtifacts),
                        tool("get_project_artifact", "Read one authorized project document.",
                                schema("object", List.of("artifactId")), this::projectArtifact),
                        tool("save_artifact_draft", "Create or update the current project document draft.",
                                schema("object", List.of("artifactType", "title", "content")), this::saveProjectDraft),
                        tool("validate_artifact", "Validate the minimum structure of a project document draft.",
                                schema("object", List.of("artifactType", "content")), this::validateProjectArtifact),
                        tool("workflow_request_human_input", "Pause the current workflow Agent and ask the human one explicit question. Ask only one question at a time.",
                                schema("object", List.of("question")), this::requestHumanInput),
                        tool("get_skill_file_content", "Get a safe, bounded segment of a published text file.",
                                schema("object", List.of("skillKey", "path")), this::file),
                        tool("submit_skill_recommendation", "Submit the final structured skill recommendation.",
                                recommendationSchema(), this::submit),
                        tool("submit_resource_recommendation","Submit a final delivery declaration. Use only candidateRef values from current-run tools. Wiki references require a successful get_wiki_document read.",
                                new McpSchema.JsonSchema("object",Map.of(
                                    "deliveryMode",Map.of("type","string","enum",List.of("ANSWER_ONLY","RESOURCES","NO_AVAILABLE_RESOURCE","CLARIFICATION")),
                                    "requiredKinds",Map.of("type","array","maxItems",5,"items",Map.of("type","string")),
                                    "catalogRefs",Map.of("type","array","maxItems",8,"items",Map.of("type","string")),
                                    "unavailable",Map.of("type","array","maxItems",5,"items",Map.of("type","object",
                                        "properties",Map.of("kind",Map.of("type","string"),"reason",Map.of("type","string")),
                                        "required",List.of("kind","reason"),"additionalProperties",false)),
                                    "items",Map.of("type","array","maxItems",20,"items",Map.of("type","object",
                                        "properties",Map.of("candidateRef",Map.of("type","string"),"purpose",Map.of("type","string","enum",List.of("RESOURCE","REFERENCE"))),
                                        "required",List.of("candidateRef","purpose"),"additionalProperties",false))),
                                    List.of("deliveryMode","items"),false,Map.of(),Map.of()),this::submitResources));
        if(direct){
            var enabled=Set.of("get_current_user_context","get_retrieval_plan","resolve_external_roles","list_knowledge_catalog",
                    "search_knowledge","search_wiki_documents","get_wiki_document","list_wiki_children","search_skills",
                    "get_skill_detail","get_skill_file_content","search_feishu_documents","get_feishu_document","submit_skill_recommendation","submit_resource_recommendation");
            tools=tools.stream().filter(tool->enabled.contains(tool.tool().name())).map(this::directTool).toList();
        }
        McpServer.sync(transport).serverInfo("skill-platform", "1.0").instructions(instructions)
                .tools(tools.toArray(io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification[]::new)).build();
        var registration=new ServletRegistrationBean<>(transport,endpoint+"/*");
        registration.setName(direct?"directAgentMcp":"agentMcp");
        return registration;
    }

    private io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification directTool(
            io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification specification) {
        return new io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification(specification.tool(),(exchange,args)->{
            var context=org.springframework.security.core.context.SecurityContextHolder.getContext();
            try{
                return specification.call().apply(exchange,args);
            }catch(BusinessException error){
                String status=switch(error.getStatus()){
                    case NOT_FOUND,FORBIDDEN -> "NOT_FOUND_OR_NOT_VISIBLE";
                    case UNAUTHORIZED -> "REAUTH_REQUIRED";
                    case CONFLICT -> "VERSION_CHANGED";
                    case TOO_MANY_REQUESTS -> "BUDGET_EXHAUSTED";
                    case SERVICE_UNAVAILABLE,BAD_GATEWAY,GATEWAY_TIMEOUT -> "UPSTREAM_UNAVAILABLE";
                    default -> "INVALID_ARGUMENT";
                };
                return directFailure(status,error.getCode(),error.getMessage());
            }catch(org.springframework.security.access.AccessDeniedException error){
                return directFailure("NOT_FOUND_OR_NOT_VISIBLE","ACCESS_DENIED",error.getMessage());
            }catch(IllegalArgumentException error){
                return directFailure("INVALID_ARGUMENT","INVALID_ARGUMENT",error.getCause()==null?error.getMessage():"无法读取所选文件，请检查文件路径及发布版本。");
            }catch(org.springframework.dao.DataAccessException error){
                log.warn("event=agent.direct.tool_unavailable tool={} cause={}",specification.tool().name(),error.getClass().getSimpleName());
                return directFailure("UPSTREAM_UNAVAILABLE","TOOL_UNAVAILABLE","资料服务暂不可用，请稍后重试。");
            }finally{
                org.springframework.security.core.context.SecurityContextHolder.setContext(context);
            }
        });
    }

    private McpSchema.CallToolResult directFailure(String status,String code,String message){
        var result=Map.of("status",status,"code",code,"message",Objects.toString(message,status));
        return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(write(result))),true,result,Map.of());
    }

    private io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification tool(String name, String description,
            McpSchema.JsonSchema schema, java.util.function.BiFunction<io.modelcontextprotocol.server.McpSyncServerExchange, Map<String,Object>, McpSchema.CallToolResult> fn) {
        return new io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name(name).description(description).inputSchema(schema).build(), fn);
    }
    private McpSchema.JsonSchema retrievalProposalSchema() {
        Map<String,Object> task = new LinkedHashMap<>(Map.of(
                "taskId", Map.of("type", "string", "pattern", "^t[1-4]$"),
                "roleId", Map.of("type", "integer", "minimum", 0),
                "resolutionId", Map.of("type", "string"),
                "resourceKind", Map.of("type", "string", "enum", List.of("DOCUMENT","SKILL","ASDM-TOOL","RECOMMEND","CATEGORY","CATEGORY_PREFER","SKILL_READ","ROLE_CATALOG","KNOWLEDGE","WIKI_READ","FEISHU_READ")),
                "category", Map.of("type", "string", "enum", List.of("PROJECT_CONTEXT","SKILL_TOOL","RULES","INTERNAL_KNOWLEDGE","FDE_WIKI","OTHER")),
                "strategy", Map.of("type", "string", "enum", List.of("CATALOG","SEMANTIC")),
                "roleEvidence", Map.of("type", "string", "description", "Verbatim quoted role name from the current user message"),
                "actionEvidence", Map.of("type", "string", "description", "Verbatim action phrase outside the role name"),
                "categoryEvidence", Map.of("type", "string", "description", "Verbatim topic phrase outside the role name"),
                "stage", Map.of("type", "string", "enum", Arrays.stream(DevelopmentStage.values()).map(Enum::name).toList())));
        task.put("candidateRef", Map.of("type","integer","minimum",1,"description","Exact Skill candidate reference from this run"));
        task.put("referenceId", Map.of("type","integer","minimum",1,"description","Server evidence ID from the previous turn trustedReferences"));
        return new McpSchema.JsonSchema("object", Map.of(
                "revision", Map.of("type", "integer", "minimum", 1),
                "tasks", Map.of("type", "array", "minItems", 1, "maxItems", 4,
                        "items", Map.of("type", "object", "properties", task, "additionalProperties", false,
                                "required", List.of("taskId","resourceKind","strategy","actionEvidence")))),
                List.of("revision","tasks"), false, Map.of(), Map.of());
    }
    private McpSchema.JsonSchema schema(String type, List<String> required) {
        Map<String,Object> props = new LinkedHashMap<>();
        props.put("taskId", Map.of("type", "string"));
        props.put("exactKey", Map.of("type","string","description","Exact Skill key"));
        props.put("category",Map.of("type","string"));
        props.put("externalRoleIds",Map.of("type","array","items",Map.of("type","integer","minimum",1),"minItems",1,"maxItems",10,"uniqueItems",true));
        props.put("exactName", Map.of("type","boolean","description","Exact published Skill name or key lookup, without artifact filtering"));
        props.put("versionId", Map.of("type", "integer", "minimum", 1));
        props.put("developmentStage", Map.of("type", "string", "enum", Arrays.stream(DevelopmentStage.values()).map(Enum::name).toList()));
        props.put("platform", Map.of("type", "string")); props.put("osType", Map.of("type", "string"));
        props.put("skillKey", Map.of("type", "string")); props.put("path", Map.of("type", "string"));
        props.put("teamId", Map.of("type", "integer", "minimum", 1));
        props.put("documentId", Map.of("type", "integer", "minimum", 1));
        props.put("audience", Map.of("type", "string", "enum", List.of("TEAM", "PLATFORM")));
        props.put("keyword", Map.of("type", "string", "maxLength", 200)); props.put("query", Map.of("type", "string", "minLength", 1, "maxLength", 200)); props.put("docId", Map.of("type", "string", "minLength", 1, "maxLength", 512));
        props.put("docType", Map.of("type", "string", "enum", List.of("DOCX", "DOC", "SHEET", "BITABLE", "SLIDES", "MINDNOTE", "WIKI", "UNKNOWN")));
        props.put("limit", Map.of("type", "integer", "minimum", 1, "maximum", 10));
        props.put("artifactId", Map.of("type", "integer", "minimum", 1));
        props.put("revisionId", Map.of("type", "integer", "minimum", 1));
        props.put("artifactType", Map.of("type", "string", "enum", List.of("REQUIREMENT", "PRD", "ARCHITECTURE", "UI_DESIGN")));
        props.put("title", Map.of("type", "string", "minLength", 1, "maxLength", 255));
        props.put("content", Map.of("type", "string", "minLength", 1, "maxLength", 1000000));
        props.put("versionNo", Map.of("type", "integer", "minimum", 0));
        props.put("sourceArtifactIds", Map.of("type", "array", "items", Map.of("type", "integer", "minimum", 1), "maxItems", 20));
        props.put("profileKey", Map.of("type", "string", "maxLength", 64));
        props.put("agentSessionId", Map.of("type", "string", "maxLength", 128));
        props.put("agentJobId", Map.of("type", "string", "maxLength", 128));
        props.put("offset", Map.of("type", "integer", "minimum", 0)); props.put("maxBytes", Map.of("type", "integer", "minimum", 1, "maximum", MAX_BYTES));
        props.put("page", Map.of("type", "integer", "minimum", 0)); props.put("pageSize", Map.of("type", "integer", "minimum", 1, "maximum", 20));
        props.put("summary", Map.of("type", "string", "maxLength", 2000)); props.put("items", Map.of("type", "array", "maxItems", 20));
        props.put("question", Map.of("type", "string", "minLength", 1, "maxLength", 4000));
        props.put("choices", Map.of("type", "array", "items", Map.of("type", "string", "minLength", 1, "maxLength", 500), "maxItems", 10));
        return new McpSchema.JsonSchema(type, props, required, false, Map.of(), Map.of());
    }
    private McpSchema.JsonSchema wikiReadSchema() {
        Map<String,Object> props=new LinkedHashMap<>();
        props.put("taskId",Map.of("type","string"));
        props.put("category",Map.of("type","string"));
        props.put("documentId",Map.of("type","integer","minimum",1));
        props.put("versionId",Map.of("type","integer","minimum",1));
        props.put("offset",Map.of("type","integer","minimum",0));
        props.put("maxBytes",Map.of("type","integer","minimum",1));
        props.put("audience",Map.of("type","string","enum",List.of("PLATFORM","TEAM")));
        props.put("externalRoleIds",Map.of("type","array","items",Map.of("type","integer","minimum",1),"minItems",1,"maxItems",10,"uniqueItems",true));
        props.put("roleMode",Map.of("type","string","enum",List.of("STRICT")));
        return new McpSchema.JsonSchema("object",props,List.of("documentId"),false,Map.of(),Map.of());
    }
    private McpSchema.JsonSchema knowledgeSearchSchema() {
        Map<String,Object> props=new LinkedHashMap<>();
        props.put("taskId",Map.of("type","string"));
        props.put("query",Map.of("type","string","minLength",1,"maxLength",1000));
        props.put("developmentStage",Map.of("type","string","enum",Arrays.stream(DevelopmentStage.values()).map(Enum::name).toList()));
        props.put("knowledgeCategory",Map.of("type","string","enum",List.of("SKILL_TOOL","PROJECT_CONTEXT","RULES","INTERNAL_KNOWLEDGE","FDE_WIKI","OTHER")));
        props.put("externalRoleIds", Map.of("type","array","items",Map.of("type","integer","minimum",1),"minItems",1,"maxItems",10,"uniqueItems",true));
        props.put("roleMode",Map.of("type","string","enum",List.of("STRICT","PREFER")));
        props.put("categoryMode",Map.of("type","string","enum",List.of("PREFER","STRICT")));
        props.put("resourceType",Map.of("type","string","enum",List.of("DOCUMENT","ASDM-TOOL")));
        props.put("limit",Map.of("type","integer","minimum",1,"maximum",10,"default",5));
        return new McpSchema.JsonSchema("object",props,List.of("query"),false,Map.of(),Map.of());
    }
    private McpSchema.JsonSchema recommendationSchema() {
        Map<String,Object> itemProperties=new LinkedHashMap<>();
        itemProperties.put("skillKey",Map.of("type","string","minLength",1,"maxLength",64));
        itemProperties.put("versionId",Map.of("type","integer","minimum",1));
        itemProperties.put("platform",Map.of("type","string","maxLength",32));
        itemProperties.put("osType",Map.of("type","string","maxLength",32));
        itemProperties.put("priority",Map.of("type","string","enum",List.of("REQUIRED","RECOMMENDED","OPTIONAL")));
        itemProperties.put("reason",Map.of("type","string","minLength",1,"maxLength",2048));
        itemProperties.put("usageExample",Map.of("type","string","maxLength",4096));
        Map<String,Object> item=Map.of("type","object","properties",itemProperties,"required",List.of("skillKey","priority","reason"),"additionalProperties",false);
        Map<String,Object> props=new LinkedHashMap<>();
        props.put("taskId",Map.of("type","string"));
        props.put("summary",Map.of("type","string","maxLength",2000));
        props.put("items",Map.of("type","array","maxItems",20,"items",item));
        props.put("citations",Map.of("type","array","maxItems",20));
        return new McpSchema.JsonSchema("object",props,List.of("summary","items"),false,Map.of(),Map.of());
    }
    private McpSchema.JsonSchema codeGraphSchema(List<String> required) {
        Map<String,Object> selectorProperties = new LinkedHashMap<>();
        selectorProperties.put("uid", Map.of("type", "string", "maxLength", 200));
        selectorProperties.put("name", Map.of("type", "string", "maxLength", 300));
        selectorProperties.put("kind", Map.of("type", "string", "maxLength", 80));
        selectorProperties.put("filePath", Map.of("type", "string", "maxLength", 500));
        var selector = Map.of("type", "object", "properties", selectorProperties, "additionalProperties", false);
        Map<String,Object> props = new LinkedHashMap<>();
        props.put("query", Map.of("type", "string", "minLength", 1, "maxLength", 500));
        props.put("repository", Map.of("type", "string", "maxLength", 128));
        props.put("target", selector); props.put("from", selector); props.put("to", selector);
        props.put("direction", Map.of("type", "string", "enum", List.of("UPSTREAM", "DOWNSTREAM")));
        props.put("depth", Map.of("type", "integer", "minimum", 1, "maximum", 10));
        props.put("maxDepth", Map.of("type", "integer", "minimum", 1, "maximum", 20));
        props.put("limit", Map.of("type", "integer", "minimum", 1, "maximum", 100));
        return new McpSchema.JsonSchema("object", props, required, false, Map.of(), Map.of());
    }
    private boolean direct(AgentRun run) {
        return retrievalPlans!=null && retrievalPlans.isDirect(run.runRef());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.company.skillplatform.knowledge.application.ExternalRoleDirectoryService roleDirectory;

    private McpSchema.CallToolResult search(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "skill.search"); String stage = str(args, "developmentStage"); String platform = normalizePlatform(str(args,"platform")), osType = normalizeOs(str(args,"osType")); int page = integer(args, "page", 0), size = Math.min(integer(args, "pageSize", 20), 20);
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"skill.search",str(args,"taskId"));
        if(direct(agent)) {
            String exactKey=str(args,"exactKey");
            platform=platform==null?agent.platform():platform;
            osType=osType==null?agent.osType():osType;
            final String targetPlatform=platform,targetOs=osType;
            boolean resourceV2=retrievalPlans.resourceProtocolV2(agent.runRef());
            if(exactKey!=null) {
                long version=skills.currentAssistantVersion(exactKey);
                var view=skills.get(exactKey);
                boolean matches=(stage==null||stage.equals(String.valueOf(view.developmentStage())))
                        &&(!"PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope()) || "PLATFORM".equals(view.scopeType()))
                        &&hasArtifact(version,platform,osType);
                var item=new LinkedHashMap<String,Object>(Map.of("skillKey",view.skillKey(),"displayName",view.displayName(),
                        "versionId",version,"detailPath",detailPath(view.skillKey(),platform,osType)));
                if(matches && page==0 && resourceV2) item.put("candidateRef",resourceDelivery.offer(agent.runRef(),"SKILL",view.id(),
                        version,"",null,view.displayName(),(String)item.get("detailPath"),false));
                var items=matches&&page==0?List.of(item):List.of();
                return ok(Map.of("items",items,"total",matches?1:0,"page",page,"pageSize",size));
            }
            var result=skills.searchAssistantSkills(str(args,"keyword"),platform,osType,stage,false,
                    "PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope()),PageRequest.of(page,size));
            return ok(Map.of("items",result.stream().map(entry->{
                var skill=entry.skill();
                String url=detailPath(skill.skillKey(),targetPlatform,targetOs);
                var item=new LinkedHashMap<String,Object>(Map.of("skill",skill,"skillKey",skill.skillKey(),
                        "versionId",entry.versionId(),"detailPath",url));
                if(resourceV2) item.put("candidateRef",resourceDelivery.offer(agent.runRef(),"SKILL",skill.id(),
                        entry.versionId(),"",null,skill.displayName(),url,false));
                return item;
            }).toList(),
                    "total",result.getTotalElements(),"page",page,"pageSize",size,"hasMore",result.hasNext()));
        }
        if(discovery.nonRole(agent.runRef())&&(task==null||task.roleId()==0)){
            return searchNonRoleSkills(agent,task,args,page,size);
        }
        if(task!=null){
            if(stage!=null&&!stage.equals(task.stage()))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
            stage=task.stage();
            platform=lockedTarget(platform,agent.platform());
            osType=lockedTarget(osType,agent.osType());
        }
        final String targetPlatform=platform,targetOs=osType;
        var result = skills.search(null, null, null, platform, osType, "PUBLISHED", null, stage, null,
                org.springframework.data.domain.PageRequest.of(page, size, org.springframework.data.domain.Sort.by("skillKey").ascending()));
        List<Map<String,Object>> items = result.getContent().stream().filter(view->task==null||skillBelongsToRole(view.id(),task.roleId())).map(view -> {
            Map<String,Object> item = objectMapper.convertValue(view, new TypeReference<Map<String,Object>>() {});
            item.put("targetPlatform", targetPlatform == null ? "DEFAULT" : targetPlatform);
            item.put("targetOsType", targetOs == null ? "DEFAULT" : targetOs);
            item.put("detailPath", detailPath(view.skillKey(), targetPlatform, targetOs));
            item.put("selectionHint", "Use this detailPath to preserve the requested platform and operating system.");
            return item;
        }).toList();
        return ok(Map.of("target", target(platform, osType), "items", items, "page", result.getNumber(), "pageSize", result.getSize(), "total", result.getTotalElements(), "selectionHint", "Each item contains targetPlatform, targetOsType and detailPath; preserve them in the final recommendation."));
    }
    private McpSchema.CallToolResult searchNonRoleSkills(com.company.skillplatform.agent.domain.AgentRun run,
            com.company.skillplatform.agent.application.RetrievalPlanner.Task task,Map<String,Object> args,int page,int size){
        boolean exact=Boolean.TRUE.equals(args.get("exactName"));
        String keyword=str(args,"keyword");
        if(task==null&&!exact)throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        String platform=lockedTarget(normalizePlatform(str(args,"platform")),run.platform());
        String os=lockedTarget(normalizeOs(str(args,"osType")),run.osType());
        String stage=str(args,"developmentStage");
        if(task!=null&&task.stage()!=null){
            if(stage!=null&&!stage.equals(task.stage()))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
            stage=task.stage();
        }
        var result=skills.searchAssistantSkills(keyword,platform,os,stage,exact,
                org.springframework.data.domain.PageRequest.of(page,Math.min(size,15)));
        var rows=new ArrayList<Map<String,Object>>();
        for(var entry:result){
            var view=entry.skill();
            String id=String.valueOf(view.id()),version=String.valueOf(entry.versionId());
            String key=view.skillKey();
            var metadata=Map.<String,Object>of("title",view.displayName(),"skillKey",key,
                    "exact",exact&&result.getTotalElements()==1);
            long ref=retrievalPlans.recordNonRole(run.runRef(),task==null?"discovery":task.taskId(),
                    task==null?"NON_ROLE_SKILL_CANDIDATE":"NON_ROLE_SKILL_OFFER",id,version,"",metadata);
            var item=new LinkedHashMap<String,Object>(Map.of("id",view.id(),"versionId",entry.versionId(),"skillKey",key,
                    "displayName",view.displayName(),"version",view.latestPublishedVersion(),"candidateRef",ref,
                    "detailPath",detailPath(key,platform,os)));
            item.put("description",view.description());
            item.put("developmentStage",view.developmentStage());
            rows.add(item);
        }
        if(task!=null)retrievalPlans.recordNonRole(run.runRef(),task.taskId(),"NON_ROLE_SEARCH","skill","","",Map.of());
        if(task==null&&exact&&discovery.scopeHints(run.runRef()).get("exactSkillName") instanceof String title
                &&title.equalsIgnoreCase(keyword)){
            String kind=result.isEmpty()?"NON_ROLE_EMPTY_SEARCH":result.getTotalElements()>1?"NON_ROLE_AMBIGUOUS":"NON_ROLE_SEARCH";
            retrievalPlans.recordNonRole(run.runRef(),"discovery",kind,"skill","","",Map.of("title",title));
        }
        var response=new LinkedHashMap<String,Object>(Map.of("items",rows,"total",result.getTotalElements(),
                "page",result.getNumber(),"pageSize",result.getSize(),"target",target(platform,os)));
        if(task==null&&exact&&result.getTotalElements()==1&&rows.size()==1){
            response.put("status","CONFIRM_SKILL_READ");
            response.put("nextAction",Map.of("tool","propose_retrieval_tasks","revision",retrievalPlans.revision(run.runRef()),
                    "resourceKind","SKILL_READ","strategy","SEMANTIC","roleId",0,"candidateRef",rows.get(0).get("candidateRef"),
                    "roleEvidence",keyword));
        }
        return ok(response);
    }

    private McpSchema.CallToolResult currentUserContext(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "user.context.read");
        var teams = "PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope()) ? List.of() : wiki.visibleTeams(agent.userId());
        return ok(Map.of("userId", agent.userId(), "knowledgeScope", agent.knowledgeScope(), "teams", teams,
                "rankingRule", "Prefer skills linked from the current user's team Wiki; never infer access to another team."));
    }
    private McpSchema.CallToolResult getRetrievalPlan(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args) {
        var agent=run(ex,"retrieval.plan.read");
        var trusted=intentPlans.load(agent.runRef());
        if(direct(agent))return ok(Map.of("route","DSH_DIRECT","trustedReferences",retrievalPlans.directReferences(agent.runRef())));
        if(trusted!=null&&Integer.valueOf(3).equals(trusted.get("schemaVersion"))){
            var view=new LinkedHashMap<>(trusted);
            view.remove("proposalIdentity");
            view.put("revision",retrievalPlans.revision(agent.runRef()));
            if(discovery.discovering(agent.runRef())){
                view.put("trustedReferences",discovery.history(agent));
                if(discovery.nonRole(agent.runRef()))view.put("nonRoleReferences",discovery.nonRoleHistory(agent));
            }
            return ok(view);
        }
        var plan=retrievalPlans.find(agent.runRef()).orElseThrow();
        return ok(Map.of("strategy",plan.strategy(),"tasks",plan.tasks(),"roles",plan.roles(),
                "revision",retrievalPlans.revision(agent.runRef())));
    }

    private McpSchema.CallToolResult refineRetrievalTask(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args) {
        var agent=run(ex,"retrieval.task.refine");
        return ok(retrievalPlans.refine(agent.runRef(),required(args,"taskId"),integer(args,"revision",0),
                required(args,"category"),required(args,"evidence")));
    }

    private McpSchema.CallToolResult submitResources(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args){
        var run=run(ex,"resource.recommendation.submit");
        if(!retrievalPlans.resourceProtocolV2(run.runRef())) throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        List<com.company.skillplatform.agent.application.AgentResourceDelivery.Selection> selections=
                objectMapper.convertValue(args.get("items"),new TypeReference<>() {});
        List<String> requiredKinds=objectMapper.convertValue(args.getOrDefault("requiredKinds",List.of()),new TypeReference<>() {});
        List<String> catalogRefs=objectMapper.convertValue(args.getOrDefault("catalogRefs",List.of()),new TypeReference<>() {});
        List<com.company.skillplatform.agent.application.AgentResourceDelivery.Unavailable> unavailable=
                objectMapper.convertValue(args.getOrDefault("unavailable",List.of()),new TypeReference<>() {});
        return ok(resourceDelivery.submit(run,required(args,"deliveryMode"),selections,requiredKinds,unavailable,catalogRefs));
    }

    private McpSchema.CallToolResult listKnowledgeCatalog(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args) {
        var agent=run(ex,"knowledge.catalog.list");
        if(direct(agent)){
            String kind=required(args,"resourceKind"),category=str(args,"category"),keyword=str(args,"keyword");
            Long roleId=optionalLong(args,"roleId");
            if(roleId!=null)validateDirectRoles(agent,List.of(roleId));
            int number=integer(args,"page",0),size=integer(args,"pageSize",30);
            var page=structuredCatalog.listDirect(agent.userId(),agent.knowledgeScope(),roleId,kind,category,number,size,keyword);
            var view=new com.company.skillplatform.agent.application.RetrievalPlanStore.CatalogView(
                    kind,roleId,category,keyword,page.pageSize(),page.total());
            String id=retrievalPlans.saveCatalogView(agent.runRef(),view);
            retrievalPlans.recordDirectCatalog(agent.runRef(),id,view.kind(),page);
            var response=new LinkedHashMap<String,Object>(Map.of("items",page.items(),"total",page.total(),"page",number,"pageSize",page.pageSize(),
                    "hasMore",(long)(number+1)*page.pageSize()<page.total(),"catalogId",id,
                    "catalogUrl",com.company.skillplatform.agent.application.RetrievalPlanStore.catalogUrl(agent.runRef(),id)));
            if(retrievalPlans.resourceProtocolV2(agent.runRef())){
                response.put("items",page.items().stream().map(item->{
                    var candidate=new LinkedHashMap<>(item);
                    candidate.put("candidateRef",resourceDelivery.offer(agent.runRef(),kind,
                            ((Number)item.get("id")).longValue(),((Number)item.get("versionId")).longValue(),
                            Objects.toString(item.get("audience"),""),roleId,(String)item.get("title"),
                            (String)item.get("sourceUrl"),false));
                    return candidate;
                }).toList());
            }
            if(roleId!=null && page.total()>0 && Set.of("RULES","CONTEXT").contains(kind)){
                var descriptions=structuredCatalog.listDirect(agent.userId(),agent.knowledgeScope(),roleId,"DOCUMENT",
                        "RULES".equals(kind)?"RULES":"PROJECT_CONTEXT",0,5,null);
                response.put("descriptionWikiCandidates",descriptions.items());
            }
            response.put("status",page.total()==0?"EMPTY":"OK");
            if("ASDM-TOOL".equals(view.kind())&&Boolean.TRUE.equals(args.get("includeCommands")))
                response.put("commandMappings",structuredCatalog.asdmCommands(page));
            log.info("event=agent.direct.catalog runKey={} kind={} roleId={} page={} total={}",
                    agent.runRef(),view.kind(),view.roleId(),number,page.total());
            return ok(response);
        }
        var task=retrievalGuard.task(agent,"knowledge.catalog.list",str(args,"taskId"));
        if(task==null||task.objectId()!=null||task.strategy()!=null&&!"CATALOG".equals(task.strategy()))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        var page=structuredCatalog.list(agent.userId(),agent.knowledgeScope(),task.roleId(),task.resourceKind(),
                task.category(),integer(args,"page",0),integer(args,"pageSize",30),str(args,"keyword"),null);
        retrievalPlans.record(agent.runRef(),task,page);
        return ok(page);
    }

    private McpSchema.CallToolResult proposeRetrievalTasks(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args){
        var agent=run(ex,"retrieval.task.propose");
        requireRoleSearchScope(agent);
        List<com.company.skillplatform.agent.application.AgentRetrievalDiscovery.Proposal> proposals=
                objectMapper.convertValue(args.get("tasks"),new TypeReference<>() {});
        try{
            discovery.countNonRoleProposal(agent.runRef(),proposals);
            var confirmed = new LinkedHashMap<>(discovery.confirm(agent,integer(args,"revision",0),proposals));
            confirmed.remove("proposalIdentity");
            return ok(confirmed);
        }catch(com.company.skillplatform.common.application.BusinessException e){
            if(!e.getCode().startsWith("NON_ROLE_")&&!(discovery.nonRole(agent.runRef())
                    &&Set.of("RETRIEVAL_PLAN_STALE","RETRIEVAL_VERSION_CHANGED").contains(e.getCode())))throw e;
            return ok(Map.of("status","REJECTED","code",e.getCode(),"message",e.getMessage()));
        }
    }

    private McpSchema.CallToolResult resolveExternalRoles(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args) {
        var agent=run(ex,"role.resolve","knowledge.search");
        requireRoleSearchScope(agent);
        if(direct(agent)){
            String mode=str(args,"matchMode");
            if(mode!=null&&!Set.of("EXACT_ONLY","EXACT_OR_FUZZY").contains(mode))throw new IllegalArgumentException("Invalid matchMode");
            return ok(roleDirectory.match(agent.userId(),agent.knowledgeScope(),str(args,"sourceSystem"),
                    required(args,"name"),integer(args,"limit",10),"EXACT_ONLY".equals(mode)));
        }
        if(!discovery.discovering(agent.runRef()))return ok(externalRoles.lookup(agent.userId(),agent.knowledgeScope(),required(args,"name"),str(args,"sourceSystem"),integer(args,"limit",10)));
        return ok(discovery.search(agent,required(args,"name"),str(args,"sourceSystem"),str(args,"matchMode"),integer(args,"limit",10)));

    }

    private void requireRoleSearchScope(AgentRun run) {
        if(run.sessionKey()!=null || run.projectKey()!=null || (run.runRef()!=null && run.runRef().startsWith("workflow-")))
            throw new org.springframework.security.access.AccessDeniedException("External role search is unavailable in a restricted run");
    }

    private List<Long> roleIds(Map<String,Object> args) {
        Object input=args.get("externalRoleIds");
        if(input==null)return null;
        if(!(input instanceof List<?> values))throw new IllegalArgumentException("externalRoleIds must be an array");
        return values.stream().map(value -> {
            if(!(value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger))
                throw new IllegalArgumentException("externalRoleIds must contain integers");
            return Long.valueOf(value.toString());
        }).toList();
    }

    private McpSchema.CallToolResult searchKnowledge(io.modelcontextprotocol.server.McpSyncServerExchange ex,Map<String,Object> args){
        var agent=run(ex,"knowledge.search");String query=required(args,"query");String stage=str(args,"developmentStage");if(stage!=null)DevelopmentStage.valueOf(stage);
        List<Long> ids=roleIds(args);
        String roleMode=str(args,"roleMode");
        if(ids!=null||roleMode!=null){
            requireRoleSearchScope(agent);
            if(discovery!=null&&discovery.discovering(agent.runRef()))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        }
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"knowledge.search",str(args,"taskId"));
        if(task!=null){
            if(task.objectId()!=null)throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
            if(task.roleId()>0){
                if(!"DOCUMENT".equals(task.resourceKind())||(ids!=null&&!ids.equals(List.of(task.roleId())))
                        ||(roleMode!=null&&!"STRICT".equals(roleMode)))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
                ids=List.of(task.roleId());roleMode="STRICT";
            }else if(ids!=null||roleMode!=null)throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        }
        String category=str(args,"knowledgeCategory"), categoryMode=str(args,"categoryMode");
        if(task!=null&&task.category()!=null){
            String enforcedMode="CATEGORY_PREFER".equals(task.resourceKind())?"PREFER":"STRICT";
            if((category!=null&&!task.category().equals(category))||(categoryMode!=null&&!enforcedMode.equals(categoryMode)))
                throw new org.springframework.security.access.AccessDeniedException("RETRIEVAL_SCOPE_CONFLICT");
            category=task.category();categoryMode=enforcedMode;
        }
        boolean direct=direct(agent);
        String resourceType=task!=null&&task.roleId()>0?task.resourceKind():null;
        if(direct){
            if(ids!=null)validateDirectRoles(agent,ids);
            if(ids!=null&&roleMode==null)roleMode="STRICT";
            if(category!=null&&categoryMode==null)categoryMode="STRICT";
            resourceType=str(args,"resourceType");
            if(resourceType!=null&&!Set.of("DOCUMENT","ASDM-TOOL").contains(resourceType))
                throw new IllegalArgumentException("resourceType must be DOCUMENT or ASDM-TOOL");
        }
        com.company.skillplatform.knowledge.application.KnowledgeSearchResult result;
        try { result=knowledge.search(agent.userId(),agent.knowledgeScope(),query,stage,category,categoryMode,integer(args,"limit",5),ids,roleMode,resourceType);
        } catch(com.company.skillplatform.common.application.BusinessException failure) {
            if(task==null||task.roleId()==0||!"ROLE_SEARCH_NOT_READY".equals(failure.getCode()))throw failure;
            return scopedSearchFallback(agent,task,"ROLE_INDEX_PENDING");
        }
        if(task!=null&&task.roleId()>0&&(result.retrieverUnavailable()||result.roleIndexPending()))
            return scopedSearchFallback(agent,task,result.roleIndexPending()?"ROLE_INDEX_PENDING":"SEMANTIC_UNAVAILABLE");
        Map<String,Object> response=objectMapper.convertValue(result,new TypeReference<>() {});
        List<Map<String,Object>> documents=objectMapper.convertValue(result.results(),new TypeReference<>() {});
        if(task!=null&&task.roleId()>0) documents.removeIf(document->!task.resourceKind().equals(
                wikiRoles.resolve(((Number)document.get("documentId")).longValue()).resourceType()));
        for(Map<String,Object> document:documents) {
            long id=((Number)document.get("documentId")).longValue();
            boolean platform="PLATFORM".equals(document.get("teamScope"));
            if(!direct||"ASDM-TOOL".equals(resourceType)){
                String asdmLink=asdmDownloadLink(wiki.get(id,agent.userId(),platform).markdownContent());
                if(asdmLink!=null) document.put("asdmToolDownloadUrl",asdmLink);
            }
            if(direct){
                Long version=jdbc.queryForObject(platform
                        ?"SELECT approved_revision_id FROM wiki_platform_snapshot WHERE document_id=?"
                        :"SELECT current_revision_id FROM wiki_document WHERE id=?",Long.class,id);
                document.put("versionId",version);
                document.put("audience",platform?"PLATFORM":"TEAM");
            }
            document.putAll(wikiLinks(id,platform));if(task==null&&!direct)addWikiDirectory(document,id,agent.userId(),"PLATFORM".equals(document.get("teamScope")),3,20,"STRICT".equals(result.roleMode())?ids:null);
        }
        if(task!=null&&task.roleId()==0&&discovery.nonRole(agent.runRef())&&!result.retrieverUnavailable())
            retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),
                    documents.isEmpty()?"NON_ROLE_EMPTY_SEARCH":"NON_ROLE_SEARCH","knowledge","","",Map.of());
        if(direct){
            response.put("status",result.retrieverUnavailable()?"UPSTREAM_UNAVAILABLE":documents.isEmpty()?"EMPTY":"OK");
            log.info("event=agent.direct.knowledge runKey={} roles={} roleMode={} category={} categoryMode={} resourceType={} results={}",
                    agent.runRef(),ids,roleMode,category,categoryMode,resourceType,documents.size());
        }
        response.put("results",documents);return ok(response);
    }
    private McpSchema.CallToolResult scopedSearchFallback(AgentRun agent,
            com.company.skillplatform.agent.application.RetrievalPlanner.Task task,String reason) {
        var directory=structuredCatalog.list(agent.userId(),agent.knowledgeScope(),task.roleId(),
                task.resourceKind(),task.category(),0,20);
        retrievalPlans.record(agent.runRef(),task,directory);
        return ok(Map.of("status",reason,"results",List.of(),"catalog",directory,
                "message","语义索引暂不可用。可从当前任务目录选择文档，按返回的 audience 和 versionId 读取原文。"));
    }

    private McpSchema.CallToolResult detail(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "skill.detail"); String key = required(args,"skillKey"); var view = skills.get(key); var task=retrievalGuard==null?null:retrievalGuard.task(agent,"skill.detail",str(args,"taskId"));
        if(task==null&&discovery.nonRole(agent.runRef())&&discovery.discovering(agent.runRef()))
            return skillConfirmationRequired();
        requireScopedSkill(task,view.id(),view.developmentStage());
        Long selectedVersion=scopedVersion(task,optionalLong(args,"versionId"));
        boolean nonRole=task!=null&&task.roleId()==0&&discovery.nonRole(agent.runRef());
        boolean direct=direct(agent);
        if(nonRole||direct)selectedVersion=currentNonRoleSkillVersion(key,selectedVersion);
        String content = readText(key, "skill.md", integer(args,"offset",0), bounded(args),selectedVersion);
        boolean substantive=nonRole&&recordNonRoleSkillRead(agent,task,key,view.id(),view.displayName(),selectedVersion,content);
        if(task!=null&&task.roleId()>0&&task.objectId()!=null&&task.versionId()!=null)
            retrievalPlans.recordSkillRead(agent.runRef(),task,view.displayName());
        var docs = "PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope()) ? List.of() : task!=null?List.of():wiki.search(agent.userId(), null, key, null, PageRequest.of(0, 20)).items().stream().map(this::linkedWiki).toList();
        String platform = normalizePlatform(str(args,"platform")), osType = normalizeOs(str(args,"osType"));
        var result=new LinkedHashMap<String,Object>(Map.of("skill",view,"target",target(platform,osType),
                "detailPath",detailPath(key,platform,osType),"file","skill.md","content",content,"offset",integer(args,"offset",0),
                "hasMore",content.length()>=bounded(args),"wikiDocuments",docs));
        if(direct){
            result.put("versionId",selectedVersion);
            if(retrievalPlans.resourceProtocolV2(agent.runRef()))
                result.put("candidateRef",resourceDelivery.offer(agent.runRef(),"SKILL",view.id(),selectedVersion,"",null,
                        view.displayName(),detailPath(key,platform,osType),false));
            substantive=recordNonRoleSkillRead(agent,null,key,view.id(),view.displayName(),selectedVersion,content);
        }
        if(nonRole||direct)result.put("bodyEvidence",substantive?"SUBSTANTIVE":"INSUFFICIENT");
        return ok(result);
    }
    private McpSchema.CallToolResult skillConfirmationRequired(){
        return ok(Map.of("status","REJECTED","code","NON_ROLE_TARGET_CONFIRMATION_REQUIRED",
                "message","先用 search_skills 精确定位，再用该结果的 candidateRef 确认 SKILL_READ，确认后才能读取正文。"));
    }

    private long currentNonRoleSkillVersion(String key,Long requested){
        long current=skills.currentAssistantVersion(key);
        if(requested!=null&&requested!=current)
            throw new BusinessException("RETRIEVAL_VERSION_CHANGED","发布版本已更新，请重新查询",org.springframework.http.HttpStatus.CONFLICT);
        return current;
    }

    private boolean recordNonRoleSkillRead(AgentRun agent,
            com.company.skillplatform.agent.application.RetrievalPlanner.Task task,String key,long skillId,
            String title,long selectedVersion,String content){
        if(content.isBlank())return false;
        var detail=detailPath(key,agent.platform(),agent.osType());
        String body=content.replaceFirst("(?s)^---\\s*.*?\\n---\\s*","").replaceAll("(?m)^#+.*$","").strip();
        boolean substantive=body.length()>=40&&!body.matches("(?s).*(?:正文内容待补充|正文待补充).*");
        if(task==null){
            retrievalPlans.recordDirect(agent.runRef(),"direct","SKILL_READ",String.valueOf(skillId),
                    String.valueOf(selectedVersion),"",Map.of("title",title,"skillKey",key,"sourceUrl",detail));
            return substantive;
        }
        retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),"NON_ROLE_SKILL_READ",
                String.valueOf(skillId),String.valueOf(selectedVersion),"",Map.of("title",title,
                "skillKey",key,"sourceUrl",detail));
        if(substantive)retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),"NON_ROLE_SKILL_SUBSTANTIVE",
                String.valueOf(skillId),String.valueOf(selectedVersion),"",Map.of());
        return substantive;
    }

    private McpSchema.CallToolResult searchWiki(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "wiki.search");
        Long workflowId = workflowRunId(agent);
        if (workflowId != null) return workflowWikiSearch(workflowId, str(args, "keyword"));
        if (agent.sessionKey() != null) return ok(Map.of("items", documentAgents.searchSelectedWiki(agent.sessionKey(), agent.runRef(), str(args,"keyword")), "page", 0, "size", 10));
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"wiki.search",str(args,"taskId"));
        if(task!=null&&!(task.roleId()==0&&"KNOWLEDGE".equals(task.resourceKind()))){
            if(task.objectId()!=null||!"DOCUMENT".equals(task.resourceKind())||args.get("teamId")!=null||args.get("skillKey")!=null)
                throw new org.springframework.security.access.AccessDeniedException("RETRIEVAL_SCOPE_CONFLICT");
            return scopedCatalog(agent,task,args,null);
        }
        if(direct(agent)){
            if(args.containsKey("externalRoleIds")||args.containsKey("roleId"))
                throw new IllegalArgumentException("Use list_knowledge_catalog or search_knowledge for role filters");
            String audience=directWikiAudience(agent,args);
            Long teamId=optionalLong(args,"teamId");
            if("TEAM".equals(audience)&&(teamId==null||wiki.visibleTeams(agent.userId()).stream().noneMatch(team->team.id().equals(teamId))))
                throw new org.springframework.security.access.AccessDeniedException("Team Wiki is not visible");
            var result=wiki.search(agent.userId(),teamId,str(args,"skillKey"),str(args,"keyword"),
                    str(args,"category"),audience,PageRequest.of(integer(args,"page",0),Math.min(integer(args,"pageSize",20),50)));
            return ok(Map.of("items",result.items().stream().map(document->{
                var item=new LinkedHashMap<>(linkedWiki(document));
                if("PLATFORM".equals(audience))item.putAll(wikiLinks(document.id(),true));
                return item;
            }).toList(),"page",result.page(),"size",result.size(),"totalElements",result.totalElements(),"totalPages",result.totalPages()));
        }
        requireUserKnowledge(agent); var result = wiki.search(agent.userId(), optionalLong(args,"teamId"), str(args,"skillKey"), str(args,"keyword"), PageRequest.of(integer(args,"page",0), Math.min(integer(args,"pageSize",20),20)));
        if(task!=null&&task.roleId()==0&&discovery.nonRole(agent.runRef()))
            retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),"NON_ROLE_SEARCH","wiki","","",Map.of());
        return ok(Map.of("items", result.items().stream().map(document -> {
            Map<String,Object> item=linkedWiki(document);addWikiDirectory(item,document.id(),agent.userId(),false,1,5);return item;
        }).toList(), "page", result.page(), "size", result.size(), "totalElements", result.totalElements(), "totalPages", result.totalPages()));
    }
    private McpSchema.CallToolResult wikiDocument(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "wiki.read"); long id = longRequired(args,"documentId"); int offset = integer(args,"offset",0); int max = bounded(args);
        List<Long> ids=roleIds(args);
        String mode=str(args,"roleMode");
        if(ids!=null||mode!=null){
            requireRoleSearchScope(agent);
            if(discovery!=null&&discovery.discovering(agent.runRef()))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
            KnowledgeSearchService.validateRoleOptions(ids,mode);
            if(mode!=null&&!"STRICT".equals(mode))throw new IllegalArgumentException("Wiki reads require STRICT role mode");

        }
        Long workflowId = workflowRunId(agent);
        if (workflowId != null) return workflowWikiRead(workflowId, id, offset, max);
        if (agent.sessionKey() != null) return ok(objectMapper.convertValue(documentAgents.readSelectedWiki(agent.sessionKey(), agent.runRef(), id, offset, max), new TypeReference<Map<String,Object>>() {}));
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"wiki.read",str(args,"taskId"));
        if(task!=null&&task.roleId()>0){
            if(ids!=null&&!ids.equals(List.of(task.roleId())))throw new org.springframework.security.access.AccessDeniedException("RETRIEVAL_SCOPE_CONFLICT");
            ids=List.of(task.roleId());
        }
        boolean direct=direct(agent);
        if(direct)directWikiAudience(agent,args);
        else if(task==null)requireUserKnowledge(agent);
        if(task!=null&&task.objectId()!=null&&
                (task.objectId()!=id||str(args,"audience")!=null&&!Objects.equals(task.audience(),str(args,"audience"))))
            throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        if("PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope())&&"TEAM".equals(str(args,"audience")))
            throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        boolean platformAudience=task!=null&&("ASDM-TOOL".equals(task.resourceKind())||"PLATFORM".equals(task.audience()))||"PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope()) ||"PLATFORM".equals(str(args,"audience"));var document = wiki.get(id, agent.userId(),platformAudience); String text = document.markdownContent(); String content = offset >= text.length() ? "" : text.substring(offset, Math.min(text.length(), offset + max));
        Map<String,Object> response=new LinkedHashMap<>(Map.of("documentId", id, "title", document.title(), "skills", document.skills(), "content", content, "offset", offset, "hasMore", offset + content.length() < text.length()));
        Long requestedVersion=scopedVersion(task,optionalLong(args,"versionId"));
        if(requestedVersion!=null){
            String sql=platformAudience?
                    "SELECT approved_revision_id FROM wiki_platform_snapshot WHERE document_id=?":
                    "SELECT current_revision_id FROM wiki_document WHERE id=?";
            var selected=jdbc.query(sql,(rs,row)->rs.getObject(1,Long.class),id).stream().findFirst().orElse(null);
            if(!requestedVersion.equals(selected)||!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM wiki_document_revision WHERE id=? AND document_id=? AND revision_no=?)
                    """,Boolean.class,requestedVersion,id,document.revisionNo())))
                throw new com.company.skillplatform.common.application.BusinessException("RETRIEVAL_VERSION_CHANGED",
                        "Wiki 发布版本已变化，请刷新目录后重试",org.springframework.http.HttpStatus.CONFLICT);
        }
        if(direct){
            requireDirectWikiFilters(agent,args,document,ids);
            if("TEAM".equals(str(args,"audience")))requireTeamWiki(agent,document);
            Long version=jdbc.queryForObject("SELECT id FROM wiki_document_revision WHERE document_id=? AND revision_no=?",
                    Long.class,id,document.revisionNo());
            boolean published=platformAudience||Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM wiki_platform_snapshot WHERE document_id=? AND approved_revision_id=?)",
                    Boolean.class,id,version));
            response.put("versionId",version);
            response.put("audience",published?"PLATFORM":"TEAM");
            platformAudience=published;
            if(!content.isBlank() && retrievalPlans.resourceProtocolV2(agent.runRef()))
                response.put("candidateRef",resourceDelivery.offer(agent.runRef(),"DOCUMENT",id,version,
                        published?"PLATFORM":"TEAM",ids!=null && ids.size()==1?ids.get(0):null,document.title(),(String)wikiLinks(id,published).get("sourceUrl"),true));
            if(!content.isBlank())retrievalPlans.recordDirect(agent.runRef(),"direct","WIKI_READ",String.valueOf(id),
                    String.valueOf(version),published?"PLATFORM":"TEAM",
                    Map.of("title",document.title(),"sourceUrl",wikiLinks(id,published).get("sourceUrl")));
        }
        response.put("parentId", document.parentId());
        String asdmLink = asdmDownloadLink(text);
        if (asdmLink != null) response.put("asdmToolDownloadUrl", asdmLink);
        response.put("knowledgeCategory",document.knowledgeCategory());
        if(wikiRoles!=null) {
            var metadata=wikiRoles.resolve(id);
            if(task!=null)retrievalGuard.requireWiki(task,metadata,document.knowledgeCategory());
            var effectiveIds=ids;
            if(effectiveIds!=null&&metadata.roles().stream().noneMatch(role->effectiveIds.contains(role.id())))
                throw new org.springframework.security.access.AccessDeniedException("Wiki does not match the selected external roles");
            response.putAll(metadata.toPayload());
        }
        if(task!=null&&task.roleId()>0&&"DOCUMENT".equals(task.resourceKind())){
            var version=jdbc.queryForObject("SELECT id FROM wiki_document_revision WHERE document_id=? AND revision_no=?",
                    Long.class,id,document.revisionNo());
            retrievalPlans.recordWikiRead(agent.runRef(),task,id,version,platformAudience?"PLATFORM":"TEAM",document.title());
        }
        if(task!=null&&task.roleId()==0&&discovery.nonRole(agent.runRef())&&!content.isBlank()){
            var version=jdbc.queryForObject("SELECT id FROM wiki_document_revision WHERE document_id=? AND revision_no=?",
                    Long.class,id,document.revisionNo());
            retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),"NON_ROLE_WIKI_READ",String.valueOf(id),
                    String.valueOf(version),platformAudience?"PLATFORM":"TEAM",Map.of("title",document.title(),
                    "category",document.knowledgeCategory(),"sourceUrl",wikiLinks(id,platformAudience).get("sourceUrl")));
        }
        response.putAll(wikiLinks(id,platformAudience));if(task==null)addWikiDirectory(response,id,agent.userId(),platformAudience,3,20,ids);return ok(response);
    }
    private McpSchema.CallToolResult wikiChildren(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "wiki.read");
        long id = longRequired(args, "documentId");
        if(direct(agent)){
            String audience=directWikiAudience(agent,args);
            boolean platform="PLATFORM".equals(audience);
            var parent=wiki.get(id,agent.userId(),platform);
            if("TEAM".equals(audience))requireTeamWiki(agent,parent);
            Long version=optionalLong(args,"versionId");
            if(version!=null&&!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM wiki_document_revision WHERE id=? AND document_id=? AND revision_no=?)
                    """,Boolean.class,version,id,parent.revisionNo())))
                throw new BusinessException("RETRIEVAL_VERSION_CHANGED","Wiki 版本已变化",org.springframework.http.HttpStatus.CONFLICT);
            var ids=roleIds(args);
            if(ids!=null)validateDirectRoles(agent,ids);
            var directory=wiki.visibleDescendants(id,agent.userId(),platform,1,50);
            var items=new ArrayList<Map<String,Object>>();
            for(var child:directory.items()){
                var document=wiki.get(child.documentId(),agent.userId(),platform);
                if("TEAM".equals(audience)&&!isTeamWiki(agent,document)||!matchesDirectWikiFilters(args,document,ids))continue;
                var item=new LinkedHashMap<>(linkedWiki(document));
                item.putAll(wikiLinks(document.id(),platform));
                items.add(item);
            }
            return ok(Map.of("parentId",id,"items",items,"truncated",directory.truncated()));
        }
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"wiki.read",str(args,"taskId"));
        if(task!=null){
            if(task.roleId()==0||task.objectId()!=null)throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
            boolean platform="PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope())||"PLATFORM".equals(str(args,"audience"));
            var parent=wiki.get(id,agent.userId(),platform);
            retrievalGuard.requireWiki(task,wikiRoles.resolve(id),parent.knowledgeCategory());
            return scopedCatalog(agent,task,args,id);
        }
        requireUserKnowledge(agent);
        return ok(Map.of("parentId", id, "items", wiki.children(id, agent.userId()).stream().map(document -> {
            Map<String,Object> item=new LinkedHashMap<>();
            item.put("documentId", document.id()); item.put("title", document.title());
            item.put("parentId", document.parentId());
            item.put("revisionNo", document.revisionNo()); item.putAll(wikiLinks(document.id()));
            return item;
        }).toList()));
    }
    private String directWikiAudience(AgentRun agent,Map<String,Object> args){
        String audience=str(args,"audience");
        if(audience!=null&&!Set.of("PLATFORM","TEAM").contains(audience))throw new IllegalArgumentException("Invalid Wiki audience");
        if("PLATFORM_PUBLIC_ONLY".equals(agent.knowledgeScope())){
            if("TEAM".equals(audience))throw new org.springframework.security.access.AccessDeniedException("Team Wiki is unavailable");
            return "PLATFORM";
        }
        return audience;
    }

    private boolean isTeamWiki(AgentRun agent,WikiDocumentService.DocumentView doc){
        return doc.teamId()!=null&&wiki.visibleTeams(agent.userId()).stream().anyMatch(team->team.id().equals(doc.teamId()));
    }

    private void requireTeamWiki(AgentRun agent,WikiDocumentService.DocumentView doc){
        if(!isTeamWiki(agent,doc))throw new org.springframework.security.access.AccessDeniedException("Team Wiki is not visible");
    }

    private boolean matchesDirectWikiFilters(Map<String,Object> args,WikiDocumentService.DocumentView doc,List<Long> ids){
        String category=str(args,"category");
        if(category==null)category=str(args,"knowledgeCategory");
        if(category!=null&&!category.equals(doc.knowledgeCategory()))return false;
        return ids==null||wikiRoles.resolve(doc.id()).roles().stream().anyMatch(role->ids.contains(role.id()));
    }

    private void requireDirectWikiFilters(AgentRun agent,Map<String,Object> args,WikiDocumentService.DocumentView doc,List<Long> ids){
        if(ids!=null)validateDirectRoles(agent,ids);
        if(!matchesDirectWikiFilters(args,doc,ids))
            throw new BusinessException("NOT_FOUND_OR_NOT_VISIBLE","Wiki does not match the requested filters",org.springframework.http.HttpStatus.NOT_FOUND);
    }

    private void validateDirectRoles(AgentRun agent,List<Long> ids){
        KnowledgeSearchService.validateRoleOptions(ids,"STRICT");
        var visible=roleDirectory.visibleNames(agent.userId(),agent.knowledgeScope(),null).stream()
                .map(com.company.skillplatform.knowledge.application.ExternalRoleDirectoryService.Name::id).collect(java.util.stream.Collectors.toSet());
        if(!visible.containsAll(ids))throw new BusinessException("NOT_FOUND_OR_NOT_VISIBLE","Role is not available",org.springframework.http.HttpStatus.NOT_FOUND);
    }

    private McpSchema.CallToolResult scopedCatalog(AgentRun agent,
            com.company.skillplatform.agent.application.RetrievalPlanner.Task task,Map<String,Object> args,Long parentId) {
        String scope="PLATFORM".equals(str(args,"audience"))?"PLATFORM_PUBLIC_ONLY":agent.knowledgeScope();
        var page=structuredCatalog.list(agent.userId(),scope,task.roleId(),task.resourceKind(),task.category(),
                integer(args,"page",0),integer(args,"pageSize",30),str(args,"keyword"),parentId);
        retrievalPlans.record(agent.runRef(),task,page);
        return ok(page);
    }
    private McpSchema.CallToolResult searchFeishu(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "feishu.search");
        requireUserKnowledge(agent);
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"feishu.search",str(args,"taskId"));
        String query = required(args,"query");
        Long workflowId = workflowRunId(agent);
        if (workflowId != null) return workflowFeishuSearch(workflowId, query);
        var budget = feishuGuard.beforeSearch(agent.runRef());
        if (!budget.allowed()) return ok(Map.of("status", budget.code(), "query", query, "message", "检索预算已用尽，请基于已获得的资料直接回答。"));
        int limit = Math.min(integer(args, "limit", 10), 10), offset = Math.min(integer(args, "offset", 0), 10_000);
        try {
            var result=withFeishuRetry(() -> feishu.search(agent.userId(),query,limit,offset));
            boolean direct=direct(agent);
            if(direct||task!=null&&task.roleId()==0&&discovery!=null&&discovery.nonRole(agent.runRef())){
                for(var item:result.path("files")){
                    String id=item.path("docId").asText(), type=item.path("docType").asText();
                    if(id.isBlank()||type.isBlank()||!item.path("readable").asBoolean())continue;
                    var source=Map.<String,Object>of("title",item.path("title").asText(item.path("docs_title").asText("飞书文档")),
                            "sourceUrl",item.path("open_url").asText());
                    if(direct)retrievalPlans.recordDirect(agent.runRef(),"direct","FEISHU_OFFER",id,type,"USER",source);
                    else retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),"NON_ROLE_FEISHU_OFFER",id,type,"USER",source);
                }
            }
            return ok(Map.of("query",query,"offset",offset,"limit",limit,"result",result));
        } catch (RuntimeException failure) {
            return feishuFailure("search", query, null, failure);
        }
    }
    private McpSchema.CallToolResult getFeishu(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "feishu.read");
        requireUserKnowledge(agent);
        var task=retrievalGuard==null?null:retrievalGuard.task(agent,"feishu.read",str(args,"taskId"));
        String docId=required(args,"docId"), docType=required(args,"docType");
        if(task!=null&&"FEISHU_READ".equals(task.resourceKind())
                &&(!docId.equals(task.skillKey())||!docType.equals(task.audience())))throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        Long workflowId = workflowRunId(agent);
        if (workflowId != null && !workflowContextAllows(workflowId, "FEISHU", null, docId, docType)) throw new BusinessException("WORKFLOW_CONTEXT_DENIED", "The Feishu document was not selected for this workflow run", org.springframework.http.HttpStatus.FORBIDDEN);
        if (agent.sessionKey() != null && !documentAgents.allowsFeishu(agent.sessionKey(), docId, docType))
            throw new BusinessException("DOCUMENT_AGENT_CONTEXT_DENIED", "The Feishu document was not selected for the active document job", org.springframework.http.HttpStatus.FORBIDDEN);
        int offset=integer(args,"offset",0), maxBytes=bounded(args);
        String readKey=direct(agent)?docType+":"+docId+":"+offset+":"+maxBytes:docId;
        var budget = feishuGuard.beforeRead(agent.runRef(), readKey);
        if (!budget.allowed()) return ok(Map.of("status", budget.code(), "docId", docId, "message", "该文档已读取过或检索预算已用尽，请基于已有资料直接回答。"));
        try {
            var result = withFeishuRetry(() -> feishu.fetch(agent.userId(), docId, docType, offset, maxBytes));
            feishuGuard.readSucceeded(agent.runRef(), readKey);
            if(direct(agent)&&hasFeishuBody(result)){
                var source=new LinkedHashMap<>(retrievalPlans.nonRoleMetadata(agent.runRef(),"direct","DIRECT_FEISHU_OFFER",docId,docType));
                if("".equals(source.get("sourceUrl")))source.remove("sourceUrl");
                if(!result.path("sourceUrl").asText().isBlank())source.putIfAbsent("sourceUrl",result.path("sourceUrl").asText());
                source.putIfAbsent("title",result.path("title").asText("飞书文档"));
                source.put("docId",docId);
                source.put("docType",docType);
                retrievalPlans.recordDirect(agent.runRef(),"direct","FEISHU_READ",docId,docType,"USER",source);
            }
            if(task!=null&&task.roleId()==0&&discovery!=null&&discovery.nonRole(agent.runRef())&&hasFeishuBody(result)){
                var source=new LinkedHashMap<>(retrievalPlans.nonRoleMetadata(agent.runRef(),task.taskId(),
                        "NON_ROLE_FEISHU_OFFER",docId,docType));
                if("FEISHU_READ".equals(task.resourceKind()))
                    source.putAll(retrievalPlans.priorFeishuSource(agent.runRef(),task.objectId()));
                if(!result.path("sourceUrl").asText().isBlank())source.putIfAbsent("sourceUrl",result.path("sourceUrl").asText());
                source.putIfAbsent("title","飞书文档");
                retrievalPlans.recordNonRole(agent.runRef(),task.taskId(),"NON_ROLE_FEISHU_READ",docId,docType,"USER",source);
            }
            return ok(Map.of("docId", docId, "result", result));
        } catch (RuntimeException failure) {
            feishuGuard.readFailed(agent.runRef(), readKey);
            return feishuFailure("read", null, docId, failure);
        }
    }
    private boolean hasFeishuBody(JsonNode result){
        if(result.path("isError").asBoolean())return false;
        if(!result.path("markdown").asText().isBlank()||!result.path("content").asText().isBlank())return true;
        for(var item:result.path("content")){
            if(!"text".equals(item.path("type").asText()))continue;
            try{
                var body=objectMapper.readTree(item.path("text").asText());
                if(body!=null&&!body.path("isError").asBoolean()&&(!body.path("markdown").asText().isBlank()
                        ||"OK".equals(body.path("status").asText())&&!body.path("content").asText().isBlank()))return true;
            }catch(com.fasterxml.jackson.core.JsonProcessingException ignored){
                // Control messages and failed tool responses are not source evidence.
            }
        }
        return false;
    }

    private Long workflowRunId(AgentRun agent) { if (agent.runRef()==null || !agent.runRef().startsWith("workflow-")) return null; try { return Long.valueOf(agent.runRef().substring("workflow-".length(), agent.runRef().indexOf("-agent-"))); } catch (Exception ignored) { return null; } }
    private boolean workflowContextAllows(long runId,String kind,Long wikiId,String docId,String docType) { Integer n=jdbc.queryForObject("select count(*) from workflow_run_context_snapshot where workflow_run_id=? and context_kind=? and ((? is not null and wiki_document_id=?) or (? is not null and feishu_doc_id=? and feishu_doc_type=?))",Integer.class,runId,kind,wikiId,wikiId,docId,docId,docType); return n!=null&&n>0; }
    private McpSchema.CallToolResult workflowWikiSearch(long runId,String keyword) { String q=keyword==null?"":keyword; List<Map<String,Object>> items=jdbc.query("select s.wiki_document_id,p.approved_title,r.revision_no from workflow_run_context_snapshot s join wiki_document d on d.id=s.wiki_document_id join wiki_platform_snapshot p on p.document_id=d.id join wiki_document_revision r on r.id=p.approved_revision_id where s.workflow_run_id=? and s.context_kind='PLATFORM_WIKI' and d.status='ACTIVE' and d.platform_visible=1 and (?='' or p.approved_title like concat('%',?,'%')) order by p.approved_title",(r,n)->Map.of("documentId",r.getLong(1),"title",r.getString(2),"revisionNo",r.getObject(3)),runId,q,q); return ok(Map.of("items",items,"page",0,"size",items.size(),"totalElements",items.size())); }
    private McpSchema.CallToolResult workflowWikiRead(long runId,long documentId,int offset,int max) { Map<String,Object> row=jdbc.queryForMap("select r.revision_no,p.approved_title,r.markdown_content from workflow_run_context_snapshot s join wiki_document d on d.id=s.wiki_document_id join wiki_platform_snapshot p on p.document_id=d.id join wiki_document_revision r on r.id=p.approved_revision_id where s.workflow_run_id=? and s.context_kind='PLATFORM_WIKI' and s.wiki_document_id=? and d.status='ACTIVE' and d.platform_visible=1",runId,documentId); String text=String.valueOf(row.get("markdown_content"));String content=offset>=text.length()?"":text.substring(offset,Math.min(text.length(),offset+max));return ok(Map.of("documentId",documentId,"title",row.get("approved_title"),"revisionNo",row.get("revision_no"),"content",content,"offset",offset,"hasMore",offset+content.length()<text.length())); }
    private McpSchema.CallToolResult workflowFeishuSearch(long runId,String query) { List<Map<String,Object>> items=jdbc.query("select feishu_doc_id,feishu_doc_type,title from workflow_run_context_snapshot where workflow_run_id=? and context_kind='FEISHU' and (?='' or title like concat('%',?,'%')) order by title",(r,n)->Map.of("docId",r.getString(1),"docType",r.getString(2),"title",r.getString(3),"readable",true),runId,query==null?"":query,query==null?"":query);return ok(Map.of("query",query,"result",Map.of("items",items))); }
    private McpSchema.CallToolResult requestHumanInput(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent=run(ex,"workflow.human_input.request"); Long workflowId=workflowRunId(agent); Long agentRunId=workflowAgentRunId(agent);
        if(workflowId==null||agentRunId==null)throw new BusinessException("WORKFLOW_CONTEXT_REQUIRED","Workflow context is required",org.springframework.http.HttpStatus.FORBIDDEN);
        String question=required(args,"question").trim(); Object choices=args.get("choices"); String choicesJson=choices==null?null:write(choices);
        Map<String,Object> ids=jdbc.queryForMap("select ar.session_id,ar.stage_run_id,ar.status,ar.runtime_conversation_id from agent_workflow_run ar join stage_run sr on sr.id=ar.stage_run_id where ar.id=? and sr.workflow_run_id=?",agentRunId,workflowId);
        String agentStatus=String.valueOf(ids.get("status"));
        if(!Set.of("STARTING","RUNNING","WAITING_HUMAN").contains(agentStatus))throw new BusinessException("WORKFLOW_AGENT_NOT_ACTIVE","The workflow Agent is no longer active",org.springframework.http.HttpStatus.CONFLICT);
        List<Map<String,Object>> pending=jdbc.queryForList("select id,question_text,choices_json from workflow_human_question where workflow_run_id=? and status in ('PENDING','ANSWER_SUBMITTED') order by id desc limit 1",workflowId);
        signalGatewayWaiting(agentRunId,ids.get("runtime_conversation_id"));
        if(!pending.isEmpty())return ok(Map.of("questionId",pending.get(0).get("id"),"status","WAITING_HUMAN","question",pending.get(0).get("question_text"),"instruction","Wait for the human answer and do not continue this turn."));
        jdbc.update("insert into workflow_human_question(time_created,time_updated,workflow_run_id,stage_run_id,agent_session_id,agent_run_id,question_text,choices_json,status) values(now(3),now(3),?,?,?,?,?,?,'PENDING')",workflowId,ids.get("stage_run_id"),ids.get("session_id"),agentRunId,question,choicesJson);
        Long questionId=jdbc.queryForObject("select id from workflow_human_question where agent_run_id=? order by id desc limit 1",Long.class,agentRunId);
        int changed=jdbc.update("update agent_workflow_run set status='WAITING_HUMAN',time_updated=now(3) where id=? and status in ('STARTING','RUNNING','WAITING_HUMAN')",agentRunId);
        if(changed!=1)throw new BusinessException("WORKFLOW_AGENT_NOT_ACTIVE","The workflow Agent stopped before the human question was recorded",org.springframework.http.HttpStatus.CONFLICT);
        jdbc.update("update agent_workflow_session set status='WAITING_HUMAN',time_updated=now(3) where id=?",ids.get("session_id"));
        jdbc.update("update stage_run set status='HUMAN_REQUIRED',time_updated=now(3) where id=?",ids.get("stage_run_id"));
        jdbc.update("update workflow_run set status='WAITING_HUMAN',time_updated=now(3) where id=?",workflowId);
        Map<String,Object> data=new LinkedHashMap<>();data.put("questionId",questionId);data.put("question",question);data.put("choices",choices==null?List.of():choices);data.put("stageId",ids.get("stage_run_id"));data.put("agentSessionId",ids.get("session_id"));data.put("agentRunId",agentRunId);data.put("agentNodeKey",jdbc.queryForObject("select node_key from agent_workflow_run where id=?",String.class,agentRunId));
        var stored=workflowEvents.append("human-question-"+questionId,workflowId,((Number)ids.get("stage_run_id")).longValue(),((Number)ids.get("session_id")).longValue(),agentRunId,"human.question.created",data);workflowSse.publish(workflowId,stored);
        return ok(Map.of("questionId",questionId,"status","WAITING_HUMAN","question",question,"instruction","Wait for the human answer and do not continue this turn."));
    }
    private McpSchema.CallToolResult codeGraphOverview(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "code_graph.overview");
        return ok(codeGraphPolicy.execute(requiredWorkflowAgentRunId(agent), agent.userId(), "overview", null, Map.of()));
    }
    private McpSchema.CallToolResult codeGraphQuery(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        return codeGraph(ex, args, "query", "code_graph.query");
    }
    private McpSchema.CallToolResult codeGraphContext(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        return codeGraph(ex, args, "context", "code_graph.context");
    }
    private McpSchema.CallToolResult codeGraphImpact(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        return codeGraph(ex, args, "impact", "code_graph.impact");
    }
    private McpSchema.CallToolResult codeGraphTrace(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        return codeGraph(ex, args, "trace", "code_graph.trace");
    }
    private McpSchema.CallToolResult codeGraphRouteMap(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        return codeGraph(ex, args, "route-map", "code_graph.route_map");
    }
    private McpSchema.CallToolResult codeGraph(io.modelcontextprotocol.server.McpSyncServerExchange ex,
                                               Map<String,Object> args, String operation, String capability) {
        var agent = run(ex, capability);
        var parameters = new LinkedHashMap<String,Object>(args == null ? Map.of() : args);
        Object repository = parameters.remove("repository");
        var result = codeGraphPolicy.execute(requiredWorkflowAgentRunId(agent), agent.userId(), operation,
                repository == null ? null : String.valueOf(repository), parameters);
        return ok(result);
    }
    private long requiredWorkflowAgentRunId(AgentRun agent) {
        Long id = workflowAgentRunId(agent);
        if (id == null) throw new BusinessException("WORKFLOW_CONTEXT_REQUIRED", "Workflow context is required", org.springframework.http.HttpStatus.FORBIDDEN);
        return id;
    }
    private void signalGatewayWaiting(Long agentRunId,Object conversationId) {
        String conversation=conversationId==null?"":String.valueOf(conversationId).trim();
        if(conversation.isEmpty()||"null".equalsIgnoreCase(conversation))throw new BusinessException("WORKFLOW_RUNTIME_NOT_READY","The workflow runtime conversation is not ready",org.springframework.http.HttpStatus.CONFLICT);
        workflowGateway.post().uri("/internal/v1/conversations/{conversationId}/wait-human",conversation)
                .header("X-SMS-Service-Token",workflowServiceToken).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("requestId","human-wait-"+agentRunId+"-"+UUID.randomUUID())).retrieve().toBodilessEntity();
    }
    private Long workflowAgentRunId(AgentRun agent) { if(agent.runRef()==null)return null;try{return Long.valueOf(agent.runRef().substring(agent.runRef().indexOf("-agent-")+7));}catch(Exception ignored){return null;} }
    private McpSchema.CallToolResult projectContext(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "project.context.read"); requireProject(agent);
        var project = projectControl.get(agent.projectKey(), agent.userId());
        var docs = projectControl.listDocuments(agent.projectKey(), agent.userId(), PageRequest.of(0, 50)).items();
        return ok(Map.of("project", project, "project_id", agent.projectKey(), "documents", docs, "externalResources", List.of()));
    }
    private McpSchema.CallToolResult projectArtifacts(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "project.artifact.list"); requireProject(agent);
        return ok(Map.of("project_id", agent.projectKey(), "artifacts", projectControl.listDocuments(agent.projectKey(), agent.userId(), PageRequest.of(0, 50)).items()));
    }
    private McpSchema.CallToolResult projectArtifact(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "project.artifact.read"); requireProject(agent);
        long id = longRequired(args, "artifactId");
        Object revision = args.get("revisionId");
        if (revision == null) return ok(projectControl.getDocument(agent.projectKey(), id, agent.userId()));
        return ok(Map.of("artifactId", id, "revision",
                projectControl.getDocumentRevision(agent.projectKey(), id, Long.valueOf(String.valueOf(revision)), agent.userId())));
    }
    private McpSchema.CallToolResult saveProjectDraft(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "project.artifact.write"); requireProject(agent);
        String type = required(args, "artifactType").toUpperCase(Locale.ROOT), title = required(args, "title"), content = required(args, "content");
        Long artifactId = args.get("artifactId") == null ? null : Long.valueOf(String.valueOf(args.get("artifactId")));
        String profile = str(args, "profileKey");
        ProjectControlService.DocumentView saved = documentAgents.saveAgentDraft(agent, type, title, content, artifactId,
                args.get("versionNo") == null ? null : Integer.parseInt(String.valueOf(args.get("versionNo"))),
                args.get("skillSnapshots"), args.get("assumptions"), args.get("openQuestions"), longList(args.get("sourceArtifactIds")));
        return ok(Map.of("saved", true, "artifact", saved));
    }
    private McpSchema.CallToolResult validateProjectArtifact(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var agent = run(ex, "project.artifact.validate"); requireProject(agent); String type = required(args, "artifactType").toUpperCase(Locale.ROOT), content = required(args, "content");
        List<String> required = switch (type) { case "REQUIREMENT" -> List.of("背景", "目标", "验收"); case "PRD" -> List.of("问题", "用户", "功能", "验收"); case "ARCHITECTURE" -> List.of("上下文", "组件", "数据", "风险"); case "UI_DESIGN" -> List.of("信息架构", "用户流程", "页面"); default -> throw new IllegalArgumentException("invalid artifact type"); };
        List<String> missing = required.stream().filter(s -> !content.contains(s)).toList();
        return ok(Map.of("valid", missing.isEmpty(), "artifact_type", type, "missing_sections", missing));
    }
    private void requireProject(com.company.skillplatform.agent.domain.AgentRun agent) { if (agent.projectKey() == null) throw new com.company.skillplatform.common.application.BusinessException("PROJECT_CONTEXT_REQUIRED", "Project agent context is required", org.springframework.http.HttpStatus.FORBIDDEN); }
    private List<Long> longList(Object value) { if (!(value instanceof List<?> values)) return null; return values.stream().map(v -> Long.valueOf(String.valueOf(v))).toList(); }

    private <T> T withFeishuRetry(java.util.function.Supplier<T> operation) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try { return operation.get(); }
            catch (RuntimeException failure) {
                last = failure;
                if (!retryableFeishuFailure(failure) || attempt == 2) break;
                try { Thread.sleep(150L * (1L << attempt)); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interruptedFailure();
                }
            }
        }
        throw last == null ? new IllegalStateException("Feishu operation failed") : last;
    }

    private boolean retryableFeishuFailure(RuntimeException failure) {
        if (!(failure instanceof BusinessException business)) return true;
        return Set.of("FEISHU_UPSTREAM_ERROR", "FEISHU_RATE_LIMITED", "FEISHU_TOOL_FAILED").contains(business.getCode())
                && business.getStatus().is5xxServerError();
    }

    private RuntimeException interruptedFailure() {
        return new BusinessException("FEISHU_UPSTREAM_ERROR", "Feishu document service was interrupted", org.springframework.http.HttpStatus.BAD_GATEWAY);
    }

    private McpSchema.CallToolResult feishuFailure(String operation, String query, String docId, RuntimeException failure) {
        String code = failure instanceof BusinessException business ? business.getCode() : "FEISHU_UPSTREAM_ERROR";
        boolean retryable = retryableFeishuFailure(failure);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("status", code);
        result.put("retryable", retryable);
        result.put("operation", operation);
        if (query != null) result.put("query", query);
        if (docId != null) result.put("docId", docId);
        result.put("message", retryable ? "飞书资料暂时不可用，请基于已有资料继续回答。" : "该飞书资料当前无法读取，请跳过并继续处理其他资料。");
        return ok(result);
    }
    private McpSchema.CallToolResult file(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var actor=run(ex, "skill.file.read"); String key = required(args,"skillKey"), path = required(args,"path"); if (path.startsWith("/") || path.contains("..")) throw new IllegalArgumentException("unsafe path");
        var task=retrievalGuard==null?null:retrievalGuard.task(actor,"skill.file.read",str(args,"taskId"));
        if(task==null&&discovery.nonRole(actor.runRef())&&discovery.discovering(actor.runRef()))
            return skillConfirmationRequired();
        var view=skills.get(key);
        requireScopedSkill(task,view.id(),view.developmentStage());
        Long selectedVersion=scopedVersion(task,optionalLong(args,"versionId"));
        boolean nonRole=task!=null&&task.roleId()==0&&discovery.nonRole(actor.runRef());
        boolean direct=direct(actor);
        if(nonRole||direct)selectedVersion=currentNonRoleSkillVersion(key,selectedVersion);
        String content = readText(key,path,integer(args,"offset",0),bounded(args),selectedVersion);
        if(direct||nonRole&&"skill.md".equalsIgnoreCase(path))
            recordNonRoleSkillRead(actor,task,key,view.id(),view.displayName(),selectedVersion,content);
        return ok(Map.of("skillKey", key, "path", path, "content", content, "offset", integer(args,"offset",0), "hasMore", content.length() >= bounded(args)));
    }
    private McpSchema.CallToolResult submit(io.modelcontextprotocol.server.McpSyncServerExchange ex, Map<String,Object> args) {
        var run=run(ex,"recommendation.submit");
        var task=retrievalGuard==null?null:retrievalGuard.task(run,"recommendation.submit",str(args,"taskId"));
        boolean nonRole=task!=null&&task.roleId()==0&&discovery.nonRole(run.runRef());
        boolean direct=direct(run);
        if(!(args.get("items") instanceof List<?> list)||list.size()>20){
            if(nonRole)return ok(Map.of("status","REJECTED","code","NON_ROLE_RECOMMENDATION_LIMIT","maxItems",20));
            throw new IllegalArgumentException("items must contain 0..20 recommendations");
        }
        String runPlatform=com.company.skillplatform.agent.application.AgentRequestTarget.optionalPlatform(run.platform());
        String runOsType=com.company.skillplatform.agent.application.AgentRequestTarget.optionalOsType(run.osType());
        List<Map<String,Object>> accepted=new ArrayList<>();
        for(Object item:list){
            if(!(item instanceof Map<?,?> submitted))throw new IllegalArgumentException("invalid item");
            String key=String.valueOf(submitted.get("skillKey"));
            var view=skills.get(key);
            requireScopedSkill(task,view.id(),view.developmentStage());
            if(view.status()!=com.company.skillplatform.skill.domain.SkillStatus.ACTIVE||!direct&&view.latestPublishedVersion()==null)continue;
            var trustedVersion=(nonRole||direct)?versions.findById(skills.currentAssistantVersion(key)).orElse(null):
                    versions.findFirstBySkillIdAndLifecycleStatusInOrderByPublishedAtDesc(view.id(),
                            List.of(LifecycleStatus.PUBLISHED,LifecycleStatus.DEPRECATED)).orElse(null);
            if(trustedVersion==null||!direct&&!view.latestPublishedVersion().equals(trustedVersion.getVersion()))continue;
            if(direct && submitted.get("versionId") instanceof Number requested && requested.longValue()!=trustedVersion.getId())
                throw new BusinessException("RETRIEVAL_VERSION_CHANGED","Skill 版本已变化，请重新查询",org.springframework.http.HttpStatus.CONFLICT);
            String itemPlatform=direct&&submitted.get("platform") instanceof String platform?normalizePlatform(platform):runPlatform;
            String itemOs=direct&&submitted.get("osType") instanceof String os?normalizeOs(os):runOsType;
            if((task!=null||direct)&&!hasArtifact(trustedVersion.getId(),itemPlatform,itemOs)){
                if(direct)throw new IllegalArgumentException("Skill has no compatible available artifact");
                if(nonRole)return ok(Map.of("status","REJECTED","code","NON_ROLE_ARTIFACT_UNAVAILABLE","skillKey",key));
                throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
            }
            String priority=Objects.toString(submitted.get("priority"),"RECOMMENDED").toUpperCase(Locale.ROOT);
            if(!Set.of("REQUIRED","RECOMMENDED","OPTIONAL").contains(priority))throw new IllegalArgumentException("invalid priority");
            var trusted=new LinkedHashMap<String,Object>();
            trusted.put("skillKey",key);trusted.put("displayName",view.displayName());trusted.put("description",view.description());
            trusted.put("version",trustedVersion.getVersion());trusted.put("versionId",trustedVersion.getId());
            trusted.put("developmentStage",view.developmentStage());trusted.put("priority",priority);
            trusted.put("reason",Objects.toString(submitted.get("reason"),""));
            if(itemPlatform!=null)trusted.put("platform",itemPlatform);
            if(itemOs!=null)trusted.put("osType",itemOs);
            trusted.put("detailPath",detailPath(key,itemPlatform,itemOs));
            accepted.add(trusted);
        }
        if(nonRole){
            if(!retrievalPlans.hasNonRoleEvidence(run.runRef(),task.taskId(),"NON_ROLE_SEARCH","skill",null))
                return ok(Map.of("status","REJECTED","code","NON_ROLE_CANDIDATES_REQUIRED"));
            if(accepted.stream().map(item->item.get("skillKey")).distinct().count()!=accepted.size())
                return ok(Map.of("status","REJECTED","code","NON_ROLE_DUPLICATE_SKILL"));
            for(var item:accepted){
                var view=skills.get(String.valueOf(item.get("skillKey")));
                String id=String.valueOf(view.id()),version=String.valueOf(item.get("versionId"));
                if(!retrievalPlans.hasNonRoleEvidence(run.runRef(),task.taskId(),"NON_ROLE_SKILL_OFFER",id,version)
                        ||!retrievalPlans.hasNonRoleEvidence(run.runRef(),task.taskId(),"NON_ROLE_SKILL_SUBSTANTIVE",id,version))
                    return ok(Map.of("status","REJECTED","code","NON_ROLE_SKILL_EVIDENCE_REQUIRED","skillKey",view.skillKey()));
            }
        }
        if(task!=null&&accepted.size()!=list.size())throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        if(direct&&(accepted.size()!=list.size()||accepted.stream().map(item->item.get("skillKey")).distinct().count()!=accepted.size()))
            throw new IllegalArgumentException("Recommendations must be distinct and currently available");
        accepted=accepted.stream().map(com.company.skillplatform.agent.application.AgentAnswerPresentation::recommendationItem).toList();
        String summary = args.get("summary") == null ? "" : com.company.skillplatform.agent.application.AgentAnswerPresentation.clean(String.valueOf(args.get("summary")));
        String status=accepted.size()==list.size()?"VALID":accepted.isEmpty()?"EMPTY":"PARTIALLY_VALID";
        Map<String,Object> result = Map.of("accepted", true, "runRef", run.runRef(), "summary", summary, "status",status,"items", accepted);
        String payload=write(result);var existing=recommendations.findByRunRef(run.runRef());
        if(existing.isPresent()&&!existing.get().getPayload().equals(payload))throw new IllegalArgumentException("recommendation already submitted");
        if(existing.isEmpty()){var persistent=persistentRuns.findByRunKey(run.runRef()).orElse(null);recommendations.save(new AgentRecommendationEntity(run.runRef(),persistent,summary,status,payload));events.publish(run.runRef(),"recommendation.completed",new LinkedHashMap<>(result));}
        if(direct){
            int ordinal=0;
            for(var item:accepted){
                var reference=Map.<String,Object>of("ordinal",++ordinal,"title",item.get("displayName"),
                        "skillKey",item.get("skillKey"),"sourceUrl",item.get("detailPath"));
                retrievalPlans.recordDirect(run.runRef(),"recommendations","SKILL_RECOMMENDED",String.valueOf(item.get("skillKey")),
                        String.valueOf(item.get("versionId")),"",reference);
            }
        }
        if(nonRole){
            int ordinal=0;
            for(var item:accepted){
                var view=skills.get(String.valueOf(item.get("skillKey")));
                retrievalPlans.recordNonRole(run.runRef(),task.taskId(),"NON_ROLE_RECOMMENDED",String.valueOf(view.id()),
                        String.valueOf(item.get("versionId")),"",Map.of("title",view.displayName(),"skillKey",view.skillKey(),"ordinal",++ordinal));
            }
            retrievalPlans.recordNonRole(run.runRef(),task.taskId(),"NON_ROLE_RECOMMENDATION","submission","","",Map.of("count",accepted.size()));
        }
        return ok(result);
    }
    private com.company.skillplatform.agent.domain.AgentRun run(io.modelcontextprotocol.server.McpSyncServerExchange ex, String capability, String... fallback) { HttpServletRequest req=(HttpServletRequest)ex.transportContext().get("request"); String h=req==null?null:req.getHeader("Authorization"); if(h==null||!h.startsWith("Bearer ")) throw new IllegalArgumentException("agent token required"); var run=runs.require(h.substring(7));
        if("/internal/mcp/direct".equals(req.getServletPath())&&!direct(run))
            throw new org.springframework.security.access.AccessDeniedException("This run cannot use direct Agent tools");
        if(fallback.length>0){
            requireRoleSearchScope(run);
            var stored=intentPlans.load(run.runRef());
            if(stored==null||!(stored.get("schemaVersion") instanceof Number schema)||schema.intValue()<3){
                runs.requireCapability(run,fallback[0]);
            }else runs.requireCapability(run,capability);
        }else {
            if(Set.of("retrieval.task.propose","retrieval.task.refine").contains(capability)&&direct(run))
                throw new BusinessException("DIRECT_MODE_NO_PLAN_REQUIRED","请直接调用查询工具，无需提交检索计划",org.springframework.http.HttpStatus.BAD_REQUEST);
            runs.requireCapability(run, capability);
        }
        if(retrievalGuard!=null)retrievalGuard.authorize(run,capability); var authorities=new java.util.ArrayList<org.springframework.security.core.authority.SimpleGrantedAuthority>(); authorities.add(new org.springframework.security.core.authority.SimpleGrantedAuthority("skill:browse")); authorities.add(new org.springframework.security.core.authority.SimpleGrantedAuthority("agent:mcp")); if("PLATFORM_PUBLIC_ONLY".equals(run.knowledgeScope())) authorities.add(new org.springframework.security.core.authority.SimpleGrantedAuthority("agent:platform-public")); var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(run.userId(), null, authorities); org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth); return run; }
    private void requireUserKnowledge(com.company.skillplatform.agent.domain.AgentRun run) { if("PLATFORM_PUBLIC_ONLY".equals(run.knowledgeScope())) throw new org.springframework.security.access.AccessDeniedException("This Agent session is restricted to public platform knowledge"); }
    private String readText(String key,String path,int offset,int max,Long versionId) {
        var view=skills.get(key);
        SkillVersionEntity v=versionId==null?versions.findFirstBySkillIdAndLifecycleStatusInOrderByPublishedAtDesc(view.id(), List.of(LifecycleStatus.PUBLISHED)).orElseThrow():
                versions.findById(versionId).filter(item->item.getSkill().getId().equals(view.id())
                        &&view.latestPublishedVersion()!=null&&view.latestPublishedVersion().equals(item.getVersion())
                        &&Set.of(LifecycleStatus.PUBLISHED,LifecycleStatus.DEPRECATED).contains(item.getLifecycleStatus()))
                        .orElseThrow(com.company.skillplatform.agent.application.RetrievalScopeGuard::denied); try(InputStream in=storage.get(v.getSourceObjectKey()); ZipInputStream zip=new ZipInputStream(in, StandardCharsets.UTF_8)){ ZipEntry e; while((e=zip.getNextEntry())!=null){ if(e.isDirectory()||!e.getName().equalsIgnoreCase(path)) continue; byte[] b=zip.readNBytes(MAX_BYTES+1); if(b.length>MAX_BYTES) throw new IllegalArgumentException("file too large"); String s=new String(b, StandardCharsets.UTF_8); return offset>=s.length()?"":s.substring(offset, Math.min(s.length(), offset+max)); } throw new IllegalArgumentException("SKILL_FILE_NOT_FOUND"); } catch(Exception e){ throw new IllegalArgumentException(e.getMessage(), e); } }
    private String lockedTarget(String requested,String frozen){
        if(requested!=null&&frozen!=null&&!requested.equals(frozen))
            throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        return frozen==null?requested:frozen;
    }

    private boolean skillBelongsToRole(long skillId,long roleId) {
        if(roleId==0)return true;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM external_role er JOIN external_role_resource rr ON rr.role_id=er.id AND rr.status='ACTIVE'
                JOIN external_resource r ON r.id=rr.resource_id AND r.availability_status='ACTIVE' AND r.resource_type='SKILL'
                JOIN external_resource_version ev ON ev.resource_id=r.id
                JOIN external_import_record ir ON ir.resource_version_id=ev.id AND ir.result='SUCCESS' AND ir.target_type='SKILL'
                JOIN skill s ON s.id=ir.target_id AND s.latest_published_version_id=ir.draft_version_id
                WHERE er.id=? AND er.status='ACTIVE' AND s.id=?)
                """,Boolean.class,roleId,skillId));
    }

    private void requireScopedSkill(com.company.skillplatform.agent.application.RetrievalPlanner.Task task,long skillId,Object stage){
        if(task!=null&&((task.stage()!=null&&!task.stage().equals(String.valueOf(stage)))
                ||(task.objectId()!=null&&task.objectId()!=skillId)||!skillBelongsToRole(skillId,task.roleId())))
            throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
    }

    private Long scopedVersion(com.company.skillplatform.agent.application.RetrievalPlanner.Task task,Long requested) {
        if(task==null||task.versionId()==null)return requested;
        if(requested!=null&&!task.versionId().equals(requested))
            throw com.company.skillplatform.agent.application.RetrievalScopeGuard.denied();
        return task.versionId();
    }

    private boolean hasArtifact(long versionId,String platform,String os){
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM skill_artifact a JOIN platform p ON p.id=a.platform_id
                   WHERE a.skill_version_id=? AND a.status='AVAILABLE' AND (? IS NULL OR p.platform_key=?)
                     AND (? IS NULL OR a.os_type=? OR a.os_type='ANY'))
                """,Boolean.class,versionId,platform,platform,os,os));
    }
    private McpSchema.CallToolResult ok(Object value){ return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(write(value))), false, value, Map.of()); }
    private String write(Object v){ try{return objectMapper.writeValueAsString(v);}catch(Exception e){return "{}";} }
    private Map<String,Object> target(String platform, String osType) {
        Map<String,Object> target = new LinkedHashMap<>();
        target.put("platform", platform == null ? "DEFAULT" : platform);
        target.put("osType", osType == null ? "DEFAULT" : osType);
        return target;
    }
    private String detailPath(String key, String platform, String osType) {
        String path = key == null ? "/skills/{skillKey}" : "/skills/" + key;
        List<String> query = new ArrayList<>();
        if (platform != null) query.add("platform=" + platform);
        if (osType != null) query.add("osType=" + osType);
        return webBaseUrl + path + (query.isEmpty() ? "" : "?" + String.join("&", query));
    }
    private Map<String,Object> linkedWiki(WikiDocumentService.DocumentView document) {
        Map<String,Object> response=objectMapper.convertValue(document,new TypeReference<>() {});
        String asdmLink = asdmDownloadLink(document.markdownContent());
        if (asdmLink != null) response.put("asdmToolDownloadUrl", asdmLink);
        response.putAll(wikiLinks(document.id()));return response;
    }
    private String asdmDownloadLink(String markdown) {
        if (markdown == null) return null;
        var matcher=java.util.regex.Pattern.compile("https?://[^\\s)]+/asdm-tools/download/[1-9][0-9]*").matcher(markdown);
        return matcher.find() ? matcher.group() : null;
    }
    private Map<String,Object> wikiLinks(long documentId) {
        return wikiLinks(documentId,false);
    }
    private Map<String,Object> wikiLinks(long documentId,boolean platformAudience) {
        String page=webBaseUrl+"/wiki?documentId="+documentId+(platformAudience?"&audience=PLATFORM":"");
        return Map.of("sourceUrl",page,"downloadUrl",page+"&download=1");
    }
    private void addWikiDirectory(Map<String,Object> response,long documentId,long userId,boolean platformOnly,int depth,int limit) {
        addWikiDirectory(response,documentId,userId,platformOnly,depth,limit,null);
    }

    private void addWikiDirectory(Map<String,Object> response,long documentId,long userId,boolean platformOnly,int depth,int limit,List<Long> strictRoleIds) {
        var directory=wiki.visibleDescendants(documentId,userId,platformOnly,depth,limit);
        var metadata=wikiRoles==null?Map.<Long,com.company.skillplatform.knowledge.domain.ExternalRoleMetadata>of():
                wikiRoles.resolveAll(directory.items().stream().map(WikiDocumentService.DescendantSummary::documentId).toList());
        List<Map<String,Object>> children=directory.items().stream().filter(child -> strictRoleIds==null
                || metadata.get(child.documentId()).roles().stream().anyMatch(role->strictRoleIds.contains(role.id()))).map(child -> {
            Map<String,Object> item=new LinkedHashMap<>(objectMapper.convertValue(child,new TypeReference<Map<String,Object>>() {}));
            var roles=metadata.get(child.documentId());
            if(roles!=null)item.putAll(roles.toPayload());
            item.putAll(wikiLinks(child.documentId(),platformOnly));return item;
        }).toList();
        response.put("childDocuments",children);
        response.put("childrenTruncated",directory.truncated());
    }
    private String normalizePlatform(String value) { return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT); }
    private String normalizeOs(String value) { return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT); }
    private long longRequired(Map<String,Object> a,String k){Object v=a.get(k);if(!(v instanceof Number n)||n.longValue()<1)throw new IllegalArgumentException(k+" is required");return n.longValue();}
    private Long optionalLong(Map<String,Object> a,String k){Object v=a.get(k);if(v==null)return null;if(!(v instanceof Number n)||n.longValue()<1)throw new IllegalArgumentException(k+" must be a positive integer");return n.longValue();}
    private String str(Map<String,Object> a,String k){Object v=a.get(k);return v==null?null:String.valueOf(v);} private int integer(Map<String,Object>a,String k,int d){Object v=a.get(k);return v instanceof Number n?n.intValue():d;} private int bounded(Map<String,Object>a){return Math.min(integer(a,"maxBytes",32768),MAX_BYTES);} private String required(Map<String,Object>a,String k){String v=str(a,k);if(v==null||v.isBlank())throw new IllegalArgumentException(k+" is required");return v;}
}
