package com.example.globalnewsenginev1.retention;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;

/** Observability must not turn a committed cleanup into a failed cleanup. */
@Component
public class CleanupRunRecorder {
    public static final String DATA = "data-retention";
    public static final String PAYLOAD = "payload-retention";
    public static final String SNAPSHOT = "snapshot-retention";
    private static final Logger LOGGER = LoggerFactory.getLogger(CleanupRunRecorder.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public CleanupRunRecorder(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = new JdbcTemplate(jdbc.getDataSource());
        this.jdbc.setQueryTimeout(2);
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setTimeout(2);
    }

    public void succeeded(String job, Instant at) {
        try {
            transaction.executeWithoutResult(status -> jdbc.update("""
                    INSERT INTO statistics_cleanup_runs(job_key,last_success_at) VALUES (?,?)
                    ON CONFLICT(job_key) DO UPDATE SET last_success_at =
                        GREATEST(statistics_cleanup_runs.last_success_at,EXCLUDED.last_success_at)
                    """, job, Timestamp.from(at)));
        } catch (RuntimeException unavailable) {
            LOGGER.warn("Cleanup telemetry unavailable: job={} reason={}", job, unavailable.getClass().getSimpleName());
        }
    }
}
