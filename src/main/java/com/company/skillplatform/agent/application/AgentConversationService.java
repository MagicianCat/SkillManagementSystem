package com.company.skillplatform.agent.application;

import com.company.skillplatform.agent.infrastructure.entity.*;
import com.company.skillplatform.agent.infrastructure.repository.*;
import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.ops.OpsEventService;
import com.company.skillplatform.common.logging.LogContext;
import org.slf4j.MDC;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;

@Service
public class AgentConversationService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AgentConversationService.class);
    private final AgentSessionRepository sessions;private final AgentRunRepository runs;private final AgentMessageRepository messages;
    private final AgentRecommendationRepository recommendations;private final AgentRunService tokens;private final AgentRuntimeClient runtime;
    private final AgentEventHub events;private final AgentMcpAuditService mcpAudits;private final ExecutorService executor;private final ObjectMapper json;private final String runtimeVersion;private final String modelKey;
    private final AgentTargetContextResolver targetContextResolver; private final IntentPlanService intentPlans;
    private final OpsEventService ops;private final ConcurrentMap<String,FutureTask<Void>> queuedTasks=new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    public AgentConversationService(AgentSessionRepository sessions,AgentRunRepository runs,AgentMessageRepository messages,
            AgentRecommendationRepository recommendations,AgentRunService tokens,AgentRuntimeClient runtime,AgentEventHub events,AgentMcpAuditService mcpAudits,
            ExecutorService executor,ObjectMapper json,@Value("${agent.runtime.version:local}")String runtimeVersion,
            @Value("${agent.runtime.model-key:deepseek-v4-pro}")String modelKey,AgentTargetContextResolver targetContextResolver,IntentPlanService intentPlans,OpsEventService ops){this.sessions=sessions;this.runs=runs;this.messages=messages;this.recommendations=recommendations;this.tokens=tokens;this.runtime=runtime;this.events=events;this.mcpAudits=mcpAudits;this.executor=executor;this.json=json;this.runtimeVersion=runtimeVersion;this.modelKey=modelKey;this.targetContextResolver=targetContextResolver;this.intentPlans=intentPlans;this.ops=ops;}
    public AgentConversationService(AgentSessionRepository sessions,AgentRunRepository runs,AgentMessageRepository messages,
            AgentRecommendationRepository recommendations,AgentRunService tokens,AgentRuntimeClient runtime,AgentEventHub events,AgentMcpAuditService mcpAudits,
            ExecutorService executor,ObjectMapper json,String runtimeVersion,String modelKey,AgentTargetContextResolver targetContextResolver){this(sessions,runs,messages,recommendations,tokens,runtime,events,mcpAudits,executor,json,runtimeVersion,modelKey,targetContextResolver,null,null);}

    public List<ProfileView> profiles(){return List.of(new ProfileView("skill-advisor","研途助手","研发全流程助手：推荐平台 Skill、回答有权限访问的公司资料问题，并支持研发基础知识问答",List.of("SKILL_RECOMMENDATION","COMPANY_KNOWLEDGE_QA","ENGINEERING_KNOWLEDGE_QA")));}
    @Transactional public SessionView create(Long owner,String profile,String platform,String osType){
        return create(owner, profile, platform, osType, "WEB", "USER_VISIBLE");
    }
    @Transactional public SessionView create(Long owner,String profile,String platform,String osType,String sourceChannel,String knowledgeScope){
        if(!"skill-advisor".equals(profile))throw error("AGENT_PROFILE_NOT_FOUND","Unknown agent profile",HttpStatus.NOT_FOUND);
        return view(sessions.save(new AgentSessionEntity(owner,profile,platform,osType,sourceChannel,knowledgeScope)),List.of(),null,null);
    }
    @Transactional(readOnly=true) public List<SessionSummary> list(Long owner){return sessions.findByOwnerUserIdAndStatusNotOrderByLastMessageAtDescTimeCreatedDesc(owner,"DELETED").stream().map(this::summary).toList();}
    @Transactional(readOnly=true) public SessionView get(String key,Long owner){AgentSessionEntity session=requireSession(key,owner);AgentRunEntity latest=runs.findFirstBySessionOrderByRunNoDesc(session).orElse(null);return view(session,messages.findBySessionOrderBySequenceNoAsc(session),latest,recommendation(latest));}
    @Transactional public void close(String key,Long owner){AgentSessionEntity session=requireSession(key,owner);runs.findFirstBySessionAndStatusInOrderByRunNoDesc(session,List.of("PENDING","RUNNING")).ifPresent(run->cancel(run.getRunKey(),owner));session.softDelete();sessions.save(session);}
    @Transactional public SessionView updateContext(String key,Long owner,String platform,String osType){AgentSessionEntity session=requireSession(key,owner);if(runs.findFirstBySessionAndStatusInOrderByRunNoDesc(session,List.of("PENDING","RUNNING")).isPresent())throw error("AGENT_RUN_ACTIVE","The session already has an active run",HttpStatus.CONFLICT);session.updateContext(blankToNull(platform),blankToNull(osType));sessions.save(session);return get(key,owner);}
    @Transactional public AcceptedRun send(String key,Long owner,String content){
        return send(key,owner,content,null,null,false);
    }
    @Transactional public AcceptedRun send(String key,Long owner,String content,String platform,String osType,boolean contextPresent){
        AgentSessionEntity session=requireSession(key,owner);if(!"ACTIVE".equals(session.getStatus()))throw error("AGENT_SESSION_CLOSED","Agent session is closed",HttpStatus.CONFLICT);
        if(content==null||content.isBlank()||content.length()>10000)throw error("AGENT_MESSAGE_INVALID","Message must contain 1..10000 characters",HttpStatus.BAD_REQUEST);
        if(runs.findFirstBySessionAndStatusInOrderByRunNoDesc(session,List.of("PENDING","RUNNING")).isPresent())throw error("AGENT_RUN_ACTIVE","The session already has an active run",HttpStatus.CONFLICT);
        if(contextPresent){session.updateContext(blankToNull(platform),blankToNull(osType));sessions.save(session);}
        else {AgentTargetContextResolver.Resolution resolved=targetContextResolver.resolve(content);
            String nextPlatform=resolved.platformSpecified()?resolved.platform():session.getPlatform();
            String nextOsType=resolved.osTypeSpecified()?resolved.osType():session.getOsType();
            if(resolved.platformSpecified()||resolved.osTypeSpecified()){session.updateContext(nextPlatform,nextOsType);sessions.save(session);}}
        int runNo=(int)runs.countBySession(session)+1;AgentRunEntity run=runs.save(new AgentRunEntity(session,runNo,runtimeVersion,modelKey));
        long sequence=messages.countBySession(session)+1;messages.save(new AgentMessageEntity(session,run,sequence,"USER",content.trim(),"COMPLETE"));session.touch(content.trim());sessions.save(session);
        java.util.Map<String,String> parentMdc=MDC.getCopyOfContextMap();
        Runnable launch=()->{String runKey=run.getRunKey();FutureTask<Void> task=new FutureTask<>(()->{try(var scope=LogContext.withSnapshot(parentMdc)){MDC.put(LogContext.MDC_RUN_KEY,runKey);dispatch(runKey,owner);}catch(Exception e){log.error("event=agent.run.dispatch_unhandled runKey={} causeType={}",runKey,e.getClass().getSimpleName());failRun(runKey,"AGENT_DISPATCH_FAILED","Agent 运行启动失败，请稍后重试");}finally{queuedTasks.remove(runKey);}},null);queuedTasks.put(runKey,task);try{executor.execute(task);}catch(RejectedExecutionException e){queuedTasks.remove(runKey,task);log.warn("event=agent.run.queue_full runKey={}",runKey);failRun(runKey,"AGENT_QUEUE_FULL","Agent 运行队列已满，请稍后重试");}};
        if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCommit(){launch.run();}});else launch.run();
        return new AcceptedRun(run.getRunKey(),run.getStatus(),session.getPlatform(),session.getOsType());
    }
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter subscribe(String runKey,Long owner,long after){AgentRunEntity run=requireRun(runKey,owner);restoreTerminalEvent(run);return events.subscribe(runKey,after);}
    @Transactional(readOnly=true) public RunView run(String key,Long owner){AgentRunEntity run=requireRun(key,owner);return runView(run,recommendation(run));}
    @Transactional public void cancel(String key,Long owner){requireRun(key,owner);if(runs.cancelActiveRun(key,java.time.Instant.now())==0)return;FutureTask<Void> task=queuedTasks.remove(key);if(task!=null){task.cancel(false);if(executor instanceof ThreadPoolExecutor pool)pool.remove(task);}runtime.cancel(key);recordRun(key,"CANCELLED",null);events.publish(key,"run.cancelled",Map.of("runKey",key));}

    @org.springframework.beans.factory.annotation.Value("${agent.retrieval.v3-enabled:false}")
    private boolean flexibleRetrievalEnabled;
    @org.springframework.beans.factory.annotation.Value("${agent.retrieval.direct-enabled:false}")
    private boolean directRetrievalEnabled;

    @org.springframework.beans.factory.annotation.Autowired private RetrievalPlanner retrievalPlanner;
    @org.springframework.beans.factory.annotation.Autowired private io.micrometer.core.instrument.MeterRegistry retrievalMetrics;
    @org.springframework.beans.factory.annotation.Autowired private RetrievalPlanStore retrievalPlans;
    @org.springframework.beans.factory.annotation.Autowired private com.company.skillplatform.knowledge.application.StructuredCatalogService catalogs;

    public com.company.skillplatform.knowledge.application.StructuredCatalogService.Page catalog(String runKey,long owner,String taskId,int page) {
        var run=requireRun(runKey,owner);
        var direct=retrievalPlans.catalogViews(runKey).get(taskId);
        if(direct!=null){
            var result=catalogs.listDirect(owner,run.getSession().getKnowledgeScope(),direct.roleId(),
                    direct.kind(),direct.category(),page,direct.size(),direct.keyword());
            retrievalPlans.recordDirectCatalog(runKey,taskId,direct.kind(),result);
            return result;
        }
        var plan=retrievalPlans.find(runKey)
                .orElseThrow(()->error("AGENT_CATALOG_NOT_FOUND","Run has no resource catalog",HttpStatus.NOT_FOUND));
        var task=plan.tasks().stream().filter(item->item.taskId().equals(taskId)&&plan.isCatalog(item)).findFirst()
                .orElseThrow(()->error("AGENT_CATALOG_NOT_FOUND","Unknown catalog",HttpStatus.NOT_FOUND));
        var result=catalogs.list(owner,run.getSession().getKnowledgeScope(),task.roleId(),task.resourceKind(),task.category(),page,30);
        retrievalPlans.record(runKey,task,result);
        return result;
    }

    public List<String> catalogIds(String runKey,long owner) {
        requireRun(runKey,owner);
        if(retrievalPlans.resourceProtocolV2(runKey)){
            var delivery=resources.result(runKey).orElse(null);
            return delivery!=null && delivery.get("catalogs") instanceof List<?> selected
                    ?selected.stream().filter(Map.class::isInstance).map(row->String.valueOf(((Map<?,?>)row).get("id"))).toList()
                    :List.of();
        }
        if(retrievalPlans.isDirect(runKey))return List.copyOf(retrievalPlans.catalogViews(runKey).keySet());
        return retrievalPlans.find(runKey)
                .stream().flatMap(plan->plan.tasks().stream().filter(plan::isCatalog))
                .map(RetrievalPlanner.Task::taskId).toList();
    }

    private String renderCatalog(String runKey,RetrievalPlanner.Plan plan,RetrievalPlanner.Task task,
                                 com.company.skillplatform.knowledge.application.StructuredCatalogService.Page page) {
        return renderCatalog(runKey,plan,task,page,Map.of());
    }

    private String renderCatalog(String runKey,RetrievalPlanner.Plan plan,RetrievalPlanner.Task task,
                                 com.company.skillplatform.knowledge.application.StructuredCatalogService.Page page,
                                 Map<String,Set<String>> sharedRoles) {
        retrievalPlans.markPresented(runKey,task,page);
        String name=plan.roleName(task).replaceAll("[\\r\\n\\[\\]]"," ");
        String label=switch(task.resourceKind()){
            case "SKILL" -> "已发布 Skill";
            case "ASDM-TOOL" -> "ASDM 工具包";
            default -> "PROJECT_CONTEXT".equals(task.category())?"项目上下文":"Wiki 文档";
        };
        var text=new StringBuilder("## ").append(name).append(" · ").append(label).append("\n\n共 ").append(page.total()).append(" 项。\n\n");
        for(var item:page.items()){
            String title=String.valueOf(item.get("title")).replaceAll("[\\r\\n\\[\\]]"," ");
            text.append("- [").append(title).append("](").append(item.get("sourceUrl")).append(")");
            if(item.containsKey("downloadUrl"))text.append(" · [下载工具包](").append(item.get("downloadUrl")).append(")");
            var members=sharedRoles.get(resourceKey(task,item));
            if(members!=null&&members.size()>1)text.append(" · ").append(String.join("、",members));
            text.append("\n");
        }
        String catalogUrl="/agent?catalogRun="+runKey+"&catalogId="+task.taskId();
        text.append("\n[打开资源目录](").append(catalogUrl).append(")");
        return text.toString();
    }
    @org.springframework.beans.factory.annotation.Autowired private AgentResourceDelivery resources;

    private void dispatch(String runKey,Long owner){
        if(runs.claimPendingRun(runKey,java.time.Instant.now())==0)return;
        AgentRunEntity run=requireRun(runKey,owner);AgentSessionEntity session=run.getSession();
        events.publish(runKey,"run.started",Map.of("runKey",runKey));
        List<AgentRuntimeClient.Message> history=messages.findBySessionOrderBySequenceNoAsc(session).stream().map(m->new AgentRuntimeClient.Message(m.getRole(),m.getContent())).toList();
        String phase="intent";
        try{
            events.publish(runKey,"run.phase",Map.of("runKey",runKey,"phase","RECOGNIZING_INTENT","message","正在理解本轮需求"));
            String current=messages.findByRunAndRole(run,"USER").map(AgentMessageEntity::getContent).orElseThrow();
            List<String> recent=history.stream().limit(Math.max(0,history.size()-1)).skip(Math.max(0,history.size()-5)).map(AgentRuntimeClient.Message::content).toList();
            Map<String,Object> plan;
            if(directRetrievalEnabled&&"skill-advisor".equals(session.getProfileKey())){
                phase="direct_retrieval";
                long started=System.nanoTime();
                if(!isRunning(runKey))return;
                plan=new LinkedHashMap<>(retrievalPlans.saveDirect(runKey));
                plan.put("trustedReferences",retrievalPlans.resourceProtocolV2(runKey)
                        ?resources.recentDelivered(runKey,owner,session.getKnowledgeScope())
                        :retrievalPlans.directReferences(runKey));
                observeRoute(runKey,"DSH_DIRECT",started,null);
            }else if(retrievalPlanner!=null&&flexibleRetrievalEnabled&&"skill-advisor".equals(session.getProfileKey())){
                phase="retrieval_plan";
                long routeStarted=System.nanoTime();
                var fast=discovery.selectRoleOption(runKey,owner,session.getKnowledgeScope(),current)
                        .or(()->retrievalPlanner.fastCatalog(owner,session.getKnowledgeScope(),current));
                if(!isRunning(runKey))return;
                if(fast.isPresent()){
                    var retrieval=fast.get();
                    retrievalPlans.save(runKey,retrieval);
                    if(retrieval.tasks().size()>1){
                        observeRoute(runKey,"FAST_CATALOG",routeStarted,null);
                        completeRun(runKey,withMixedCatalog(runKey,"","FAST_CATALOG"));
                    }else{
                        var task=retrieval.task();
                        var page=catalog(runKey,owner,task.taskId(),0);
                        observeRoute(runKey,"FAST_CATALOG",routeStarted,page.total());
                        events.publish(runKey,"catalog.completed",Map.of("catalogId",task.taskId(),"total",page.total()));
                        completeRun(runKey,renderCatalog(runKey,retrieval,task,page));
                    }
                    return;
                }
                plan=discovery.begin(runKey,current,retrievalPlanner.mentionsRole(owner,session.getKnowledgeScope(),current));
                observeRoute(runKey,"DSH_DISCOVERY",routeStarted,null);
                events.publish(runKey,"retrieval.plan.ready",Map.of("schemaVersion",3,"strategy","DISCOVERY"));
            }else{
                var legacy=retrievalPlanner!=null&&"skill-advisor".equals(session.getProfileKey())?
                        retrievalPlanner.plan(runKey,owner,session.getKnowledgeScope(),current)
                                .filter(item->!"CLARIFY".equals(item.strategy())):Optional.<RetrievalPlanner.Plan>empty();
                if(legacy.isPresent()){
                    plan=retrievalPlans.save(runKey,legacy.get());
                    if("CATALOG".equals(legacy.get().strategy())){
                        completeRun(runKey,withMixedCatalog(runKey,""));
                        return;
                    }
                }else plan=intentPlans.classifyOrDegrade(runKey,current,recent);
            }
            if(!"RUNNING".equals(runs.findByRunKey(runKey).orElseThrow().getStatus()))return;
            if("CONFLICT".equals(plan.get("status"))){completeRun(runKey,"你同时要求推荐和排除 Skill，请明确本轮是否需要 Skill 推荐。");return;}
            phase="issue_token";
            var issued=tokens.issueForRun(runKey,owner,session.getProfileKey(),session.getPlatform(),session.getOsType(),session.getKnowledgeScope());
            phase="runtime";
            List<AgentRuntimeClient.Message> runtimeHistory=Integer.valueOf(4).equals(plan.get("schemaVersion"))
                    ?history.subList(Math.max(0,history.size()-100),history.size()):history;
            runtime.run(new AgentRuntimeClient.RunRequest(runKey,session.getSessionKey(),runtimeHistory,issued.token(),session.getPlatform(),session.getOsType(),run.getRunNo()==1,plan),event->handleRuntime(runKey,event));}
        catch(Exception e){
            Throwable cause=e;while(cause.getCause()!=null&&cause.getCause()!=cause)cause=cause.getCause();
            String code=switch(phase){
                case "runtime"->"AGENT_RUNTIME_UNAVAILABLE";
                case "issue_token"->"AGENT_RUN_TOKEN_FAILED";
                case "direct_retrieval"->"AGENT_RETRIEVAL_UNAVAILABLE";
                default->e.getMessage()!=null&&e.getMessage().startsWith("INTENT_MODEL_INVALID_RESPONSE")?"INTENT_MODEL_INVALID_RESPONSE":e.getMessage()!=null&&e.getMessage().startsWith("INTENT_PLAN_PERSIST_FAILED")?"INTENT_PLAN_PERSIST_FAILED":e.getMessage()!=null&&e.getMessage().contains("not configured")?"INTENT_MODEL_CONFIG_MISSING":"INTENT_MODEL_UNAVAILABLE";
            };
            String upstream=cause.getMessage()!=null&&cause.getMessage().matches("Decision Model HTTP [0-9]{3}")?cause.getMessage():"";
            log.error("[Yanshu][AGENT] event=agent.run.dispatch_failed runKey={} phase={} code={} causeType={} upstream={}",runKey,phase,code,cause.getClass().getSimpleName(),upstream,e);
            String message=switch(phase){
                case "intent"->"意图识别服务暂时不可用，请稍后重试";
                case "direct_retrieval"->"资料服务暂时不可用，请稍后重试";
                default->"Agent 服务暂时不可用，请稍后重试";
            };
            failRun(runKey,code,message);
        }
    }
    private void observeRoute(String runKey,String route,long started,Long catalogTotal){
        long elapsed=System.nanoTime()-started;
        retrievalMetrics.timer("agent.retrieval.route","route",route).record(elapsed,java.util.concurrent.TimeUnit.NANOSECONDS);
        if(catalogTotal!=null)retrievalMetrics.summary("agent.retrieval.catalog.size","route",route).record(catalogTotal);
        log.info("[Yanshu][AGENT] runKey={} route={} elapsedMs={} catalogTotal={}",runKey,route,elapsed/1_000_000,catalogTotal);
    }

    private boolean isRunning(String runKey){
        return runs.findByRunKey(runKey).map(run->"RUNNING".equals(run.getStatus())).orElse(false);
    }

    @org.springframework.beans.factory.annotation.Autowired private AgentRetrievalDiscovery discovery;

    private void handleRuntime(String runKey,AgentRuntimeClient.RuntimeEvent event){
        Map<String,Object> data=new LinkedHashMap<>(event.data());data.put("runKey",runKey);
        switch(event.type()){
            case "message.delta"->{ /* Complete answers are formatted before delivery. */ }
            case "tool.started"->{Map<String,Object> safe=safeToolData(data);auditTool(runKey,()->mcpAudits.started(runKey,string(data.get("callId")),string(data.get("toolName")),data));events.publish(runKey,event.type(),safe);}
            case "tool.completed"->{Map<String,Object> safe=safeToolData(data);auditTool(runKey,()->mcpAudits.completed(runKey,string(data.get("callId")),!Boolean.FALSE.equals(data.get("success")),string(data.get("errorCode"))));events.publish(runKey,event.type(),safe);}
            case "tool.failed"->{Map<String,Object> safe=safeToolData(data);auditTool(runKey,()->mcpAudits.completed(runKey,string(data.get("callId")),false,string(data.get("errorCode"))));events.publish(runKey,event.type(),safe);}
            case "run.phase"->events.publish(runKey,"run.phase",safePhaseData(data));
            case "runtime.completed"->completeRun(runKey,runtimeAnswer(runKey,String.valueOf(data.getOrDefault("finalResponse",""))));
            case "runtime.retrying"->events.publish(runKey,"run.retrying",Map.of("runKey",runKey,"attempt",data.getOrDefault("attempt",2),"message","模型未生成最终回答，正在重新整理已检索结果…"));
            case "runtime.failed"->{String code=runtimeFailureCode(data.get("code"));failRun(runKey,code,runtimeFailureMessage(code));}
            case "runtime.cancelled"->cancelRuntime(runKey);
            default->{ }
        }
    }
    private void auditTool(String runKey,Runnable write){
        try{write.run();}
        catch(RuntimeException error){
            log.warn("event=agent.mcp.audit_unavailable runKey={} causeType={}",runKey,error.getClass().getSimpleName());
        }
    }

    private String runtimeAnswer(String runKey,String answer){
        if(retrievalPlans!=null&&retrievalPlans.isDirect(runKey))return directAnswer(runKey,answer);
        if(discovery!=null&&discovery.discovering(runKey)){
            var run=runs.findByRunKey(runKey).orElseThrow();
            var session=run.getSession();
            var question=messages.findByRunAndRole(run,"USER").map(AgentMessageEntity::getContent);
            var options=question.flatMap(content->discovery.bareRoleOptions(runKey,session.getOwnerUserId(),
                    session.getKnowledgeScope(),content));
            if(options.isPresent())return options.get();
        }
        if(discovery!=null&&discovery.nonRole(runKey))return nonRoleAnswer(runKey,answer);
        return withMixedCatalog(runKey,answer);
    }

    private String directAnswer(String runKey,String answer){
        if(retrievalPlans.resourceProtocolV2(runKey)){
            resources.result(runKey).orElseThrow(()->new BusinessException("DELIVERY_INCOMPLETE",
                    "本轮未提交资源交付结果",org.springframework.http.HttpStatus.CONFLICT));
            return answer;
        }
        var sources=new LinkedHashMap<String,String>();
        for(var source:retrievalPlans.directSources(runKey)){
            if(source.get("sourceUrl") instanceof String url && !url.matches(".*[\\s<>()].*")
                    &&(url.startsWith("/")&&!url.startsWith("//")||url.startsWith("https://"))){
                sources.putIfAbsent(url,Objects.toString(source.get("title"),"查看原文").replaceAll("[\\[\\]\r\n]"," "));
            }
        }
        var paginated=new LinkedHashMap<String,String>();
        retrievalPlans.catalogViews(runKey).forEach((id,view)->{
            if(view.initialTotal()==null||view.initialTotal()<=view.size())return;
            String label=switch(view.kind()){
                case "ASDM-TOOL" -> "ASDM 工具包目录";
                case "SKILL" -> "Skill 目录";
                default -> "Wiki 目录";
            };
            paginated.put(RetrievalPlanStore.catalogUrl(runKey,id),label+"（"+view.initialTotal()+" 项）");
        });
        var formatted=new StringBuilder(AgentAnswerPresentation.withCatalogLinks(answer,paginated));
        if(!sources.isEmpty()){
            formatted.append("\n\n**已核实的来源**");
            sources.forEach((url,title)->formatted.append("\n- [").append(title).append("](").append(url).append(')'));
        }
        return formatted.toString();
    }

    private String nonRoleAnswer(String runKey,String answer){
        var plan=retrievalPlans.find(runKey);
        var scope=discovery.scopeHints(runKey);
        if(plan.isEmpty()){
            if(retrievalPlans.hasNonRoleEvidence(runKey,"discovery","NON_ROLE_REFERENCE_CHANGED","history",null))
                return "上轮资料版本已变化或当前无法访问，请重新查询后再继续。";
            if(retrievalPlans.hasNonRoleEvidence(runKey,"discovery","NON_ROLE_EMPTY_SEARCH","skill",null))
                return "本次在可见的已发布 Skill 中未找到这个名称。可以提供完整名称或 Skill key。";
            if(retrievalPlans.hasNonRoleEvidence(runKey,"discovery","NON_ROLE_AMBIGUOUS","skill",null))
                return "找到多个同名 Skill，请提供要查询的 Skill key。";
            if(Boolean.TRUE.equals(scope.get("priorNonRole"))&&retrievalPlans.priorNonRoleReferences(runKey).stream()
                    .map(ref->ref.kind()+":"+Objects.toString(ref.docId(),Long.toString(ref.id())))
                    .distinct().count()>1)
                return "上轮涉及多份资料。请告诉我想继续看哪一份，可以用资料标题或推荐顺序指定。";
            if(Boolean.TRUE.equals(scope.get("requiresTask")))
                return "本次未能确认检索任务，暂时无法核实资料。";
            return answer;
        }
        var missing=new ArrayList<String>();
        int done=0;
        for(var task:plan.get().tasks()){
            String kind=task.resourceKind();
            boolean complete=switch(kind){
                case "RECOMMEND" -> retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_RECOMMENDATION",null,null);
                case "SKILL_READ" -> retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_SKILL_READ",null,null);
                default -> retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_WIKI_READ",null,null)
                        ||retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_FEISHU_READ",null,null);
            };
            if(complete)done++;
            else missing.add("RECOMMEND".equals(kind)?"Skill 推荐":"SKILL_READ".equals(kind)?"Skill 说明":"知识正文核实");
        }
        if(done==0&&plan.get().tasks().stream().allMatch(task->
                retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_EMPTY_SEARCH",null,null)
                        &&!retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_SEARCH",null,null)))
            return "本次在指定范围内未检索到匹配的资料。";
        if(done==0&&plan.get().tasks().stream().allMatch(task->
                retrievalPlans.hasNonRoleEvidence(runKey,task.taskId(),"NON_ROLE_SEARCH","knowledge",null)))
            return "本次已在指定范围内检索，暂未找到能够核实问题的正文。";
        if(done==0)return "本次未能完成"+String.join("、",new LinkedHashSet<>(missing))+"，暂时没有可核实的结果。";
        var sources=retrievalPlans.nonRoleSources(runKey);
        var links=new LinkedHashMap<String,String>();
        for(var source:sources){
            if(source.get("sourceUrl") instanceof String url
                    &&(url.startsWith("/")&&!url.startsWith("//")||url.startsWith("https://")||url.startsWith("http://"))
                    &&!url.matches(".*[\\s<>()].*")){
                String title=Objects.toString(source.get("title"),"查看原文").replaceAll("[\\[\\]\\r\\n]"," ");
                links.putIfAbsent(url,title);
            }
        }
        String formatted=AgentAnswerPresentation.cleanVerified(answer,links.keySet());
        var tasks=plan.get().tasks();
        if(tasks.size()==1&&done==1&&"SKILL_READ".equals(tasks.get(0).resourceKind())
                &&!retrievalPlans.hasNonRoleEvidence(runKey,tasks.get(0).taskId(),"NON_ROLE_SKILL_SUBSTANTIVE",null,null)){
            String title=sources.stream().map(source->Objects.toString(source.get("title"),""))
                    .filter(name->!name.isBlank()).findFirst().orElse("该 Skill");
            formatted="已找到已发布的「"+title+"」。现有说明未提供足够细节，暂无法核实它是否支持你问的用法。";
        }
        if(!missing.isEmpty()){
            String partial="本轮已完成部分任务。尚未完成"+String.join("、",new LinkedHashSet<>(missing))+"。";
            if(missing.size()>0&&plan.get().tasks().stream().anyMatch(t->!"RECOMMEND".equals(t.resourceKind())
                    &&!retrievalPlans.hasNonRoleEvidence(runKey,t.taskId(),"NON_ROLE_WIKI_READ",null,null)
                    &&!retrievalPlans.hasNonRoleEvidence(runKey,t.taskId(),"NON_ROLE_FEISHU_READ",null,null)
                    &&!retrievalPlans.hasNonRoleEvidence(runKey,t.taskId(),"NON_ROLE_SKILL_READ",null,null)))formatted=partial;
            else formatted=partial+"\n\n"+formatted;
        }
        if(!links.isEmpty()){
            var text=new StringBuilder(formatted).append("\n\n**已核实的来源**");
            links.forEach((url,title)->text.append("\n- [").append(title).append("](").append(url).append(')'));
            return text.toString();
        }
        return formatted;
    }

    private String resourceKey(RetrievalPlanner.Task task,Map<String,Object> item){
        return task.resourceKind()+":"+item.get("id");
    }

    private String withMixedCatalog(String runKey,String answer) {
        return withMixedCatalog(runKey,answer,"DSH_DISCOVERY");
    }

    private String withMixedCatalog(String runKey,String answer,String route) {
        if(retrievalPlans==null)return answer;
        var plan=retrievalPlans.find(runKey);
        if(plan.isEmpty())return answer;
        var run=runs.findByRunKey(runKey).orElseThrow();
        if(!"RUNNING".equals(run.getStatus()))return answer;
        var sections=new ArrayList<String>();
        var pages=new LinkedHashMap<RetrievalPlanner.Task,com.company.skillplatform.knowledge.application.StructuredCatalogService.Page>();
        var sharedRoles=new LinkedHashMap<String,Set<String>>();
        for(var task:plan.get().tasks()){
            if(!plan.get().isCatalog(task))continue;
            var page=catalog(runKey,run.getSession().getOwnerUserId(),task.taskId(),0);
            retrievalMetrics.summary("agent.retrieval.catalog.size","route",route).record(page.total());
            log.info("[Yanshu][AGENT] runKey={} taskKind={} catalogTotal={}",runKey,task.resourceKind(),page.total());
            pages.put(task,page);
            String role=plan.get().roleName(task).replaceAll("[\\r\\n\\[\\]]"," ");
            for(var item:page.items())sharedRoles.computeIfAbsent(resourceKey(task,item),key->new LinkedHashSet<>()).add(role);
        }
        Set<String> shown=new HashSet<>();
        pages.forEach((task,page)->{
            var entries=page.items().stream().filter(item->shown.add(resourceKey(task,item))).toList();
            var displayed=new com.company.skillplatform.knowledge.application.StructuredCatalogService.Page(
                    page.total(),page.page(),page.pageSize(),entries);
            String section=renderCatalog(runKey,plan.get(),task,displayed,sharedRoles);
            if(entries.size()<page.items().size())section+="\n\n与前述角色共享的资料可在完整目录中查看。";
            sections.add(section);
        });
        if(sections.isEmpty())return answer;
        String catalog=String.join("\n\n",sections);
        return "CATALOG".equals(plan.get().strategy())&&(sections.size()==1||answer.isBlank())?catalog:catalog+"\n\n"+answer;
    }
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.support.TransactionTemplate completionTransaction;

    private void completeRun(String runKey,String rawAnswer){
        String answer=AgentAnswerPresentation.clean(rawAnswer);
        var catalogRecommendation=new LinkedHashMap<String,Object>();
        if(!Boolean.TRUE.equals(completionTransaction.execute(tx->{
            if(runs.completeActiveRun(runKey,java.time.Instant.now())!=1)return false;
            AgentRunEntity run=runs.findByRunKey(runKey).orElseThrow();
            catalogRecommendation.putAll(persistCatalogRecommendation(run));
            long sequence=messages.countBySession(run.getSession())+1;
            messages.save(new AgentMessageEntity(run.getSession(),run,sequence,"ASSISTANT",answer,"COMPLETE"));
            return true;
        })))return;
        if(discovery!=null&&discovery.discovering(runKey)&&discovery.roleRequired(runKey)){
            retrievalMetrics.counter("agent.retrieval.unresolved","reason","ROLE_SCOPE_UNCONFIRMED").increment();
            log.info("[Yanshu][AGENT] runKey={} clarificationReason=ROLE_SCOPE_UNCONFIRMED",runKey);
        }
        recordRun(runKey,"SUCCESS",null);
        if(!catalogRecommendation.isEmpty())events.publish(runKey,"recommendation.completed",catalogRecommendation);
        var terminal=new LinkedHashMap<String,Object>(Map.of("runKey",runKey,"message",answer));
        if(resources!=null) resources.result(runKey).ifPresent(result->terminal.put("resourceDelivery",result));
        events.publish(runKey,"run.completed",terminal);
    }

    private Map<String,Object> persistCatalogRecommendation(AgentRunEntity run){
        if(retrievalPlans==null)return Map.of();
        String runKey=run.getRunKey();
        if(retrievalPlans.resourceProtocolV2(runKey))return Map.of();
        var plan=retrievalPlans.find(runKey).orElse(null);
        if(plan==null)return Map.of();
        var session=run.getSession();
        var items=new LinkedHashMap<String,Map<String,Object>>();
        for(var task:plan.tasks()){
            if(!"SKILL".equals(task.resourceKind())||!plan.isCatalog(task))continue;
            for(int index=0;;index++){
                var page=catalogs.list(session.getOwnerUserId(),session.getKnowledgeScope(),task.roleId(),"SKILL",null,index,50);
                for(var row:page.items()){
                    String key=(String)row.get("skillKey");
                    var item=new LinkedHashMap<String,Object>();
                    item.put("skillKey",key);
                    item.put("displayName",row.get("title"));
                    item.put("versionId",row.get("versionId"));
                    item.put("version",row.get("version"));
                    item.put("description",row.get("description"));
                    item.put("detailPath",row.get("sourceUrl"));
                    if(session.getPlatform()!=null)item.put("platform",session.getPlatform());
                    if(session.getOsType()!=null)item.put("osType",session.getOsType());
                    items.putIfAbsent(key,item);
                }
                if((index+1L)*page.pageSize()>=page.total())break;
            }
        }
        if(items.isEmpty())return Map.of();
        var existing=recommendations.findByRunRef(runKey);
        String summary=existing.map(AgentRecommendationEntity::getSummary).orElse("当前角色的已发布 Skill");
        existing.ifPresent(rec->{
            try {
                Map<String,Object> previous=json.readValue(rec.getPayload(),new TypeReference<>(){});
                if(previous.get("items") instanceof List<?> results)
                    for(Object result:results){
                        Map<String,Object> item=json.convertValue(result,new TypeReference<>(){});
                        if(item.get("skillKey") instanceof String key)items.putIfAbsent(key,item);
                    }
            } catch(com.fasterxml.jackson.core.JsonProcessingException e){
                throw new IllegalStateException("Cannot read Agent recommendation",e);
            }
        });
        var cards=items.values().stream().map(AgentAnswerPresentation::recommendationItem).toList();
        Map<String,Object> result=Map.of("summary",summary,"status","VALID","items",cards);
        String payload=retrievalPlans.encode(result);
        if(existing.isPresent())existing.get().updatePayload(payload);
        else recommendations.save(new AgentRecommendationEntity(runKey,run,summary,"VALID",payload));
        return result;
    }
    private void failRun(String runKey,String code,String message){AgentRunEntity run=runs.findByRunKey(runKey).orElseThrow();if(!List.of("PENDING","RUNNING").contains(run.getStatus()))return;run.failed(code,message);runs.save(run);recordRun(runKey,"FAILED",code);events.publish(runKey,"run.failed",Map.of("runKey",runKey,"code",code,"message",message));}
    private void recordRun(String runKey,String outcome,String code){if(ops==null)return;var fact=new OpsEventService.Event("agent-run:"+runKey+":"+outcome,"agent.run.terminal","AGENT","run",outcome,"GLOBAL",code,runKey,null,null,null,null,null);if("FAILED".equals(outcome))ops.recordFailure(fact);else ops.record(fact);}
    private void cancelRuntime(String runKey){AgentRunEntity run=runs.findByRunKey(runKey).orElseThrow();if(!List.of("PENDING","RUNNING").contains(run.getStatus()))return;run.cancelled();runs.save(run);recordRun(runKey,"CANCELLED",null);events.publish(runKey,"run.cancelled",Map.of("runKey",runKey));}
    private String runtimeFailureCode(Object value){String code=value==null?"AGENT_RUNTIME_FAILED":String.valueOf(value);return Set.of("EMPTY_RESPONSE_AFTER_RETRY","MODEL_NO_PROGRESS","RUNTIME_TIMEOUT","AGENT_RUNTIME_FAILED","DELIVERY_INCOMPLETE").contains(code)?code:"AGENT_RUNTIME_FAILED";}
    private String runtimeFailureMessage(String code){return switch(code){case "EMPTY_RESPONSE_AFTER_RETRY"->"模型未生成最终回答，请稍后重试";case "MODEL_NO_PROGRESS"->"模型长时间没有进展，请稍后重试";case "RUNTIME_TIMEOUT"->"Agent 运行超时，请缩小问题范围后重试";default->"Agent 运行失败，请稍后重试";};}
    private Map<String,Object> safePhaseData(Map<String,Object> data){
        String phase=string(data.get("phase"));
        String message=switch(phase==null?"":phase){
            case "CONTEXT"->"正在确认你的团队和知识权限";
            case "SEARCHING_KNOWLEDGE"->"正在检索相关研发知识";
            case "SEARCHING_DOCUMENTS"->"正在检索相关飞书文档";
            case "READING_DOCUMENTS"->"正在读取可访问的业务资料";
            case "COMPOSING"->"资料检索完成，正在整理回答";
            default->"正在处理…";
        };
        return Map.of("runKey",data.get("runKey"),"phase",Set.of("CONTEXT","SEARCHING_KNOWLEDGE","SEARCHING_DOCUMENTS","READING_DOCUMENTS","COMPOSING").contains(phase)?phase:"COMPOSING","message",message);
    }
    private Map<String,Object>safeToolData(Map<String,Object>data){Map<String,Object>safe=new LinkedHashMap<>();safe.put("runKey",data.get("runKey"));if(data.get("callId")!=null)safe.put("callId",data.get("callId"));if(data.get("toolName")!=null)safe.put("toolName",data.get("toolName"));if(data.get("success")!=null)safe.put("success",data.get("success"));if(data.get("errorCode")!=null)safe.put("errorCode",data.get("errorCode"));return safe;}
    private String string(Object value){return value==null?null:String.valueOf(value);}
    private String blankToNull(String value){return value==null||value.isBlank()?null:value.trim().toUpperCase(Locale.ROOT);}
    private void restoreTerminalEvent(AgentRunEntity run){
        Map<String,Object>data=new LinkedHashMap<>();data.put("runKey",run.getRunKey());
        switch(run.getStatus()){
            case "SUCCEEDED"->events.restoreTerminal(run.getRunKey(),"run.completed",data);
            case "FAILED"->{data.put("code",Objects.requireNonNullElse(run.getErrorCode(),"AGENT_RUNTIME_FAILED"));data.put("message",Objects.requireNonNullElse(run.getErrorMessage(),"Agent 运行失败"));events.restoreTerminal(run.getRunKey(),"run.failed",data);}
            case "CANCELLED"->events.restoreTerminal(run.getRunKey(),"run.cancelled",data);
            default->{ }
        }
    }

    private AgentSessionEntity requireSession(String key,Long owner){AgentSessionEntity session=sessions.findBySessionKeyAndOwnerUserId(key,owner).orElseThrow(()->error("AGENT_SESSION_NOT_FOUND","Agent session not found",HttpStatus.NOT_FOUND));if(session.isDeleted())throw error("AGENT_SESSION_NOT_FOUND","Agent session not found",HttpStatus.NOT_FOUND);return session;}
    private AgentRunEntity requireRun(String key,Long owner){return runs.findByRunKeyAndSessionOwnerUserId(key,owner).orElseThrow(()->error("AGENT_RUN_NOT_FOUND","Agent run not found",HttpStatus.NOT_FOUND));}
    private BusinessException error(String code,String message,HttpStatus status){return new BusinessException(code,message,status);}
    private SessionSummary summary(AgentSessionEntity s){return new SessionSummary(s.getSessionKey(),s.getTitle(),s.getStatus(),s.getProfileKey(),s.getPlatform(),s.getOsType(),s.getLastMessageAt());}
    private SessionView view(AgentSessionEntity s,List<AgentMessageEntity>ms,AgentRunEntity run,RecommendationView rec){return new SessionView(summary(s),ms.stream().map(m->new MessageView(m.getSequenceNo(),m.getRole(),"ASSISTANT".equals(m.getRole())?AgentAnswerPresentation.clean(m.getContent()):m.getContent(),m.getStatus(),m.getRun()==null?null:m.getRun().getRunKey(),"ASSISTANT".equals(m.getRole())?recommendation(m.getRun()):null,
                "ASSISTANT".equals(m.getRole())&&m.getRun()!=null&&resources!=null?resources.result(m.getRun().getRunKey()).orElse(null):null)).toList(),run==null?null:runView(run,rec),rec);}
    private RunView runView(AgentRunEntity r,RecommendationView rec){return new RunView(r.getRunKey(),r.getStatus(),r.getRunNo(),r.getStartedAt(),r.getFinishedAt(),r.getErrorCode(),r.getErrorMessage(),rec);}
    @SuppressWarnings("unchecked") private RecommendationView recommendation(AgentRunEntity run){
        if(run==null)return null;
        if(resources!=null && "SUCCEEDED".equals(run.getStatus()) && resources.result(run.getRunKey()).isPresent()){
            var items=resources.skillRecommendations(run.getRunKey());
            return items.isEmpty()?null:new RecommendationView("","VALID",items);
        }
        return recommendations.findByRunRef(run.getRunKey()).map(r->{try{Map<String,Object>p=json.readValue(r.getPayload(),new TypeReference<>(){});return new RecommendationView(AgentAnswerPresentation.clean(r.getSummary()),r.getStatus(),((List<Map<String,Object>>)p.getOrDefault("items",List.of())).stream().map(AgentAnswerPresentation::recommendationItem).toList());}catch(Exception e){return new RecommendationView(AgentAnswerPresentation.clean(r.getSummary()),r.getStatus(),List.of());}}).orElse(null);
    }
    public record ProfileView(String profileKey,String name,String description,List<String>capabilities){}
    public record SessionSummary(String sessionKey,String title,String status,String profileKey,String platform,String osType,java.time.Instant lastMessageAt){}
    public record MessageView(long sequence,String role,String content,String status,String runKey,RecommendationView recommendation,Map<?,?> resourceDelivery){
        public MessageView(long sequence,String role,String content,String status,String runKey,RecommendationView recommendation){
            this(sequence,role,content,status,runKey,recommendation,null);
        }
    }
    public record RecommendationView(String summary,String status,List<Map<String,Object>>items){}
    public record RunView(String runKey,String status,int runNo,java.time.Instant startedAt,java.time.Instant finishedAt,String errorCode,String errorMessage,RecommendationView recommendation){}
    public record SessionView(SessionSummary session,List<MessageView>messages,RunView latestRun,RecommendationView latestRecommendation){}
    public record AcceptedRun(String runKey,String status,String platform,String osType){}
}
