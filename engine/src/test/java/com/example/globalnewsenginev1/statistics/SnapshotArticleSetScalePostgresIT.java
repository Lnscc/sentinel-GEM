package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.stories.EmbeddingUsageMetrics;
import com.example.globalnewsenginev1.stories.snapshot.SnapshotArticleSetCodec;
import com.example.globalnewsenginev1.stories.snapshot.SnapshotArticleSets;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.roaringbitmap.longlong.Roaring64NavigableMap;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/** Opt-in full-controller scale check; its legacy tables can remain locked throughout each report. */
@EnabledIfEnvironmentVariable(named = "GEM129_ARTICLE_SET_SCALE", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SnapshotArticleSetScalePostgresIT {
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private PGSimpleDataSource source;
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;
    private MockMvc mvc;

    @BeforeAll
    void fixture() throws Exception {
        String url = System.getenv("GEM129_SCALE_JDBC_URL");
        assertThat(url).isIn("jdbc:postgresql://127.0.0.1:55429/gem129_test",
                "jdbc:postgresql://gem129-postgres:5432/gem129_test");
        source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser("gem129_test");
        source.setPassword("gem129-test-only");
        admin = new JdbcTemplate(source);
        schema = "gem129_scale_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source.setCurrentSchema(schema);
        jdbc = new JdbcTemplate(source);
        Path fixture = Path.of("scripts/gem128-statistics/fixture.sql");
        if (!Files.exists(fixture)) fixture = Path.of("../scripts/gem128-statistics/fixture.sql");
        try (var connection = source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource(fixture));
        }
        jdbc.execute("ALTER TABLE articles ADD COLUMN first_seen_at TIMESTAMP WITH TIME ZONE DEFAULT TIMESTAMP WITH TIME ZONE '2026-11-27 12:00:00+00'");
        jdbc.execute("""
                CREATE TABLE story_snapshot_article_set_chunks (
                    snapshot_id BIGINT NOT NULL REFERENCES story_snapshot_article_sets(snapshot_id),
                    last_input_id BIGINT NOT NULL, article_ids BYTEA NOT NULL,
                    PRIMARY KEY(snapshot_id,last_input_id))
                """);
        var manager = new DataSourceTransactionManager(source);
        var transaction = new TransactionTemplate(manager);
        var sets = new SnapshotArticleSets(jdbc);
        // All legacy fixtures, including partial compaction and a shared successful snapshot,
        // retain their exact authoritative membership before any scale rows are added.
        for (long snapshot : jdbc.queryForList("SELECT id FROM story_snapshots", Long.class)) {
            while (!Boolean.TRUE.equals(transaction.execute(s -> sets.prepareBatch(snapshot, 5000)))) { }
        }
        jdbc.execute("""
                INSERT INTO articles(id, domain, created_at)
                SELECT n, 'source-' || (n % 1000) || '.test', '2026-11-30T12:00:00Z'
                FROM generate_series(194003,500000) n
                """);
        jdbc.execute("TRUNCATE gdelt_events, gdelt_mentions, gdelt_gkg, gdelt_event_payloads, gdelt_mention_payloads, gdelt_gkg_payloads");
        jdbc.execute("INSERT INTO gdelt_events SELECT n FROM generate_series(1,600000) n");
        jdbc.execute("INSERT INTO gdelt_event_payloads SELECT n FROM generate_series(1,600000) n");
        jdbc.execute("INSERT INTO gdelt_mentions SELECT n FROM generate_series(1,1500000) n");
        jdbc.execute("INSERT INTO gdelt_mention_payloads SELECT n FROM generate_series(1,1500000) n");
        jdbc.execute("INSERT INTO gdelt_gkg(id) SELECT n FROM generate_series(1,600000) n");
        jdbc.execute("CREATE UNIQUE INDEX scale_gkg_id ON gdelt_gkg(id)");
        jdbc.execute("INSERT INTO gdelt_gkg_payloads SELECT n FROM generate_series(1,600000) n");
        jdbc.execute("""
                INSERT INTO stories(id,clustering_version_id,state,member_count,public_id)
                SELECT n,1,'ACTIVE',5,md5('scale:' || n)::UUID FROM generate_series(1001,100000) n
                """);
        jdbc.execute("TRUNCATE story_memberships, story_locations");
        jdbc.execute("INSERT INTO story_memberships SELECT 1+(n-1)%100000,1,n,1 FROM generate_series(1,500000) n");
        jdbc.execute("INSERT INTO story_locations(story_id,rank,country_code) SELECT n,1,'DE' FROM generate_series(1,100000) n");
        jdbc.execute("CREATE INDEX scale_membership_current ON story_memberships(clustering_version_id,current_marker,story_id,article_id)");
        jdbc.execute("CREATE INDEX scale_locations ON story_locations(story_id,rank)");
        var templates = new ArrayList<byte[]>();
        for (int i = 0; i < 120; i++) {
            var bitmap = new Roaring64NavigableMap(true);
            // 300k shared, deliberately non-contiguous IDs plus 50k changing tail IDs.
            for (long id = 1; id <= 375000; id++) if (id % 5 != 0) bitmap.addLong(id);
            for (long n = 0; n < 50000; n++) bitmap.addLong(375001 + (n + 1000L * i) % 125000);
            assertThat(bitmap.getLongCardinality()).isEqualTo(350000);
            templates.add(SnapshotArticleSetCodec.encode(bitmap));
        }
        var largest = new Roaring64NavigableMap(true);
        largest.addRange(1, 500001);
        byte[] largestPayload = SnapshotArticleSetCodec.encode(largest);
        // 120 complete snapshots/day over the full supported 31-day period.
        transaction.executeWithoutResult(s -> {
            for (int i = 0; i < 3720; i++) {
                long snapshot = 1000L + i;
                Instant completed = NOW.minus(Duration.ofDays(31)).plusSeconds(360L + 720L * i);
                jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id) VALUES (?,1)", snapshot);
                jdbc.update("INSERT INTO story_processing_runs(id,snapshot_id,clustering_version_id,status,started_at,completed_at) VALUES (?,?,1,'SUCCEEDED',?,?)",
                        snapshot, snapshot, Timestamp.from(completed.minusSeconds(30)), Timestamp.from(completed));
                jdbc.update("INSERT INTO story_snapshot_article_sets(snapshot_id,article_ids) VALUES (?,?)",
                        snapshot, i == 3719 ? largestPayload : templates.get(i % templates.size()));
            }
        });
        jdbc.execute("VACUUM ANALYZE articles");
        for (String table : new String[]{"gdelt_events", "gdelt_mentions", "gdelt_gkg", "gdelt_event_payloads",
                "gdelt_mention_payloads", "gdelt_gkg_payloads", "stories", "story_memberships", "story_locations"}) {
            jdbc.execute("VACUUM ANALYZE " + table);
        }
        var target = new StatisticsService(jdbc, new EmbeddingUsageMetrics(new SimpleMeterRegistry()),
                "visible", Clock.fixed(NOW, ZoneOffset.UTC));
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        mvc = standaloneSetup(new StatisticsController((StatisticsService) proxy.getProxy()))
                .setControllerAdvice(new StatisticsExceptionHandler()).build();
        System.out.printf("GEM129 scale fixture: 3720 prepared snapshots, 350k/500k memberships each, %s payload bytes%n",
                jdbc.queryForObject("SELECT SUM(octet_length(article_ids)) FROM story_snapshot_article_sets", Long.class));
    }

    @Test
    void complete24HourAndSevenDayReportsStayExactWithLegacyTablesLockedAndConcurrentWrites() throws Exception {
        var stop = new AtomicBoolean();
        try (var blocker = source.getConnection(); var executor = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("LOCK TABLE story_snapshot_members, story_snapshot_retention IN ACCESS EXCLUSIVE MODE");
            var writes = executor.submit(() -> {
                while (!stop.get()) {
                    jdbc.update("UPDATE stories SET member_count=member_count WHERE id BETWEEN 1 AND 1000");
                    try { Thread.sleep(250); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                }
            });
            try {
                assertReport(24, 500000);
                assertReport(168, 500000); // Expired/missing article IDs in old archives are excluded.
                assertReport(24, 500000);
            } finally {
                stop.set(true);
                writes.get();
                blocker.rollback();
            }
        }
    }

    private void assertReport(int hours, double expected) throws Exception {
        long start = System.nanoTime();
        var pending = mvc.perform(get("/statistics").param("hours", Integer.toString(hours))).andReturn();
        pending.getAsyncResult(55_000);
        mvc.perform(asyncDispatch(pending)).andDo(result -> {
            if (result.getResolvedException() != null) result.getResolvedException().printStackTrace();
        }).andExpect(status().isOk())
                .andExpect(jsonPath("$.metrics[?(@.id == 'articles')].value").value(contains(500000.0)))
                .andExpect(jsonPath("$.metrics[?(@.id == 'processedArticles')].value").value(contains(expected)));
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("GEM129 scale HTTP 200: hours=%d, processed=%.0f, elapsed=%d ms%n", hours, expected, elapsed);
        assertThat(elapsed).isLessThan(45_000);
    }

    @AfterAll
    void cleanup() {
        if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }
}
