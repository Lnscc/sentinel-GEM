package com.example.globalnewsenginev1.stories.snapshot;

import com.example.globalnewsenginev1.retention.CleanupRunRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Component
@ConditionalOnProperty(name = "stories.snapshots.retention.enabled", havingValue = "true")
class StorySnapshotRetention {

    private static final Logger LOGGER = LoggerFactory.getLogger(StorySnapshotRetention.class);
    private static final int RECENT_PUBLISHED_SNAPSHOTS = 3;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Duration minimumAge;
    private final int batchSize;
    private final int maxBatches;
    private final Duration statementTimeout;
    private final Duration lockTimeout;
    private final StorySnapshotRetentionPreparation preparation;
    private CleanupRunRecorder cleanupRuns;

    @Value("${stories.snapshots.retention.max-run-time:PT2S}")
    private Duration maxRunTime = Duration.ofSeconds(2);
    @Value("${stories.snapshots.retention.batch-pause:PT0.025S}")
    private Duration batchPause = Duration.ofMillis(25);
    LongSupplier nanoTime = System::nanoTime;
    private long nextVersion;

    @Autowired
    void setCleanupRuns(CleanupRunRecorder cleanupRuns) { this.cleanupRuns = cleanupRuns; }

    StorySnapshotRetention(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            @Value("${stories.snapshots.retention.minimum-age:PT30M}") Duration minimumAge,
            @Value("${stories.snapshots.retention.batch-size:5000}") int batchSize,
            @Value("${stories.snapshots.retention.max-batches-per-run:32}") int maxBatches,
            @Value("${stories.snapshots.retention.statement-timeout:PT2S}") Duration statementTimeout,
            @Value("${stories.snapshots.retention.lock-timeout:PT0.25S}") Duration lockTimeout,
            @Value("${stories.snapshots.retention.transaction-timeout:PT5S}") Duration transactionTimeout
    ) {
        if (minimumAge.isNegative() || batchSize <= 0 || maxBatches <= 0
                || statementTimeout.toMillis() <= 0 || lockTimeout.toMillis() <= 0
                || transactionTimeout.toSeconds() <= 0
                || transactionTimeout.toSeconds() > Integer.MAX_VALUE
                || statementTimeout.compareTo(transactionTimeout) > 0
                || lockTimeout.compareTo(statementTimeout) > 0) {
            throw new IllegalArgumentException("Invalid story snapshot retention settings");
        }
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setTimeout((int) transactionTimeout.toSeconds());
        this.minimumAge = minimumAge;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.statementTimeout = statementTimeout;
        this.lockTimeout = lockTimeout;
        this.preparation = new StorySnapshotRetentionPreparation(jdbc);
    }

    @Scheduled(
            scheduler = "snapshotMaintenanceScheduler",
            initialDelayString = "${stories.snapshots.retention.initial-delay:PT2M}",
            fixedDelayString = "${stories.snapshots.retention.poll-interval:PT10S}"
    )
    void compactSnapshots() {
        if (maxRunTime.isNegative() || maxRunTime.isZero() || batchPause.isNegative()) {
            throw new IllegalArgumentException("Invalid snapshot maintenance time budget");
        }
        long started = nanoTime.getAsLong();
        Instant cutoff = Instant.now().minus(minimumAge);
        int remainingBatches = maxBatches;
        boolean attempted = false;
        boolean successful = true;
        var versions = jdbc.queryForList("SELECT id FROM story_clustering_versions ORDER BY id", Long.class);
        int start = Math.max(0, versions.indexOf(nextVersion));
        versions: for (int offset = 0; offset < versions.size(); offset++) {
            long version = versions.get((start + offset) % versions.size());
            while (remainingBatches > 0) {
                if (attempted && nanoTime.getAsLong() - started >= maxRunTime.toNanos()) {
                    break versions;
                }
                // A busy version must not monopolize every bounded poll; batch checkpoints are durable.
                nextVersion = versions.get((start + offset + 1) % versions.size());
                Batch batch;
                try {
                    attempted = true;
                    batch = compactBatch(version, cutoff);
                } catch (QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException exception) {
                    successful = false;
                    remainingBatches--;
                    // A rolled-back batch is safe to retry at the next poll; let publishers proceed now.
                    LOGGER.warn("Story snapshot retention yielded: version={} reason={}",
                            version, exception.getClass().getSimpleName());
                    break;
                }
                if (batch == null) break;
                remainingBatches--;
                LOGGER.info("Story snapshot retention: snapshot={} removedPairs={} removedMembers={} complete={} archiveMs={} elapsedMs={}",
                        batch.snapshotId(), batch.removedPairs(), batch.removedMembers(), batch.complete(),
                        batch.archiveMillis(), batch.elapsedMillis());
                if (remainingBatches > 0 && !batchPause.isZero()) {
                    try {
                        // Pause after commit, holding neither a database connection nor the version lock.
                        TimeUnit.NANOSECONDS.sleep(batchPause.toNanos());
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        successful = false;
                        break versions;
                    }
                }
            }
            if (remainingBatches == 0) break;
        }
        if (successful && cleanupRuns != null) cleanupRuns.succeeded(CleanupRunRecorder.SNAPSHOT, Instant.now());
    }

