package com.example.globalnewsenginev1.stories.snapshot;

import db.migration.V44__prepare_snapshot_article_sets;
import org.flywaydb.core.api.migration.Context;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.roaringbitmap.longlong.Roaring64NavigableMap;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SnapshotArticleSetsTests {
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private SnapshotArticleSets sets;

    @BeforeEach
    void fixture() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:sets-" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        jdbc.execute("CREATE TABLE story_snapshots(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE story_article_inputs(id BIGINT PRIMARY KEY, article_id BIGINT)");
        jdbc.execute("CREATE TABLE story_snapshot_members(snapshot_id BIGINT, article_input_id BIGINT, embedding_artifact_id BIGINT, PRIMARY KEY(snapshot_id, article_input_id))");
        jdbc.execute("CREATE TABLE story_snapshot_retention(snapshot_id BIGINT PRIMARY KEY, article_id_deltas BIGINT ARRAY)");
        try (var connection = source.getConnection()) {
            var context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V44__prepare_snapshot_article_sets().migrate(context);
        }
        jdbc.update("INSERT INTO story_snapshots VALUES (1), (2)");
        sets = new SnapshotArticleSets(jdbc);
    }

    @Test
    void canonicalIdsFreezeWithoutMemberReadsAndRollbackWithSnapshotTransaction() {
        assertThatThrownBy(() -> sets.create(1, new long[]{9, 20})).isInstanceOf(IllegalStateException.class);
        transaction.executeWithoutResult(status -> {
            sets.create(1, new long[]{20, 9, 20, Long.MAX_VALUE});
            assertThat(ids(1)).containsExactly(9, 20, Long.MAX_VALUE);
            status.setRollbackOnly();
        });
        assertThat(sets.isComplete(1)).isFalse();
        transaction.executeWithoutResult(status -> sets.create(1, new long[]{20, 9, 20, Long.MAX_VALUE}));
        assertThat(ids(1)).containsExactly(9, 20, Long.MAX_VALUE);
        transaction.executeWithoutResult(status -> sets.create(1, new long[]{99}));
        assertThat(ids(1)).containsExactly(9, 20, Long.MAX_VALUE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_set_chunks", Integer.class)).isZero();
        transaction.executeWithoutResult(status -> sets.create(2, new long[0]));
        assertThat(sets.isComplete(2)).isTrue();
        assertThat(ids(2)).isEmpty();
    }

    @Test
    void preparationCheckpointsRollsBackAndIncludesPendingMembersWithoutRewritingReadySet() {
        jdbc.update("INSERT INTO story_article_inputs VALUES (1, 20), (2, 1099511627776), (3, 20), (4, 9223372036854775807)");
        jdbc.update("INSERT INTO story_snapshot_members VALUES (1, 1, 8), (1, 2, NULL), (1, 3, 8), (1, 4, NULL)");
        assertThat(sets.isComplete(1)).isFalse();
        assertThatThrownBy(() -> sets.prepareBatch(1, 2)).isInstanceOf(IllegalStateException.class);
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 2))).isFalse();
        assertThat(sets.isComplete(1)).isFalse();
        assertThat(jdbc.queryForObject("SELECT last_input_id FROM story_snapshot_article_sets WHERE snapshot_id = 1", Long.class)).isEqualTo(2);
        transaction.executeWithoutResult(status -> {
            assertThat(sets.prepareBatch(1, 2)).isFalse();
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT last_input_id FROM story_snapshot_article_sets WHERE snapshot_id = 1", Long.class)).isEqualTo(2);
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 2))).isFalse();
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 2))).isTrue();
        assertThat(sets.isComplete(1)).isTrue();
        assertThat(ids(1)).containsExactly(20, 1L << 40, Long.MAX_VALUE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_set_chunks", Integer.class)).isZero();
        byte[] before = jdbc.queryForObject("SELECT article_ids FROM story_snapshot_article_sets WHERE snapshot_id = 1", byte[].class);
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 2))).isTrue();
        assertThat(jdbc.queryForObject("SELECT article_ids FROM story_snapshot_article_sets WHERE snapshot_id = 1", byte[].class)).isEqualTo(before);
    }

    @Test
    void partialOldArchiveOverridesRemainingMembersAndClearsPriorChunks() {
        jdbc.update("INSERT INTO story_article_inputs VALUES (1, 99), (2, 100)");
        jdbc.update("INSERT INTO story_snapshot_members VALUES (1, 1, NULL), (1, 2, NULL)");
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 1))).isFalse();
        jdbc.update("INSERT INTO story_snapshot_retention VALUES (1, ARRAY[10, 10, 0, 1099511627756])");
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 1))).isTrue();
        assertThat(ids(1)).containsExactly(10, 20, 1L << 40);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_set_chunks", Integer.class)).isZero();
    }

    @Test
    void emptySnapshotHasACompleteNonNullPayload() {
        assertThatThrownBy(() -> sets.articleIdDeltas(1)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(transaction.<Boolean>execute(status -> sets.prepareBatch(1, 2))).isTrue();
        assertThat(sets.isComplete(1)).isTrue();
        assertThat(sets.articleIdDeltas(1)).isEmpty();
    }

    @Test
    void portableCodecPreservesSignedSparseBigintsAndRejectsTruncationUnknownVersionsAndBitRot() {
        var articles = new Roaring64NavigableMap(true);
        long[] expected = {Long.MIN_VALUE, -1, 0, 1, 1L << 40, Long.MAX_VALUE};
        for (long id : expected) articles.addLong(id);
        byte[] payload = SnapshotArticleSetCodec.encode(articles);
        assertThat(SnapshotArticleSetCodec.decode(payload).toArray()).containsExactlyInAnyOrder(expected);
        jdbc.update("INSERT INTO story_snapshot_article_sets(snapshot_id, article_ids) VALUES (?, ?)", 2,
                SnapshotArticleSetCodec.encode(Roaring64NavigableMap.bitmapOf(-20, -1, 1, 1L << 40)));
        assertThat(ids(2)).containsExactly(-20, -1, 1, 1L << 40);
        assertThat(SnapshotArticleSetCodec.decode(SnapshotArticleSetCodec.encode(new Roaring64NavigableMap(true))).isEmpty()).isTrue();
        assertThatThrownBy(() -> SnapshotArticleSetCodec.decode(null)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> SnapshotArticleSetCodec.decode(Arrays.copyOf(payload, payload.length - 1))).isInstanceOf(DataIntegrityViolationException.class);
        payload[0] ^= 1;
        assertThatThrownBy(() -> SnapshotArticleSetCodec.decode(payload)).isInstanceOf(DataIntegrityViolationException.class);
        payload[0] ^= 1;
        payload[12] ^= 1;
        assertThatThrownBy(() -> SnapshotArticleSetCodec.decode(payload)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private long[] ids(long snapshot) {
        long[] values = sets.articleIdDeltas(snapshot);
        long id = 0;
        for (int index = 0; index < values.length; index++) values[index] = id += values[index];
        return values;
    }
}
