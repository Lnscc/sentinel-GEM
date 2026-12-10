package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.stories.EmbeddingUsageMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class StatisticsServiceTests {
    private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");
    private JdbcTemplate jdbc;
    private StatisticsService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:statistics-" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE articles(id BIGINT, domain TEXT, created_at TIMESTAMP WITH TIME ZONE, first_seen_at TIMESTAMP WITH TIME ZONE DEFAULT TIMESTAMP WITH TIME ZONE '2026-11-18 00:00:00+00')");
        for (String dataset : new String[]{"event", "mention", "gkg"}) {
            jdbc.execute("CREATE TABLE gdelt_" + dataset + "_payloads(id BIGINT PRIMARY KEY)");
        }
        for (String dataset : new String[]{"events", "mentions", "gkg"}) {
            jdbc.execute("CREATE TABLE gdelt_" + dataset + "(id BIGINT PRIMARY KEY)");
        }
        jdbc.execute("CREATE TABLE gdelt_processing_errors(dataset_type TEXT, resolved_at TIMESTAMP WITH TIME ZONE)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19__create_gdelt_pipeline_health_view.sql"))
                .execute(source);
        jdbc.execute("CREATE TABLE story_clustering_versions(id BIGINT, version_key TEXT, status TEXT)");
        jdbc.execute("CREATE TABLE stories(id BIGINT, clustering_version_id BIGINT, state TEXT, member_count INTEGER)");
        jdbc.execute("CREATE TABLE story_memberships(story_id BIGINT, clustering_version_id BIGINT, article_id BIGINT, current_marker SMALLINT)");
        jdbc.execute("CREATE TABLE story_locations(story_id BIGINT, rank INTEGER, country_code TEXT)");
        jdbc.execute("""
                CREATE TABLE gdelt_import_files(id BIGINT, status TEXT, row_count BIGINT,
                    started_at TIMESTAMP WITH TIME ZONE, completed_at TIMESTAMP WITH TIME ZONE)
                """);
        jdbc.execute("""
                CREATE TABLE story_processing_runs(id BIGINT, clustering_version_id BIGINT, snapshot_id BIGINT,
                    status TEXT, started_at TIMESTAMP WITH TIME ZONE, completed_at TIMESTAMP WITH TIME ZONE)
                """);
        jdbc.execute("CREATE TABLE story_snapshot_members(snapshot_id BIGINT, clustering_version_id BIGINT, article_input_id BIGINT)");
        jdbc.execute("CREATE TABLE story_snapshots(id BIGINT, clustering_version_id BIGINT)");
        jdbc.execute("CREATE TABLE story_snapshot_article_sets(snapshot_id BIGINT PRIMARY KEY, article_ids BYTEA)");
        jdbc.execute("CREATE TABLE story_snapshot_retention(snapshot_id BIGINT, article_id_deltas BIGINT ARRAY, completed_at TIMESTAMP WITH TIME ZONE)");
        jdbc.execute("CREATE TABLE story_article_inputs(clustering_version_id BIGINT, current_marker SMALLINT, embedding_status TEXT, attempt_count INTEGER, id BIGINT, article_id BIGINT)");
        service = new StatisticsService(jdbc, new EmbeddingUsageMetrics(new SimpleMeterRegistry()), "visible",
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inventoryMatchesTheRealHealthViewWithEmptyAndMixedData(boolean populated) {
        if (populated) {
            jdbc.update("INSERT INTO articles(id,domain,created_at) VALUES (1, 'one.test', ?), (2, 'one.test', ?), (3, 'two.test', ?), (4, NULL, ?)",
                    NOW, NOW, NOW, NOW);
            // Matches, ID gaps, and retained domain rows whose payload has already been removed.
            jdbc.update("INSERT INTO gdelt_events VALUES (1), (3)");
            jdbc.update("INSERT INTO gdelt_event_payloads VALUES (1), (2)");
            jdbc.update("INSERT INTO gdelt_mentions VALUES (4)");
            jdbc.update("INSERT INTO gdelt_mention_payloads VALUES (4), (6), (8)");
            jdbc.update("INSERT INTO gdelt_gkg VALUES (9)");
            jdbc.update("INSERT INTO gdelt_gkg_payloads VALUES (10)");
            jdbc.update("""
                    INSERT INTO gdelt_processing_errors VALUES
                    ('EVENTS', NULL), ('MENTIONS', NULL), ('GKG', NULL), ('EVENTS', ?), ('OTHER', NULL)
                    """, NOW);
        }
        var reference = jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM articles) AS articles,
                       (SELECT COUNT(DISTINCT domain) FROM articles) AS sources,
                       COALESCE(SUM(domain_rows), 0) AS signals,
                       COALESCE(SUM(pending_payload_rows), 0) AS pending,
                       COALESCE(SUM(open_processing_errors), 0) AS errors
                FROM gdelt_pipeline_health_view
                """);
        var report = service.report(null, null);
        for (var entry : java.util.Map.of("articles", "articles", "sources", "sources", "signals", "signals",
                "pendingPayloads", "pending", "processingErrors", "errors").entrySet()) {
            assertValue(report, entry.getKey(), ((Number) reference.get(entry.getValue())).doubleValue());
        }
        assertValue(report, "articles", populated ? 4 : 0);
        assertValue(report, "sources", populated ? 2 : 0);
        assertValue(report, "signals", populated ? 4 : 0);
        assertValue(report, "pendingPayloads", populated ? 4 : 0);
        assertValue(report, "processingErrors", populated ? 3 : 0);
    }

    @Test
    void sourceCountMatchesDistinctForNullsEmptyStringsUnicodeAndDuplicates() {
        assertValue(service.report(null, null), "sources", 0);
        jdbc.update("INSERT INTO articles(id,domain,created_at) VALUES (1, NULL, ?), (2, NULL, ?)", NOW, NOW);
        assertValue(service.report(null, null), "sources", 0);
        long id = 3;
        for (String domain : new String[]{"", "", "münchen.test", "東京.test", "münchen.test", "é.test", "e.test"}) {
            jdbc.update("INSERT INTO articles(id,domain,created_at) VALUES (?, ?, ?)", id++, domain, NOW);
        }
        double reference = jdbc.queryForObject("SELECT COUNT(DISTINCT domain) FROM articles", Double.class);
        assertThat(reference).isEqualTo(5);
        var report = service.report(null, null);
        assertValue(report, "sources", reference);
        assertValue(report, "articles", 9);
    }

    @Test
    void countsCurrentInventoryAndPeriodWorkWithoutMixingVersionsOrBoundaryTimes() {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible', 'ACTIVE'), (2, 'other', 'SHADOW')");
        jdbc.update("INSERT INTO articles(id,domain,created_at) VALUES (1, 'one.test', '2026-11-17T12:00:00Z'), (2, 'one.test', '2026-11-18T11:00:00Z'), (3, 'two.test', '2026-11-18T12:00:00Z')");
        jdbc.update("INSERT INTO gdelt_events SELECT X FROM SYSTEM_RANGE(1, 10)");
        jdbc.update("INSERT INTO gdelt_mentions SELECT X FROM SYSTEM_RANGE(1, 20)");
        jdbc.update("INSERT INTO gdelt_event_payloads VALUES (101), (102), (103)");
        jdbc.update("INSERT INTO gdelt_processing_errors VALUES ('EVENTS', NULL), ('EVENTS', NULL), ('MENTIONS', NULL)");
        jdbc.update("INSERT INTO stories VALUES (1, 1, 'ACTIVE', 1), (2, 1, 'CLOSED', 3), (3, 1, 'ACTIVE', 8), (4, 1, 'ACTIVE', 30), (5, 1, 'SUPERSEDED', 1), (6, 2, 'ACTIVE', 1)");
        jdbc.update("INSERT INTO story_locations VALUES (1, 1, 'GM'), (2, 1, 'GM'), (3, 1, 'FR'), (3, 2, 'US'), (5, 1, 'UK'), (6, 1, 'IT')");
        jdbc.update("INSERT INTO story_memberships VALUES (1, 1, 1, 1), (2, 1, 2, 1), (5, 1, 3, 1), (6, 2, 3, 1), (2, 1, 3, NULL)");
        jdbc.update("INSERT INTO gdelt_import_files VALUES (1, 'COMPLETED', 100, '2026-11-18T10:00:00Z', '2026-11-18T10:00:05Z'), (2, 'FAILED', 0, '2026-11-18T11:00:00Z', '2026-11-18T11:00:02Z'), (3, 'COMPLETED', 500, '2026-11-18T11:00:00Z', '2026-11-18T12:00:00Z')");
        jdbc.update("INSERT INTO story_processing_runs VALUES (1, 1, 10, 'SUCCEEDED', '2026-11-18T10:00:00Z', '2026-11-18T10:00:03Z'), (2, 1, 11, 'SUCCEEDED', '2026-11-18T10:01:00Z', '2026-11-18T10:01:02Z'), (3, 2, 20, 'SUCCEEDED', '2026-11-18T11:00:00Z', '2026-11-18T11:00:04Z')");
        jdbc.update("INSERT INTO story_snapshots VALUES (10, 1), (11, 1), (20, 2)");
        jdbc.update("INSERT INTO story_snapshot_members VALUES (10, 1, 1), (10, 1, 2), (11, 1, 1), (20, 2, 3)");
        jdbc.update("INSERT INTO story_article_inputs(clustering_version_id, current_marker, embedding_status, attempt_count) VALUES (1, 1, 'PENDING', 0), (1, 1, 'RETRYABLE_FAILURE', 4), (1, 1, 'RETRYABLE_FAILURE', 5), (1, 1, 'TERMINAL_FAILURE', 1), (2, 1, 'PENDING', 0)");

        jdbc.update("INSERT INTO story_article_inputs(id, article_id) VALUES (1, 1), (2, 2), (3, 3)");

        StatisticsReport report = service.report(null, null);

        assertThat(report.visibleVersion()).isEqualTo("visible");
        assertThat(report.visibleVersionStatus()).isEqualTo("ACTIVE");
        assertValue(report, "articles", 3);
        assertValue(report, "sources", 2);
        assertValue(report, "signals", 30);
        assertValue(report, "pendingPayloads", 3);
        assertValue(report, "processingErrors", 3);
        assertValue(report, "stories", 4);
        assertValue(report, "countries", 2);
        assertValue(report, "assignedArticles", 2);
        for (String id : new String[]{"singletonStories", "smallStories", "mediumStories", "largeStories"}) {
            assertValue(report, id, 1);
        }
        assertValue(report, "incomingArticles", 2);
        assertValue(report, "processedArticles", 2);
        assertValue(report, "processingThroughput", 2 / 24.0);
        assertValue(report, "completedImports", 1);
        assertValue(report, "failedImports", 1);
        assertValue(report, "importedRows", 100);
        assertValue(report, "importDuration", 7);
        assertValue(report, "successfulStoryRuns", 2);
        assertValue(report, "storyDuration", 5);
        assertValue(report, "pendingEmbeddings", 2);
        assertValue(report, "failedEmbeddings", 2);
        assertThat(report.recentRuns().stream().filter(run -> run.kind().equals("STORY"))).hasSize(2);
        assertThat(metric(report, "incomingArticles").from()).isEqualTo(NOW.minusSeconds(86400));
        assertThat(metric(report, "articles").from()).isNull();
        assertThat(metric(report, "articles").to()).isEqualTo(NOW);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SHADOW", "RETIRED", "UNKNOWN"})
    void hidesStoryDataWhenConfiguredVersionIsNotActive(String status) {
        if (!status.equals("UNKNOWN")) {
            jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible', ?)", status);
        }
        jdbc.update("INSERT INTO story_clustering_versions VALUES (2, 'other', 'ACTIVE')");
        jdbc.update("INSERT INTO articles(id,domain,created_at) VALUES (1, 'one.test', '2026-11-18T11:00:00Z')");
        jdbc.update("INSERT INTO stories VALUES (1, 1, 'ACTIVE', 1), (2, 2, 'ACTIVE', 1)");
        jdbc.update("INSERT INTO story_locations VALUES (1, 1, 'GM'), (2, 1, 'FR')");
        jdbc.update("INSERT INTO story_memberships VALUES (1, 1, 1, 1), (2, 2, 1, 1)");
        jdbc.update("INSERT INTO story_processing_runs VALUES (1, 1, 10, 'SUCCEEDED', '2026-11-18T10:00:00Z', '2026-11-18T10:00:03Z'), (2, 2, 20, 'SUCCEEDED', '2026-11-18T11:00:00Z', '2026-11-18T11:00:04Z')");
        jdbc.update("INSERT INTO story_snapshot_members VALUES (10, 1, 1), (20, 2, 1)");
        jdbc.update("INSERT INTO story_article_inputs(clustering_version_id, current_marker, embedding_status, attempt_count) VALUES (1, 1, 'PENDING', 0), (1, 1, 'TERMINAL_FAILURE', 1)");
        jdbc.update("INSERT INTO gdelt_import_files VALUES (1, 'COMPLETED', 100, '2026-11-18T10:00:00Z', '2026-11-18T10:00:05Z')");

        jdbc.update("INSERT INTO story_article_inputs(id, article_id) VALUES (1, 1), (2, 2), (3, 3)");

        StatisticsReport report = service.report(null, null);

        assertThat(report.visibleVersion()).isEqualTo("visible");
        assertThat(report.visibleVersionStatus()).isEqualTo(status.equals("UNKNOWN") ? null : status);
        for (String id : new String[]{"stories", "singletonStories", "smallStories", "mediumStories",
                "largeStories", "countries", "assignedArticles", "processedArticles", "processingThroughput",
                "successfulStoryRuns", "failedStoryRuns", "storyDuration", "runningStoryRuns",
                "pendingStoryRuns", "pendingEmbeddings", "failedEmbeddings"}) {
            assertThat(metric(report, id).value()).as(id).isNull();
            assertThat(metric(report, id).unavailableReason()).as(id).contains("nicht ACTIVE");
        }
        assertValue(report, "articles", 1);
        assertValue(report, "incomingArticles", 1);
        assertValue(report, "completedImports", 1);
        assertThat(report.recentRuns()).singleElement().satisfies(run -> assertThat(run.kind()).isEqualTo("IMPORT"));
    }

    @Test
    void distinguishesAbsentMeasurementsFromMeasuredZeroAndMissingVersion() {
        StatisticsReport missing = service.report(null, null);
        assertValue(missing, "articles", 0);
        assertThat(metric(missing, "stories").value()).isNull();
        assertThat(metric(missing, "stories").unavailableReason()).isNotBlank();
        assertThat(missing.visibleVersionStatus()).isNull();
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible', 'ACTIVE')");
        StatisticsReport empty = service.report(null, null);
        assertValue(empty, "stories", 0);
        assertValue(empty, "processedArticles", 0);
        assertValue(empty, "embeddingCalls", 0);
        for (String id : new String[]{"storyDuration", "importDuration", "embeddingDuration", "embeddingTokens", "estimatedEmbeddingCost"}) {
            assertThat(metric(empty, id).value()).as(id).isNull();
            assertThat(metric(empty, id).unavailableReason()).as(id).isNotBlank();
        }
    }

    @Test
    void relativePeriodUsesServerClock() {
        var report = service.recent(168);
        assertThat(report.period().to()).isEqualTo(NOW);
        assertThat(report.period().from()).isEqualTo(NOW.minusSeconds(168 * 3600));
        assertThatIllegalArgumentException().isThrownBy(() -> service.recent(0));
        assertThatIllegalArgumentException().isThrownBy(() -> service.recent(745));
    }

    @Test
    void rejectsInvalidUnboundedAndFuturePeriods() {
        for (String[] period : new String[][]{
                {"not-a-time", null}, {"2026-11-18T11:00:00", null},
                {null, "2026-11-18T12:01:00Z"}, {"2026-11-18T12:00:00Z", null},
                {"2026-10-01T00:00:00Z", null}, {null, "0001-01-01T00:00:00Z"}
        }) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.report(period[0], period[1]));
        }
    }

    private static StatisticsReport.Metric metric(StatisticsReport report, String id) {
        return report.metrics().stream().filter(metric -> metric.id().equals(id)).findFirst().orElseThrow();
    }

    private static void assertValue(StatisticsReport report, String id, double expected) {
        assertThat(metric(report, id).value()).as(id).isEqualTo(expected);
    }
}
