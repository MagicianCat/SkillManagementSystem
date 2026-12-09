package com.company.skillplatform.external;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class ExternalRoleMembershipRepublishWorker {
    private static final Logger log=LoggerFactory.getLogger(ExternalRoleMembershipRepublishWorker.class);
    private final JdbcTemplate db;
    private final ExternalAutoPublishQueue queue;
    private final TransactionTemplate transactions;

    ExternalRoleMembershipRepublishWorker(JdbcTemplate db, ExternalAutoPublishQueue queue, PlatformTransactionManager manager) {
        this.db=db;
        this.queue=queue;
        this.transactions=new TransactionTemplate(manager);
        this.transactions.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Scheduled(fixedDelay=3000)
    public void process() {
        var resources=db.queryForList("""
                SELECT resource_id FROM external_role_membership_republish_job WHERE scheduled_at<=NOW(3)
                ORDER BY scheduled_at,resource_id LIMIT 20
                """,Long.class);
        for (long resource:resources) {
            try {
                transactions.executeWithoutResult(tx -> {
                    var current=queue.lockResource(resource);
                    var jobs=db.queryForList("""
                            SELECT republish_document FROM external_role_membership_republish_job
                            WHERE resource_id=? AND scheduled_at<=NOW(3) FOR UPDATE
                            """,Boolean.class,resource);
                    if (jobs.isEmpty()) return;
                    if (queue.reconcileMembership(current,jobs.get(0)))
                        db.update("DELETE FROM external_role_membership_republish_job WHERE resource_id=?",resource);
                    else db.update("""
                            UPDATE external_role_membership_republish_job SET scheduled_at=TIMESTAMPADD(SECOND,5,NOW(3))
                            WHERE resource_id=?
                            """,resource);
                });
            } catch (RuntimeException ex) {
                log.warn("event=external.snapshot.membership_republish.retry resourceId={}",resource,ex);
                db.update("""
                        UPDATE external_role_membership_republish_job SET attempts=attempts+1,
                          scheduled_at=TIMESTAMPADD(SECOND,30,NOW(3)),last_error=? WHERE resource_id=?
                        """,ex.getClass().getSimpleName(),resource);
            }
        }
    }
}
