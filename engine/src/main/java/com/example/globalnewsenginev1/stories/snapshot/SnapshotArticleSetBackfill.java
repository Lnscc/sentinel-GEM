package com.example.globalnewsenginev1.stories.snapshot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

/** Legacy preparation yields to the same version lock as foreground publication and retention. */
@Component
@ConditionalOnProperty(name = "stories.snapshots.article-sets.backfill.enabled", havingValue = "true", matchIfMissing = true)
class SnapshotArticleSetBackfill {
    private static final Logger LOGGER = LoggerFactory.getLogger(SnapshotArticleSetBackfill.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    @Value("${stories.snapshots.article-sets.backfill.max-pages-per-run:2}")
    private int maxPages = 2;
    private long nextVersion;

    SnapshotArticleSetBackfill(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setTimeout(2);
    }

    @Scheduled(scheduler = "snapshotMaintenanceScheduler",
            initialDelayString = "${stories.snapshots.article-sets.backfill.initial-delay:PT10S}",
            fixedDelayString = "${stories.snapshots.article-sets.backfill.poll-interval:PT1S}")
    void prepareLegacySets() {
        if (maxPages <= 0) throw new IllegalArgumentException("Snapshot backfill page budget must be positive");
        if (!Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())))) return;
        long deadline = System.nanoTime() + 1_000_000_000L;
        int pages = 0;
        var versions = jdbc.queryForList("""
                SELECT id FROM story_clustering_versions ORDER BY CASE WHEN status = 'ACTIVE' THEN 0 ELSE 1 END, id
                """, Long.class);
        int start = Math.max(0, versions.indexOf(nextVersion));
        for (int offset = 0; offset < versions.size(); offset++) {
            long version = versions.get((start + offset) % versions.size());
            while (pages < maxPages && System.nanoTime() < deadline) {
                nextVersion = versions.get((start + offset + 1) % versions.size());
                try {
                    if (!Boolean.TRUE.equals(transaction.execute(status -> preparePage(version)))) break;
                    pages++;
                } catch (QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException exception) {
                    LOGGER.debug("Snapshot article preparation yielded: version={}", version);
                    break;
                }
            }
        }
    }

    boolean preparePage(long version) {
        jdbc.execute("SET LOCAL statement_timeout = '1s'");
        jdbc.execute("SET LOCAL lock_timeout = '50ms'");
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, version))) {
            return false;
        }
        var snapshots = jdbc.queryForList("""
                SELECT snapshot.id FROM story_snapshots snapshot
                WHERE snapshot.clustering_version_id = ?
                  AND EXISTS (SELECT 1 FROM story_processing_runs run
                              WHERE run.snapshot_id = snapshot.id AND run.status = 'SUCCEEDED')
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_article_sets prepared
                                  WHERE prepared.snapshot_id = snapshot.id AND prepared.article_ids IS NOT NULL)
                ORDER BY EXISTS (SELECT 1 FROM story_snapshot_retention archive
                                 WHERE archive.snapshot_id = snapshot.id), snapshot.id DESC LIMIT 1
                """, Long.class, version);
        if (snapshots.isEmpty()) return false;
        new SnapshotArticleSets(jdbc).prepareBatch(snapshots.getFirst(), 5000);
        return true;
    }
}
