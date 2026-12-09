package com.company.skillplatform.external;

import com.company.skillplatform.common.application.BusinessException;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.company.skillplatform.external.ExternalAutoPublishQueue.limit;
import static com.company.skillplatform.external.ExternalAutoPublishQueue.number;

@Service
class ExternalAutoPublishWorker {
    private static final Logger log=LoggerFactory.getLogger(ExternalAutoPublishWorker.class);
    private static final Set<String> TRANSIENT_CODES=Set.of("STORAGE_ERROR","EXTERNAL_SKILL_DIRECT_BUILD_FAILED",
            "ARTIFACT_BUILD_FAILED","BUILD_TASK_ALREADY_RUNNING","STORAGE_READ_FAILED","STORAGE_WRITE_FAILED","ASDM_ASSET_STORAGE_ERROR","ASDM_IMPORT_IN_PROGRESS");
    private static final int[] RETRY_DELAYS={30,120,600,1800};
    private final JdbcTemplate db;
    @org.springframework.beans.factory.annotation.Autowired private ExternalResourceAvailabilityService availability;
    private final TransactionTemplate tx;
    private final TransactionTemplate publication;
    private final ExternalAutoPublishQueue queue;
    private final ExternalAutoPublishHandler handler;
    private final java.util.concurrent.ExecutorService executors;
    private final Semaphore localSlots;
    private final boolean workerEnabled;
    private final int skillSlots;
    private final int wikiSlots;
    private final int sourceSlots;
    private final int leaseSeconds;
    private final int maxAttempts;

    ExternalAutoPublishWorker(JdbcTemplate db, PlatformTransactionManager manager, ExternalAutoPublishQueue queue,
            ExternalAutoPublishHandler handler,
            @Value("${integration.external.auto-publish.worker-enabled:true}") boolean workerEnabled,
            @Value("${integration.external.auto-publish.skill-concurrency:2}") int skillSlots,
            @Value("${integration.external.auto-publish.wiki-concurrency:4}") int wikiSlots,
            @Value("${integration.external.auto-publish.source-concurrency:2}") int sourceSlots,
            @Value("${integration.external.auto-publish.lease-seconds:120}") int leaseSeconds,
            @Value("${integration.external.auto-publish.max-attempts:5}") int maxAttempts,
            @Value("${integration.external.auto-publish.transaction-timeout-seconds:300}") int timeout) {
        this.db=db;
        this.tx=new TransactionTemplate(manager);
        this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.publication=new TransactionTemplate(manager);
        this.publication.setTimeout(timeout);
        this.publication.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.queue=queue;
        this.handler=handler;
        this.workerEnabled=workerEnabled;
        this.skillSlots=Math.max(1,skillSlots);
        this.wikiSlots=Math.max(1,wikiSlots);
        this.sourceSlots=Math.max(1,sourceSlots);
        this.leaseSeconds=Math.max(30,leaseSeconds);
        this.maxAttempts=Math.max(1,maxAttempts);
        this.localSlots=new Semaphore(this.skillSlots+this.wikiSlots);
        this.executors=Executors.newFixedThreadPool(this.skillSlots+this.wikiSlots);
    }

    @PreDestroy
    void shutdown() { executors.shutdown(); }

    @Scheduled(fixedDelayString="${integration.external.auto-publish.poll-ms:1000}")
    public void poll() {
        if (!queue.enabled() || !workerEnabled || executors.isShutdown()) return;
        for (int count=0; count<10 && localSlots.tryAcquire(); count++) {
            boolean dispatched=false;
            try {
                Long actor=db.query("""
                        SELECT id FROM iam_user WHERE identity_provider='SYSTEM' AND external_user_id='EXTERNAL_RESOURCE_AUTOMATION'
                          AND status='ACTIVE'
                        """,(rs,n)->rs.getLong(1)).stream().findFirst().orElse(null);
                if (actor==null) {
                    log.warn("event=external.auto_publish.paused reason=missing_system_actor");
                    return;
                }
                Map<String,Object> job=tx.execute(status->claim());
                if (job==null) return;
                executors.execute(()->{
                    try { execute(job,actor); }
                    finally { localSlots.release(); }
                });
                dispatched=true;
            } finally {
                if (!dispatched) localSlots.release();
            }
        }
    }

