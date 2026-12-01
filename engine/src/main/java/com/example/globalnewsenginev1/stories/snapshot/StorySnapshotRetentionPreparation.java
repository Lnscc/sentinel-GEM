package com.example.globalnewsenginev1.stories.snapshot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;

import java.util.Arrays;

/** Durable preparation without publishing the archive marker that disables frozen replay. */
final class StorySnapshotRetentionPreparation {
    private static final int ARTICLE_PAGE_SIZE = 5_000;
    private static final int ASSIGNMENT_PAGE_SIZE = 256;
    private final JdbcTemplate jdbc;
    private final SnapshotArticleSets articleSets;

    StorySnapshotRetentionPreparation(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.articleSets = new SnapshotArticleSets(jdbc);
    }

    boolean isComplete(long snapshot) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM story_snapshot_retention_preparation preparation
                    JOIN story_processing_runs run ON run.snapshot_id = preparation.snapshot_id
                    WHERE preparation.snapshot_id = ? AND preparation.pairs_complete
                      AND preparation.article_id_deltas IS NOT NULL
                      AND preparation.run_fencing_token = run.fencing_token
                )
                """, Boolean.class, snapshot));
    }

    // The caller owns the transaction, eligibility check, and version advisory lock.
    void prepareBatch(long snapshot) {
        long token = jdbc.queryForObject("SELECT fencing_token FROM story_processing_runs WHERE snapshot_id = ?",
                Long.class, snapshot);
        jdbc.update("""
                INSERT INTO story_snapshot_retention_preparation (snapshot_id, run_fencing_token)
                VALUES (?, ?) ON CONFLICT (snapshot_id) DO NOTHING
                """, snapshot, token);
        long preparedToken = jdbc.queryForObject("""
                SELECT run_fencing_token FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                """, Long.class, snapshot);
        if (preparedToken != token) {
            // A failed run can still be retried before compaction. Preserve its frozen article set,
            // but rebuild evidence against the new attempt's assignments and comparisons.
            jdbc.update("DELETE FROM story_snapshot_retention_prepared_pairs WHERE snapshot_id = ?", snapshot);
            jdbc.update("""
                    UPDATE story_snapshot_retention_preparation
                    SET run_fencing_token = ?, last_assignment_id = 0, pairs_complete = FALSE
                    WHERE snapshot_id = ?
                    """, token, snapshot);
            return;
        }
        if (!articleSets.isComplete(snapshot)) {
            articleSets.prepareBatch(snapshot, ARTICLE_PAGE_SIZE);
            return;
        }
        boolean hasDeltas = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT article_id_deltas IS NOT NULL FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                """, Boolean.class, snapshot));
        if (!hasDeltas) {
            long[] deltas = articleSets.articleIdDeltas(snapshot);
            jdbc.update("""
                    UPDATE story_snapshot_retention_preparation SET article_id_deltas = ? WHERE snapshot_id = ?
                    """, new SqlArrayValue("bigint", Arrays.stream(deltas).boxed().toArray()), snapshot);
            return;
        }
        preparePairPage(snapshot);
    }

    private void preparePairPage(long snapshot) {
        long after = jdbc.queryForObject("""
                SELECT last_assignment_id FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                """, Long.class, snapshot);
        var page = jdbc.queryForObject("""
                WITH assignments AS MATERIALIZED (
                    SELECT id, snapshot_id, article_input_id, best_comparison_article_ref
                    FROM story_assignment_decisions
                    WHERE snapshot_id = ? AND id > ? ORDER BY id LIMIT ?
                ), kept AS (
                    INSERT INTO story_snapshot_retention_prepared_pairs (snapshot_id, pair_id)
                    SELECT ?, evidence.id FROM assignments assignment
                    CROSS JOIN LATERAL (
                        SELECT pair.id FROM story_pair_decisions pair
                        WHERE pair.snapshot_id = assignment.snapshot_id
                          AND (pair.left_article_input_id = assignment.article_input_id
                            OR pair.right_article_input_id = assignment.article_input_id)
                        ORDER BY (
                            CASE WHEN pair.left_article_input_id = assignment.article_input_id
                                THEN pair.right_article_ref ELSE pair.left_article_ref END
                            = assignment.best_comparison_article_ref
                        ) DESC NULLS LAST, pair.cosine_similarity DESC, pair.id
                        LIMIT 1
                    ) evidence
                    ON CONFLICT DO NOTHING
                )
                SELECT COALESCE(MAX(id), ?) AS last_id, COUNT(*) < ? AS complete FROM assignments
                """, (row, index) -> new PairPage(row.getLong("last_id"), row.getBoolean("complete")),
                snapshot, after, ASSIGNMENT_PAGE_SIZE, snapshot, after, ASSIGNMENT_PAGE_SIZE);
        jdbc.update("""
                UPDATE story_snapshot_retention_preparation SET last_assignment_id = ?, pairs_complete = ?
                WHERE snapshot_id = ?
                """, page.lastId(), page.complete(), snapshot);
    }

    private record PairPage(long lastId, boolean complete) { }
}
