package com.company.skillplatform.external;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ExternalPublicationMetrics {
    private final JdbcTemplate db;
    private final MultiGauge jobs;
    private final AtomicLong oldestJob=new AtomicLong();
    private final AtomicLong oldestCard=new AtomicLong();

    ExternalPublicationMetrics(JdbcTemplate db,MeterRegistry registry) {
        this.db=db;
        jobs=MultiGauge.builder("external.publication.jobs").register(registry);
        Gauge.builder("external.publication.oldest.wait.seconds",oldestJob,AtomicLong::get).register(registry);
        Gauge.builder("external.role.card.oldest.wait.seconds",oldestCard,AtomicLong::get).register(registry);
    }

    @Scheduled(fixedDelayString="${integration.external.metrics.poll-ms:30000}")
    public void collect() {
        var states=db.<MultiGauge.Row<?>>query("""
                SELECT resource_type,status,COUNT(*) AS amount FROM external_auto_publish_job
                GROUP BY resource_type,status
                """,(rs,n)->MultiGauge.Row.of(Tags.of("type",rs.getString("resource_type"),
                        "status",rs.getString("status")),rs.getLong("amount")));
        jobs.register(states,true);
        oldestJob.set(db.queryForObject("""
                SELECT COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),NOW(3)),0)
                FROM external_auto_publish_job WHERE status IN ('PENDING','RETRY_WAIT')
                """,Long.class));
        oldestCard.set(db.queryForObject("""
                SELECT COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),NOW(3)),0)
                FROM external_role_card_event WHERE update_batch_id IS NOT NULL AND status IN ('PENDING','SENDING','PARTIAL')
                  AND expires_at>NOW(3)
                """,Long.class));
    }
}