    private Map<String,Object> claim() {
        db.queryForObject("SELECT id FROM external_auto_publish_gate WHERE id=2 FOR UPDATE",Integer.class);
        var jobs=db.queryForList("""
                SELECT j.* FROM external_auto_publish_job j
                WHERE ((j.status IN ('PENDING','RETRY_WAIT') AND j.next_attempt_at<=NOW(3))
                    OR (j.status='RUNNING' AND j.lease_until<=NOW(3)))
                  AND EXISTS (SELECT 1 FROM external_resource r WHERE r.id=j.resource_id AND r.availability_status='ACTIVE')
                  AND (j.status='RUNNING' OR ((SELECT COUNT(*) FROM external_auto_publish_job a WHERE a.status='RUNNING' AND a.id<>j.id
                         AND (a.resource_type='SKILL')=(j.resource_type='SKILL'))<IF(j.resource_type='SKILL',?,?)
                  AND (SELECT COUNT(*) FROM external_auto_publish_job a WHERE a.status='RUNNING' AND a.id<>j.id
                         AND a.source_system=j.source_system)<?))
                ORDER BY j.next_attempt_at,j.id LIMIT 1 FOR UPDATE SKIP LOCKED
                """,skillSlots,wikiSlots,sourceSlots);
        if (jobs.isEmpty()) return null;
        long id=number(jobs.get(0),"id");
        db.update("""
                UPDATE external_auto_publish_attempt SET status='LEASE_EXPIRED',finished_at=NOW(3)
                WHERE job_id=? AND status='RUNNING'
                """,id);
        db.update("""
                UPDATE external_auto_publish_job SET status='RUNNING',attempt_count=attempt_count+1,
                  lease_token=lease_token+1,lease_until=TIMESTAMPADD(SECOND,?,NOW(3)),
                  started_at=COALESCE(started_at,NOW(3)) WHERE id=?
                """,leaseSeconds,id);
        var claimed=queue.job(id);
        db.update("""
                INSERT INTO external_auto_publish_attempt(job_id,lease_token,retry_epoch,status) VALUES(?,?,?,'RUNNING')
                """,id,claimed.get("lease_token"),claimed.get("retry_epoch"));
        return claimed;
    }

