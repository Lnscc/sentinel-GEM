package com.example.globalnewsenginev1.stories.snapshot;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StorySnapshotServicePostgresIT {

    private static final String VERSION_24 =
            "story-mvp-title-embedding-24h-v1.0.0";
    private static final String VERSION_48 =
            "story-mvp-title-embedding-48h-v1.0.0";
    private static final String VERSION_24_ELIGIBILITY =
            "story-mvp-title-embedding-24h-v1.1.0";
    private static final String VERSION_24_COHERENT =
            "story-mvp-title-embedding-24h-v1.3.0";

    private DataSource adminDataSource;
    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private String schemaName;
    private Instant effectiveAt;
    private Instant watermark;
    private Clock clock;

    @BeforeEach
    void setUp() {
        adminDataSource = postgresDataSource(null);
        Assumptions.assumeTrue(canConnect(adminDataSource),
                "Story snapshot test requires the local compose database");
        schemaName = "it_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(adminDataSource).execute("CREATE SCHEMA " + schemaName);
        dataSource = postgresDataSource(schemaName);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas(schemaName).defaultSchema(schemaName).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE story_clustering_versions DISABLE TRIGGER USER");
        jdbc.update("UPDATE story_clustering_versions SET status = 'SHADOW'");
        jdbc.execute("ALTER TABLE story_clustering_versions ENABLE TRIGGER USER");
        effectiveAt = Instant.parse("2026-07-25T08:00:00Z");
        watermark = effectiveAt.plus(Duration.ofHours(26));
        clock = Clock.fixed(watermark.plusSeconds(60), ZoneOffset.UTC);
    }

    @AfterEach
    void tearDown() {
        if (adminDataSource != null && schemaName != null) {
            new JdbcTemplate(adminDataSource)
                    .execute("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
        }
    }

    @Test
    void existingAssignmentsPreferRetainedRepresentativeAndFallBackAtTheRetentionBoundary() {
        activateIncrementalVersion();
        for (String suffix : List.of("a", "b", "c")) {
            insertReadyInput(VERSION_24_ELIGIBILITY, suffix, vector(1, 0), effectiveAt, null);
        }
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        var repository = new StorySnapshotRepository(jdbc);
        long version = versionId(VERSION_24_ELIGIBILITY);
        UUID story = story("a");
        assertThat(story("b")).isEqualTo(story);
        assertThat(story("c")).isEqualTo(story);
        String preferred = jdbc.queryForObject("SELECT representative_article_ref FROM stories WHERE id = ?",
                String.class, story);
        Instant cutoff = clock.instant().minus(Duration.ofDays(7));
        // The preferred member wins even when another retained member was seen earlier.
        jdbc.update("UPDATE articles SET first_seen_at = ?", java.sql.Timestamp.from(cutoff));
        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE url_hash = ?",
                java.sql.Timestamp.from(cutoff.plusSeconds(1)), preferred);
        assertThat(repository.findExistingAssignments(version, cutoff)).hasSize(3)
                .extracting(StorySnapshotRepository.ExistingAssignment::representativeArticleRef)
                .containsOnly(preferred);

        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE url_hash = ?",
                java.sql.Timestamp.from(cutoff.minusSeconds(1)), preferred);
        String fallback = List.of(ref("a"), ref("b"), ref("c")).stream()
                .filter(ref -> !ref.equals(preferred)).sorted().findFirst().orElseThrow();
        var retained = repository.findExistingAssignments(version, cutoff);
        assertThat(retained).hasSize(2)
                .extracting(StorySnapshotRepository.ExistingAssignment::representativeArticleRef)
                .containsOnly(fallback);
        assertThat(retained).extracting(StorySnapshotRepository.ExistingAssignment::articleRef)
                .doesNotContain(preferred).isSorted();
        jdbc.update("UPDATE articles SET first_seen_at = ?", java.sql.Timestamp.from(cutoff.minusSeconds(1)));
        assertThat(repository.findExistingAssignments(version, cutoff)).isEmpty();
    }

    @Test
    void snapshotWindowUsesFirstSeenAndCannotBeRenewedByAnUpdate() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        Instant cutoff = clock.instant().minus(Duration.ofDays(7));
        jdbc.update("UPDATE articles SET first_seen_at = ?, updated_at = ? WHERE url_hash = ?",
                java.sql.Timestamp.from(cutoff.minusSeconds(1)), java.sql.Timestamp.from(clock.instant()),
                ref("a"));
        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE url_hash = ?",
                java.sql.Timestamp.from(cutoff), ref("b"));
        var repository = new StorySnapshotRepository(jdbc);
        assertThat(repository.findSnapshotInputs(versionId(VERSION_24), watermark, cutoff))
                .extracting(StorySnapshotRepository.SnapshotInput::articleRef)
                .containsExactly(ref("b"));
        assertThat(repository.findIncrementalSnapshotInputs(versionId(VERSION_24), watermark, 500, cutoff))
                .extracting(StorySnapshotRepository.SnapshotInput::articleRef)
                .containsExactly(ref("b"));
    }

    @Test
    void incrementalPublicationDoesNotRequireAlreadyExpiredMembers() {
        jdbc.update("UPDATE story_clustering_versions SET status='ACTIVE',updated_at=CURRENT_TIMESTAMP WHERE version_key=?",
                VERSION_24);
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE url_hash = ?",
                java.sql.Timestamp.from(clock.instant().minus(Duration.ofDays(6))), ref("a"));
        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE url_hash = ?",
                java.sql.Timestamp.from(clock.instant().minus(Duration.ofDays(1))), ref("b"));
        assertThat(service().processBackfill(watermark, 1).succeededVersions()).isOne();
        clock = Clock.fixed(clock.instant().plus(Duration.ofDays(2)), ZoneOffset.UTC);
        var result = service().processIncremental(1);
        assertThat(result.failedVersions()).isZero();
        assertThat(result.succeededVersions()).isOne();
        long snapshot = jdbc.queryForObject("SELECT MAX(id) FROM story_snapshots", Long.class);
        assertThat(jdbc.queryForList("SELECT article_ref FROM story_snapshot_members WHERE snapshot_id = ?",
                String.class, snapshot)).containsExactly(ref("b"));
    }

    @Test
    void freezesReadyInputsPersistsExactPairsAndReusesRetriesAndHistory() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(0.8f, 0.6f), effectiveAt, null);
        insertReadyInput(VERSION_24, "c", vector(0, 1), effectiveAt, null);
        insertReadyInput(VERSION_24, "d", vector(-1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "e", vector(0, -1),
                effectiveAt.plus(Duration.ofHours(25)), null);
        StorySnapshotService service = service();

        StorySnapshotService.ProcessingResult first =
                service.processBackfill(watermark, 1);

        assertThat(first.succeededVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshots", Integer.class)).isOne();
        long frozenSnapshot = jdbc.queryForObject(
                "SELECT id FROM story_snapshots", Long.class);
        StoryPartitionService partitionService = new StoryPartitionService(new StorySnapshotRepository(jdbc));
        StoryPartitionService.Partition partition = partitionService.calculate(frozenSnapshot);
        assertThat(partition.snapshot().versionKey()).isEqualTo(VERSION_24);
        assertThat(partition.components()).extracting(StoryPartitionService.Component::medoidArticleRef)
                .containsExactly(ref("a"), ref("c"), ref("d"), ref("e"));
        assertThat(partition.components().getFirst().members())
                .extracting(StoryPartitionService.MemberEvidence::articleRef)
                .containsExactly(ref("a"), ref("b"));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?
                """, Integer.class, frozenSnapshot)).isEqualTo(5);
        assertThat(jdbc.queryForObject("""
                SELECT candidate_count FROM story_processing_runs
                """, Long.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_pair_decisions WHERE result = 'SAME_STORY'
                """, Integer.class)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_pair_decisions
                WHERE result = 'UNCERTAIN' AND top_one_below_threshold
                """, Integer.class)).isEqualTo(2);
        assertThat(jdbc.query("""
                SELECT left_article_ref, right_article_ref, cosine_similarity,
                       candidate_rank, result
                FROM story_pair_decisions
                ORDER BY candidate_rank
                """, (resultSet, rowNum) -> List.of(
                resultSet.getString("left_article_ref"),
                resultSet.getString("right_article_ref"),
                resultSet.getBigDecimal("cosine_similarity").toPlainString(),
                Integer.toString(resultSet.getInt("candidate_rank")),
                resultSet.getString("result"))))
                .containsExactly(
                        List.of(ref("a"), ref("b"), "0.800000", "1", "SAME_STORY"),
                        List.of(ref("b"), ref("c"), "0.600000", "2", "UNCERTAIN"),
                        List.of(ref("c"), ref("d"), "0.000000", "3", "UNCERTAIN"));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_pair_decisions
                WHERE left_article_ref >= right_article_ref
                """, Integer.class)).isZero();
        assertPublishedStories();

        long originalRun = jdbc.queryForObject(
                "SELECT id FROM story_processing_runs", Long.class);
        long originalFencingToken = jdbc.queryForObject(
                "SELECT fencing_token FROM story_processing_runs", Long.class);
        jdbc.update("""
                UPDATE story_processing_runs SET status = 'FAILED'
                WHERE id = ?
                """, originalRun);
        StorySnapshotService.ProcessingResult resumed =
                service.processBackfill(watermark.plusSeconds(30), 1);
        assertThat(resumed.reusedVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT id FROM story_processing_runs", Long.class)).isEqualTo(originalRun);
        assertThat(jdbc.queryForObject(
                "SELECT fencing_token FROM story_processing_runs", Long.class))
                .isGreaterThan(originalFencingToken);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_pair_decisions", Integer.class)).isEqualTo(3);

        StorySnapshotService.ProcessingResult retry =
                service.processBackfill(watermark, 1);
        assertThat(retry.reusedVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshots", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_pair_decisions", Integer.class)).isEqualTo(3);

        long oldInput = currentInput(VERSION_24, "a");
        jdbc.update("""
                UPDATE story_article_inputs
                SET current_marker = NULL, superseded_at = ?
                WHERE id = ?
                """, OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), oldInput);
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, "changed");

        StorySnapshotService.ProcessingResult changed =
                service.processBackfill(watermark, 1);

        assertThat(changed.succeededVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshots", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_members
                WHERE snapshot_id = ? AND article_input_id = ?
                """, Integer.class, frozenSnapshot, oldInput)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?
                """, Integer.class, frozenSnapshot)).isEqualTo(5);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT snapshot_input_hash) FROM story_snapshots
                """, Integer.class)).isEqualTo(2);
        assertThat(partitionService.calculate(frozenSnapshot)).isEqualTo(partition);
        assertPublishedStories();
    }

    @Test
    void freezesExactArticleSetFromCanonicalInputsInSnapshotTransaction() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(0, 1), effectiveAt, null);
        var repository = new StorySnapshotRepository(jdbc);
        var version = repository.findProcessingVersions(1).getFirst();
        var inputs = repository.findSnapshotInputs(version.id(), watermark);
        assertThat(inputs).allSatisfy(input -> assertThat(input.articleId()).isPositive());
        String hash = StorySnapshotCanonicalizer.snapshotInputHash(version.key(), watermark, inputs);
        var snapshot = new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            repository.lockVersion(version.id());
            return repository.ensureSnapshot(version, watermark,
                    StorySnapshotCanonicalizer.snapshotKey(version.key(), watermark, hash),
                    hash, inputs, clock.instant());
        });
        var prepared = new SnapshotArticleSets(jdbc);
        assertThat(prepared.isComplete(snapshot.id())).isTrue();
        long[] deltas = prepared.articleIdDeltas(snapshot.id());
        long id = 0;
        for (int index = 0; index < deltas.length; index++) deltas[index] = id += deltas[index];
        assertThat(deltas).containsExactly(inputs.stream().mapToLong(StorySnapshotRepository.SnapshotInput::articleId)
                .sorted().distinct().toArray());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_article_set_chunks", Integer.class)).isZero();
    }

    @Test
    void loadsTheTitleFrozenWithTheSnapshot() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        StorySnapshotRepository repository = new StorySnapshotRepository(jdbc);
        var version = repository.findProcessingVersions(1).getFirst();
        var inputs = repository.findSnapshotInputs(version.id(), watermark);
        String hash = StorySnapshotCanonicalizer.snapshotInputHash(version.key(), watermark, inputs);
        var snapshot = new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            repository.lockVersion(version.id());
            return repository.ensureSnapshot(version, watermark,
                    StorySnapshotCanonicalizer.snapshotKey(version.key(), watermark, hash),
                    hash, inputs, clock.instant());
        });

        jdbc.update("UPDATE story_article_inputs SET normalized_title = 'Changed after snapshot'");

        assertThat(repository.loadSnapshotInputs(snapshot.id()))
                .extracting(StorySnapshotRepository.SnapshotInput::normalizedTitle)
                .containsExactly("Title a");
    }

    @Test
    void excludedInputsNeverEnterSnapshotsOrMemberships() {
        jdbc.update("""
                UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                WHERE version_key = ?
                """, VERSION_24_ELIGIBILITY);
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertExcludedInput(VERSION_24_ELIGIBILITY, "n");

        StorySnapshotService.ProcessingResult result = service().processBackfill(watermark, 1);

        assertThat(result.succeededVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshot_members", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_memberships", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_members member
                JOIN story_article_inputs input ON input.id = member.article_input_id
                WHERE input.input_disposition = 'EXCLUDE'
                """, Integer.class)).isZero();
    }

    @Test
    void incrementalRunOnlyComparesChangedArticlesAndKeepsOtherAssignmentsStable() {
        jdbc.update("""
                UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                WHERE version_key = ?
                """, VERSION_24_ELIGIBILITY);
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(0, 1), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "e", vector(1, 0), effectiveAt, null);
        jdbc.update("UPDATE story_article_inputs SET embedding_status = 'PENDING' WHERE id = ?",
                currentInput(VERSION_24_ELIGIBILITY, "e"));
        StorySnapshotService service = serviceWithHnsw();

        assertThat(service.processIncremental(1).succeededVersions()).isOne();
        UUID firstStory = story("a");
        UUID unrelatedStory = story("c");
        assertThat(story("b")).isEqualTo(firstStory);

        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_ELIGIBILITY, "d", vector(1, 0), effectiveAt, null);
        assertThat(service.processIncremental(1).succeededVersions()).isOne();

        assertThat(story("a")).isEqualTo(firstStory);
        assertThat(story("b")).isEqualTo(firstStory);
        assertThat(story("c")).isEqualTo(unrelatedStory);
        assertThat(story("d")).isEqualTo(firstStory);
        assertThat(jdbc.queryForObject("""
                SELECT candidate_count FROM story_processing_runs ORDER BY id DESC LIMIT 1
                """, Long.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_hnsw_shadow_runs",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_assignment_decisions WHERE article_ref = ?
                """, Integer.class, ref("e"))).isZero();
        assertThat(service.processIncremental(1).reusedVersions()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1
                """, Integer.class)).isEqualTo(4);
    }

    @Test
    void incrementalBatchesDeferHistoricalReplacementsWithTheirPublishedFrozenInputs() {
        activateIncrementalVersion();
        Instant first = effectiveAt.minus(Duration.ofDays(100));
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), first.plusSeconds(3600), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), first, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        long oldB = currentInput(VERSION_24_ELIGIBILITY, "b");
        var membershipB = jdbc.queryForMap(
                "SELECT * FROM story_memberships WHERE article_ref = ? AND current_marker = 1", ref("b"));
        advance(Duration.ofMinutes(5));
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE article_ref IN (?, ?)",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), ref("a"), ref("b"));
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(0, 1), first.plusSeconds(3600), "changed");
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), first, "changed");
        jdbc.update("UPDATE story_article_inputs SET normalized_title = 'Later mutable title' WHERE id = ?", oldB);
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(0, 1), first.plus(Duration.ofHours(24)), null);
        seedLocation("c", "Hamburg", "GM", "GM04", 53.55, 10.0, 90);
        var service = service();
        ReflectionTestUtils.setField(service, "maxChangedArticles", 1);

        assertThat(service.processIncremental(1).succeededVersions()).isOne();
        long firstBatch = jdbc.queryForObject("SELECT MAX(id) FROM story_snapshots", Long.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Integer.class, firstBatch)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT article_input_id FROM story_snapshot_members WHERE snapshot_id = ? AND article_ref = ?",
                Long.class, firstBatch, ref("b"))).isEqualTo(oldB);
        assertThat(jdbc.queryForObject("SELECT normalized_title FROM story_snapshot_members WHERE snapshot_id = ? AND article_ref = ?",
                String.class, firstBatch, ref("b"))).isEqualTo("Title b");
        assertThat(jdbc.queryForMap("SELECT * FROM story_memberships WHERE article_ref = ? AND current_marker = 1",
                ref("b"))).isEqualTo(membershipB);
        assertThat(jdbc.queryForObject("SELECT candidate_count FROM story_processing_runs ORDER BY id DESC LIMIT 1",
                Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships WHERE article_ref = ? AND current_marker = 1",
                Integer.class, ref("c"))).isOne();

        advance(Duration.ofMinutes(1));
        assertThat(service.processIncremental(1).succeededVersions()).isOne();
        assertThat(story("a")).isEqualTo(story("c"));
        assertThat(jdbc.queryForObject("SELECT article_input_fingerprint FROM story_memberships WHERE article_ref = ? AND current_marker = 1",
                String.class, ref("b"))).isEqualTo(membershipB.get("article_input_fingerprint"));
        advance(Duration.ofMinutes(1));
        assertThat(service.processIncremental(1).succeededVersions()).isOne();
        assertThat(story("c")).isEqualTo(story("a"));
        assertThat(jdbc.queryForObject("SELECT candidate_count FROM story_processing_runs ORDER BY id DESC LIMIT 1",
                Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_locations WHERE name = 'Hamburg'",
                Integer.class)).isPositive();
        assertThat(service.processIncremental(1).reusedVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1",
                Integer.class)).isEqualTo(3);
    }

    @Test
    void incrementalBatchLimitMustBePositive() {
        activateIncrementalVersion();
        var service = service();
        ReflectionTestUtils.setField(service, "maxChangedArticles", 0);
        assertThat(service.processIncremental(1).failedVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshots", Integer.class)).isZero();
    }

    @Test
    void compactsOnlyHistoricalIncrementalEvidenceAndKeepsExactStatistics() {
        jdbc.update("""
                UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                WHERE version_key = ?
                """, VERSION_24_ELIGIBILITY);
        for (String article : List.of("a", "b", "c", "d", "e")) {
            insertReadyInput(VERSION_24_ELIGIBILITY, article, vector(1, 0), effectiveAt, null);
        }
        jdbc.update("UPDATE story_article_inputs SET embedding_status = 'PENDING' WHERE id = ?",
                currentInput(VERSION_24_ELIGIBILITY, "e"));
        Instant originalWatermark = clock.instant();
        assertThat(service().processIncremental(1).succeededVersions()).isOne();

        var repository = new StorySnapshotRepository(jdbc);
        var version = repository.findActiveVersion().getFirst();
        var original = jdbc.queryForObject("""
                SELECT id, snapshot_key, snapshot_input_hash FROM story_snapshots
                """, (rs, row) -> new StorySnapshotRepository.Snapshot(rs.getLong("id"), version.id(),
                rs.getString("snapshot_key"), originalWatermark, rs.getString("snapshot_input_hash"), false));
        var claim = jdbc.queryForObject("""
                SELECT id, fencing_token FROM story_processing_runs
                """, (rs, row) -> new StorySnapshotRepository.RunClaim(rs.getLong(1), rs.getLong(2)));
        var exhaustive = StorySnapshotService.search(version, repository.loadSnapshotInputs(original.id()));
        for (var pair : exhaustive.decisions()) {
            var hash = StorySnapshotCanonicalizer.decisionHash(original, pair.left(), pair.right(),
                    pair, version.pairRuleVersion());
            repository.insertDecision(version, original, claim, pair, hash, originalWatermark);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_pair_decisions", Integer.class)).isEqualTo(6);

        advance(Duration.ofMinutes(1));
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        jdbc.update("""
                INSERT INTO story_clustering_version_status_history
                  (clustering_version_id, previous_status, new_status, reason, changed_at)
                VALUES (?, 'ACTIVE', 'RETIRED', 'Release basis', ?)
                """, version.id(), OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));

        advance(Duration.ofMinutes(1));
        assertThat(service().processBackfill(version.id(), clock.instant()).succeededVersions()).isOne();
        advance(Duration.ofMinutes(1));
        assertThat(service().reprocess(clock.instant(), 1).succeededVersions()).isOne();
        advance(Duration.ofMinutes(1));
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        // A second run mode on the same frozen snapshot makes it a replay-protected case.
        assertThat(service().reprocess(clock.instant(), 1).reusedVersions()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_processing_runs WHERE snapshot_id =
                    (SELECT MAX(id) FROM story_snapshots)
                """, Integer.class)).isEqualTo(2);
        for (int index = 0; index < 3; index++) {
            advance(Duration.ofMinutes(1));
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
        }

        List<Long> protectedSnapshots = jdbc.queryForList(
                "SELECT id FROM story_snapshots WHERE id <> ? ORDER BY id", Long.class, original.id());
        long assignmentsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM story_assignment_decisions", Long.class);
        var retention = retention(1);
        // The cutoff is based on completion time; an otherwise eligible young run stays intact.
        assertThat(retention.compactBatch(version.id(), originalWatermark)).isNull();
        var firstBatch = firstCompaction(retention, version.id());
        assertThat(firstBatch.snapshotId()).isEqualTo(original.id());
        assertThat(firstBatch.complete()).isFalse();
        String archivedIds = jdbc.queryForObject("""
                SELECT article_id_deltas::text FROM story_snapshot_retention WHERE snapshot_id = ?
                """, String.class, original.id());
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT article_id) FROM story_snapshot_statistics_members WHERE snapshot_id = ?
                """, Integer.class, original.id())).isEqualTo(5);
        // Simulate restart between committed deletion batches; no in-memory progress is needed.
        retention = retention(1);
        int pairsRemoved = firstBatch.removedPairs();
        int membersRemoved = firstBatch.removedMembers();
        for (int batchNumber = 0; batchNumber < 8; batchNumber++) {
            var batch = retention.compactBatch(version.id(), clock.instant().plusSeconds(1));
            if (batch == null) break;
            assertThat(batch.snapshotId()).isEqualTo(original.id());
            assertThat(batch.removedPairs()).isBetween(0, 1);
            assertThat(batch.removedMembers()).isBetween(0, 1);
            pairsRemoved += batch.removedPairs();
            membersRemoved += batch.removedMembers();
        }
        assertThat(pairsRemoved).isGreaterThanOrEqualTo(2);
        assertThat(membersRemoved).isOne();
        assertThat(retention.compactBatch(version.id(), clock.instant().plusSeconds(1))).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT article_id_deltas::text FROM story_snapshot_retention WHERE snapshot_id = ?
                """, String.class, original.id())).isEqualTo(archivedIds);
        assertThat(jdbc.queryForList("SELECT snapshot_id FROM story_snapshot_retention", Long.class))
                .containsExactly(original.id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_assignment_decisions", Long.class))
                .isEqualTo(assignmentsBefore);
        for (long protectedSnapshot : protectedSnapshots) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                    Integer.class, protectedSnapshot)).isEqualTo(5);
            assertThat(new StoryPartitionService(repository).calculate(protectedSnapshot).components()).isNotEmpty();
        }
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT article_id) FROM story_snapshot_statistics_members
                WHERE snapshot_id = ?
                """, Integer.class, original.id())).isEqualTo(5);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?
                """, Integer.class, original.id())).isEqualTo(4);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1
                """, Integer.class)).isEqualTo(4);
        assertThatThrownBy(() -> jdbc.update("""
                DELETE FROM story_snapshot_members WHERE snapshot_id = ?
                """, original.id())).hasMessageContaining("Snapshot members are immutable");
        assertThatThrownBy(() -> new StoryPartitionService(repository).calculate(original.id()))
                .hasMessageContaining("Snapshot is archived");
        assertThat(service(Clock.fixed(originalWatermark, ZoneOffset.UTC)).processIncremental(1).reusedVersions())
                .isOne();
    }

    @Test
    void retentionLockTimeoutRollsBackAndReleasesThePublicationLock() throws Exception {
        long version = prepareRetentionCandidate();
        var retention = new StorySnapshotRetention(jdbc, new DataSourceTransactionManager(dataSource),
                Duration.ZERO, 1, 8, Duration.ofSeconds(1), Duration.ofMillis(100), Duration.ofSeconds(3));
        try (var blocker = dataSource.getConnection(); var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("LOCK TABLE story_snapshot_retention IN ACCESS EXCLUSIVE MODE");
            assertThatThrownBy(() -> retention.compactBatch(version, clock.instant().plusSeconds(1)))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("lock timeout");
            assertVersionLockAvailable(version);
            blocker.rollback();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention", Integer.class)).isZero();
        assertThat(retention.compactBatch(version, clock.instant().plusSeconds(1))).isNotNull();
    }

    @Test
    void interruptedArchivePreparationRollsBackBeforeDeletingAndCanResume() {
        long version = prepareRetentionCandidate();
        long preparedSnapshot = prepareRetentionArchive(version);
        long members = jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members", Long.class);
        long pairs = jdbc.queryForObject("SELECT COUNT(*) FROM story_pair_decisions", Long.class);
        jdbc.execute("""
                CREATE FUNCTION pause_retention_archive() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_sleep(1); RETURN NEW; END; $$
                """);
        jdbc.execute("""
                CREATE TRIGGER pause_retention_archive BEFORE INSERT ON story_snapshot_retention
                FOR EACH ROW EXECUTE FUNCTION pause_retention_archive()
                """);
        var interrupted = new StorySnapshotRetention(jdbc, new DataSourceTransactionManager(dataSource),
                Duration.ZERO, 1, 8, Duration.ofMillis(100), Duration.ofMillis(50), Duration.ofSeconds(3));
        assertThatThrownBy(() -> interrupted.compactBatch(version, clock.instant().plusSeconds(1)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("statement timeout");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members", Long.class)).isEqualTo(members);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_pair_decisions", Long.class)).isEqualTo(pairs);
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(preparedSnapshot)).isTrue();
        assertVersionLockAvailable(version);
        jdbc.execute("DROP TRIGGER pause_retention_archive ON story_snapshot_retention");
        assertThat(retention(1).compactBatch(version, clock.instant().plusSeconds(1))).isNotNull();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT article_id) FROM story_snapshot_statistics_members
                """, Integer.class)).isEqualTo(2);
    }

    @Test
    void compactsOnlySupersededFailedIncrementalSnapshotsAndKeepsTheLatestFrozenRetry() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        var repository = new StorySnapshotRepository(jdbc);
        long version = versionId(VERSION_24_ELIGIBILITY);
        var failed = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        repository.failRun(failed.run(), 1, clock.instant());
        var failedRun = jdbc.queryForMap("SELECT * FROM story_processing_runs WHERE id = ?", failed.run().id());
        var frozenArticles = jdbc.queryForList("""
                SELECT article_id FROM story_snapshot_statistics_members WHERE snapshot_id = ? ORDER BY article_id
                """, Long.class, failed.snapshot().id());
        assertThat(retention(1).compactBatch(version, clock.instant().plusSeconds(1))).isNull();

        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(1, 0), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_ELIGIBILITY, "d", vector(0, 1), effectiveAt, null);
        var latest = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        repository.failRun(latest.run(), 1, clock.instant());
        var inputRows = jdbc.queryForList("SELECT * FROM story_article_inputs ORDER BY id");
        var artifactRows = jdbc.queryForList("SELECT row_to_json(artifact)::text FROM story_embedding_artifacts artifact ORDER BY id", String.class);
        var memberships = jdbc.queryForList("SELECT * FROM story_memberships ORDER BY id");
        var assignments = jdbc.queryForList("SELECT * FROM story_assignment_decisions ORDER BY id");

        var first = firstCompaction(retention(1), version);
        assertThat(first.snapshotId()).isEqualTo(failed.snapshot().id());
        assertThat(first.complete()).isFalse();
        // A partial archive already makes this obsolete snapshot ineligible for frozen retry.
        assertThat(repository.findRetryableSnapshot(version, StorySnapshotService.RunMode.INCREMENTAL,
                clock.instant(), Duration.ofMinutes(30)).orElseThrow().snapshot().id())
                .isEqualTo(latest.snapshot().id());
        for (int batch = 0; batch < 3; batch++) {
            var compacted = retention(1).compactBatch(version, clock.instant().plusSeconds(1));
            if (compacted.complete()) break;
        }
        assertThat(jdbc.queryForObject("SELECT completed_at IS NOT NULL FROM story_snapshot_retention WHERE snapshot_id = ?",
                Boolean.class, failed.snapshot().id())).isTrue();
        assertThat(retention(1).compactBatch(version, clock.instant().plusSeconds(1))).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Integer.class, failed.snapshot().id())).isZero();
        assertThat(jdbc.queryForList("""
                SELECT article_id FROM story_snapshot_statistics_members WHERE snapshot_id = ? ORDER BY article_id
                """, Long.class, failed.snapshot().id())).isEqualTo(frozenArticles);
        assertThat(jdbc.queryForMap("SELECT * FROM story_processing_runs WHERE id = ?", failed.run().id()))
                .isEqualTo(failedRun);
        assertThat(jdbc.queryForList("SELECT * FROM story_article_inputs ORDER BY id")).isEqualTo(inputRows);
        assertThat(jdbc.queryForList("SELECT row_to_json(artifact)::text FROM story_embedding_artifacts artifact ORDER BY id", String.class))
                .isEqualTo(artifactRows);
        assertThat(jdbc.queryForList("SELECT * FROM story_memberships ORDER BY id")).isEqualTo(memberships);
        assertThat(jdbc.queryForList("SELECT * FROM story_assignment_decisions ORDER BY id")).isEqualTo(assignments);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_statistics_members member
                JOIN story_processing_runs run ON run.snapshot_id = member.snapshot_id
                WHERE run.status = 'SUCCEEDED'
                """, Integer.class)).isEqualTo(3);
    }

    @Test
    void retentionKeepsRunningBackfillReprocessingAndSharedFailedSnapshotsEvenAfterANewerPublication() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        var repository = new StorySnapshotRepository(jdbc);
        for (var mode : List.of(StorySnapshotService.RunMode.BACKFILL, StorySnapshotService.RunMode.REPROCESSING)) {
            var failed = prepareRetentionWork(mode);
            repository.failRun(failed.run(), 1, clock.instant());
            advance(Duration.ofMinutes(1));
        }
        var shared = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        repository.failRun(shared.run(), 1, clock.instant());
        var otherMode = prepareRetentionWork(StorySnapshotService.RunMode.BACKFILL);
        assertThat(otherMode.snapshot().id()).isEqualTo(shared.snapshot().id());
        repository.failRun(otherMode.run(), 1, clock.instant());
        advance(Duration.ofMinutes(1));
        var running = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        advance(Duration.ofMinutes(31));
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();

        assertThat(retention(10).compactBatch(versionId(VERSION_24_ELIGIBILITY), clock.instant().plusSeconds(1)))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM story_processing_runs WHERE id = ?",
                String.class, running.run().id())).isEqualTo("RUNNING");
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void nativeCompactionStillFinishesBeyondSevenDaysAndKeepsProtectedPublications(boolean partiallyPrepared) {
        var failed=prepareSupersededFailedRetentionCandidate();
        long version=versionId(VERSION_24_ELIGIBILITY);
        jdbc.update("""
                INSERT INTO story_clustering_version_status_history
                  (clustering_version_id,previous_status,new_status,reason,changed_at)
                SELECT ?, 'ACTIVE','RETIRED','Protected release basis',published_at
                FROM story_publish_commits
                """,version);
        for(int publication=0;publication<3;publication++) {
            advance(Duration.ofMinutes(1));
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
        }
        List<Long> protectedSnapshots=jdbc.queryForList("SELECT snapshot_id FROM story_publish_commits ORDER BY id",Long.class);
        assertThat(protectedSnapshots).hasSize(4); // release basis plus the three most recent publications
        if(partiallyPrepared) {
            var prepared=retention(1).compactBatch(version,clock.instant().plusSeconds(1));
            assertThat(prepared.snapshotId()).isEqualTo(failed.snapshot().id());
            assertThat(prepared.removedMembers()).isZero();
            assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(failed.snapshot().id())).isFalse();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_retention_preparation WHERE snapshot_id=?",
                    Integer.class,failed.snapshot().id())).isOne();
        }
        advance(Duration.ofDays(8));
        assertThat(failed.snapshot().watermark()).isBefore(clock.instant().minus(Duration.ofDays(7)));
        StorySnapshotRetention.Batch completed=null;
        for(int attempt=0;attempt<20;attempt++) {
            var batch=retention(1).compactBatch(version,clock.instant().plusSeconds(1));
            assertThat(batch).isNotNull();
            assertThat(batch.snapshotId()).isEqualTo(failed.snapshot().id());
            if(batch.complete()) { completed=batch; break; }
        }
        assertThat(completed).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id=?",
                Integer.class,failed.snapshot().id())).isZero();
        assertThat(jdbc.queryForObject("SELECT cardinality(article_id_deltas) FROM story_snapshot_retention WHERE snapshot_id=?",
                Integer.class,failed.snapshot().id())).isEqualTo(2);
        for(long protectedSnapshot:protectedSnapshots) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id=?",
                    Integer.class,protectedSnapshot)).isEqualTo(3);
            assertThat(new StorySnapshotRepository(jdbc).isCompacted(protectedSnapshot)).isFalse();
        }
        assertThat(retention(1).compactBatch(version,clock.instant().plusSeconds(1))).isNull();
    }

    @Test
    void legacyArticleSetBackfillResumesACommittedPageBeyondSevenDays() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY,"a",vector(1,0),effectiveAt,null);
        insertReadyInput(VERSION_24_ELIGIBILITY,"b",vector(0,1),effectiveAt,null);
        long version=versionId(VERSION_24_ELIGIBILITY);
        OffsetDateTime old=OffsetDateTime.now(ZoneOffset.UTC).minusDays(8);
        long snapshot=jdbc.queryForObject("""
                INSERT INTO story_snapshots(clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at)
                VALUES(?,?,?,?,?) RETURNING id
                """,Long.class,version,"d".repeat(64),old,"e".repeat(64),old);
        jdbc.update("""
                INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,
                  article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
                SELECT ?,input.clustering_version_id,input.id,input.article_ref,input.article_input_fingerprint,
                  input.embedding_artifact_id,artifact.vector_hash,input.normalized_title
                FROM story_article_inputs input JOIN story_embedding_artifacts artifact ON artifact.id=input.embedding_artifact_id
                WHERE input.clustering_version_id=?
                """,snapshot,version);
        jdbc.update("""
                INSERT INTO story_processing_runs(run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,
                  started_at,completed_at)
                VALUES(?,?,?,'INCREMENTAL','SUCCEEDED',1,?,?)
                ""","f".repeat(64),version,snapshot,old,old);
        var manager=new DataSourceTransactionManager(dataSource);
        var sets=new SnapshotArticleSets(jdbc);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            new StorySnapshotRepository(jdbc).lockVersion(version);
            assertThat(sets.prepareBatch(snapshot,1)).isFalse();
        });
        assertThat(sets.isComplete(snapshot)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_article_set_chunks WHERE snapshot_id=?",
                Integer.class,snapshot)).isOne();
        new SnapshotArticleSetBackfill(jdbc,manager).prepareLegacySets();
        assertThat(sets.isComplete(snapshot)).isTrue();
        assertThat(sets.articleIdDeltas(snapshot)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id=?",
                Integer.class,snapshot)).isEqualTo(2);
    }

    @Test
    void retentionProcessesOldestFailureWhileNewPublicationsContinue() {
        var failed = prepareSupersededFailedRetentionCandidate();
        long published = jdbc.queryForObject("SELECT snapshot_id FROM story_publish_commits", Long.class);
        for (int run = 0; run < 3; run++) {
            advance(Duration.ofMinutes(1));
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
        }
        // A later failed retry must not renew this snapshot's FIFO position.
        jdbc.update("UPDATE story_processing_runs SET started_at=?,completed_at=? WHERE id=?",
                java.sql.Timestamp.from(clock.instant()),java.sql.Timestamp.from(clock.instant()),failed.run().id());
        long version = versionId(VERSION_24_ELIGIBILITY);
        StorySnapshotRetention.Batch completed = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            // Every maintenance step competes with more eligible successful history.
            advance(Duration.ofMinutes(1));
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
            var batch = retention(1).compactBatch(version, clock.instant().plusSeconds(1));
            assertThat(batch).isNotNull();
            assertThat(batch.snapshotId()).isEqualTo(failed.snapshot().id());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_retention WHERE snapshot_id=?",
                    Integer.class, published)).isZero();
            if (batch.complete()) {
                completed = batch;
                break;
            }
        }
        assertThat(completed).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id=?",
                Integer.class, failed.snapshot().id())).isZero();
        assertThat(firstCompaction(retention(1), version).snapshotId()).isEqualTo(published);
    }

    @Test
    void alreadyStartedPreparationKeepsPriorityOverAnOlderFailure() {
        var failed = prepareSupersededFailedRetentionCandidate();
        long published = jdbc.queryForObject("SELECT snapshot_id FROM story_publish_commits", Long.class);
        for (int run = 0; run < 3; run++) {
            advance(Duration.ofMinutes(1));
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
        }
        long version = versionId(VERSION_24_ELIGIBILITY);
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            new StorySnapshotRepository(jdbc).lockVersion(version);
            new StorySnapshotRetentionPreparation(jdbc).prepareBatch(published);
        });
        var chosen = retention(1).compactBatch(version, clock.instant().plusSeconds(1));
        assertThat(chosen).isNotNull();
        assertThat(chosen.snapshotId()).isEqualTo(published);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_retention_preparation WHERE snapshot_id=?",
                Integer.class, failed.snapshot().id())).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings={"PENDING","RUNNING"})
    void anotherLiveRetryOnTheFailedSnapshotPreventsNativeCompaction(String retryStatus) {
        var failed = prepareSupersededFailedRetentionCandidate();
        var repository = new StorySnapshotRepository(jdbc);
        var rules = repository.findActiveVersion().getFirst();
        var retry = new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            repository.lockVersion(rules.id());
            return repository.claimRun(rules, failed.snapshot(), StorySnapshotService.RunMode.BACKFILL,
                    StorySnapshotCanonicalizer.runKey(rules.key(), failed.snapshot().inputHash(),
                            StorySnapshotService.RunMode.BACKFILL, rules.pairRuleVersion()),
                    clock.instant(), Duration.ofMinutes(30)).orElseThrow();
        });
        assertThat(retry.id()).isNotEqualTo(failed.run().id());
        jdbc.update("UPDATE story_processing_runs SET status=? WHERE id=?",retryStatus,retry.id());
        assertThat(retention(10).compactBatch(rules.id(),clock.instant().plusSeconds(1))).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_retention",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_retention_preparation",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id=?",
                Integer.class,failed.snapshot().id())).isEqualTo(2);
    }

    @Test
    void frozenRetryAndRetentionUseTheSameVersionLock() throws Exception {
        var failed = prepareSupersededFailedRetentionCandidate();
        long version = versionId(VERSION_24_ELIGIBILITY);
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            var retryJdbc = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true));
            var retryRepository = new StorySnapshotRepository(retryJdbc);
            retryRepository.lockVersion(version);
            assertThat(retryRepository.findRetryableSnapshot(version, StorySnapshotService.RunMode.INCREMENTAL,
                    clock.instant(), Duration.ofMinutes(30)).orElseThrow().snapshot().id())
                    .isEqualTo(failed.snapshot().id());
            assertThatThrownBy(() -> retention(1).compactBatch(version, clock.instant().plusSeconds(1)))
                    .isInstanceOf(org.springframework.dao.CannotAcquireLockException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention", Integer.class)).isZero();
            connection.rollback();
        }
        assertThat(retention(1).compactBatch(version, clock.instant().plusSeconds(1)).snapshotId())
                .isEqualTo(failed.snapshot().id());
    }

    @Test
    void firstDeletionTimeoutRollsBackTheArchiveMarkerButKeepsCommittedPreparation() {
        var failed = prepareSupersededFailedRetentionCandidate();
        long version = versionId(VERSION_24_ELIGIBILITY);
        assertThat(prepareRetentionArchive(version)).isEqualTo(failed.snapshot().id());
        jdbc.execute("""
                CREATE FUNCTION pause_retention_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_sleep(1); RETURN OLD; END; $$
                """);
        jdbc.execute("""
                CREATE TRIGGER pause_retention_delete BEFORE DELETE ON story_snapshot_members
                FOR EACH ROW EXECUTE FUNCTION pause_retention_delete()
                """);
        var interrupted = new StorySnapshotRetention(jdbc, new DataSourceTransactionManager(dataSource),
                Duration.ZERO, 1, 8, Duration.ofMillis(100), Duration.ofMillis(50), Duration.ofSeconds(3));
        assertThatThrownBy(() -> interrupted.compactBatch(version, clock.instant().plusSeconds(1)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("statement timeout");
        assertThat(new StorySnapshotRepository(jdbc).isCompacted(failed.snapshot().id())).isFalse();
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(failed.snapshot().id())).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Integer.class, failed.snapshot().id())).isEqualTo(2);
        assertVersionLockAvailable(version);
        jdbc.execute("DROP TRIGGER pause_retention_delete ON story_snapshot_members");
        assertThat(firstCompaction(retention(1), version).removedMembers()).isOne();
    }

    @Test
    void laterPairBatchReleasesLowerInputAfterHigherMemberWasRemoved() {
        activateIncrementalVersion();
        for (String key : List.of("a", "b", "c", "d")) {
            insertReadyInput(VERSION_24_ELIGIBILITY, key, vector(1, 0), effectiveAt, null);
        }
        var repo = new StorySnapshotRepository(jdbc);
        var version = repo.findActiveVersion().getFirst();
        long low = currentInput(version.key(), "a");
        long assigned = currentInput(version.key(), "b");
        long kept = currentInput(version.key(), "c");
        long high = currentInput(version.key(), "d");
        jdbc.update("UPDATE story_article_inputs SET embedding_status='PENDING' WHERE id=?", high);
        long snapshot = 0;
        for (int i = 0; i < 4; i++) {
            var work = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
            var time = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            if (i == 0) {
                snapshot = work.snapshot().id();
                var search = StorySnapshotService.search(version, repo.loadSnapshotInputs(snapshot));
                assertThat(search.decisions()).hasSize(3);
                for (var pair : search.decisions()) {
                    String hash = StorySnapshotCanonicalizer.decisionHash(work.snapshot(), pair.left(),
                            pair.right(), pair, version.pairRuleVersion());
                    repo.insertDecision(version, work.snapshot(), work.run(), pair, hash, clock.instant());
                }
                jdbc.update("""
                        INSERT INTO story_assignment_decisions(decision_hash, clustering_version_id, run_id,
                            snapshot_id, article_input_id, article_ref, article_input_fingerprint, result,
                            assignment_reason, component_rule_version, best_comparison_article_ref, created_at)
                        SELECT article_ref, clustering_version_id, ?, snapshot_id, article_input_id, article_ref,
                            article_input_fingerprint, 'UNASSIGNED', 'fixture', 'fixture', ?, ?
                        FROM story_snapshot_members WHERE snapshot_id=? AND article_input_id=?
                        """, work.run().id(), ref("c"), time, snapshot, assigned);
            }
            jdbc.update("""
                    INSERT INTO story_publish_commits(publish_key, clustering_version_id, snapshot_id,
                        run_id, fencing_token, published_at) VALUES (repeat(?,64),?,?,?,?,?)
                    """, Integer.toString(i), version.id(), work.snapshot().id(), work.run().id(),
                    work.run().fencingToken(), time);
            repo.completeRun(work.run(), 4, i == 0 ? 1 : 0, 0, i == 0 ? 3 : 0, clock.instant());
            advance(Duration.ofMinutes(1));
        }
        String members = "SELECT article_input_id FROM story_snapshot_members WHERE snapshot_id=? ORDER BY 1";
        String stats = "SELECT article_id FROM story_snapshot_statistics_members WHERE snapshot_id=? ORDER BY 1";
        var original = jdbc.queryForList(stats, Long.class, snapshot);
        assertThat(original).hasSize(4);
        assertThat(jdbc.queryForList(members, Long.class, snapshot)).containsExactly(low, assigned, kept, high);
        assertThat(prepareRetentionArchive(version.id())).isEqualTo(snapshot);
        var cleanup = retention(1);
        Instant cutoff = clock.instant().plusSeconds(1);
        var first = cleanup.compactBatch(version.id(), cutoff);
        assertThat(first.removedPairs()).isOne();
        assertThat(first.removedMembers()).isOne();
        assertThat(first.complete()).isFalse();
        assertThat(jdbc.queryForList(members, Long.class, snapshot)).containsExactly(low, assigned, kept);
        assertThat(jdbc.queryForList(stats, Long.class, snapshot)).isEqualTo(original);
        var second = cleanup.compactBatch(version.id(), cutoff);
        assertThat(second.removedPairs()).isOne();
        assertThat(second.removedMembers()).isOne();
        assertThat(second.complete()).isFalse();
        assertThat(jdbc.queryForList(members, Long.class, snapshot)).containsExactly(assigned, kept);
        assertThat(cleanup.compactBatch(version.id(), cutoff).complete()).isTrue();
        assertThat(cleanup.compactBatch(version.id(), cutoff)).isNull();
        assertThat(jdbc.queryForList(members, Long.class, snapshot)).containsExactly(assigned, kept);
        assertThat(jdbc.queryForList(stats, Long.class, snapshot)).isEqualTo(original);
        assertThat(jdbc.queryForList("SELECT article_input_id FROM story_assignment_decisions", Long.class))
                .containsExactly(assigned);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM story_pair_decisions WHERE snapshot_id=?
                  AND left_article_input_id=? AND right_article_input_id=?
                """, Integer.class, snapshot, assigned, kept)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshot_members WHERE snapshot_id<>?",
                Integer.class, snapshot)).isEqualTo(12);
    }

    @Test
    void secondMemberChunkFailureRollsBackTheWholeBatchAndRetryKeepsTheAggregateLimit() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        long version = versionId(VERSION_24_ELIGIBILITY);
        var timestamp = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO articles(canonical_url, url_hash, domain, first_seen_at, created_at, updated_at)
                SELECT 'https://chunks.example/' || n, repeat(md5('chunk:' || n), 2),
                       'chunks.example', ?, ?, ? FROM generate_series(1, 5005) n
                """, timestamp, timestamp, timestamp);
        jdbc.update("""
                INSERT INTO story_article_inputs(clustering_version_id, article_id, article_ref,
                    effective_at, effective_at_source, title_usability, article_input_fingerprint,
                    embedding_status, current_marker, created_at)
                SELECT ?, article.id, article.url_hash, ?, 'FIRST_SEEN_AT', 'TITLE_MISSING',
                       repeat(md5('chunk-input:' || n), 2), 'NOT_REQUIRED', 1, ?
                FROM generate_series(1, 5005) n
                JOIN articles article ON article.url_hash = repeat(md5('chunk:' || n), 2)
                """, version, timestamp, timestamp);
        var failed = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        long snapshot = failed.snapshot().id();
        new StorySnapshotRepository(jdbc).failRun(failed.run(), 1, clock.instant());
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(1, 0), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        long otherMembers = jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id <> ?",
                Long.class, snapshot);
        assertThat(prepareRetentionArchive(version)).isEqualTo(snapshot);
        jdbc.execute("CREATE SEQUENCE member_delete_statement_attempts");
        jdbc.execute("""
                CREATE FUNCTION fail_second_member_chunk() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF nextval('member_delete_statement_attempts') = 2 THEN
                        RAISE EXCEPTION 'Injected failure in second member chunk';
                    END IF;
                    RETURN NULL;
                END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER fail_second_member_chunk BEFORE DELETE ON story_snapshot_members
                FOR EACH STATEMENT EXECUTE FUNCTION fail_second_member_chunk()
                """);
        assertThatThrownBy(() -> retention(5000).compactBatch(version, clock.instant().plusSeconds(1)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("Injected failure in second member chunk");
        // Sequence changes survive rollback, proving that the first DELETE actually preceded the failure.
        assertThat(jdbc.queryForObject("SELECT last_value FROM member_delete_statement_attempts", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Long.class, snapshot)).isEqualTo(5007);
        assertThat(new StorySnapshotRepository(jdbc).isCompacted(snapshot)).isFalse();
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(snapshot)).isTrue();
        assertThat(new SnapshotArticleSets(jdbc).isComplete(snapshot)).isTrue();
        assertVersionLockAvailable(version);
        jdbc.execute("DROP TRIGGER fail_second_member_chunk ON story_snapshot_members");
        var first = retention(5000).compactBatch(version, clock.instant().plusSeconds(1));
        assertThat(first.removedMembers()).isEqualTo(5000);
        assertThat(first.complete()).isFalse();
        var last = retention(5000).compactBatch(version, clock.instant().plusSeconds(1));
        assertThat(last.removedMembers()).isEqualTo(7);
        assertThat(last.complete()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Long.class, snapshot)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id <> ?",
                Long.class, snapshot)).isEqualTo(otherMembers);
    }

    @Test
    void existingPartialArchiveContinuesWithoutNewPreparation() {
        var failed = prepareSupersededFailedRetentionCandidate();
        long version = versionId(VERSION_24_ELIGIBILITY);
        var articles = jdbc.queryForList("""
                SELECT input.article_id FROM story_snapshot_members member
                JOIN story_article_inputs input ON input.id = member.article_input_id
                WHERE member.snapshot_id = ? ORDER BY input.article_id
                """, Long.class, failed.snapshot().id());
        jdbc.update("""
                INSERT INTO story_snapshot_retention(snapshot_id, article_id_deltas, kept_pair_ids)
                VALUES (?, ARRAY[?, ?]::BIGINT[], '{}'::BIGINT[])
                """, failed.snapshot().id(), articles.getFirst(), articles.getLast() - articles.getFirst());
        StorySnapshotRetention.Batch batch = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            batch = retention(1).compactBatch(version, clock.instant().plusSeconds(1));
            assertThat(batch.snapshotId()).isEqualTo(failed.snapshot().id());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention_preparation", Integer.class)).isZero();
        }
        assertThat(batch.complete()).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT article_id FROM story_snapshot_statistics_members WHERE snapshot_id = ? ORDER BY article_id
                """, Long.class, failed.snapshot().id())).isEqualTo(articles);
    }

    @Test
    void retentionCheckpointsAssignmentsWithoutPairEvidenceBeforePublishingAnArchive() {
        activateIncrementalVersion();
        for (int input = 0; input < 257; input++) {
            insertReadyInput(VERSION_24_ELIGIBILITY, String.valueOf((char) (0x100 + input)), vector(1, 0),
                    effectiveAt.minus(Duration.ofHours(25L * input)), null);
        }
        for (int run = 0; run < 4; run++) {
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
            advance(Duration.ofMinutes(1));
        }
        long snapshot = jdbc.queryForObject("SELECT MIN(id) FROM story_snapshots", Long.class);
        long version = versionId(VERSION_24_ELIGIBILITY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_assignment_decisions WHERE snapshot_id = ?",
                Integer.class, snapshot)).isEqualTo(257);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_pair_decisions WHERE snapshot_id = ?",
                Integer.class, snapshot)).isZero();
        long checkpoint = 0;
        for (int batch = 0; batch < 10 && checkpoint == 0; batch++) {
            var prepared = retention(1).compactBatch(version, clock.instant().plusSeconds(1));
            assertThat(prepared.removedMembers()).isZero();
            checkpoint = jdbc.queryForObject("""
                    SELECT last_assignment_id FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                    """, Long.class, snapshot);
        }
        assertThat(checkpoint).isEqualTo(jdbc.queryForList("""
                SELECT id FROM story_assignment_decisions WHERE snapshot_id = ? ORDER BY id LIMIT 256
                """, Long.class, snapshot).getLast());
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(snapshot)).isFalse();
        assertThat(new StorySnapshotRepository(jdbc).isCompacted(snapshot)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Integer.class, snapshot)).isEqualTo(257);
        jdbc.execute("""
                CREATE FUNCTION pause_retention_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_sleep(1); RETURN NEW; END; $$
                """);
        jdbc.execute("""
                CREATE TRIGGER pause_retention_checkpoint BEFORE UPDATE ON story_snapshot_retention_preparation
                FOR EACH ROW WHEN (NEW.last_assignment_id > OLD.last_assignment_id)
                EXECUTE FUNCTION pause_retention_checkpoint()
                """);
        var interrupted = new StorySnapshotRetention(jdbc, new DataSourceTransactionManager(dataSource),
                Duration.ZERO, 1, 8, Duration.ofMillis(100), Duration.ofMillis(50), Duration.ofSeconds(3));
        assertThatThrownBy(() -> interrupted.compactBatch(version, clock.instant().plusSeconds(1)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("statement timeout");
        assertThat(jdbc.queryForObject("""
                SELECT last_assignment_id FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                """, Long.class, snapshot)).isEqualTo(checkpoint);
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(snapshot)).isFalse();
        assertVersionLockAvailable(version);
        jdbc.execute("DROP TRIGGER pause_retention_checkpoint ON story_snapshot_retention_preparation");
        // A fresh worker resumes from the committed assignment checkpoint, even with no kept pairs.
        assertThat(retention(1).compactBatch(version, clock.instant().plusSeconds(1)).removedMembers()).isZero();
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(snapshot)).isTrue();
        assertThat(new StorySnapshotRepository(jdbc).isCompacted(snapshot)).isFalse();
        assertThat(firstCompaction(retention(1), version).complete()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention_preparation", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention_prepared_pairs", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_statistics_members WHERE snapshot_id = ?",
                Integer.class, snapshot)).isEqualTo(257);
    }

    @Test
    void retriedFailedRunRebuildsPreparedEvidenceWithoutBlockingFrozenRetryOrReplacingItsArticles() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, null);
        var repository = new StorySnapshotRepository(jdbc);
        var failed = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        repository.failRun(failed.run(), 1, clock.instant());
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(0, 1), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        long versionId = versionId(VERSION_24_ELIGIBILITY);
        assertThat(prepareRetentionArchive(versionId)).isEqualTo(failed.snapshot().id());
        String deltas = jdbc.queryForObject("""
                SELECT article_id_deltas::text FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                """, String.class, failed.snapshot().id());
        assertThat(repository.findRetryableSnapshot(versionId, StorySnapshotService.RunMode.INCREMENTAL,
                clock.instant(), Duration.ofMinutes(30)).orElseThrow().snapshot().id()).isEqualTo(failed.snapshot().id());
        var version = repository.findActiveVersion().getFirst();
        var retry = new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            repository.lockVersion(versionId);
            return repository.claimRun(version, failed.snapshot(), StorySnapshotService.RunMode.INCREMENTAL,
                    StorySnapshotCanonicalizer.runKey(version.key(), failed.snapshot().inputHash(),
                            StorySnapshotService.RunMode.INCREMENTAL, version.pairRuleVersion()),
                    clock.instant(), Duration.ofMinutes(30)).orElseThrow();
        });
        assertThat(retention(1).compactBatch(versionId, clock.instant().plusSeconds(1))).isNull();
        var comparison = StorySnapshotService.search(version, repository.loadSnapshotInputs(failed.snapshot().id()))
                .decisions().getFirst();
        repository.insertDecision(version, failed.snapshot(), retry, comparison,
                StorySnapshotCanonicalizer.decisionHash(failed.snapshot(), comparison.left(), comparison.right(),
                        comparison, version.pairRuleVersion()), clock.instant());
        jdbc.update("""
                INSERT INTO story_assignment_decisions (decision_hash, clustering_version_id, run_id, snapshot_id,
                    article_input_id, article_ref, article_input_fingerprint, result, assignment_reason,
                    component_rule_version, best_comparison_article_ref, best_cosine_similarity, created_at)
                SELECT ?, ?, ?, ?, id, article_ref, article_input_fingerprint,
                    'UNASSIGNED', 'TEST', 'test-component-rule', ?, 1, ?
                FROM story_article_inputs WHERE article_ref = ?
                """, "d".repeat(64), versionId, retry.id(), failed.snapshot().id(), ref("b"),
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), ref("a"));
        repository.failRun(retry, 1, clock.instant());
        var reset = retention(1).compactBatch(versionId, clock.instant().plusSeconds(1));
        assertThat(reset.removedMembers()).isZero();
        assertThat(new StorySnapshotRetentionPreparation(jdbc).isComplete(failed.snapshot().id())).isFalse();
        assertThat(repository.isCompacted(failed.snapshot().id())).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT article_id_deltas::text FROM story_snapshot_retention_preparation WHERE snapshot_id = ?
                """, String.class, failed.snapshot().id())).isEqualTo(deltas);
        assertThat(prepareRetentionArchive(versionId)).isEqualTo(failed.snapshot().id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_retention_prepared_pairs WHERE snapshot_id = ?",
                Integer.class, failed.snapshot().id())).isOne();
        assertThat(firstCompaction(retention(1), versionId).complete()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_pair_decisions WHERE snapshot_id = ?",
                Integer.class, failed.snapshot().id())).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?",
                Integer.class, failed.snapshot().id())).isEqualTo(2);
    }

    private Work prepareSupersededFailedRetentionCandidate() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        var failed = prepareRetentionWork(StorySnapshotService.RunMode.INCREMENTAL);
        new StorySnapshotRepository(jdbc).failRun(failed.run(), 1, clock.instant());
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(1, 0), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        return failed;
    }

    private Work prepareRetentionWork(StorySnapshotService.RunMode mode) {
        var repository = new StorySnapshotRepository(jdbc);
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            var version = repository.findActiveVersion().getFirst();
            repository.lockVersion(version.id());
            var inputs = repository.findSnapshotInputs(version.id(), clock.instant());
            String hash = StorySnapshotCanonicalizer.snapshotInputHash(version.key(), clock.instant(), inputs);
            var snapshot = repository.ensureSnapshot(version, clock.instant(),
                    StorySnapshotCanonicalizer.snapshotKey(version.key(), clock.instant(), hash),
                    hash, inputs, clock.instant());
            String key = StorySnapshotCanonicalizer.runKey(version.key(), hash, mode, version.pairRuleVersion());
            var run = repository.claimRun(version, snapshot, mode, key, clock.instant(), Duration.ofMinutes(30))
                    .orElseThrow();
            return new Work(snapshot, run);
        });
    }

    private long prepareRetentionCandidate() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, null);
        for (int index = 0; index < 4; index++) {
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
            advance(Duration.ofMinutes(1));
        }
        return versionId(VERSION_24_ELIGIBILITY);
    }

    private StorySnapshotRetention retention(int batchSize) {
        return new StorySnapshotRetention(jdbc, new DataSourceTransactionManager(dataSource),
                Duration.ZERO, batchSize, 8, Duration.ofSeconds(2), Duration.ofMillis(250), Duration.ofSeconds(5));
    }

    private StorySnapshotRetention.Batch firstCompaction(StorySnapshotRetention retention, long version) {
        for (int attempt = 0; attempt < 100; attempt++) {
            var batch = retention.compactBatch(version, clock.instant().plusSeconds(1));
            assertThat(batch).isNotNull();
            if (new StorySnapshotRepository(jdbc).isCompacted(batch.snapshotId())) return batch;
            assertThat(batch.removedPairs()).isZero();
            assertThat(batch.removedMembers()).isZero();
            assertThat(batch.complete()).isFalse();
        }
        throw new AssertionError("Preparation did not reach the first committed compaction");
    }

    private long prepareRetentionArchive(long version) {
        for (int attempt = 0; attempt < 100; attempt++) {
            var batch = retention(1).compactBatch(version, clock.instant().plusSeconds(1));
            assertThat(batch).isNotNull();
            assertThat(batch.removedPairs()).isZero();
            assertThat(batch.removedMembers()).isZero();
            assertThat(new StorySnapshotRepository(jdbc).isCompacted(batch.snapshotId())).isFalse();
            if (new StorySnapshotRetentionPreparation(jdbc).isComplete(batch.snapshotId())) return batch.snapshotId();
        }
        throw new AssertionError("Preparation did not complete");
    }

    private void assertVersionLockAvailable(long version) {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status ->
                assertThat(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, version)).isTrue());
    }

    @Test
    void incrementalExtensionKeepsAnExistingMemberWhileItsReplacementEmbeddingIsPending() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        UUID originalStory = story("a");
        var previousMembership = jdbc.queryForMap("""
                SELECT * FROM story_memberships WHERE article_ref = ? AND current_marker = 1
                """, ref("b"));

        advance(Duration.ofMinutes(5));
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), currentInput(VERSION_24_ELIGIBILITY, "b"));
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, "pending-replacement");
        jdbc.update("UPDATE story_article_inputs SET embedding_status = 'PENDING' WHERE id = ?",
                currentInput(VERSION_24_ELIGIBILITY, "b"));
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(1, 0), effectiveAt, null);

        assertThat(service().processIncremental(1).succeededVersions()).isOne();

        assertThat(story("a")).isEqualTo(originalStory);
        assertThat(story("b")).isEqualTo(originalStory);
        assertThat(story("c")).isEqualTo(originalStory);
        assertThat(jdbc.queryForMap("""
                SELECT * FROM story_memberships WHERE article_ref = ? AND current_marker = 1
                """, ref("b"))).isEqualTo(previousMembership);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_assignment_decisions
                WHERE article_ref = ? AND run_id = (SELECT MAX(id) FROM story_processing_runs)
                """, Integer.class, ref("b"))).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1
                """, Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM (SELECT article_ref FROM story_memberships
                    WHERE current_marker = 1 GROUP BY article_ref HAVING COUNT(*) > 1) duplicates
                """, Integer.class)).isZero();
    }

    @Test
    void selectiveVectorsCoverHistoricalWindowUnionAndCompleteSourceAndTargetGroups() {
        activateIncrementalVersion();
        Instant historical = effectiveAt.minus(Duration.ofDays(100));
        Instant laterHistorical = effectiveAt.minus(Duration.ofDays(4));
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), historical, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), historical.minus(Duration.ofHours(24)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(1, 0), historical.plus(Duration.ofHours(24)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "d", vector(0, 1), historical.minus(Duration.ofHours(80)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "e", vector(1, 0), historical.plus(Duration.ofHours(60)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "f", vector(1, 0), historical.plus(Duration.ofDays(5)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "g", vector(1, 0), laterHistorical, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "h", vector(1, 0), laterHistorical.minus(Duration.ofHours(24)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "i", vector(1, 0), laterHistorical.plus(Duration.ofHours(24)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "j", vector(1, 0), laterHistorical.plus(Duration.ofHours(24)).plusSeconds(1), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "k", vector(1, 0), effectiveAt, null);
        Work work = prepareWork();
        var repository = new StorySnapshotRepository(jdbc);
        var version = repository.findActiveVersion().getFirst();
        UUID source = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        var assignments = List.of(
                new StorySnapshotRepository.ExistingAssignment(ref("a"), source, ref("d")),
                new StorySnapshotRepository.ExistingAssignment(ref("d"), source, ref("d")),
                new StorySnapshotRepository.ExistingAssignment(ref("c"), target, ref("e")),
                new StorySnapshotRepository.ExistingAssignment(ref("e"), target, ref("e")),
                new StorySnapshotRepository.ExistingAssignment(ref("b"), UUID.randomUUID(), ref("b")),
                new StorySnapshotRepository.ExistingAssignment(ref("h"), UUID.randomUUID(), ref("h")),
                new StorySnapshotRepository.ExistingAssignment(ref("i"), UUID.randomUUID(), ref("i")));
        Set<String> changed = Set.of(ref("a"), ref("g"));
        // Frozen titles, rather than subsequently edited live input titles, govern coherence.
        jdbc.update("UPDATE story_article_inputs SET normalized_title = 'Changed after freeze' WHERE article_ref = ?", ref("c"));
        var full = repository.loadSnapshotInputs(work.snapshot().id());
        var selected = repository.loadIncrementalSnapshotInputs(work.snapshot().id(), changed, assignments, version.windowHours());

        assertThat(selected).usingRecursiveComparison().ignoringFields("vectorBytes", "decodedVector").isEqualTo(full);
        assertThat(StorySnapshotCanonicalizer.snapshotInputHash(version.key(), watermark, selected))
                .isEqualTo(work.snapshot().inputHash());
        assertThat(selected).filteredOn(input -> input.decodedVector() != null)
                .extracting(StorySnapshotRepository.SnapshotInput::articleRef)
                .containsExactlyInAnyOrder(ref("a"), ref("b"), ref("c"), ref("d"), ref("e"), ref("g"), ref("h"), ref("i"));
        assertThat(selected).allSatisfy(input -> assertThat(input.vectorBytes()).isNull());
        assertThat(selected).filteredOn(input -> input.articleRef().equals(ref("c")))
                .extracting(StorySnapshotRepository.SnapshotInput::normalizedTitle).containsExactly("Title c");
        assertSelectivePartitionMatchesReference(repository.loadPartitionRules(work.snapshot().id()), version,
                full, selected, changed, assignments);
    }

    @Test
    void selectiveVectorsKeepOffWindowMembersNeededToRejectTheBestCandidate() {
        jdbc.update("UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP WHERE version_key = ?",
                VERSION_24_COHERENT);
        insertReadyInput(VERSION_24_COHERENT, "a", vectorAtDegrees(0), effectiveAt.minus(Duration.ofHours(1)), null);
        insertReadyInput(VERSION_24_COHERENT, "b", vectorAtDegrees(40), effectiveAt, null);
        insertReadyInput(VERSION_24_COHERENT, "c", vectorAtDegrees(90), effectiveAt.plus(Duration.ofHours(24)), null);
        insertReadyInput(VERSION_24_COHERENT, "d", vectorAtDegrees(50), effectiveAt.plus(Duration.ofHours(24)), null);
        insertReadyInput(VERSION_24_COHERENT, "e", vectorAtDegrees(50), effectiveAt.minus(Duration.ofDays(5)), null);
        Work work = prepareWork();
        var repository = new StorySnapshotRepository(jdbc);
        var version = repository.findActiveVersion().getFirst();
        UUID firstStory = UUID.randomUUID();
        var assignments = List.of(
                new StorySnapshotRepository.ExistingAssignment(ref("a"), firstStory, ref("a")),
                new StorySnapshotRepository.ExistingAssignment(ref("b"), firstStory, ref("a")),
                new StorySnapshotRepository.ExistingAssignment(ref("c"), UUID.randomUUID(), ref("c")));
        Set<String> changed = Set.of(ref("d"));
        var full = repository.loadSnapshotInputs(work.snapshot().id());
        var selected = repository.loadIncrementalSnapshotInputs(work.snapshot().id(), changed, assignments, version.windowHours());
        var rules = repository.loadPartitionRules(work.snapshot().id());

        assertThat(selected).filteredOn(input -> input.decodedVector() != null)
                .extracting(StorySnapshotRepository.SnapshotInput::articleRef)
                .containsExactlyInAnyOrder(ref("a"), ref("b"), ref("c"), ref("d"));
        assertSelectivePartitionMatchesReference(rules, version, full, selected, changed, assignments);
        var partition = StoryPartitionService.incrementalPartition(rules, selected,
                new StoryIncrementalPairSearch(version, selected), changed, assignments);
        assertThat(partition.components()).hasSize(1);
        assertThat(partition.components().getFirst().members())
                .extracting(StoryPartitionService.MemberEvidence::articleRef).containsExactly(ref("c"), ref("d"));
    }

    @Test
    void incrementalSelectionMatchesReferenceForPendingAndUnusableReplacements() {
        activateIncrementalVersion();
        for (String suffix : List.of("a", "b", "c")) {
            insertReadyInput(VERSION_24_ELIGIBILITY, suffix, vector(1, 0), effectiveAt, null);
        }
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        UUID original = story("a");
        var previousUnusableMembership = jdbc.queryForMap(
                "SELECT * FROM story_memberships WHERE article_ref = ? AND current_marker = 1", ref("b"));
        advance(Duration.ofMinutes(5));
        makeMissing(VERSION_24_ELIGIBILITY, "b");
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), currentInput(VERSION_24_ELIGIBILITY, "c"));
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(1, 0), effectiveAt, "pending");
        jdbc.update("UPDATE story_article_inputs SET embedding_status = 'PENDING' WHERE id = ?",
                currentInput(VERSION_24_ELIGIBILITY, "c"));
        insertReadyInput(VERSION_24_ELIGIBILITY, "d", vector(1, 0), effectiveAt, null);

        assertIncrementalMatchesFullFrozenPartition();

        assertThat(story("c")).isEqualTo(original);
        assertThat(story("d")).isEqualTo(original);
        assertThat(jdbc.queryForMap(
                "SELECT * FROM story_memberships WHERE article_ref = ? AND current_marker = 1", ref("b")))
                .isEqualTo(previousUnusableMembership);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_assignment_decisions
                WHERE article_ref = ? AND run_id = (SELECT MAX(id) FROM story_processing_runs)
                """, Integer.class, ref("b"))).isZero();
        assertThat(service().processIncremental(1).reusedVersions()).isOne();
    }

    @Test
    void unchangedSnapshotKeepsAllMetadataWithoutLoadingAnyVectors() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt.minus(Duration.ofDays(100)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        var repository = new StorySnapshotRepository(jdbc);
        var version = repository.findActiveVersion().getFirst();
        advance(Duration.ofMinutes(5));
        Work work = prepareWork();
        Set<String> changed = repository.findChangedArticleRefs(work.snapshot().id());
        assertThat(changed).isEmpty();
        var assignments = repository.findExistingAssignments(version.id());
        var full = repository.loadSnapshotInputs(work.snapshot().id());
        var selected = repository.loadIncrementalSnapshotInputs(work.snapshot().id(), changed, assignments, version.windowHours());

        assertThat(selected).hasSize(2);
        assertThat(selected).usingRecursiveComparison().ignoringFields("vectorBytes", "decodedVector").isEqualTo(full);
        assertThat(selected).allSatisfy(input -> {
            assertThat(input.vectorBytes()).isNull();
            assertThat(input.decodedVector()).isNull();
        });
        assertSelectivePartitionMatchesReference(repository.loadPartitionRules(work.snapshot().id()), version,
                full, selected, changed, assignments);
    }

    @Test
    void incrementalWindowsMatchTheFullFrozenPartitionAndKeepRetriesIdempotent() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(0, 1), effectiveAt.minus(Duration.ofDays(4)), null);
        assertIncrementalMatchesFullFrozenPartition();
        for (String suffix : List.of("d", "e", "f")) {
            advance(Duration.ofMinutes(5));
            insertReadyInput(VERSION_24_ELIGIBILITY, suffix, vector(1, 0), effectiveAt, null);
            assertIncrementalMatchesFullFrozenPartition();
            assertThat(service().processIncremental(1).reusedVersions()).isOne();
        }
        advance(Duration.ofMinutes(5));
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), currentInput(VERSION_24_ELIGIBILITY, "a"));
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(0, 1), effectiveAt.minus(Duration.ofDays(4)), "corrected");
        assertIncrementalMatchesFullFrozenPartition();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM (SELECT article_ref FROM story_memberships
                    WHERE current_marker = 1 GROUP BY article_ref HAVING COUNT(*) > 1) duplicates
                """, Integer.class)).isZero();
    }

    @Test
    void closesOnlyStaleStoriesWithoutRecentMemberEvidenceOutsideThePublicationScope() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "c", vector(-1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "d", vector(0, -1), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        advance(Duration.ofDays(4));
        var now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("UPDATE story_article_inputs SET created_at = ? WHERE article_ref = ?", now, ref("b"));
        jdbc.update("UPDATE stories SET updated_at = ? WHERE id = ?", now, story("d"));
        var snapshot = jdbc.queryForObject("""
                SELECT id, clustering_version_id, snapshot_key, snapshot_input_hash FROM story_snapshots
                ORDER BY id DESC LIMIT 1
                """, (row, index) -> new StorySnapshotRepository.Snapshot(row.getLong("id"),
                row.getLong("clustering_version_id"), row.getString("snapshot_key"), clock.instant(),
                row.getString("snapshot_input_hash"), false));
        var run = jdbc.queryForObject("SELECT id, fencing_token FROM story_processing_runs ORDER BY id DESC LIMIT 1",
                (row, index) -> new StorySnapshotRepository.RunClaim(row.getLong("id"), row.getLong("fencing_token")));
        var counts = new java.util.HashMap<String, Long>();

        ReflectionTestUtils.invokeMethod(publisher(), "closeUnchangedStories", snapshot, run,
                clock.instant(), Set.of(story("c")), counts);

        assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, story("a")))
                .isEqualTo("CLOSED");
        for (String suffix : List.of("b", "c", "d")) {
            assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, story(suffix)))
                    .isEqualTo("ACTIVE");
        }
        assertThat(counts).containsEntry("closed", 1L);
    }

    @Test
    void incrementalNoOpDoesNotRewriteUnrelatedStoriesButStillClosesAndReopens() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt.minus(Duration.ofDays(5)), null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(0, 1), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        UUID oldStory = story("a");
        jdbc.execute("CREATE TABLE projection_writes (story_id UUID)");
        jdbc.execute("""
                CREATE FUNCTION record_projection_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO projection_writes VALUES (NEW.id); RETURN NEW; END $$
                """);
        jdbc.execute("CREATE TRIGGER projection_write AFTER UPDATE ON stories FOR EACH ROW EXECUTE FUNCTION record_projection_write()");
        advance(Duration.ofMinutes(5));
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM projection_writes", Integer.class)).isZero();
        advance(Duration.ofHours(73));
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, oldStory)).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT candidate_count FROM story_processing_runs ORDER BY id DESC LIMIT 1", Long.class)).isZero();
        advance(Duration.ofMinutes(5));
        insertReadyInput(VERSION_24_ELIGIBILITY, "d", vector(1, 0), effectiveAt.minus(Duration.ofDays(5)), null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(story("d")).isEqualTo(oldStory);
        assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, oldStory)).isEqualTo("ACTIVE");
    }

    @Test
    void incrementalRefreshesLateLocationAndConfidenceWithoutReassigningArticles() {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        UUID id = story("a");
        int decisions = jdbc.queryForObject("SELECT COUNT(*) FROM story_assignment_decisions", Integer.class);
        advance(Duration.ofMinutes(5));
        seedLocation("a", "Berlin", "GM", "GM16", 52.52, 13.405, 60);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT confidence FROM story_locations WHERE story_id = ?", Integer.class, id)).isEqualTo(60);
        advance(Duration.ofMinutes(5));
        jdbc.update("UPDATE gdelt_mentions SET confidence = 95");
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT confidence FROM story_locations WHERE story_id = ?", Integer.class, id)).isEqualTo(95);
        advance(Duration.ofMinutes(5));
        jdbc.update("DELETE FROM gdelt_mentions");
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_locations WHERE story_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_assignment_decisions", Integer.class)).isEqualTo(decisions);
    }

    @Test
    void incrementalPicksUpSourceTransactionThatCommitsAfterPublication() throws Exception {
        activateIncrementalVersion();
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24_ELIGIBILITY, "b", vector(1, 0), effectiveAt, null);
        seedLocation("b", "Berlin", "GM", "GM16", 52.52, 13.405, 60);
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        jdbc.update("UPDATE gdelt_mentions SET confidence = 60"); // A committed key now held by the writer.
        CountDownLatch updated = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        var writer = executor.submit(() -> new TransactionTemplate(new DataSourceTransactionManager(dataSource))
                .executeWithoutResult(status -> {
                    jdbc.update("UPDATE gdelt_mentions SET confidence = 95");
                    updated.countDown();
                    try {
                        if (!allowCommit.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Writer timed out");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(exception);
                    }
                }));
        try {
            assertThat(updated.await(5, TimeUnit.SECONDS)).isTrue();
            advance(Duration.ofMinutes(5));
            UUID previousStory = story("b");
            jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                    OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), currentInput(VERSION_24_ELIGIBILITY, "a"));
            insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(0, 1), effectiveAt, "correction");
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
            assertThat(story("b")).isNotEqualTo(previousStory);
            assertThat(jdbc.queryForObject("SELECT confidence FROM story_locations", Integer.class)).isEqualTo(60);
            allowCommit.countDown();
            writer.get(5, TimeUnit.SECONDS);
            advance(Duration.ofMinutes(5));
            assertThat(service().processIncremental(1).succeededVersions()).isOne();
            assertThat(jdbc.queryForObject("SELECT confidence FROM story_locations", Integer.class)).isEqualTo(95);
        } finally {
            allowCommit.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void activationRefreshesShadowProjectionsEvenAfterPreviousActiveConsumedTheSourceChange() {
        insertReadyInput(VERSION_24_ELIGIBILITY, "a", vector(1, 0), effectiveAt, null);
        seedLocation("a", "Berlin", "GM", "GM16", 52.52, 13.405, 60);
        assertThat(service().processBackfill(versionId(VERSION_24_ELIGIBILITY), watermark).succeededVersions()).isOne();
        jdbc.update("UPDATE gdelt_mentions SET confidence = 95");
        jdbc.update("DELETE FROM story_projection_dirty_sources");
        activateIncrementalVersion();
        advance(Duration.ofMinutes(5));
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT confidence FROM story_locations", Integer.class)).isEqualTo(95);
        assertThat(jdbc.queryForObject("SELECT candidate_count FROM story_processing_runs ORDER BY id DESC LIMIT 1", Long.class)).isZero();
    }

    private void activateIncrementalVersion() {
        jdbc.update("UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP WHERE version_key = ?",
                VERSION_24_ELIGIBILITY);
    }

    private void assertIncrementalMatchesFullFrozenPartition() {
        var repository = new StorySnapshotRepository(jdbc);
        var publisher = publisher();
        var version = repository.findActiveVersion().getFirst();
        var beforeStories = publisher.stories(version.id());
        var beforeMembers = publisher.memberships(version.id());
        var assignments = repository.findExistingAssignments(version.id());
        var changed = repository.findSnapshotInputs(version.id(), clock.instant()).stream()
                .filter(input -> input.embeddingArtifactId() != 0)
                .filter(input -> beforeMembers.stream().noneMatch(member -> member.ref().equals(input.articleRef())
                        && member.fingerprint().equals(input.articleInputFingerprint())))
                .map(StorySnapshotRepository.SnapshotInput::articleRef).collect(java.util.stream.Collectors.toSet());
        assertThat(service().processIncremental(1).succeededVersions()).isOne();
        long snapshotId = jdbc.queryForObject("SELECT MAX(id) FROM story_snapshots", Long.class);
        var inputs = repository.loadSnapshotInputs(snapshotId);
        var rules = repository.loadPartitionRules(snapshotId);
        var search = new StoryIncrementalPairSearch(version, inputs);
        var expected = StoryPartitionService.incrementalPartition(rules, inputs, search, changed, assignments);
        var selected = repository.loadIncrementalSnapshotInputs(snapshotId, changed, assignments, version.windowHours());
        assertThat(selected).usingRecursiveComparison().ignoringFields("vectorBytes", "decodedVector").isEqualTo(inputs);
        assertThat(StorySnapshotCanonicalizer.snapshotInputHash(version.key(), clock.instant(), selected))
                .isEqualTo(StorySnapshotCanonicalizer.snapshotInputHash(version.key(), clock.instant(), inputs));
        assertSelectivePartitionMatchesReference(rules, version, inputs, selected, changed, assignments);
        var indexes = new java.util.HashMap<String, Integer>();
        for (int index = 0; index < expected.components().size(); index++) {
            for (var member : expected.components().get(index).members()) indexes.put(member.articleRef(), index);
        }
        var identity = StoryIdentity.match(beforeStories, beforeMembers, indexes);
        String hash = jdbc.queryForObject("SELECT snapshot_input_hash FROM story_snapshots WHERE id = ?", String.class, snapshotId);
        for (int index = 0; index < expected.components().size(); index++) {
            var component = expected.components().get(index);
            var winner = StoryIdentity.winner(identity.nominees().getOrDefault(index, List.of()));
            UUID expectedId = winner == null ? UUID.nameUUIDFromBytes((version.id() + ":" + hash + ":"
                    + component.members().getFirst().articleRef()).getBytes(java.nio.charset.StandardCharsets.UTF_8)) : winner.id();
            for (var member : component.members()) {
                assertThat(jdbc.queryForObject("SELECT story_id FROM story_memberships WHERE article_ref = ? AND current_marker = 1",
                        UUID.class, member.articleRef())).isEqualTo(expectedId);
            }
            assertThat(jdbc.queryForObject("SELECT representative_article_ref FROM stories WHERE id = ?", String.class, expectedId))
                    .isEqualTo(component.medoidArticleRef());
        }
    }

    private void assertSelectivePartitionMatchesReference(
            StoryPartitionService.SnapshotRules rules,
            StorySnapshotRepository.ClusteringVersion version,
            List<StorySnapshotRepository.SnapshotInput> full,
            List<StorySnapshotRepository.SnapshotInput> selected,
            Set<String> changed,
            List<StorySnapshotRepository.ExistingAssignment> assignments
    ) {
        var referenceSearch = new StoryIncrementalPairSearch(version, full);
        var selectiveSearch = new StoryIncrementalPairSearch(version, selected);
        assertThat(StoryPartitionService.incrementalPartition(rules, selected, selectiveSearch, changed, assignments))
                .isEqualTo(StoryPartitionService.incrementalPartition(rules, full, referenceSearch, changed, assignments));
        assertThat(selectiveSearch.result()).usingRecursiveComparison()
                .ignoringFields("decisions.left.vectorBytes", "decisions.left.decodedVector",
                        "decisions.right.vectorBytes", "decisions.right.decodedVector")
                .isEqualTo(referenceSearch.result());
    }

    @Test
    void incrementalRunCanUseTheSecondBestCompatibleStory() {
        jdbc.update("""
                UPDATE story_clustering_versions SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
                WHERE version_key = ?
                """, VERSION_24_COHERENT);
        insertReadyInput(VERSION_24_COHERENT, "a", vectorAtDegrees(0), effectiveAt, null);
        insertReadyInput(VERSION_24_COHERENT, "b", vectorAtDegrees(40), effectiveAt, null);
        insertReadyInput(VERSION_24_COHERENT, "c", vectorAtDegrees(90), effectiveAt, null);
        StorySnapshotService service = service();

        assertThat(service.processBackfill(watermark, 1).succeededVersions()).isOne();
        UUID firstStory = story("a");
        UUID secondStory = story("c");
        assertThat(story("b")).isEqualTo(firstStory);
        assertThat(secondStory).isNotEqualTo(firstStory);

        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24_COHERENT, "d", vectorAtDegrees(50), effectiveAt, null);

        assertThat(service.processIncremental(1).succeededVersions()).isOne();
        assertThat(story("d")).isEqualTo(secondStory);
        assertThat(story("a")).isEqualTo(firstStory);
        assertThat(story("b")).isEqualTo(firstStory);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_pair_decisions
                WHERE run_id = (SELECT MAX(id) FROM story_processing_runs)
                  AND result = 'SAME_STORY'
                """, Integer.class)).isEqualTo(2);
    }

    @Test
    void hnswShadowKeepsOnlyTheCurrentWindowAndLeavesExactResultsAuthoritative() {
        insertReadyInput(VERSION_24, "x", vector(1, 0),
                watermark.minus(Duration.ofHours(24)).minusSeconds(1), null);
        insertReadyInput(VERSION_24, "a", vector(1, 0), watermark.minus(Duration.ofHours(1)), null);
        insertReadyInput(VERSION_24, "b", vector(0.8f, 0.6f), watermark, null);
        StorySnapshotService service = serviceWithHnsw();

        StorySnapshotService.ProcessingResult result = service.processBackfill(watermark, 1);

        assertThat(result.succeededVersions()).isOne();
        assertThat(jdbc.queryForList("""
                SELECT article_ref FROM story_hnsw_shadow_embeddings ORDER BY article_ref
                """, String.class)).containsExactly(ref("a"), ref("b"));
        assertThat(jdbc.queryForObject("""
                SELECT status FROM story_hnsw_shadow_runs
                """, String.class)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_pair_decisions WHERE result = 'SAME_STORY'
                """, Integer.class)).isEqualTo(2);
    }

    @Test
    void hnswFailureIsRecordedSeparatelyAndDoesNotFailExactProcessing() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(0.8f, 0.6f), effectiveAt, null);
        jdbc.execute("DROP TABLE story_hnsw_shadow_embeddings");

        StorySnapshotService.ProcessingResult result = serviceWithHnsw().processBackfill(watermark, 1);

        assertThat(result.succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT exact_error IS NULL AND hnsw_error IS NOT NULL
                FROM story_hnsw_shadow_runs
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_pair_decisions
                """, Integer.class)).isOne();
    }

    @Test
    void concurrentWorkersCreateOneSnapshotRunAndPairSet() throws Exception {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(0.8f, 0.6f), effectiveAt, null);
        StorySnapshotService first = service();
        StorySnapshotService second = service();
        CountDownLatch start = new CountDownLatch(1);
        Thread firstWorker = Thread.ofPlatform().start(
                () -> awaitAndRun(start, first));
        Thread secondWorker = Thread.ofPlatform().start(
                () -> awaitAndRun(start, second));

        start.countDown();
        firstWorker.join();
        secondWorker.join();

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshots", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshot_members", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_pair_decisions", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_publish_commits", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM stories", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1", Integer.class)).isEqualTo(2);
    }

    @Test
    void freshRunBlocksANewSnapshotButNewInputSupersedesAStaleRun() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(0.8f, 0.6f), effectiveAt, null);
        StorySnapshotRepository repository = new StorySnapshotRepository(jdbc);
        DataSourceTransactionManager transactionManager =
                new DataSourceTransactionManager(dataSource);
        StorySnapshotRepository.RunClaim originalClaim =
                new TransactionTemplate(transactionManager).execute(status -> {
                    StorySnapshotRepository.ClusteringVersion version =
                            repository.findProcessingVersions(1).getFirst();
                    repository.lockVersion(version.id());
                    List<StorySnapshotRepository.SnapshotInput> inputs =
                            repository.findSnapshotInputs(version.id(), watermark);
                    String inputHash = StorySnapshotCanonicalizer.snapshotInputHash(
                            version.key(), watermark, inputs);
                    String snapshotKey = StorySnapshotCanonicalizer.snapshotKey(
                            version.key(), watermark, inputHash);
                    StorySnapshotRepository.Snapshot snapshot =
                            repository.ensureSnapshot(version, watermark, snapshotKey,
                                    inputHash, inputs, clock.instant());
                    String runKey = StorySnapshotCanonicalizer.runKey(
                            version.key(), inputHash,
                            StorySnapshotService.RunMode.INCREMENTAL,
                            version.pairRuleVersion());
                    return repository.claimRun(version, snapshot,
                            StorySnapshotService.RunMode.INCREMENTAL, runKey,
                            clock.instant(), Duration.ofMinutes(30)).orElseThrow();
                });

        StorySnapshotService.ProcessingResult blocked = service().process(
                StorySnapshotService.RunMode.INCREMENTAL,
                watermark.plusSeconds(300), 1);

        assertThat(blocked.reusedVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshots", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM story_processing_runs", String.class))
                .isEqualTo("RUNNING");

        Clock afterTimeout = Clock.fixed(
                clock.instant().plus(Duration.ofMinutes(31)), ZoneOffset.UTC);
        insertReadyInput(VERSION_24, "c", vector(0, 1),
                effectiveAt.plus(Duration.ofMinutes(1)), null);
        StorySnapshotService.ProcessingResult resumed =
                service(afterTimeout).process(StorySnapshotService.RunMode.INCREMENTAL,
                        watermark.plusSeconds(600), 1);

        assertThat(resumed.succeededVersions()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_snapshots", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM story_processing_runs ORDER BY id DESC LIMIT 1", String.class))
                .isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject(
                "SELECT fencing_token FROM story_processing_runs WHERE id = ?", Long.class,
                originalClaim.id())).isEqualTo(originalClaim.fencingToken());
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1", Integer.class))
                .isEqualTo(3);
    }

    @Test
    void invalidVectorFailsOnlyItsVersionAndDoesNotReachSearch() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt,
                "corrupt-hash");
        insertReadyInput(VERSION_48, "b", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_48, "c", vector(0.8f, 0.6f), effectiveAt, null);

        StorySnapshotService.ProcessingResult result =
                service().processBackfill(watermark, 2);

        assertThat(result.failedVersions()).isOne();
        assertThat(result.succeededVersions()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT run.status
                FROM story_processing_runs run
                JOIN story_clustering_versions version
                  ON version.id = run.clustering_version_id
                WHERE version.version_key = ?
                """, String.class, VERSION_24)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("""
                SELECT run.status
                FROM story_processing_runs run
                JOIN story_clustering_versions version
                  ON version.id = run.clustering_version_id
                WHERE version.version_key = ?
                """, String.class, VERSION_48)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM story_pair_decisions decision
                JOIN story_clustering_versions version
                  ON version.id = decision.clustering_version_id
                WHERE version.version_key = ?
                """, Integer.class, VERSION_24)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM story_pair_decisions decision
                JOIN story_clustering_versions version
                  ON version.id = decision.clustering_version_id
                WHERE version.version_key = ?
                """, Integer.class, VERSION_48)).isOne();
    }

    @Test
    void preservesIdentityAcrossNoOpExtensionClosingAndReopening() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        publish();
        UUID id = story("a");
        assertThat(jdbc.queryForObject("SELECT member_count FROM stories WHERE id = ?", Integer.class, id))
                .isOne();
        assertThat(jdbc.queryForObject("SELECT representative_domain FROM stories WHERE id = ?", String.class, id))
                .isEqualTo("example.org");
        long membership = jdbc.queryForObject("SELECT id FROM story_memberships", Long.class);
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("a")).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT id FROM story_memberships", Long.class)).isEqualTo(membership);
        assertThat(jdbc.queryForObject("SELECT optimistic_version FROM stories", Long.class)).isZero();

        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("b")).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT member_count FROM stories WHERE id = ?", Integer.class, id))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT identity_anchor_article_ref FROM stories", String.class))
                .isEqualTo(ref("a"));
        advance(Duration.ofHours(73));
        publish();
        assertThat(jdbc.queryForObject("SELECT state FROM stories", String.class)).isEqualTo("CLOSED");
        insertReadyInput(VERSION_24, "c", vector(1, 0), effectiveAt, null);
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("c")).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT state FROM stories", String.class)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_clustering_versions WHERE status = 'ACTIVE'",
                Integer.class)).isZero();
    }

    @Test
    void materializesIndependentReportsWithoutCountingSyndicatedTitlesTwice() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "c", vector(1, 0), effectiveAt, null);
        jdbc.update("UPDATE articles SET domain = ? WHERE url_hash = ?", "publisher-a.example", ref("a"));
        jdbc.update("UPDATE articles SET domain = ? WHERE url_hash = ?", "publisher-b.example", ref("b"));
        jdbc.update("UPDATE articles SET domain = ? WHERE url_hash = ?", "publisher-c.example", ref("c"));
        jdbc.update("""
                UPDATE story_article_inputs syndicated
                SET normalized_title = original.normalized_title,
                    title_input_hash = original.title_input_hash,
                    embedding_artifact_id = original.embedding_artifact_id
                FROM story_article_inputs original
                WHERE syndicated.id = ? AND original.id = ?
                """, currentInput(VERSION_24, "b"), currentInput(VERSION_24, "a"));

        publish();

        UUID id = story("a");
        assertThat(jdbc.queryForObject("SELECT member_count FROM stories WHERE id = ?", Integer.class, id))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT source_count FROM stories WHERE id = ?", Integer.class, id))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject(
                "SELECT independent_report_count FROM stories WHERE id = ?", Integer.class, id))
                .isEqualTo(2);
    }

    @Test
    void mergesAndSplitsWithUnchangedNeighborFingerprintAndDeterministicSurvivor() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        publish();
        UUID oldest = story("a");
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24, "b", vector(0, 1), effectiveAt, null);
        publish();
        UUID second = story("b");
        assertThat(second).isNotEqualTo(oldest);
        // B keeps its fingerprint; A's correction makes the two stories merge.
        replace("a", vector(0, 1), "merge");
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("b")).isEqualTo(oldest);
        assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, second))
                .isEqualTo("SUPERSEDED");
        replace("a", vector(1, 0), "split");
        advance(Duration.ofMinutes(1));
        publish();
        UUID split = story("b");
        assertThat(story("a")).isEqualTo(oldest);
        assertThat(split).isNotIn(oldest, second);
        int memberships = jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships", Integer.class);
        assertThat(service().processBackfill(watermark, 1).reusedVersions()).isOne();
        assertThat(story("b")).isEqualTo(split);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships", Integer.class)).isEqualTo(memberships);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_assignment_decisions
                WHERE article_ref = ? AND result = 'ASSIGNED'
                """, Integer.class, ref("b"))).isEqualTo(3);
        // A retry of an already committed older snapshot must not restore its partition.
        jdbc.update("UPDATE story_processing_runs SET status = 'FAILED' WHERE id = (SELECT MIN(id) FROM story_processing_runs)");
        assertThat(service().processBackfill(watermark, 1).reusedVersions()).isOne();
        assertThat(story("b")).isEqualTo(split);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships", Integer.class)).isEqualTo(memberships);
    }

    @Test
    void missingAnchorUsesLargestOverlapAndThenEarliestComponent() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "c", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "d", vector(1, 0), effectiveAt, null);
        publish();
        UUID original = story("a");
        makeMissing(VERSION_24, "a");
        replace("b", vector(0, 1), "split");
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("c")).isEqualTo(original);
        assertThat(story("d")).isEqualTo(original);
        assertThat(story("b")).isNotEqualTo(original);
        replace("d", vector(-1, 0), "tie");
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("c")).isEqualTo(original);
        assertThat(story("d")).isNotEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT identity_anchor_article_ref FROM stories WHERE id = ?",
                String.class, original)).isEqualTo(ref("a"));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_memberships WHERE article_ref = ? AND current_marker = 1
                """, Integer.class, ref("a"))).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT assignment_reason FROM story_assignment_decisions
                WHERE article_ref = ? ORDER BY id DESC LIMIT 1
                """, String.class, ref("a"))).isEqualTo("TITLE_MISSING");
    }

    @Test
    void simultaneousMergeAndSplitNominatesEachOldIdOnlyOnce() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        publish();
        UUID oldest = story("a");
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24, "c", vector(0, 1), effectiveAt, null);
        insertReadyInput(VERSION_24, "d", vector(0, 1), effectiveAt, null);
        publish();
        UUID other = story("c");
        replace("c", vector(1, 0), "merge");
        replace("b", vector(0, 1), "split");
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("a")).isEqualTo(oldest);
        assertThat(story("c")).isEqualTo(oldest);
        assertThat(story("b")).isEqualTo(story("d")).isNotIn(oldest, other);
        assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, other))
                .isEqualTo("SUPERSEDED");
    }

    @Test
    void unavailableSnapshotStaysFrozenWhenEmbeddingBecomesReady() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        jdbc.update("UPDATE story_article_inputs SET embedding_status = 'PENDING'");
        Work work = prepareWork();
        jdbc.update("UPDATE story_article_inputs SET embedding_status = 'READY'");
        StoryPublisher publisher = publisher();
        StoryPublisher.Plan plan = publisher.prepare(work.snapshot());
        assertThat(plan.partition().components()).isEmpty();
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            publisher.publish(plan, work.run(), clock.instant(), Duration.ofMinutes(30));
            new StorySnapshotRepository(jdbc).completeRun(work.run(), 1, 0, 1, 0, clock.instant());
        });
        assertThat(jdbc.queryForObject("SELECT assignment_reason FROM story_assignment_decisions", String.class))
                .isEqualTo("EMBEDDING_NOT_READY");
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(story("a")).isNotNull();
        assertThat(publisher.prepare(work.snapshot()).partition().components()).isEmpty();
    }

    @Test
    void staleUnpublishedSnapshotCannotReplaceNewerPublishedState() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        Work old = prepareWork();
        new StorySnapshotRepository(jdbc).failRun(old.run(), 1, clock.instant());
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        publish(); // BACKFILL; old work is REPROCESSING and is not retried here.
        UUID id = story("b");
        assertThat(service().reprocess(watermark, 1).reusedVersions()).isOne();
        assertThat(story("b")).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT status FROM story_processing_runs WHERE id = ?",
                String.class, old.run().id())).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_publish_commits", Integer.class)).isOne();
    }

    @Test
    void expiredAndSupersededFencingTokensCannotPublishAndExpiryRollsBackAllWrites() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        seedLocation("a", "Berlin", "GM", "GM16", 52.52, 13.405, 100);
        Work work = prepareWork();
        StoryPublisher publisher = publisher();
        StoryPublisher.Plan plan = publisher.prepare(work.snapshot());
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        Instant expired = clock.instant().plus(Duration.ofMinutes(30));
        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                publisher.publish(plan, work.run(), expired, Duration.ofMinutes(30))))
                .hasMessageContaining("lease expired");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            publisher.publish(plan, work.run(), clock.instant(), Duration.ofMinutes(30));
            publisher.assertLease(work.snapshot().versionId(), work.run(), expired, Duration.ofMinutes(30));
        })).hasMessageContaining("lease expired");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stories", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_assignment_decisions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_publish_commits", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_locations", Integer.class)).isZero();
        jdbc.update("UPDATE story_processing_runs SET fencing_token = fencing_token + 1 WHERE id = ?", work.run().id());
        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                publisher.publish(plan, work.run(), clock.instant(), Duration.ofMinutes(30))))
                .hasMessageContaining("fencing token");
    }

    @Test
    void optimisticStoryConflictRejectsTheEntirePlan() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        publish();
        advance(Duration.ofMinutes(1));
        insertReadyInput(VERSION_24, "b", vector(1, 0), effectiveAt, null);
        Work work = prepareWork();
        StoryPublisher publisher = publisher();
        StoryPublisher.Plan plan = publisher.prepare(work.snapshot());
        jdbc.update("UPDATE stories SET optimistic_version = optimistic_version + 1");
        assertThatThrownBy(() -> new TransactionTemplate(new DataSourceTransactionManager(dataSource))
                .executeWithoutResult(status -> publisher.publish(plan, work.run(), clock.instant(), Duration.ofMinutes(30))))
                .hasMessageContaining("basis changed");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_publish_commits", Integer.class)).isOne();
    }

    @Test
    void publishesSuccessfulLegacyRunWithoutAnExistingCommit() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        Work work = prepareWork();
        new StorySnapshotRepository(jdbc).completeRun(work.run(), 1, 0, 1, 0, clock.instant());
        assertThat(service().reprocess(watermark, 1).succeededVersions()).isOne();
        assertThat(story("a")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_processing_runs", Integer.class)).isOne();
    }

    @Test
    void materializesLocationsOnPublishRetryAndRestartBackfill() throws Exception {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        seedLocation("a", "Berlin", "GM", "GM16", 52.52, 13.405, 100);

        publish();
        assertThat(jdbc.queryForObject("SELECT name FROM story_locations", String.class)).isEqualTo("Berlin");

        assertThat(service().processBackfill(watermark, 1).reusedVersions()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_locations", Integer.class)).isOne();

        jdbc.update("DELETE FROM story_locations");
        new StoryLocationBackfill(jdbc, new StorySnapshotRepository(jdbc),
                new StoryLocationMaterializer(jdbc),
                new DataSourceTransactionManager(dataSource)).run(null);

        assertThat(jdbc.queryForObject("SELECT name FROM story_locations", String.class)).isEqualTo("Berlin");
    }

    @Test
    void startupBackfillIgnoresRetiredVersions() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        seedLocation("a", "Berlin", "GM", "GM16", 52.52, 13.405, 100);
        publish();
        jdbc.update("UPDATE story_clustering_versions SET status = 'RETIRED' WHERE version_key = ?", VERSION_24);
        jdbc.update("DELETE FROM story_locations");

        new StoryLocationBackfill(jdbc, new StorySnapshotRepository(jdbc),
                new StoryLocationMaterializer(jdbc),
                new DataSourceTransactionManager(dataSource)).run(null);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_locations", Integer.class)).isZero();
    }

    @Test
    void startupBackfillCannotOverwriteLocationsFromAParallelPublish() throws Exception {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        seedLocation("a", "Berlin", "GM", "GM16", 52.52, 13.405, 100);
        publish();
        UUID storyId = story("a");
        long versionId = versionId(VERSION_24);

        replace("a", vector(1, 0), "changed");
        jdbc.update("""
                UPDATE gdelt_events SET action_geo_name = 'Hamburg', action_geo_adm1_code = 'GM04',
                    action_geo_latitude = 53.55, action_geo_longitude = 10.0
                WHERE article_id = (SELECT id FROM articles WHERE url_hash = ?)
                """, ref("a"));
        advance(Duration.ofMinutes(1));

        CountDownLatch backfillHasLock = new CountDownLatch(1);
        CountDownLatch continueBackfill = new CountDownLatch(1);
        StoryLocationMaterializer staleBackfill = new StoryLocationMaterializer(jdbc) {
            @Override
            void refresh(long refreshedVersionId) {
                if (refreshedVersionId != versionId) {
                    super.refresh(refreshedVersionId);
                    return;
                }
                backfillHasLock.countDown();
                try {
                    continueBackfill.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
                jdbc.update("DELETE FROM story_locations WHERE story_id = ?", storyId);
                jdbc.update("""
                        INSERT INTO story_locations VALUES
                          (?, 1, 'Berlin', 'GM', 'GM16', 52.52, 13.405,
                           'GDELT_EVENT_ACTION', 100, 1, 1)
                        """, storyId);
            }
        };
        StoryLocationBackfill backfill = new StoryLocationBackfill(jdbc,
                new StorySnapshotRepository(jdbc), staleBackfill,
                new DataSourceTransactionManager(dataSource));
        var executor = Executors.newFixedThreadPool(2);
        try {
            var backfillFuture = executor.submit(() -> backfill.run(null));
            assertThat(backfillHasLock.await(5, TimeUnit.SECONDS)).isTrue();
            var publishFuture = executor.submit(() -> service().processBackfill(watermark, 1));

            assertThatThrownBy(() -> publishFuture.get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            continueBackfill.countDown();
            backfillFuture.get(5, TimeUnit.SECONDS);
            assertThat(publishFuture.get(10, TimeUnit.SECONDS).succeededVersions()).isOne();
        } finally {
            continueBackfill.countDown();
            executor.shutdownNow();
        }

        assertThat(jdbc.queryForObject("SELECT name FROM story_locations", String.class)).isEqualTo("Hamburg");
    }

    @Test
    void futureTimeCorrectionEndsMembershipWithFrozenReason() {
        insertReadyInput(VERSION_24, "a", vector(1, 0), effectiveAt, null);
        publish();
        UUID id = story("a");
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), currentInput(VERSION_24, "a"));
        insertReadyInput(VERSION_24, "a", vector(1, 0), watermark.plus(Duration.ofDays(1)), "future");
        advance(Duration.ofMinutes(1));
        publish();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT state FROM stories WHERE id = ?", String.class, id))
                .isEqualTo("SUPERSEDED");
        assertThat(jdbc.queryForObject("""
                SELECT assignment_reason FROM story_assignment_decisions ORDER BY id DESC LIMIT 1
                """, String.class)).isEqualTo("AFTER_WATERMARK");
    }

    private void publish() {
        assertThat(service().processBackfill(watermark, 1).succeededVersions()).isOne();
    }

    private UUID story(String suffix) {
        return jdbc.queryForObject("SELECT story_id FROM story_memberships WHERE article_ref = ? AND current_marker = 1",
                UUID.class, ref(suffix));
    }

    private void advance(Duration duration) {
        clock = Clock.fixed(clock.instant().plus(duration), ZoneOffset.UTC);
        watermark = clock.instant();
    }

    private void replace(String suffix, byte[] vector, String variant) {
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), currentInput(VERSION_24, suffix));
        insertReadyInput(VERSION_24, suffix, vector, effectiveAt, variant);
    }

    private void makeMissing(String versionKey, String suffix) {
        long old = currentInput(versionKey, suffix);
        jdbc.update("UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), old);
        jdbc.update("""
                INSERT INTO story_article_inputs (clustering_version_id, article_id, article_ref, effective_at,
                    effective_at_source, title_usability, article_input_fingerprint, embedding_status, current_marker, created_at)
                SELECT clustering_version_id, article_id, article_ref, effective_at, effective_at_source,
                    'TITLE_MISSING', ?, 'NOT_REQUIRED', 1, ? FROM story_article_inputs WHERE id = ?
                """, "0".repeat(64), OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), old);
    }

    private StoryPublisher publisher() {
        return new StoryPublisher(jdbc, new StorySnapshotRepository(jdbc),
                new DataSourceTransactionManager(dataSource), new SimpleMeterRegistry(),
                new StoryLocationMaterializer(jdbc));
    }

    private Work prepareWork() {
        StorySnapshotRepository repository = new StorySnapshotRepository(jdbc);
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            var version = repository.findProcessingVersions(1).getFirst();
            repository.lockVersion(version.id());
            var inputs = repository.findSnapshotInputs(version.id(), watermark);
            String hash = StorySnapshotCanonicalizer.snapshotInputHash(version.key(), watermark, inputs);
            var snapshot = repository.ensureSnapshot(version, watermark,
                    StorySnapshotCanonicalizer.snapshotKey(version.key(), watermark, hash), hash, inputs, clock.instant());
            String key = StorySnapshotCanonicalizer.runKey(version.key(), hash,
                    StorySnapshotService.RunMode.REPROCESSING, version.pairRuleVersion());
            var run = repository.claimRun(version, snapshot, StorySnapshotService.RunMode.REPROCESSING,
                    key, clock.instant(), Duration.ofMinutes(30)).orElseThrow();
            return new Work(snapshot, run);
        });
    }

    private record Work(StorySnapshotRepository.Snapshot snapshot, StorySnapshotRepository.RunClaim run) { }

    private StorySnapshotService service() {
        return service(clock);
    }

    private StorySnapshotService service(Clock serviceClock) {
        StorySnapshotRepository repository = new StorySnapshotRepository(jdbc);
        return new StorySnapshotService(
                repository,
                new DataSourceTransactionManager(dataSource),
                serviceClock,
                Duration.ofMinutes(30),
                new StorySnapshotMetrics(new SimpleMeterRegistry()),
                new StoryPublisher(jdbc, repository, new DataSourceTransactionManager(dataSource),
                        new SimpleMeterRegistry(), new StoryLocationMaterializer(jdbc)));
    }

    private StorySnapshotService serviceWithHnsw() {
        StorySnapshotService service = service();
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        ReflectionTestUtils.setField(service, "hnswShadow",
                new StoryHnswShadowService(jdbc, transactionManager, clock));
        return service;
    }

    private void awaitAndRun(
            CountDownLatch start,
            StorySnapshotService service
    ) {
        try {
            start.await();
            service.processBackfill(watermark, 1);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void insertReadyInput(
            String versionKey,
            String suffix,
            byte[] bytes,
            Instant inputEffectiveAt,
            String variant
    ) {
        String articleRef = ref(suffix);
        Long articleId = jdbc.query("""
                SELECT id FROM articles WHERE url_hash = ?
                """, (resultSet, rowNum) -> resultSet.getLong(1), articleRef)
                .stream().findFirst().orElse(null);
        if (articleId == null) {
            jdbc.update("""
                    INSERT INTO articles (
                        canonical_url, url_hash, domain, first_seen_at, created_at, updated_at
                    ) VALUES (?, ?, 'example.org', ?, ?, ?)
                    """, "https://example.org/" + suffix, articleRef,
                    OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC));
            articleId = jdbc.queryForObject(
                    "SELECT id FROM articles WHERE url_hash = ?",
                    Long.class, articleRef);
        }
        long versionId = versionId(versionKey);
        String discriminator = versionKey + ":" + suffix + ":"
                + (variant == null ? "initial" : variant);
        String titleHash = StorySnapshotCanonicalizer.sha256(
                ("title:" + discriminator).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String vectorHash = "corrupt-hash".equals(variant)
                ? "f".repeat(64)
                : StorySnapshotCanonicalizer.sha256(bytes);
        jdbc.update("""
                INSERT INTO story_embedding_artifacts (
                    embedding_model_id, embedding_model_version, embedding_dimension,
                    title_normalization_version, title_input_hash, status,
                    vector_bytes, vector_hash, vector_norm, attempt_count,
                    ready_at, created_at, updated_at
                ) VALUES (
                    'text-embedding-3-small',
                    'openai:text-embedding-3-small@2026-07-20',
                    1536, 'art031-title-nfkc-ws-v1', ?, 'READY',
                    ?, ?, 1.0000000000, 1, ?, ?, ?
                )
                """, titleHash, bytes, vectorHash,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        long artifactId = jdbc.queryForObject("""
                SELECT id FROM story_embedding_artifacts WHERE title_input_hash = ?
                """, Long.class, titleHash);
        String fingerprint = StorySnapshotCanonicalizer.sha256(
                ("input:" + discriminator).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO story_article_inputs (
                    clustering_version_id, article_id, article_ref, effective_at,
                    effective_at_source, normalized_title, title_input_hash,
                    title_usability, article_input_fingerprint, embedding_status,
                    embedding_artifact_id, attempt_count, current_marker, created_at
                ) VALUES (?, ?, ?, ?, 'PUBLISHED_AT', ?, ?, 'USABLE', ?,
                          'READY', ?, 1, 1, ?)
                """, versionId, articleId, articleRef,
                OffsetDateTime.ofInstant(inputEffectiveAt, ZoneOffset.UTC),
                "Title " + suffix, titleHash, fingerprint, artifactId,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    private void seedLocation(String suffix, String name, String country, String region,
                              double latitude, double longitude, int confidence) {
        long articleId = jdbc.queryForObject("SELECT id FROM articles WHERE url_hash = ?", Long.class, ref(suffix));
        long eventId = articleId + 10_000;
        String source = "https://source/" + eventId;
        OffsetDateTime timestamp = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO gdelt_import_files (dataset_type, source_file, source_url, source_timestamp,
                    status, started_at, completed_at)
                VALUES ('EVENTS', ?, ?, ?, 'COMPLETED', ?, ?),
                       ('MENTIONS', ?, ?, ?, 'COMPLETED', ?, ?)
                """, "event-" + eventId, source, timestamp, timestamp, timestamp,
                "mention-" + eventId, source, timestamp, timestamp, timestamp);
        long eventImport = jdbc.queryForObject(
                "SELECT id FROM gdelt_import_files WHERE dataset_type = 'EVENTS' AND source_file = ?",
                Long.class, "event-" + eventId);
        long mentionImport = jdbc.queryForObject(
                "SELECT id FROM gdelt_import_files WHERE dataset_type = 'MENTIONS' AND source_file = ?",
                Long.class, "mention-" + eventId);
        jdbc.update("""
                INSERT INTO gdelt_events (id, import_file_id, source_file, source_timestamp, row_number,
                    ingested_at, parsed_at, global_event_id, source_url, article_id, action_geo_type,
                    action_geo_name, action_geo_country_code, action_geo_adm1_code,
                    action_geo_latitude, action_geo_longitude, action_geo_feature_id)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, 4, ?, ?, ?, ?, ?, ?)
                """, eventId, eventImport, "event-" + eventId, timestamp, timestamp, timestamp,
                eventId, source, articleId, name, country, region, latitude, longitude, Long.toString(eventId));
        jdbc.update("""
                INSERT INTO gdelt_mentions (id, import_file_id, source_file, source_timestamp, row_number,
                    ingested_at, parsed_at, global_event_id, mention_identifier, confidence)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?)
                """, eventId, mentionImport, "mention-" + eventId, timestamp, timestamp, timestamp,
                eventId, source, confidence);
    }

    private void insertExcludedInput(String versionKey, String suffix) {
        String articleRef = ref(suffix);
        jdbc.update("""
                INSERT INTO articles (
                    canonical_url, url_hash, domain, first_seen_at, created_at, updated_at
                ) VALUES (?, ?, 'example.org', ?, ?, ?)
                """, "https://example.org/about", articleRef,
                OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC));
        long articleId = jdbc.queryForObject(
                "SELECT id FROM articles WHERE url_hash = ?", Long.class, articleRef);
        String titleHash = StorySnapshotCanonicalizer.sha256(
                "About Example".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String fingerprint = StorySnapshotCanonicalizer.sha256(
                ("excluded:" + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO story_article_inputs (
                    clustering_version_id, article_id, article_ref, effective_at,
                    effective_at_source, normalized_title, title_input_hash,
                    title_usability, input_disposition, exclusion_reason,
                    article_input_fingerprint, embedding_status, attempt_count,
                    current_marker, created_at
                ) VALUES (?, ?, ?, ?, 'PUBLISHED_AT', 'About Example', ?, 'USABLE',
                          'EXCLUDE', 'NAVIGATION_SERVICE', ?, 'NOT_REQUIRED', 0, 1, ?)
                """, versionId(versionKey), articleId, articleRef,
                OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC), titleHash, fingerprint,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    private byte[] vector(float first, float second) {
        ByteBuffer buffer = ByteBuffer.allocate(1536 * Float.BYTES);
        buffer.putFloat(first);
        buffer.putFloat(second);
        while (buffer.hasRemaining()) {
            buffer.putFloat(0);
        }
        return buffer.array();
    }

    private byte[] vectorAtDegrees(double degrees) {
        double radians = Math.toRadians(degrees);
        return vector((float) Math.cos(radians), (float) Math.sin(radians));
    }

    private long currentInput(String versionKey, String suffix) {
        return jdbc.queryForObject("""
                SELECT input.id
                FROM story_article_inputs input
                JOIN story_clustering_versions version
                  ON version.id = input.clustering_version_id
                WHERE version.version_key = ? AND input.article_ref = ?
                  AND input.current_marker = 1
                """, Long.class, versionKey, ref(suffix));
    }

    private long versionId(String versionKey) {
        return jdbc.queryForObject("""
                SELECT id FROM story_clustering_versions WHERE version_key = ?
                """, Long.class, versionKey);
    }

    private String ref(String suffix) {
        return suffix.repeat(64);
    }

    private void assertPublishedStories() {
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM stories", Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1", Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_assignment_decisions", Integer.class)).isGreaterThanOrEqualTo(5);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM story_lineage", Integer.class)).isZero();
    }

    private DataSource postgresDataSource(String schema) {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        String url = System.getProperty(
                "it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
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
}
