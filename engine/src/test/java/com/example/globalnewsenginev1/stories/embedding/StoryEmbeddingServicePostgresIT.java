package com.example.globalnewsenginev1.stories.embedding;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class StoryEmbeddingServicePostgresIT {

    private DataSource adminDataSource;
    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private String schemaName;
    private FakeClient client;
    private StoryEmbeddingService service;
    private StoryEmbeddingRepository repository;
    private OffsetDateTime timestamp;

    @BeforeEach
    void setUp() {
        adminDataSource = postgresDataSource(null);
        Assumptions.assumeTrue(canConnect(adminDataSource),
                "Story embedding test requires the local compose database");
        schemaName = "it_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(adminDataSource).execute("CREATE SCHEMA " + schemaName);
        dataSource = postgresDataSource(schemaName);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas(schemaName).defaultSchema(schemaName).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE story_clustering_versions DISABLE TRIGGER USER");
        jdbc.update("UPDATE story_clustering_versions SET status = 'SHADOW'");
        jdbc.execute("ALTER TABLE story_clustering_versions ENABLE TRIGGER USER");
        client = new FakeClient();
        repository = new StoryEmbeddingRepository(jdbc,
                new com.example.globalnewsenginev1.retention.RetentionWindow(java.time.Clock.fixed(
                        java.time.Instant.parse("2026-07-24T00:00:00Z"), java.time.ZoneOffset.UTC)));
        service = new StoryEmbeddingService(
                repository, new StoryTitleNormalizer(), client,
                new DataSourceTransactionManager(dataSource),
                new StoryEmbeddingMetrics(new SimpleMeterRegistry(), repository));
        timestamp = OffsetDateTime.parse("2026-07-23T10:00:00Z");
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schemaName != null) {
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
        }
    }

    @Test
    void neitherIncrementalNorRepairQueuesExpiredArticles() {
        long expired = insertArticle("expired-window");
        jdbc.update("UPDATE articles SET first_seen_at = ?, updated_at = ? WHERE id = ?",
                timestamp.minusDays(8), timestamp.plusDays(1), expired);
        long retained = insertArticle("retained-window");
        assertThat(repository.findCandidates(100, false)).noneMatch(row -> row.articleId() == expired)
                .anyMatch(row -> row.articleId() == retained);
        assertThat(repository.findCandidates(100, true)).noneMatch(row -> row.articleId() == expired)
                .anyMatch(row -> row.articleId() == retained);
    }

    @Test
    void createsNotRequiredAndSharedReadyInputsIdempotentlyAndHistoriesChanges() {
        int processingVersionCount = processingVersionCount();
        long first = insertArticle("first");
        long second = insertArticle("second");
        long missing = insertArticle("missing");
        long generic = insertArticle("generic");
        insertGkg(first, 101, "News &amp; Analysis", timestamp.plusHours(2));
        insertGkg(second, 102, "News & Analysis", null);
        insertGkg(generic, 103, "NPR News", null);

        StoryEmbeddingService.ProcessingResult firstRun = service.processIncremental(100);

        assertThat(firstRun.failed()).isZero();
        assertThat(client.calls()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_embedding_artifacts", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_embedding_attempts WHERE status = 'READY'", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_article_inputs WHERE current_marker = 1", Integer.class))
                .isEqualTo(4 * processingVersionCount);
        assertOneCurrentInputPerProcessingVersion(first, processingVersionCount);
        assertOneCurrentInputPerProcessingVersion(second, processingVersionCount);
        assertOneCurrentInputPerProcessingVersion(missing, processingVersionCount);
        assertOneCurrentInputPerProcessingVersion(generic, processingVersionCount);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs
                WHERE title_usability = 'TITLE_MISSING' AND embedding_status = 'NOT_REQUIRED'
                """, Integer.class)).isEqualTo(processingVersionCount);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs
                WHERE title_usability = 'TITLE_GENERIC' AND embedding_status = 'NOT_REQUIRED'
                """, Integer.class)).isEqualTo(processingVersionCount);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT embedding_artifact_id) FROM story_article_inputs
                WHERE title_usability = 'USABLE'
                """, Integer.class)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs
                WHERE article_id = ? AND effective_at_source = 'PUBLISHED_AT'
                """, Integer.class, first)).isEqualTo(processingVersionCount);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs
                WHERE article_id = ? AND effective_at_source = 'FIRST_SEEN_AT'
                """, Integer.class, second)).isEqualTo(processingVersionCount);
        assertThat(service.processIncremental(100).selected()).isZero();
        assertThat(client.calls()).isOne();

        long readyArtifact = jdbc.queryForObject(
                "SELECT id FROM story_embedding_artifacts", Long.class);
        String originalHash = jdbc.queryForObject(
                "SELECT vector_hash FROM story_embedding_artifacts WHERE id = ?",
                String.class, readyArtifact);
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status ->
                repository.recordModelDrift(readyArtifact, 2, "request-drift", 1536,
                        "f".repeat(64), java.time.Instant.now(), java.time.Instant.now()));
        assertThat(jdbc.queryForObject(
                "SELECT vector_hash FROM story_embedding_artifacts WHERE id = ?",
                String.class, readyArtifact)).isEqualTo(originalHash);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_embedding_attempts
                WHERE embedding_artifact_id = ? AND status = 'MODEL_DRIFT'
                """, Integer.class, readyArtifact)).isOne();

        jdbc.update("""
                UPDATE gdelt_gkg
                SET page_title = 'Changed title', created_at = CURRENT_TIMESTAMP + INTERVAL '1 hour'
                WHERE article_id = ?
                """, first);
        service.processIncremental(100);

        assertThat(client.calls()).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs
                WHERE article_id = ? AND current_marker IS NULL AND superseded_at IS NOT NULL
                """, Integer.class, first)).isEqualTo(processingVersionCount);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs
                WHERE article_id = ? AND current_marker = 1
                """, Integer.class, first)).isEqualTo(processingVersionCount);
        assertOneCurrentInputPerProcessingVersion(first, processingVersionCount);
    }

    @Test
    void persistsRetryAfterThenRejectsAnInvalidRetryVector() {
        long article = insertArticle("retry");
        insertGkg(article, 301, "Retry title", null);
        client.retryAfter = java.time.Duration.ofMinutes(2);

        service.processIncremental(100);

        OffsetDateTime firstAttemptCompleted = jdbc.queryForObject("""
                SELECT completed_at FROM story_embedding_attempts WHERE attempt_number = 1
                """, OffsetDateTime.class);
        OffsetDateTime nextRetry = jdbc.queryForObject("""
                SELECT next_retry_at FROM story_embedding_artifacts
                """, OffsetDateTime.class);
        assertThat(nextRetry).isEqualTo(firstAttemptCompleted.plusMinutes(2));
        assertThat(jdbc.queryForObject("""
                SELECT status FROM story_embedding_artifacts
                """, String.class)).isEqualTo("RETRYABLE_FAILURE");

        jdbc.update("""
                UPDATE story_embedding_artifacts SET next_retry_at = CURRENT_TIMESTAMP
                """);
        jdbc.update("""
                UPDATE story_article_inputs SET next_retry_at = CURRENT_TIMESTAMP
                """);
        client.retryAfter = null;
        client.invalidDimension = true;
        service.processIncremental(100);

        assertThat(jdbc.queryForObject("""
                SELECT status FROM story_embedding_artifacts
                """, String.class)).isEqualTo("TERMINAL_FAILURE");
        assertThat(jdbc.queryForObject("""
                SELECT error_code FROM story_embedding_attempts WHERE attempt_number = 2
                """, String.class)).isEqualTo("DIMENSION_MISMATCH");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_embedding_artifacts WHERE status = 'READY'
                """, Integer.class)).isZero();
    }

    @Test
    void batchesDistinctTitlesIntoOneProviderCallAndPersistsEachArtifact() {
        long first = insertArticle("batch-first");
        long second = insertArticle("batch-second");
        insertGkg(first, 601, "First batch title", null);
        insertGkg(second, 602, "Second batch title", null);

        StoryEmbeddingService.ProcessingResult result = service.processIncremental(100);

        assertThat(result.failed()).isZero();
        assertThat(client.calls()).isOne();
        assertThat(client.lastBatchSize()).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_embedding_artifacts WHERE status = 'READY'",
                Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_embedding_attempts WHERE status = 'READY'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    void concurrentWorkersDoNotDuplicateArtifactsInputsOrModelCalls() throws Exception {
        int processingVersionCount = processingVersionCount();
        long article = insertArticle("concurrent");
        insertGkg(article, 201, "Concurrent title", null);
        CountDownLatch start = new CountDownLatch(1);
        Thread first = Thread.ofPlatform().start(() -> awaitAndProcess(start));
        Thread second = Thread.ofPlatform().start(() -> awaitAndProcess(start));

        start.countDown();
        first.join();
        second.join();

        assertThat(client.calls()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_embedding_artifacts", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs WHERE current_marker = 1
                """, Integer.class)).isEqualTo(processingVersionCount);
        assertOneCurrentInputPerProcessingVersion(article, processingVersionCount);
    }

    @Test
    void excludesNavigationServiceInputsBeforeEmbeddingForTheNewVersion() {
        for (String legacy : List.of(
                "story-mvp-title-embedding-24h-v1.0.0",
                "story-mvp-title-embedding-48h-v1.0.0",
                "story-mvp-title-embedding-72h-v1.0.0")) {
            jdbc.update("""
                    UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                    WHERE version_key = ?
                    """, legacy);
            jdbc.update("""
                    UPDATE story_clustering_versions SET status = 'RETIRED', updated_at = CURRENT_TIMESTAMP
                    WHERE version_key = ?
                    """, legacy);
        }
        jdbc.update("""
                UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                WHERE version_key = 'story-mvp-title-embedding-24h-v1.1.0'
                """);
        String[][] articles = {
                {"https://fasterskier.com/about", "About FasterSkier – FasterSkier"},
                {"https://fasterskier.com/advertise", "Advertise with FasterSkier – FasterSkier"},
                {"https://fasterskier.com/meet-the-team", "Meet the Team – FasterSkier"},
                {"https://fasterskier.com/privacy", "Privacy Policy – FasterSkier"},
                {"https://fasterskier.com/resources", "Resources – FasterSkier"},
                {"https://fasterskier.com/support", "Support FasterSkier – FasterSkier"},
                {"https://fasterskier.com/2026/07/speed-creates-the-load-not-intensity",
                        "Speed Creates the Load, Not Intensity"}
        };
        for (int index = 0; index < articles.length; index++) {
            long articleId = insertArticleUrl(articles[index][0]);
            insertGkg(articleId, 400 + index, articles[index][1], null);
        }

        StoryEmbeddingService.ProcessingResult result = service.processIncremental(
                "story-mvp-title-embedding-24h-v1.1.0", false, articles.length);

        assertThat(result.failed()).isZero();
        assertThat(client.calls()).isOne();
        assertThat(service.processIncremental(
                "story-mvp-title-embedding-24h-v1.1.0", false, articles.length).selected()).isZero();
        assertThat(client.calls()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs input
                JOIN story_clustering_versions version ON version.id = input.clustering_version_id
                WHERE version.version_key = 'story-mvp-title-embedding-24h-v1.1.0'
                  AND input.input_disposition = 'EXCLUDE'
                  AND input.exclusion_reason = 'NAVIGATION_SERVICE'
                  AND input.embedding_status = 'NOT_REQUIRED'
                  AND input.embedding_artifact_id IS NULL
                """, Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs input
                JOIN story_clustering_versions version ON version.id = input.clustering_version_id
                WHERE version.version_key = 'story-mvp-title-embedding-24h-v1.1.0'
                  AND input.input_disposition = 'INCLUDE'
                  AND input.embedding_status = 'READY'
                """, Integer.class)).isOne();
    }

    @Test
    void excludesClearNonEventInputsWithoutEmbeddingForVersionOneTwo() {
        String[][] articles = {
                {"https://www.brantfordexpositor.ca/press-releases/globe-newswire/transaction-in-own-shares-30",
                        "Transaction in Own Shares"},
                {"https://economictimes.indiatimes.com/news/how-to/how-to-access-your-emails-if-microsoft-outlook-is-down-try-these-alternative-ways-to-stay-connected/articleshow/135810357.cms",
                        "How to access your emails if Microsoft Outlook is down? Try these alternative ways to stay connected"},
                {"https://www.insidermonkey.com/news/10-best-aerospace-dividend-stocks-to-buy-2-1854396",
                        "10 Best Aerospace Dividend Stocks to Buy"},
                {"https://cnycentral.com/news/local/poll-what-is-the-biggest-issue-facing-voters-in-the-midterm-election",
                        "POLL: What is the biggest issue facing voters in the midterm election?"},
                {"https://euobserver.com/eu-political/question", "VOTE: Should the EU expand?"},
                {"https://euobserver.com/topic/protests", "Protests – EUobserver"},
                {"https://markets.example.com/news-releases/research-centre",
                        "Lactalis opens new research and development centre"},
                {"https://cnycentral.com/news/local/fire-closes-main-street",
                        "Fire closes Main Street after overnight blaze"},
                {"https://euobserver.com/eu-political/158001",
                        "EU leaders approve new sanctions package"},
                {"https://culture.example.com/film/anniversary",
                        "10 Things I Hate About You cast reunites for anniversary"}
        };
        for (int index = 0; index < articles.length; index++) {
            long articleId = insertArticleUrl(articles[index][0]);
            insertGkg(articleId, 700 + index, articles[index][1], null);
        }

        StoryEmbeddingService.ProcessingResult result = service.processIncremental(
                "story-mvp-title-embedding-24h-v1.2.0", false, articles.length);

        assertThat(result.failed()).isZero();
        assertThat(client.calls()).isOne();
        assertThat(client.lastBatchSize()).isEqualTo(4);
        assertThat(jdbc.queryForList("""
                SELECT input.exclusion_reason FROM story_article_inputs input
                JOIN story_clustering_versions version ON version.id = input.clustering_version_id
                WHERE version.version_key = 'story-mvp-title-embedding-24h-v1.2.0'
                  AND input.input_disposition = 'EXCLUDE'
                  AND input.embedding_status = 'NOT_REQUIRED'
                  AND input.embedding_artifact_id IS NULL
                ORDER BY input.exclusion_reason
                """, String.class)).containsExactly(
                        "ADVICE", "CORPORATE_RELEASE", "GUIDE_LISTICLE",
                        "POLL_VOTE", "POLL_VOTE", "TOPIC_LANDING");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs input
                JOIN story_clustering_versions version ON version.id = input.clustering_version_id
                WHERE version.version_key = 'story-mvp-title-embedding-24h-v1.2.0'
                  AND input.input_disposition = 'INCLUDE'
                  AND input.embedding_status = 'READY'
                """, Integer.class)).isEqualTo(4);
    }

    @Test
    void prioritizesNewestArticlesAndSeparatesVisibleFromOtherVersions() {
        long older = insertArticle("older");
        long newer = insertArticle("newer");
        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE id = ?", timestamp.minusHours(1), older);
        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE id = ?", timestamp.plusHours(1), newer);
        insertGkg(older, 501, "Older title", null);
        insertGkg(newer, 502, "Newer title", null);

        StoryEmbeddingService.ProcessingResult visible = service.processIncremental(
                "story-mvp-title-embedding-24h-v1.1.0", false, 1);

        assertThat(visible.selected()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs input
                JOIN story_clustering_versions version ON version.id = input.clustering_version_id
                WHERE version.version_key = 'story-mvp-title-embedding-24h-v1.1.0'
                  AND input.article_id = ? AND input.current_marker = 1
                """, Integer.class, newer)).isOne();
        assertThat(service.processIncremental(
                "story-mvp-title-embedding-24h-v1.1.0", true, 1).selected()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_article_inputs input
                JOIN story_clustering_versions version ON version.id = input.clustering_version_id
                WHERE version.version_key <> 'story-mvp-title-embedding-24h-v1.1.0'
                  AND input.article_id = ? AND input.current_marker = 1
                """, Integer.class, newer)).isOne();
    }

    private int processingVersionCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_clustering_versions
                WHERE status IN ('SHADOW', 'ACTIVE')
                """, Integer.class);
    }

    private void assertOneCurrentInputPerProcessingVersion(long articleId, int processingVersionCount) {
        List<Integer> inputCounts = jdbc.query("""
                SELECT COUNT(input.id)::INTEGER
                FROM story_clustering_versions version
                LEFT JOIN story_article_inputs input
                  ON input.clustering_version_id = version.id
                 AND input.article_id = ?
                 AND input.current_marker = 1
                WHERE version.status IN ('SHADOW', 'ACTIVE')
                GROUP BY version.id
                ORDER BY version.id
                """, (resultSet, rowNumber) -> resultSet.getInt(1), articleId);

        assertThat(inputCounts)
                .as("current inputs per processing version for article %s", articleId)
                .hasSize(processingVersionCount)
                .containsOnly(1);
    }

    private void awaitAndProcess(CountDownLatch start) {
        try {
            start.await();
            service.processIncremental(100);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private long insertArticle(String suffix) {
        jdbc.update("""
                INSERT INTO articles (canonical_url, url_hash, domain, first_seen_at, created_at, updated_at)
                VALUES (?, ?, 'example.org', ?, ?, ?)
                """, "https://example.org/" + suffix, hash(suffix), timestamp, timestamp, timestamp);
        return articleId(suffix);
    }

    private long insertArticleUrl(String canonicalUrl) {
        String articleRef = StoryTitleNormalizer.sha256(
                canonicalUrl.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO articles (canonical_url, url_hash, domain, first_seen_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, canonicalUrl, articleRef, URI.create(canonicalUrl).getHost(),
                timestamp, timestamp, timestamp);
        return jdbc.queryForObject("SELECT id FROM articles WHERE url_hash = ?",
                Long.class, articleRef);
    }

    private long articleId(String suffix) {
        return jdbc.queryForObject("SELECT id FROM articles WHERE url_hash = ?",
                Long.class, hash(suffix));
    }

    private void insertGkg(long articleId, long id, String title, OffsetDateTime publishedAt) {
        String sourceFile = "gkg-" + id + ".zip";
        jdbc.update("""
                INSERT INTO gdelt_import_files (
                    dataset_type, source_file, source_url, source_timestamp,
                    status, started_at, completed_at
                ) VALUES ('GKG', ?, ?, ?, 'COMPLETED', ?, ?)
                """, sourceFile, "https://example.org/" + sourceFile,
                timestamp, timestamp, timestamp);
        long importId = jdbc.queryForObject("""
                SELECT id FROM gdelt_import_files WHERE source_file = ?
                """, Long.class, sourceFile);
        jdbc.update("""
                INSERT INTO gdelt_gkg (
                    id, import_file_id, source_file, source_timestamp, row_number,
                    ingested_at, parsed_at, gkg_record_id, page_title,
                    page_precise_pub_timestamp, article_id, themes, persons,
                    organizations, locations, created_at
                ) VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?,
                          ARRAY[]::TEXT[], ARRAY[]::TEXT[], ARRAY[]::TEXT[], '[]'::JSONB, ?)
                """, id, importId, sourceFile, timestamp, timestamp, timestamp,
                "record-" + id, title, publishedAt, articleId, timestamp);
    }

    private String hash(String value) {
        return StoryTitleNormalizer.sha256(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private DataSource postgresDataSource(String schema) {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        if (schema != null) {
            url += (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        }
        postgres.setUrl(url);
        postgres.setUser(System.getProperty("it.postgres.username", "gne"));
        postgres.setPassword(System.getProperty("it.postgres.password", "gne"));
        return postgres;
    }

    private boolean canConnect(DataSource candidate) {
        try (var ignored = candidate.getConnection()) {
            return true;
        } catch (SQLException exception) {
            return false;
        }
    }

    private static final class FakeClient implements EmbeddingClient {
        private final AtomicInteger calls = new AtomicInteger();
        private volatile int lastBatchSize;
        private volatile java.time.Duration retryAfter;
        private volatile boolean invalidDimension;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public List<EmbeddingResponse> embed(String modelId, int dimension, List<String> inputs) {
            calls.incrementAndGet();
            lastBatchSize = inputs.size();
            if (retryAfter != null) {
                throw new EmbeddingClientException("RATE_LIMIT", "rate limited",
                        true, retryAfter, "request-" + calls.get(), null);
            }
            if (invalidDimension) {
                return List.of(new EmbeddingResponse(0, new float[]{1}, "request-" + calls.get()));
            }
            return java.util.stream.IntStream.range(0, inputs.size()).mapToObj(index -> {
                float[] vector = new float[dimension];
                vector[0] = 3;
                vector[1] = 4 + index;
                return new EmbeddingResponse(index, vector, "request-" + calls.get());
            }).toList();
        }

        int calls() {
            return calls.get();
        }

        int lastBatchSize() {
            return lastBatchSize;
        }
    }
}
