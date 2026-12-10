package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.stories.snapshot.SnapshotArticleSetCodec;
import org.roaringbitmap.longlong.Roaring64NavigableMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.support.SqlArrayValue;

import java.sql.Array;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/** Counts the union without expanding every archived snapshot into SQL window rows. */
final class ProcessedArticleCounter {
    private ProcessedArticleCounter() {}

    static double count(JdbcTemplate jdbc, long version, Timestamp from, Timestamp to) {
        return count(jdbc, version, from, to, Timestamp.from(java.time.Instant.EPOCH));
    }

    static double count(JdbcTemplate jdbc, long version, Timestamp from, Timestamp to, Timestamp cutoff) {
        var articles = new Roaring64NavigableMap(false);
        var snapshotsInPeriod = jdbc.queryForList("""
                SELECT DISTINCT run.snapshot_id FROM story_processing_runs run
                WHERE run.clustering_version_id = ? AND run.status = 'SUCCEEDED'
                  AND run.completed_at >= ? AND run.completed_at < ?
                """, Long.class, version, from, to);
        List<Long> legacy = new ArrayList<>();
        // Bound JDBC's buffered bytea rows even for seven-day periods.
        for (int start = 0; start < snapshotsInPeriod.size(); start += 32) {
            StatisticsQueryBudget.checkCurrent();
            var batch = snapshotsInPeriod.subList(start, Math.min(start + 32, snapshotsInPeriod.size()));
            jdbc.query("""
                    SELECT snapshot.id, prepared.article_ids
                    FROM story_snapshots snapshot
                    LEFT JOIN story_snapshot_article_sets prepared ON prepared.snapshot_id = snapshot.id
                    WHERE snapshot.id = ANY (?)
                    """, (RowCallbackHandler) row -> {
                StatisticsQueryBudget.checkCurrent();
                byte[] payload = row.getBytes(2);
                if (payload == null) legacy.add(row.getLong(1));
                else articles.or(SnapshotArticleSetCodec.decode(payload));
                StatisticsQueryBudget.checkCurrent();
            }, new SqlArrayValue("bigint", batch.toArray()));
        }
        var liveSnapshots = legacy.isEmpty() ? List.<Long>of() : jdbc.queryForList("""
                SELECT snapshot.id FROM story_snapshots snapshot
                WHERE snapshot.id = ANY (?)
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention archive
                                  WHERE archive.snapshot_id = snapshot.id)
                """, Long.class, new SqlArrayValue("bigint", legacy.toArray()));
        if (!liveSnapshots.isEmpty()) {
            StatisticsQueryBudget.checkCurrent();
            // Snapshot IDs pin the version through composite foreign keys. Deduplicate before
            // joining inputs so overlapping live snapshots do not reread the same input metadata.
            jdbc.query("""
                    SELECT input.article_id
                    FROM (SELECT DISTINCT article_input_id FROM story_snapshot_members
                          WHERE snapshot_id = ANY (?)) member
                    JOIN story_article_inputs input ON input.id = member.article_input_id
                    """, (RowCallbackHandler) row -> {
                        StatisticsQueryBudget.checkCurrent();
                        articles.addLong(row.getLong(1));
                    }, new SqlArrayValue("bigint", liveSnapshots.toArray()));
        }
        var snapshots = legacy.isEmpty() ? List.<Long>of() : jdbc.queryForList("""
                SELECT archive.snapshot_id
                FROM story_snapshot_retention archive
                WHERE archive.snapshot_id = ANY (?)
                """, Long.class, new SqlArrayValue("bigint", legacy.toArray()));
        for (long snapshot : snapshots) {
            // Each array is its own cancellable statement with the remaining request budget.
            // PostgreSQL cursor fetches bypass Statement.cancel(), so do not stream cursor pages here.
            jdbc.query("SELECT article_id_deltas FROM story_snapshot_retention WHERE snapshot_id = ?",
                    (RowCallbackHandler) row -> {
                        Array array = row.getArray(1);
                        try {
                            long article = 0;
                            Object[] deltas = (Object[]) array.getArray();
                            for (int index = 0; index < deltas.length; index++) {
                                if ((index & 4095) == 0) StatisticsQueryBudget.checkCurrent();
                                article = Math.addExact(article, ((Number) deltas[index]).longValue());
                                articles.addLong(article);
                            }
                        } finally {
                            array.free();
                        }
                    }, snapshot);
        }
        StatisticsQueryBudget.checkCurrent();
        var retained = new Roaring64NavigableMap(false);
        jdbc.query("SELECT id FROM articles WHERE first_seen_at >= ?", (RowCallbackHandler) row -> {
            StatisticsQueryBudget.checkCurrent();
            retained.addLong(row.getLong(1));
        }, cutoff);
        articles.and(retained);
        StatisticsQueryBudget.checkCurrent();
        return articles.getLongCardinality();
    }
}
