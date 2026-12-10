package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.retention.CleanupRunRecorder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Small isolated tables exercise the production PostgreSQL probes without production data. */
class CleanupStatisticsPostgresIT {
    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private PGSimpleDataSource admin;
    private String schema;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;

    @BeforeEach
    void setUp() {
        admin = source(null);
        try (Connection ignored = admin.getConnection()) {
        } catch (SQLException unavailable) {
            assumeTrue(false, "Cleanup statistics tests require the local compose PostgreSQL database");
        }
        schema = "it_cleanup_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
        var source = source(schema);
        jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
        jdbc.execute("CREATE TABLE statistics_cleanup_runs(job_key VARCHAR(64) PRIMARY KEY,last_success_at TIMESTAMPTZ NOT NULL)");
        jdbc.execute("CREATE TABLE articles(id BIGINT PRIMARY KEY, first_seen_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_article_inputs(id BIGINT,article_id BIGINT,embedding_artifact_id BIGINT)");
        jdbc.execute("CREATE TABLE story_snapshot_members(snapshot_id BIGINT,article_input_id BIGINT,embedding_artifact_id BIGINT)");
        jdbc.execute("CREATE TABLE story_embedding_artifacts(id BIGINT,created_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_pair_decisions(left_embedding_artifact_id BIGINT,right_embedding_artifact_id BIGINT)");
        jdbc.execute("CREATE TABLE story_embedding_attempts(embedding_artifact_id BIGINT,status TEXT,started_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_processing_runs(id BIGINT,clustering_version_id BIGINT,snapshot_id BIGINT,status TEXT,run_mode TEXT,started_at TIMESTAMPTZ,completed_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_snapshots(id BIGINT,created_at TIMESTAMPTZ,snapshot_watermark TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_snapshot_retention(snapshot_id BIGINT,completed_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_publish_commits(id BIGINT,clustering_version_id BIGINT,run_id BIGINT,snapshot_id BIGINT,published_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_clustering_version_status_history(clustering_version_id BIGINT,changed_at TIMESTAMPTZ,previous_status TEXT)");
        for (String dataset : new String[]{"event", "mention", "gkg"}) {
            jdbc.execute("CREATE TABLE gdelt_" + dataset + "_payloads(id BIGINT PRIMARY KEY,source_timestamp TIMESTAMPTZ DEFAULT '2026-12-10 12:00:00Z')");
        }
        for (String dataset : new String[]{"events", "mentions", "gkg"}) {
            jdbc.execute("CREATE TABLE gdelt_" + dataset + "(id BIGINT PRIMARY KEY,parsed_at TIMESTAMPTZ,article_id BIGINT,source_timestamp TIMESTAMPTZ DEFAULT '2026-12-10 12:00:00Z')");
        }
    }