    Batch compactBatch(long version, Instant cutoff) {
        long started = System.nanoTime();
        Batch batch = transaction.execute(status -> {
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class,
                    statementTimeout.toMillis() + "ms");
            jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class,
                    lockTimeout.toMillis() + "ms");
            if (!Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT pg_try_advisory_xact_lock(?)", Boolean.class, version))) {
                throw new CannotAcquireLockException("Snapshot retention version is busy");
            }
            Long snapshot = nextSnapshot(version, cutoff);
            if (snapshot == null) return null;
            long archiveStarted = System.nanoTime();
            if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM story_snapshot_retention WHERE snapshot_id = ?)
                    """, Boolean.class, snapshot)) && !preparation.isComplete(snapshot)) {
                preparation.prepareBatch(snapshot);
                return new Batch(snapshot, 0, 0, false, (System.nanoTime() - archiveStarted) / 1_000_000, 0);
            }
            archive(snapshot);
            long archiveMillis = (System.nanoTime() - archiveStarted) / 1_000_000;
            jdbc.execute("SET LOCAL stories.snapshot_retention = 'on'");
            int pairs = deletePairs(snapshot);
            int members = deleteMembers(snapshot);
            boolean complete = pairs < batchSize && members < batchSize;
            if (complete) {
                jdbc.update("""
                        UPDATE story_snapshot_retention
                        SET completed_at = CURRENT_TIMESTAMP, kept_pair_ids = NULL
                        WHERE snapshot_id = ?
                        """, snapshot);
                jdbc.update("DELETE FROM story_snapshot_retention_preparation WHERE snapshot_id = ?", snapshot);
            }
            return new Batch(snapshot, pairs, members, complete, archiveMillis, 0);
        });
        return batch == null ? null : new Batch(batch.snapshotId(), batch.removedPairs(),
                batch.removedMembers(), batch.complete(), batch.archiveMillis(),
                (System.nanoTime() - started) / 1_000_000);
    }

    private Long nextSnapshot(long version, Instant cutoff) {
        return jdbc.query("""
                WITH recent AS (
                    SELECT id FROM story_publish_commits
                    WHERE clustering_version_id = ?
                    ORDER BY id DESC LIMIT ?
                ), releases AS (
                    SELECT basis.id
                    FROM story_clustering_version_status_history history
                    CROSS JOIN LATERAL (
                        SELECT commit.id FROM story_publish_commits commit
                        WHERE commit.clustering_version_id = history.clustering_version_id
                          AND commit.published_at <= history.changed_at
                        ORDER BY commit.id DESC LIMIT 1
                    ) basis
                    WHERE history.clustering_version_id = ? AND history.previous_status IS NOT NULL
                )
                SELECT run.snapshot_id
                FROM story_processing_runs run
                JOIN story_snapshots snapshot ON snapshot.id = run.snapshot_id
                LEFT JOIN story_publish_commits commit ON commit.run_id = run.id
                LEFT JOIN story_snapshot_retention archive ON archive.snapshot_id = run.snapshot_id
                LEFT JOIN story_snapshot_retention_preparation preparation ON preparation.snapshot_id = run.snapshot_id
                WHERE run.clustering_version_id = ? AND run.run_mode = 'INCREMENTAL'
                  AND run.completed_at < ?
                  AND archive.completed_at IS NULL
                  AND NOT EXISTS (
                      SELECT 1 FROM story_processing_runs other
                      WHERE other.snapshot_id = run.snapshot_id AND other.id <> run.id
                  )
                  AND (
                    (run.status = 'SUCCEEDED' AND commit.id IS NOT NULL
                      AND NOT EXISTS (SELECT 1 FROM recent WHERE recent.id = commit.id)
                      AND NOT EXISTS (SELECT 1 FROM releases WHERE releases.id = commit.id))
                    OR (run.status IN ('FAILED', 'DISCARDED') AND commit.id IS NULL
                      AND EXISTS (
                        SELECT 1 FROM story_publish_commits newer
                        JOIN story_processing_runs succeeded ON succeeded.id = newer.run_id
                        JOIN story_snapshots published ON published.id = newer.snapshot_id
                        WHERE newer.clustering_version_id = run.clustering_version_id
                          AND succeeded.status = 'SUCCEEDED'
                          AND published.snapshot_watermark > snapshot.snapshot_watermark
                      ))
                  )
                ORDER BY (archive.snapshot_id IS NULL), (preparation.snapshot_id IS NULL),
                         snapshot.created_at, snapshot.id, run.id
                LIMIT 1
                """, (rs, rowNum) -> rs.getLong(1), version, RECENT_PUBLISHED_SNAPSHOTS,
                version, version, Timestamp.from(cutoff)).stream().findFirst().orElse(null);
    }

    private void archive(long snapshot) {
        // Preparation committed first: a failed delete retries this small insert without rescanning members/evidence.
        jdbc.update("""
                INSERT INTO story_snapshot_retention (snapshot_id, article_id_deltas, kept_pair_ids)
                SELECT preparation.snapshot_id, preparation.article_id_deltas, ARRAY(
                    SELECT pair_id FROM story_snapshot_retention_prepared_pairs kept
                    WHERE kept.snapshot_id = preparation.snapshot_id ORDER BY pair_id
                )
                FROM story_snapshot_retention_preparation preparation
                JOIN story_processing_runs run ON run.snapshot_id = preparation.snapshot_id
                WHERE preparation.snapshot_id = ? AND preparation.pairs_complete
                  AND preparation.article_id_deltas IS NOT NULL
                  AND preparation.run_fencing_token = run.fencing_token
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention WHERE snapshot_id = ?)
                """, snapshot, snapshot);
    }

    private int deletePairs(long snapshot) {
        return jdbc.update("""
                DELETE FROM story_pair_decisions target
                WHERE target.id IN (
                    SELECT pair.id FROM story_pair_decisions pair
                    WHERE pair.snapshot_id = ?
                      AND NOT EXISTS (
                          SELECT 1 FROM unnest((SELECT kept_pair_ids FROM story_snapshot_retention
                                                WHERE snapshot_id = ?)) kept(id)
                          WHERE kept.id = pair.id
                      )
                    LIMIT ?
                )
                """, snapshot, snapshot, batchSize);
    }

    private int deleteMembers(long snapshot) {
        // A later batch may remove pairs that protected earlier inputs. Never persist this cursor.
        long nextInput = Long.MIN_VALUE;
        int removed = 0;
        while (removed < batchSize) {
            int limit = Math.min(1000, batchSize - removed);
            MemberChunk chunk = deleteMemberChunk(snapshot, nextInput, limit);
            removed += chunk.count();
            if (chunk.count() < limit || chunk.lastInput() == Long.MAX_VALUE) break;
            nextInput = chunk.lastInput() + 1;
        }
        return removed;
    }

    private record MemberChunk(int count, long lastInput) { }

    private MemberChunk deleteMemberChunk(long snapshot, long nextInput, int limit) {
        // Keep TIDs within this statement. ANY lets PostgreSQL fetch just the bounded target rows.
        return jdbc.queryForObject("""
                WITH removed AS (
                    DELETE FROM story_snapshot_members target
                    WHERE target.ctid = ANY (ARRAY(
                        SELECT member.ctid FROM story_snapshot_members member
                        WHERE member.snapshot_id = ?
                          AND member.article_input_id >= ?
                          AND NOT EXISTS (
                              SELECT 1 FROM story_assignment_decisions assignment
                              WHERE assignment.snapshot_id = member.snapshot_id
                                AND assignment.article_input_id = member.article_input_id
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM story_pair_decisions pair
                              WHERE pair.snapshot_id = member.snapshot_id
                                AND pair.left_article_input_id = member.article_input_id
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM story_pair_decisions pair
                              WHERE pair.snapshot_id = member.snapshot_id
                                AND pair.right_article_input_id = member.article_input_id
                          )
                        ORDER BY member.article_input_id
                        LIMIT ?
                    ))
                    RETURNING target.article_input_id
                )
                SELECT COUNT(*), MAX(article_input_id) FROM removed
                """, (rs, row) -> new MemberChunk(rs.getInt(1), rs.getLong(2)), snapshot, nextInput, limit);
    }

    record Batch(long snapshotId, int removedPairs, int removedMembers, boolean complete,
                 long archiveMillis, long elapsedMillis) { }
}
