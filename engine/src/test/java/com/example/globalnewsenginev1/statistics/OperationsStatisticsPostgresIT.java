package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.retention.CleanupRunRecorder;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Explicit disposable local database only; every test gets its own migrated schema. */
class OperationsStatisticsPostgresIT {
    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private String schema;
    @TempDir Path disk;

    @BeforeEach
    void fixture() {
        String url = System.getenv("GEM134_JDBC_URL");
        assumeTrue(url != null, "Explicit GEM134_JDBC_URL required");
        assertThat(url).startsWith("jdbc:postgresql://127.0.0.1:55434/");
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser("gem134");
        source.setPassword("gem134-local-test");
        admin = new JdbcTemplate(source);
        schema = "gem134_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source.setCurrentSchema(schema);
        Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .schemas(schema).defaultSchema(schema).load().migrate();
        jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
    }

    @AfterEach
    void clean() {
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void measuresPhysicalStorageFreshnessAndCleanupAndPersistsOnlySevenDays() {
        jdbc.update("""
                INSERT INTO gdelt_import_files(dataset_type,source_file,source_url,source_timestamp,status,started_at,completed_at)
                VALUES ('EVENTS','test','https://example.test/test',?,'COMPLETED',?,?)
                """, Timestamp.from(NOW.minusSeconds(120)), Timestamp.from(NOW.minusSeconds(120)), Timestamp.from(NOW.minusSeconds(60)));
        new CleanupRunRecorder(jdbc,manager).succeeded(CleanupStatistics.DATA,NOW.minusSeconds(30));
        var sampler = sampler(NOW,disk.toString());
        assertThat(sampler.report(NOW).measuredAt()).isNull();
        sampler.sample();
        var report = sampler.report(NOW);
        assertThat(report.unavailableReason()).isNull();
        assertThat(report.stale()).isFalse();
        assertThat(value(report,"databaseBytes")).isPositive();
        assertThat(value(report,"diskTotalBytes")).isPositive();
        assertThat(value(report,"diskUsedPercent")).isBetween(0.0,100.0);
        assertThat(value(report,"lastImportAge")).isEqualTo(60);
        assertThat(metric(report,"lastImportAge").from()).isEqualTo(NOW.minusSeconds(60));
        assertThat(value(report,"lastStoryAge")).isNull();
        assertThat(report.cleanups()).hasSize(5);
        assertThat(report.cleanups().getFirst().lastSuccessAt()).isEqualTo(NOW.minusSeconds(30));
        assertThat(report.cleanups()).allSatisfy(row -> assertThat(row.unavailableReason()).isNull());
        assertThat(report.storageHistory()).hasSize(1);
        assertThat(value(report,"databaseDataBytes") + value(report,"databaseIndexBytes")
                + value(report,"databaseOtherBytes")).isEqualTo(value(report,"databaseBytes"));
        assertThat(value(report,"gdeltBytes") + value(report,"articleBytes") + value(report,"embeddingBytes")
                + value(report,"storyBytes") + value(report,"otherCategoryBytes")).isEqualTo(value(report,"databaseBytes"));
        assertThat(sampler.report(NOW.plusSeconds(901)).stale()).isTrue();
        assertThat(sampler.report(NOW.plus(Duration.ofDays(8))).storageHistory()).isEmpty();
        assertThat(sampler.report(NOW.plus(Duration.ofDays(8))).metrics()).isEmpty();

        var restarted = sampler(NOW.plusSeconds(300),disk.toString());
        restarted.sample();
        assertThat(restarted.report(NOW.plusSeconds(300)).storageHistory()).hasSize(2);
        var later = sampler(NOW.plus(Duration.ofDays(8)),disk.toString());
        later.sample();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM statistics_samples",Integer.class)).isEqualTo(1);
    }

    @Test
    void freshnessUsesOnlyConfiguredActiveVersionAndExcludesFutureRuns() {
        var active = jdbc.queryForMap("SELECT id,version_key FROM story_clustering_versions WHERE status='ACTIVE'");
        var shadow = jdbc.queryForMap("SELECT id,version_key FROM story_clustering_versions WHERE status='SHADOW' ORDER BY id LIMIT 1");
        run(((Number)active.get("id")).longValue(),1,NOW.minusSeconds(120));
        run(((Number)active.get("id")).longValue(),2,NOW.plusSeconds(60));
        run(((Number)shadow.get("id")).longValue(),3,NOW.minusSeconds(10));
        var activeSampler = sampler(NOW,"",active.get("version_key").toString());
        activeSampler.sample();
        assertThat(value(activeSampler.report(NOW),"lastStoryAge")).isEqualTo(120);
        var shadowSampler = sampler(NOW,"",shadow.get("version_key").toString());
        shadowSampler.sample();
        assertThat(value(shadowSampler.report(NOW),"lastStoryAge")).isNull();
    }

    private void run(long version, int sequence, Instant completed) {
        long snapshot = jdbc.queryForObject("""
                INSERT INTO story_snapshots(clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at)
                VALUES(?,?,?,?,?) RETURNING id
                """,Long.class,version,"%064x".formatted(sequence),Timestamp.from(completed),
                "%064x".formatted(sequence),Timestamp.from(completed));
        jdbc.update("""
                INSERT INTO story_processing_runs(run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,started_at,completed_at)
                VALUES(?,?,?,'INCREMENTAL','SUCCEEDED',?,?,?)
                ""","%064x".formatted(sequence),version,snapshot,sequence,Timestamp.from(completed.minusSeconds(1)),Timestamp.from(completed));
    }

    @Test
    void unavailableDiskAndOneFailedSourceDoNotHideOtherMeasurements() {
        // A missing cleanup source rolls back only its own probe transaction.
        jdbc.execute("ALTER TABLE story_snapshot_retention RENAME TO hidden_retention");
        var sampler = sampler(NOW,"");
        sampler.sample();
        var report = sampler.report(NOW);
        assertThat(report.measuredAt()).isEqualTo(NOW);
        assertThat(value(report,"databaseBytes")).isPositive();
        assertThat(metric(report,"diskTotalBytes").unavailableReason()).isNotBlank();
        assertThat(value(report,"diskTotalBytes")).isNull();
        assertThat(report.storageHistory().getFirst().diskTotalBytes()).isNull();
        assertThat(report.cleanups().getLast().unavailableReason()).isNotBlank();
        assertThat(report.cleanups().getFirst().unavailableReason()).isNull();
    }

    @Test
    void failedPersistenceKeepsPreviousMeasurementWithFailureAndStaleState() {
        var sampler = sampler(NOW,"");
        sampler.sample();
        jdbc.execute("ALTER TABLE statistics_samples ADD CONSTRAINT fixture_limit CHECK (measured_at <= TIMESTAMPTZ '2026-12-10T12:00:00Z')");
        var restarted = sampler(NOW.plusSeconds(300),"");
        restarted.sample();
        assertThat(restarted.report(NOW.plusSeconds(300)).measuredAt()).isEqualTo(NOW);
        assertThat(restarted.report(NOW.plusSeconds(300)).unavailableReason()).isNotBlank();
        assertThat(restarted.report(NOW.plusSeconds(300)).stale()).isTrue();
        var changedVersion = sampler(NOW.plusSeconds(300),"","different-visible-version");
        changedVersion.sample();
        assertThat(changedVersion.report(NOW.plusSeconds(300)).measuredAt()).isNull();
        jdbc.execute("ALTER TABLE statistics_samples RENAME TO hidden_samples");
        sampler.sample();
        assertThat(sampler.report(NOW).stale()).isTrue();
        var report = sampler.report(NOW.plusSeconds(901));
        assertThat(report.measuredAt()).isEqualTo(NOW);
        assertThat(report.lastAttemptAt()).isEqualTo(NOW);
        assertThat(report.unavailableReason()).isNotBlank();
        assertThat(report.stale()).isTrue();
        assertThat(report.storageHistory()).hasSize(1);
    }

    private OperationsStatisticsSampler sampler(Instant now, String path) {
        return sampler(now,path,"missing");
    }

    private OperationsStatisticsSampler sampler(Instant now, String path, String visibleVersion) {
        var cleanup = new CleanupStatistics(jdbc,manager,true,true,true,Duration.ofDays(7),
                Duration.ofMinutes(30),Duration.ofMinutes(30));
        return new OperationsStatisticsSampler(jdbc,manager,JsonMapper.builder().build(),cleanup,
                new RetentionWindow(Clock.fixed(now,ZoneOffset.UTC)),path,visibleVersion);
    }

    private static StatisticsReport.Metric metric(OperationsStatistics report, String id) {
        return report.metrics().stream().filter(metric -> metric.id().equals(id)).findFirst().orElseThrow();
    }
    private static Double value(OperationsStatistics report, String id) { return metric(report,id).value(); }
}
