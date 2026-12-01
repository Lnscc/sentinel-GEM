package com.example.globalnewsenginev1.stories.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.migration.V44__prepare_snapshot_article_sets;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Opt-in native page/guard regression; only an explicit disposable localhost database is allowed. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SnapshotArticleSetPreparationPostgresIT {
    private static final int MEMBERS = 350_000;
    private static final int PAGE_SIZE = 5_000;
    private JdbcTemplate jdbc;
    private JdbcTemplate admin;
    private TransactionTemplate transaction;
    private SnapshotArticleSets sets;
    private String schema;

    @BeforeAll
    void fixture() throws Exception {
        String url = System.getenv("GEM129_PREPARATION_JDBC_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires isolated GEM129_PREPARATION_JDBC_URL");
        if (!url.matches("jdbc:postgresql://(localhost|127\\.0\\.0\\.1):55429/gem129_test")) {
            throw new IllegalArgumentException("Preparation test only permits disposable localhost:55429/gem129_test");
        }
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(System.getenv().getOrDefault("GEM129_PREPARATION_JDBC_USER", "gem129_test"));
        source.setPassword(System.getenv().getOrDefault("GEM129_PREPARATION_JDBC_PASSWORD", "gem129-test-only"));
        admin = new JdbcTemplate(source);
        schema = "prep_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source.setCurrentSchema(schema);
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.setTimeout(5);
        jdbc.execute("CREATE TABLE story_snapshots(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE story_article_inputs(id BIGINT PRIMARY KEY, article_id BIGINT NOT NULL, payload TEXT)");
        jdbc.execute("CREATE INDEX input_cover ON story_article_inputs(id) INCLUDE(article_id)");
        jdbc.execute("""
                CREATE TABLE story_snapshot_members(
                    snapshot_id BIGINT REFERENCES story_snapshots(id),
                    article_input_id BIGINT REFERENCES story_article_inputs(id),
                    embedding_artifact_id BIGINT, payload TEXT,
                    PRIMARY KEY(snapshot_id, article_input_id))
                """);
        jdbc.execute("CREATE TABLE story_snapshot_retention(snapshot_id BIGINT PRIMARY KEY, article_id_deltas BIGINT[] NOT NULL)");
        try (var connection = source.getConnection()) {
            Context context = mock(Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V44__prepare_snapshot_article_sets().migrate(context);
        }
        jdbc.update("INSERT INTO story_snapshots VALUES (1), (2)");
        jdbc.update("""
                INSERT INTO story_article_inputs
                SELECT n, CASE n WHEN 1 THEN 9223372036854775807 WHEN 2 THEN 1099511627776
                                 WHEN 3 THEN 0 WHEN 4 THEN -100 WHEN 5 THEN -1 ELSE n END,
                       repeat(md5(n::text), 8)
                FROM generate_series(1, 500000) n
                """);
        jdbc.update("""
                INSERT INTO story_snapshot_members
                SELECT 1, n, CASE WHEN n % 2 = 0 THEN NULL ELSE 8 END, repeat(md5(n::text), 8)
                FROM generate_series(1, 350000) n
                """);
        // Deliberately do not VACUUM: real newly inserted pages need heap visibility checks too.
        jdbc.execute("ANALYZE story_article_inputs");
        jdbc.execute("ANALYZE story_snapshot_members");
        sets = new SnapshotArticleSets(jdbc);
    }

    @AfterAll
    void cleanup() {
        if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    @Order(1)
    void latePageReadsOnlyItsFiveThousandInputRows() throws Exception {
        String explain = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) " + sets.pageSql(),
                String.class, 1, 300_000, PAGE_SIZE);
        JsonNode plan = new ObjectMapper().readTree(explain).get(0).get("Plan");
        List<JsonNode> inputScans = new ArrayList<>();
        collectInputScans(plan, inputScans);
        assertThat(inputScans).isNotEmpty();
        long visited = inputScans.stream().mapToLong(node ->
                node.path("Actual Rows").asLong() * node.path("Actual Loops").asLong()).sum();
        assertThat(visited).isEqualTo(PAGE_SIZE);
        assertThat(inputScans).allSatisfy(node -> assertThat(node.path("Index Cond").asText()).contains("page.article_input_id"));
        System.out.printf("GEM129 late-page EXPLAIN: inputRows=%d plan=%s%n", visited, explain);
    }

    @Test
    @Order(2)
    void checkpointsRollbackAndResumeToTheCompleteFrozenSet() {
        transaction.executeWithoutResult(status -> {
            assertThat(prepare()).isFalse();
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_sets", Integer.class)).isZero();
        assertThat(transaction.<Boolean>execute(status -> prepare())).isFalse();
        assertThat(cursor()).isEqualTo(PAGE_SIZE);
        transaction.executeWithoutResult(status -> {
            assertThat(prepare()).isFalse();
            status.setRollbackOnly();
        });
        assertThat(cursor()).isEqualTo(PAGE_SIZE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_set_chunks", Integer.class)).isEqualTo(1);
        long started = System.nanoTime();
        int pages = 0;
        while (!Boolean.TRUE.equals(transaction.execute(status -> prepare()))) {
            assertThat(++pages).isLessThanOrEqualTo(MEMBERS / PAGE_SIZE);
        }
        assertThat(sets.isComplete(1)).isTrue();
        assertThat(cursor()).isEqualTo(MEMBERS);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_set_chunks", Integer.class)).isZero();
        byte[] payload = jdbc.queryForObject("SELECT article_ids FROM story_snapshot_article_sets WHERE snapshot_id = 1", byte[].class);
        var articles = SnapshotArticleSetCodec.decode(payload);
        assertThat(articles.getLongCardinality()).isEqualTo(MEMBERS);
        jdbc.query("""
                SELECT input.article_id FROM story_snapshot_members member
                JOIN story_article_inputs input ON input.id = member.article_input_id WHERE member.snapshot_id = 1
                """, (RowCallbackHandler) row -> {
            if (!articles.contains(row.getLong(1))) throw new AssertionError("Missing frozen member " + row.getLong(1));
        });
        long[] deltas = sets.articleIdDeltas(1);
        assertThat(deltas).hasSize(MEMBERS);
        long article = 0;
        for (long delta : deltas) {
            article = Math.addExact(article, delta);
            assertThat(articles.contains(article)).isTrue();
        }
        assertThat(article).isEqualTo(Long.MAX_VALUE);
        assertThat(transaction.<Boolean>execute(status -> prepare())).isTrue();
        assertThat(jdbc.queryForObject("SELECT article_ids FROM story_snapshot_article_sets WHERE snapshot_id = 1", byte[].class)).isEqualTo(payload);
        System.out.printf("GEM129 native builder: members=%d pending=%d pages=%d payloadBytes=%d elapsedMs=%d%n",
                MEMBERS, MEMBERS / 2, pages + 1, payload.length, (System.nanoTime() - started) / 1_000_000);
    }

    @Test
    @Order(3)
    void readyRowsRejectBothUpdatesAndDeletesAtTheDatabaseBoundary() {
        for (String sql : List.of("UPDATE story_snapshot_article_sets SET article_ids = article_ids WHERE snapshot_id = 1",
                "DELETE FROM story_snapshot_article_sets WHERE snapshot_id = 1")) {
            assertThatThrownBy(() -> transaction.executeWithoutResult(status -> jdbc.update(sql)))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("Completed snapshot article sets are immutable");
        }
        assertThat(sets.isComplete(1)).isTrue();
    }

    @Test
    @Order(4)
    void oldPartialArchiveTakesPrecedenceOverRemainingMembers() {
        jdbc.update("INSERT INTO story_snapshot_members VALUES (2, 1, NULL, 'remaining')");
        jdbc.update("INSERT INTO story_snapshot_retention VALUES (2, ARRAY[10, 10, 0]::BIGINT[])");
        assertThat(transaction.<Boolean>execute(status -> {
            lockAndBudget();
            return sets.prepareBatch(2, PAGE_SIZE);
        })).isTrue();
        assertThat(sets.articleIdDeltas(2)).containsExactly(10, 10);
    }

    private boolean prepare() {
        lockAndBudget();
        return sets.prepareBatch(1, PAGE_SIZE);
    }

    private void lockAndBudget() {
        jdbc.execute("SET LOCAL statement_timeout = '2s'");
        jdbc.query("SELECT pg_advisory_xact_lock(?)", row -> null, 1);
    }

    private long cursor() {
        return jdbc.queryForObject("SELECT last_input_id FROM story_snapshot_article_sets WHERE snapshot_id = 1", Long.class);
    }

    private static void collectInputScans(JsonNode node, List<JsonNode> scans) {
        if (node.path("Relation Name").asText().equals("story_article_inputs")) scans.add(node);
        for (JsonNode child : node.path("Plans")) collectInputScans(child, scans);
    }
}