    private void execute(Map<String,Object> job, long actor) {
        long id=number(job,"id");
        long token=number(job,"lease_token");
        var previous=SecurityContextHolder.getContext();
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new ExternalPublicationAuthentication(actor,id,token));
        SecurityContextHolder.setContext(context);
        try {
            tx.executeWithoutResult(status->fence(job));
            if (number(job,"attempt_count")>maxAttempts)
                throw new BusinessException("EXTERNAL_LEASE_EXHAUSTED","任务多次执行中断，请检查服务后重试",HttpStatus.CONFLICT);
            String type=(String)job.get("resource_type");
            if ("SKILL".equals(type) || "ASDM-TOOL".equals(type)) {
                boolean skill="SKILL".equals(type);
                String key=skill?"@skill":"@asdm";
                tx.executeWithoutResult(status->{
                    fence(job);
                    addItem(id,key,skill?null:"ASDM-TOOL");
                });
                runItem(job,key,()->skill?handler.skill(job,queue.snapshot(job),actor):handler.asdm(job,actor));
            } else {
                var documents=handler.documents(number(job,"version_id"));
                if (documents.isEmpty()) throw new BusinessException("DOCUMENT_NO_MARKDOWN","ZIP 中没有可导入的 Markdown",HttpStatus.UNPROCESSABLE_ENTITY);
                tx.executeWithoutResult(status->{
                    fence(job);
                    documents.keySet().forEach(path->addItem(id,"md:"+path,path));
                    handler.markMissing(number(job,"resource_id"),id);
                });
                for (var document : documents.entrySet())
                    runItem(job,"md:"+document.getKey(),()->handler.document(job,document.getKey(),document.getValue(),actor));
            }
            tx.executeWithoutResult(status->finish(job,null));
        } catch (NoLongerOwned ignored) {
            db.update("""
                    UPDATE external_auto_publish_attempt SET status='SUPERSEDED',finished_at=NOW(3)
                    WHERE job_id=? AND lease_token=? AND status='RUNNING'
                    """,id,token);
        } catch (RuntimeException ex) {
            log.warn("event=external.auto_publish.execution_error jobId={} attempt={} code={}",id,job.get("attempt_count"),code(ex));
            try { tx.executeWithoutResult(status->finish(job,ex)); }
            catch (NoLongerOwned ignored) { /* A newer attempt owns the outcome. */ }
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private void addItem(long id,String key,String path) {
        db.update("""
                INSERT INTO external_auto_publish_item(job_id,item_key,entry_path,status) VALUES(?,?,?,'PENDING')
                ON DUPLICATE KEY UPDATE job_id=job_id
                """,id,key,path);
    }

    private void runItem(Map<String,Object> job,String key,java.util.function.Supplier<ExternalAutoPublishHandler.Target> action) {
        long id=number(job,"id");
        try {
            publication.executeWithoutResult(status->{
                fence(job);
                String state=db.queryForObject("SELECT status FROM external_auto_publish_item WHERE job_id=? AND item_key=?",String.class,id,key);
                if ("SUCCEEDED".equals(state) || "FAILED".equals(state)) return;
                var result=action.get();
                availability.refreshTargets(number(job,"resource_id"));
                db.update("""
                        UPDATE external_auto_publish_item SET status='SUCCEEDED',target_id=?,target_revision=?,build_task_id=?,
                          error_code=NULL,error_message=NULL WHERE job_id=? AND item_key=?
                        """,result.id(),result.revision(),result.buildId(),id,key);
            });
        } catch (NoLongerOwned ex) {
            throw ex;
        } catch (ExternalAutoPublishHandler.RoleSkillsPending ex) {
            recordItemFailure(job,key,"RETRY_WAIT","ROLE_SKILLS_PENDING","等待本批接收和角色 Skill 发布完成");
        } catch (RuntimeException ex) {
            log.warn("event=external.auto_publish.item_failed jobId={} item={} code={}",id,key,code(ex),ex);
            recordItemFailure(job,key,canRetry(job,ex)?"RETRY_WAIT":"FAILED",code(ex),message(ex));
        }
    }

    private void recordItemFailure(Map<String,Object> job,String key,String state,String error,String message) {
        tx.executeWithoutResult(status->{
            fence(job);
            db.update("""
                    UPDATE external_auto_publish_item SET status=?,error_code=?,error_message=?
                    WHERE job_id=? AND item_key=? AND status<>'SUCCEEDED'
                    """,state,error,message,job.get("id"),key);
        });
    }

    private void fence(Map<String,Object> job) {
        long id=number(job,"id");
        var resource=queue.lockResource(number(job,"resource_id"));
        if (!"ACTIVE".equals(resource.get("availability_status")) || !ExternalAutoPublishQueue.sameGeneration(resource,job) ||
                db.update("""
                        UPDATE external_auto_publish_job SET lease_until=TIMESTAMPADD(SECOND,?,NOW(3))
                        WHERE id=? AND lease_token=? AND status='RUNNING' AND lease_until>NOW(3)
                        """,leaseSeconds,id,job.get("lease_token"))!=1)
            throw new NoLongerOwned();
    }

    private void finish(Map<String,Object> job,RuntimeException failure) {
        fence(job);
        long id=number(job,"id");
        if (failure!=null && !canRetry(job,failure)) db.update("""
                UPDATE external_auto_publish_item SET status='FAILED',error_code=?,error_message=?
                WHERE job_id=? AND status IN ('PENDING','RETRY_WAIT')
                """,code(failure),message(failure),id);
        var counts=db.queryForMap("""
                SELECT COUNT(*) total,COUNT(IF(status='SUCCEEDED',1,NULL)) succeeded,
                  COUNT(IF(status='FAILED',1,NULL)) failed,COUNT(IF(status='RETRY_WAIT',1,NULL)) retrying,
                  COUNT(IF(status='RETRY_WAIT' AND error_code='ROLE_SKILLS_PENDING',1,NULL)) waiting_for_skills
                FROM external_auto_publish_item WHERE job_id=?
                """,id);
        long success=number(counts,"succeeded");
        long failed=number(counts,"failed");
        long retrying=number(counts,"retrying");
        boolean retry=failure==null ? retrying>0 : canRetry(job,failure);
        boolean waitingForSkills=failure==null && retrying>0 && retrying==number(counts,"waiting_for_skills");
        var itemError=db.queryForList("""
                SELECT error_code,error_message FROM external_auto_publish_item
                WHERE job_id=? AND error_code IS NOT NULL ORDER BY item_key LIMIT 1
                """,id).stream().findFirst().orElse(Map.of());
        String error=failure==null ? (String)itemError.get("error_code") : code(failure);
        String message=failure==null ? (String)itemError.get("error_message") : message(failure);
        String finalState=retry ? "RETRY_WAIT" : (failed>0 || failure!=null) ? (success>0?"PARTIAL":"FAILED") : "SUCCEEDED";
        int delay=RETRY_DELAYS[Math.min(RETRY_DELAYS.length-1,(int)number(job,"attempt_count")-1)];
        delay=waitingForSkills?3:delay+ThreadLocalRandom.current().nextInt(delay/5+1);
        db.update("""
                UPDATE external_auto_publish_job SET status=?,total_count=?,success_count=?,failure_count=?,
                  last_error_code=?,last_error_message=?,next_attempt_at=TIMESTAMPADD(SECOND,?,NOW(3)),
                  finished_at=IF(?,NULL,NOW(3)),lease_until=NULL,attempt_count=attempt_count-? WHERE id=?
                """,finalState,Math.max(number(counts,"total"),failure==null?0:1),success,
                Math.max(failed,failure!=null && !retry?1:0),error,message,delay,retry,waitingForSkills?1:0,id);
        db.update("""
                UPDATE external_auto_publish_attempt SET status=?,error_code=?,error_message=?,finished_at=NOW(3)
                WHERE job_id=? AND lease_token=?
                """,finalState,error,message,id,job.get("lease_token"));
        if ("SUCCEEDED".equals(finalState))
            db.update("UPDATE external_resource SET published_generation=? WHERE id=?",job.get("generation"),job.get("resource_id"));
    }

    private boolean canRetry(Map<String,Object> job,RuntimeException ex) {
        return number(job,"attempt_count")<maxAttempts &&
                (ex instanceof TransientDataAccessException || ex instanceof org.springframework.transaction.TransactionTimedOutException
                        || TRANSIENT_CODES.contains(code(ex)));
    }

    private static String code(RuntimeException ex) {
        return ex instanceof BusinessException business ? business.getCode() : "EXTERNAL_PUBLISH_ERROR";
    }

    private static String message(RuntimeException ex) {
        return ex instanceof BusinessException business && !TRANSIENT_CODES.contains(business.getCode())
                ? limit(business.getMessage(),2048) : "自动发布失败，请查看任务或服务日志";
    }

    private static final class NoLongerOwned extends RuntimeException {}
}
