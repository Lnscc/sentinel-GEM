package com.example.globalnewsenginev1.stories.snapshot;

import org.roaringbitmap.longlong.Roaring64NavigableMap;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Array;
import java.util.Arrays;
import java.util.List;

/** Exact immutable snapshot sets, prepared one keyset page per caller-owned transaction. */
public final class SnapshotArticleSets {
    private final JdbcTemplate jdbc;
    private final boolean postgres;

    public SnapshotArticleSets(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        postgres = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())));
    }

    public boolean isComplete(long snapshotId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM story_snapshot_article_sets
                               WHERE snapshot_id = ? AND article_ids IS NOT NULL)
                """, Boolean.class, snapshotId));
    }

    // Only a newly created snapshot may use canonical input IDs instead of reading frozen members.
    void create(long snapshotId, long[] articleIds) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Snapshot article preparation requires a transaction");
        }
        var articles = new Roaring64NavigableMap(false);
        for (long article : articleIds) articles.addLong(article);
        jdbc.update("""
                INSERT INTO story_snapshot_article_sets(snapshot_id, article_ids) VALUES (?, ?)
                ON CONFLICT DO NOTHING
                """, snapshotId, SnapshotArticleSetCodec.encode(articles));
    }

    public boolean prepareBatch(long snapshotId, int pageSize) {
        if (pageSize <= 0) throw new IllegalArgumentException("pageSize must be positive");
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Snapshot article preparation requires a transaction");
        }
        jdbc.update("""
                INSERT INTO story_snapshot_article_sets(snapshot_id) VALUES (?) ON CONFLICT DO NOTHING
                """, snapshotId);
        var state = jdbc.queryForMap("""
                SELECT last_input_id, article_ids FROM story_snapshot_article_sets WHERE snapshot_id = ? FOR UPDATE
                """, snapshotId);
        if (state.get("article_ids") != null) return true;

        // The archive remains authoritative after even the first member deletion.
        List<Roaring64NavigableMap> archive = jdbc.query("""
                SELECT article_id_deltas FROM story_snapshot_retention WHERE snapshot_id = ?
                """, (row, index) -> fromDeltas(row.getArray(1)), snapshotId);
        if (!archive.isEmpty()) return complete(snapshotId, archive.getFirst());

        long cursor = ((Number) state.get("last_input_id")).longValue();
        var page = jdbc.query(pageSql(),
                (row, index) -> new long[]{row.getLong(1), row.getLong(2)}, snapshotId, cursor, pageSize);
        if (!page.isEmpty()) {
            var articles = new Roaring64NavigableMap(false);
            for (long[] row : page) articles.addLong(row[1]);
            long last = page.getLast()[0];
            jdbc.update("""
                    INSERT INTO story_snapshot_article_set_chunks(snapshot_id, last_input_id, article_ids)
                    VALUES (?, ?, ?)
                    """, snapshotId, last, SnapshotArticleSetCodec.encode(articles));
            jdbc.update("UPDATE story_snapshot_article_sets SET last_input_id = ? WHERE snapshot_id = ?",
                    last, snapshotId);
        }
        if (page.size() == pageSize) return false;
        var articles = new Roaring64NavigableMap(false);
        jdbc.query("""
                SELECT article_ids FROM story_snapshot_article_set_chunks WHERE snapshot_id = ? ORDER BY last_input_id
                """, (RowCallbackHandler) row -> articles.or(SnapshotArticleSetCodec.decode(row.getBytes(1))), snapshotId);
        return complete(snapshotId, articles);
    }

    String pageSql() {
        // A plain join can merge-scan every input preceding a late page. OFFSET 0 pins PK probes.
        String inputLookup = postgres ? """
                CROSS JOIN LATERAL (
                    SELECT article_id FROM story_article_inputs WHERE id = page.article_input_id OFFSET 0
                ) input
                """ : "JOIN story_article_inputs input ON input.id = page.article_input_id";
        return """
                WITH page AS %s (
                    SELECT article_input_id FROM story_snapshot_members
                    WHERE snapshot_id = ? AND article_input_id > ?
                    ORDER BY article_input_id LIMIT ?
                )
                SELECT page.article_input_id, input.article_id FROM page %s
                ORDER BY page.article_input_id
                """.formatted(postgres ? "MATERIALIZED" : "", inputLookup);
    }

    public long[] articleIdDeltas(long snapshotId) {
        byte[] payload = jdbc.queryForObject("SELECT article_ids FROM story_snapshot_article_sets WHERE snapshot_id = ?",
                byte[].class, snapshotId);
        var articles = SnapshotArticleSetCodec.decode(payload);
        if (articles.getLongCardinality() > Integer.MAX_VALUE) {
            throw new DataIntegrityViolationException("Snapshot article delta array is too large");
        }
        long[] deltas = articles.toArray();
        Arrays.sort(deltas); // Retention deltas use PostgreSQL's signed BIGINT order.
        long previous = 0;
        for (int index = 0; index < deltas.length; index++) {
            long article = deltas[index];
            deltas[index] = Math.subtractExact(article, previous);
            previous = article;
        }
        return deltas;
    }

    private boolean complete(long snapshotId, Roaring64NavigableMap articles) {
        jdbc.update("UPDATE story_snapshot_article_sets SET article_ids = ? WHERE snapshot_id = ? AND article_ids IS NULL",
                SnapshotArticleSetCodec.encode(articles), snapshotId);
        jdbc.update("DELETE FROM story_snapshot_article_set_chunks WHERE snapshot_id = ?", snapshotId);
        return true;
    }

    private static Roaring64NavigableMap fromDeltas(Array array) throws java.sql.SQLException {
        try {
            var articles = new Roaring64NavigableMap(false);
            long article = 0;
            for (Object delta : (Object[]) array.getArray()) {
                article = Math.addExact(article, ((Number) delta).longValue());
                articles.addLong(article);
            }
            return articles;
        } finally {
            array.free();
        }
    }
}