    @AfterEach
    void tearDown() {
        if (schema != null) new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void distinguishesProtectedRowsAndRecentPublicationsAndKeepsDurableSuccess() {
        jdbc.update("INSERT INTO articles VALUES (1,?),(2,?),(3,?)", ts(NOW.minus(Duration.ofDays(8))),
                ts(NOW.minus(Duration.ofDays(8))), ts(NOW));
        jdbc.execute("INSERT INTO story_article_inputs VALUES(20,2,200)");
        jdbc.update("INSERT INTO story_embedding_attempts VALUES(200,'PENDING',?)", ts(NOW));
        jdbc.execute("INSERT INTO gdelt_event_payloads(id) VALUES(1),(2),(3)");
        jdbc.update("INSERT INTO gdelt_events(id,parsed_at) VALUES(1,?),(2,?)", ts(NOW.minus(Duration.ofDays(8))),ts(NOW));
        for (long id = 1; id <= 5; id++) {
            var old = ts(NOW.minus(Duration.ofHours(5)).plusSeconds(id));
            jdbc.update("INSERT INTO story_snapshots VALUES(?,?,?)",id,old,old);
            jdbc.update("INSERT INTO story_processing_runs VALUES(?,1,?,'SUCCEEDED','INCREMENTAL',?,?)",id,id,old,old);
            jdbc.update("INSERT INTO story_publish_commits VALUES(?,1,?,?,?)",id,id,id,old);
        }
        var recorder = new CleanupRunRecorder(jdbc,manager);
        recorder.succeeded(CleanupStatistics.DATA,NOW);
        recorder.succeeded(CleanupStatistics.DATA,NOW.minusSeconds(1));
        var result = collector().collect(NOW);
        assertThat(result).allSatisfy(status -> assertThat(status.unavailableReason()).isNull());
        assertThat(result.get(0).eligible()).isEqualTo(1);
        assertThat(result.get(0).protectedRows()).isEqualTo(1);
        assertThat(result.get(0).lastSuccessAt()).isEqualTo(NOW);
        assertThat(result.get(3).eligible()).isEqualTo(1);
        assertThat(result.get(3).protectedRows()).isEqualTo(2);
        assertThat(result.get(4).eligible()).isEqualTo(2);
        assertThat(result.get(4).protectedRows()).isEqualTo(3);

        // A release basis must stay protected even after leaving the latest three publications.
        jdbc.update("INSERT INTO story_clustering_version_status_history VALUES(1,?,'SHADOW')",
                ts(NOW.minus(Duration.ofHours(5)).plusSeconds(1)));
        assertThat(collector().collect(NOW).get(4).eligible()).isEqualTo(1);
    }

    @Test
    void capsArticlePageAndIsolatesOneFailedSource() {
        jdbc.update("INSERT INTO articles SELECT id,? FROM generate_series(1,10002) id",ts(NOW.minus(Duration.ofDays(8))));
        new CleanupRunRecorder(jdbc,manager).succeeded(CleanupStatistics.PAYLOAD,NOW.minusSeconds(30));
        jdbc.execute("DROP TABLE gdelt_event_payloads");
        var result = collector().collect(NOW);
        assertThat(result.get(0).eligible()).isEqualTo(10_001);
        assertThat(result.get(0).capped()).isTrue();
        assertThat(result.get(0).unavailableReason()).isNull();
        assertThat(result.get(3).eligible()).isNull();
        assertThat(result.get(3).unavailableReason()).isNotBlank();
        assertThat(result.get(3).lastSuccessAt()).isEqualTo(NOW.minusSeconds(30));
        assertThat(result.get(4).eligible()).isZero();
        assertThat(result.get(4).unavailableReason()).isNull();
    }

    @Test
    void showsExpiredSignalsAndOrphanEmbeddingsEvenWithoutExpiredArticles() {
        var old = ts(NOW.minus(Duration.ofDays(8)));
        jdbc.update("INSERT INTO gdelt_event_payloads VALUES(1,?)",old);
        jdbc.update("INSERT INTO gdelt_events(id,parsed_at,source_timestamp) VALUES(2,?,?)",old,old);
        jdbc.update("INSERT INTO articles VALUES(10,?)",ts(NOW));
        jdbc.update("INSERT INTO gdelt_gkg VALUES(3,?,10,?)",old,old);
        jdbc.update("INSERT INTO story_embedding_artifacts VALUES(1,?),(2,?),(3,?)",old,old,old);
        jdbc.execute("INSERT INTO story_article_inputs VALUES(1,10,2)");
        jdbc.update("INSERT INTO story_embedding_attempts VALUES(3,'PENDING',?)",ts(NOW));
        new CleanupRunRecorder(jdbc,manager).succeeded(CleanupStatistics.DATA,NOW);

        var result = collector().collect(NOW);
        assertThat(result.get(0).eligible()).isZero();
        assertThat(result.get(1).eligible()).isEqualTo(2);
        assertThat(result.get(1).protectedRows()).isEqualTo(1);
        assertThat(result.get(1).lastSuccessAt()).isEqualTo(NOW);
        assertThat(result.get(2).eligible()).isEqualTo(1);
        assertThat(result.get(2).protectedRows()).isEqualTo(2);
        assertThat(result.get(2).lastSuccessAt()).isEqualTo(NOW);
    }

    @Test
    void doesNotPresentMissingJobHistoryAsNeverRun() {
        jdbc.execute("DROP TABLE statistics_cleanup_runs");
        assertThat(collector().collect(NOW)).allSatisfy(status -> {
            assertThat(status.eligible()).isZero();
            assertThat(status.lastSuccessAt()).isNull();
            assertThat(status.unavailableReason()).contains("Letzter erfolgreicher");
        });
    }

    private CleanupStatistics collector() {
        return new CleanupStatistics(jdbc,manager,true,true,true,Duration.ofDays(7),Duration.ofMinutes(30),Duration.ofMinutes(30));
    }

    private PGSimpleDataSource source(String schema) {
        var source = new PGSimpleDataSource();
        var url = System.getProperty("it.postgres.jdbc-url","jdbc:postgresql://localhost:5432/gne");
        source.setUrl(schema == null ? url : url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        source.setUser(System.getProperty("it.postgres.username","gne"));
        source.setPassword(System.getProperty("it.postgres.password","gne"));
        return source;
    }

    private static Timestamp ts(Instant value) { return Timestamp.from(value); }
}
