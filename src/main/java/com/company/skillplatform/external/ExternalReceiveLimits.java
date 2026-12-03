package com.company.skillplatform.external;

import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class ExternalReceiveLimits {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Semaphore requests;
    private final long maxBytes;

    ExternalReceiveLimits(JdbcTemplate db,TransactionTemplate tx,
            @Value("${integration.external.receive.max-concurrency:4}") int concurrency,
            @Value("${integration.external.max-request-bytes:209715200}") long maxBytes) {
        this.db=db;this.tx=tx;this.requests=new Semaphore(Math.max(1,concurrency));this.maxBytes=maxBytes;
    }

    boolean oversized(long bytes) { return bytes>maxBytes; }
    boolean tryAcquire() { return requests.tryAcquire(); }
    void release() { requests.release(); }

    boolean allow(String source,int maximum) {
        return Boolean.TRUE.equals(tx.execute(status->{
            long minute=db.queryForObject("SELECT FLOOR(UNIX_TIMESTAMP(NOW())/60)",Long.class);
            db.update("""
                    INSERT INTO external_receive_rate(source_system,minute_bucket,request_count) VALUES(?,?,1)
                    ON DUPLICATE KEY UPDATE request_count=LEAST(request_count+1,?)
                    """,source,minute,Math.max(1,maximum)+1);
            return db.queryForObject("SELECT request_count FROM external_receive_rate WHERE source_system=? AND minute_bucket=?",
                    Integer.class,source,minute)<=Math.max(1,maximum);
        }));
    }

    @Scheduled(fixedDelay=3600000)
    public void prune() {
        db.update("DELETE FROM external_receive_rate WHERE minute_bucket<FLOOR(UNIX_TIMESTAMP(NOW())/60)-120");
    }
}
