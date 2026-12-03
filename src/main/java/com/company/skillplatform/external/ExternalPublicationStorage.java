package com.company.skillplatform.external;

import com.company.skillplatform.storage.domain.ObjectStoragePort;
import java.io.InputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ExternalPublicationStorage {
    private final ObjectStoragePort storage;
    private final JdbcTemplate db;
    private final TransactionTemplate independent;

    ExternalPublicationStorage(ObjectStoragePort storage,JdbcTemplate db,PlatformTransactionManager manager) {
        this.storage=storage;
        this.db=db;
        independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public String put(String key,InputStream body,long length,String contentType) {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof ExternalPublicationAuthentication automation)) {
            storage.put(key,body,length,contentType);
            return key;
        }
        String stagedKey="external-resources/publication/"+automation.jobId()+"/"+automation.leaseToken()+"/"+key;
        independent.executeWithoutResult(status->db.update("INSERT INTO external_publication_object_lease(object_key) VALUES(?)",stagedKey));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                independent.executeWithoutResult(tx->{
                    if (status==STATUS_ROLLED_BACK) storage.delete(stagedKey);
                    if (status==STATUS_COMMITTED) db.update("DELETE FROM external_publication_object_lease WHERE object_key=?",stagedKey);
                });
            }
        });
        storage.put(stagedKey,body,length,contentType);
        return stagedKey;
    }

    @Scheduled(fixedDelay=3600000)
    public void sweep() {
        var keys=db.query("""
                SELECT object_key FROM external_publication_object_lease WHERE created_at<TIMESTAMPADD(DAY,-1,NOW(3)) LIMIT 100
                """,(rs,n)->rs.getString(1));
        for (String key : keys) {
            int referenced=db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM skill_version WHERE source_object_key=?)
                         OR EXISTS(SELECT 1 FROM skill_source_revision WHERE object_key=?)
                         OR EXISTS(SELECT 1 FROM skill_artifact WHERE object_key=?)
                         OR EXISTS(SELECT 1 FROM external_asdm_tool_asset WHERE object_key=? AND status='READY')
                    """,Integer.class,key,key,key,key);
            if (referenced==0) storage.delete(key);
            db.update("DELETE FROM external_publication_object_lease WHERE object_key=?",key);
        }
    }
}
