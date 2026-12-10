package com.example.globalnewsenginev1.stories.snapshot;

import com.example.globalnewsenginev1.GlobalNewsEngineV1Application;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in storage acceptance; synthetic time distribution deliberately does not establish GEM-124 throughput. */
class StorySnapshotRetentionScalePostgresIT {
    private static final int INPUTS = Integer.getInteger("it.retention.inputs", 107_000);
    private static final int BATCH_SIZE = Integer.getInteger("it.retention.batch-size", 5_000);
    private static final int MAX_BATCHES = Integer.getInteger("it.retention.max-batches", 32);
    private static final boolean NATIVE_VACUUM = Boolean.getBoolean("it.retention.native-vacuum");
    private static final String VERSION = "story-mvp-title-embedding-24h-v1.1.0";
    private static final Instant INITIAL = Instant.parse("2026-11-01T12:00:00Z");
    private final List<Map<String, Object>> samples = new ArrayList<>();
    private final List<Map<String, Object>> requests = Collections.synchronizedList(new ArrayList<>());
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private JdbcTemplate jdbc;
    private PGSimpleDataSource dataSource;
    private long version;
    private long artifact;
    private long baselineRun;
    private boolean comparedDeletes;
    private volatile boolean comparingDeletes;

    @Test
    void boundsRepeatedSnapshotStorageWithReachableApis() throws Exception {
        assumeTrue(Boolean.getBoolean("it.retention.scale"), "Enable explicitly with -Dit.retention.scale=true");
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:55435/gne");
        assertThat(url).as("Scale fixture must use a dedicated local PostgreSQL database")
                .matches("jdbc:postgresql://(?:(?:localhost|127\\.0\\.0\\.1):(?:55429|55435)|gem129-postgres:5432)/[a-zA-Z0-9_]+(?:\\?.*)?");
        String schema = "retention_scale_" + UUID.randomUUID().toString().replace("-", "");
        PGSimpleDataSource admin = source(url);
        JdbcTemplate administration = new JdbcTemplate(admin);
        administration.execute("CREATE SCHEMA " + schema);
        dataSource = source(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        jdbc = new JdbcTemplate(dataSource);
        boolean completed = false;
        try {
            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                    .schemas(schema).defaultSchema(schema).load().migrate();
            if (NATIVE_VACUUM) {
                // Normalize absolute thresholds to the larger production table; no runtime insert/analyze policy change.
                jdbc.execute("""
                        ALTER TABLE story_snapshot_members SET (
                            autovacuum_vacuum_scale_factor = 0.01,
                            autovacuum_vacuum_threshold = 270000,
                            autovacuum_vacuum_insert_threshold = 5500000)
                        """);
            }
            seed();
            if (NATIVE_VACUUM) jdbc.execute("VACUUM (ANALYZE) story_snapshot_members, story_pair_decisions");
            sample("seed", 0);
            AtomicBoolean stop = new AtomicBoolean();
            AtomicBoolean cleaning = new AtomicBoolean();
            try (var application = application(schema); var client = HttpClient.newHttpClient();
                 var executor = Executors.newSingleThreadExecutor()) {
                int port = ((ServletWebServerApplicationContext) application).getWebServer().getPort();
                var probe = executor.submit(() -> probe(client, port, stop, cleaning));
                try {
                    for (int cycle = 1; cycle <= 8; cycle++) {
                        Instant now = INITIAL.plusSeconds(cycle * 300L);
                        int first = cycle == 1 ? INPUTS + 1 : INPUTS + 1000 + (cycle - 2) * 8 + 1;
                        int last = cycle == 1 ? INPUTS + 1000 : INPUTS + 1000 + (cycle - 1) * 8;
                        addInputs(first, last, now, false);
                        replaceInputs(cycle, now);
                        long started = System.nanoTime();
                        assertThat(service(now).processIncremental(1).succeededVersions()).isOne();
                        sample("published-" + cycle, elapsed(started));
                        cleaning.set(true);
                        try {
                            compact(now.plusSeconds(1), cycle);
                        } finally {
                            cleaning.set(false);
                        }
                        assertSnapshotStatistics();
                        sample("compacted-" + cycle, 0);
                        if (!NATIVE_VACUUM) jdbc.execute("VACUUM (ANALYZE) story_snapshot_members, story_pair_decisions");
                        sample((NATIVE_VACUUM ? "native-maintenance-" : "vacuumed-") + cycle, 0);
                    }
                    if (NATIVE_VACUUM) assertNativeMaintenance();
                } finally {
                    stop.set(true);
                    probe.get(20, TimeUnit.SECONDS);
                }
            }
            assertThat(requests).isNotEmpty().allSatisfy(request ->
                    assertThat(request.get("status")).isEqualTo(200));
            assertThat(requests).anySatisfy(request -> assertThat(request.get("duringCleanup")).isEqualTo(true));
            assertThat(count("SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1"))
                    .isEqualTo(INPUTS + 1056);
            assertThat(count("""
                    SELECT COUNT(*) FROM story_memberships member
                    JOIN story_article_inputs input ON input.article_ref = member.article_ref
                        AND input.article_input_fingerprint = member.article_input_fingerprint
                    WHERE member.current_marker = 1 AND input.current_marker = 1
                    """)).isEqualTo(INPUTS + 1056);
            assertThat(count("SELECT COUNT(*) FROM story_snapshot_retention WHERE completed_at IS NOT NULL"))
                    .isEqualTo(5);
            assertThat(count("SELECT COUNT(*) FROM story_snapshot_retention WHERE completed_at IS NULL")).isZero();
            assertThat(count("SELECT COUNT(*) FROM story_snapshot_members"))
                    .as("Protected baseline plus three recent complete copies and bounded decision evidence")
                    .isLessThan(5L * INPUTS);
            assertThat(count("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = 1")).isEqualTo(INPUTS);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM story_memberships WHERE current_marker = 1 AND valid_from_run_id = ?
                    """, Long.class, baselineRun)).as("Unchanged logical memberships retain their original evidence")
                    .isEqualTo(INPUTS - 4);
            completed = true;
        } finally {
            try {
                writeReport();
            } finally {
                if (!completed && Boolean.getBoolean("it.retention.keep-failed-fixture")) {
                    System.out.printf("Retention scale kept failed fixture: schema=%s%n", schema);
                } else {
                    administration.execute("DROP SCHEMA " + schema + " CASCADE");
                }
            }
        }
    }

    private void seed() {
        jdbc.execute("ALTER TABLE story_clustering_versions DISABLE TRIGGER USER");
        jdbc.update("UPDATE story_clustering_versions SET status = CASE WHEN version_key = ? THEN 'ACTIVE' ELSE 'SHADOW' END", VERSION);
        jdbc.execute("ALTER TABLE story_clustering_versions ENABLE TRIGGER USER");
        version = jdbc.queryForObject("SELECT id FROM story_clustering_versions WHERE version_key = ?", Long.class, VERSION);
        byte[] vector = ByteBuffer.allocate(1536 * Float.BYTES).putFloat(1).array();
        artifact = jdbc.queryForObject("""
                INSERT INTO story_embedding_artifacts (embedding_model_id, embedding_model_version,
                    embedding_dimension, title_normalization_version, title_input_hash, status,
                    vector_bytes, vector_hash, vector_norm, attempt_count, ready_at, created_at, updated_at)
                VALUES ('text-embedding-3-small', 'openai:text-embedding-3-small@2026-07-20',
                    1536, 'art031-title-nfkc-ws-v1', repeat('a', 64), 'READY', ?, ?, 1, 1, ?, ?, ?) RETURNING id
                """, Long.class, vector, StorySnapshotCanonicalizer.sha256(vector), ts(INITIAL), ts(INITIAL), ts(INITIAL));
        addInputs(1, INPUTS, INITIAL, true);
        var repository = new StorySnapshotRepository(jdbc);
        var rules = repository.findActiveVersion().getFirst();
        var inputs = repository.findSnapshotInputs(version, INITIAL);
        assertThat(inputs).hasSize(INPUTS);
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            String hash = StorySnapshotCanonicalizer.snapshotInputHash(VERSION, INITIAL, inputs);
            var snapshot = repository.ensureSnapshot(rules, INITIAL,
                    StorySnapshotCanonicalizer.snapshotKey(VERSION, INITIAL, hash), hash, inputs, INITIAL);
            var run = repository.claimRun(rules, snapshot, StorySnapshotService.RunMode.BACKFILL,
                    StorySnapshotCanonicalizer.runKey(VERSION, hash, StorySnapshotService.RunMode.BACKFILL,
                            rules.pairRuleVersion()), INITIAL, Duration.ofMinutes(30)).orElseThrow();
            baselineRun = run.id();
            // Mature independent history is already closed; bulk simultaneous state transitions are a separate load.
            jdbc.update("""
                    INSERT INTO stories (id, public_id, clustering_version_id, identity_anchor_article_ref,
                        representative_article_ref, state, effective_from, effective_to,
                        created_by_run_id, last_changed_by_run_id, created_at, updated_at,
                        representative_article_id, representative_canonical_url, representative_domain,
                        representative_first_seen_at, representative_title, member_count,
                        source_count, independent_report_count, closed_at)
                    SELECT md5(input.article_ref)::uuid, md5(input.article_ref)::uuid, input.clustering_version_id,
                        input.article_ref, input.article_ref, 'CLOSED', input.effective_at, input.effective_at,
                        ?, ?, ?, ?, article.id, article.canonical_url, article.domain, article.first_seen_at,
                        NULL, 1, 1, 1, ?
                    FROM story_article_inputs input JOIN articles article ON article.id = input.article_id
                    """, run.id(), run.id(), ts(INITIAL), ts(INITIAL), ts(INITIAL));
            jdbc.update("""
                    INSERT INTO story_assignment_decisions (decision_hash, clustering_version_id, run_id,
                        snapshot_id, article_input_id, article_ref, article_input_fingerprint,
                        resulting_story_id, result, assignment_reason, component_rule_version,
                        best_comparison_article_ref, best_cosine_similarity, created_at)
                    SELECT repeat(md5('decision:' || article_ref), 2), clustering_version_id, ?, ?, id,
                        article_ref, article_input_fingerprint, md5(article_ref)::uuid, 'ASSIGNED',
                        'MEDOID_RADIUS', ?, article_ref, 1, ? FROM story_article_inputs
                    """, run.id(), snapshot.id(), repository.loadPartitionRules(snapshot.id()).componentRuleVersion(), ts(INITIAL));
            jdbc.update("""
                    INSERT INTO story_memberships (story_id, clustering_version_id, article_id, article_ref,
                        article_input_fingerprint, valid_from_run_id, decision_id, assignment_reason,
                        current_marker, created_at)
                    SELECT decision.resulting_story_id, input.clustering_version_id, input.article_id,
                        input.article_ref, input.article_input_fingerprint, ?, decision.id,
                        'MEDOID_RADIUS', 1, ?
                    FROM story_article_inputs input JOIN story_assignment_decisions decision
                        ON decision.article_input_id = input.id
                    """, run.id(), ts(INITIAL));
            jdbc.update("""
                    INSERT INTO story_publish_commits (publish_key, clustering_version_id, snapshot_id,
                        run_id, fencing_token, published_at) VALUES (repeat('b', 64), ?, ?, ?, ?, ?)
                    """, version, snapshot.id(), run.id(), run.fencingToken(), ts(INITIAL));
            repository.completeRun(run, INPUTS, INPUTS, 0, 0, INITIAL);
            // The bulk baseline above also materializes publication projections. Consume its article
            // notifications in the same seed transaction, as a real publisher would after refreshing them.
            assertThat(jdbc.update("""
                    DELETE FROM story_projection_dirty_sources dirty USING articles article
                    WHERE dirty.article_id = article.id AND dirty.source_key = 'a:' || article.id
                    """)).isEqualTo(INPUTS);
            assertThat(count("SELECT COUNT(*) FROM story_projection_dirty_sources")).isZero();
        });
        jdbc.execute("ANALYZE");
    }

    private void addInputs(int first, int last, Instant now, boolean old) {
        jdbc.update("""
                INSERT INTO articles (canonical_url, url_hash, domain, first_seen_at, created_at, updated_at)
                SELECT 'https://scale.example/' || n, repeat(md5('article:' || n), 2),
                    'scale.example', ?, ?, ? FROM generate_series(?, ?) n
                """, ts(now), ts(now), ts(now), first, last);
        jdbc.update("""
                INSERT INTO story_article_inputs (clustering_version_id, article_id, article_ref,
                    effective_at, effective_at_source, normalized_title, title_input_hash, title_usability,
                    article_input_fingerprint, embedding_status, embedding_artifact_id,
                    attempt_count, current_marker, created_at)
                SELECT ?, article.id, article.url_hash,
                    ?::timestamptz - CASE WHEN ? THEN (n * interval '25 hours') ELSE interval '0' END,
                    'PUBLISHED_AT', 'Synthetic scale title', repeat('a', 64), 'USABLE',
                    repeat(md5('input:' || n), 2), 'READY', ?, 1, 1, ?
                FROM generate_series(?, ?) n
                JOIN articles article ON article.url_hash = repeat(md5('article:' || n), 2)
                """, version, ts(now), old, artifact, ts(now), first, last);
    }

    private void replaceInputs(int cycle, Instant now) {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            jdbc.update("""
                    UPDATE story_article_inputs SET current_marker = NULL, superseded_at = ?
                    WHERE article_ref IN (SELECT repeat(md5('article:' || n), 2)
                        FROM generate_series(1, 4) n
                        UNION ALL SELECT repeat(md5('article:' || n), 2)
                        FROM generate_series(?, ?) n WHERE ? > 1) AND current_marker = 1
                    """, ts(now), INPUTS + 1, INPUTS + 1000, cycle);
            jdbc.update("""
                    INSERT INTO story_article_inputs (clustering_version_id, article_id, article_ref,
                        effective_at, effective_at_source, normalized_title, title_input_hash, title_usability,
                        article_input_fingerprint, embedding_status, embedding_artifact_id,
                        attempt_count, current_marker, created_at)
                    SELECT clustering_version_id, article_id, article_ref, effective_at,
                        effective_at_source, normalized_title, title_input_hash, title_usability,
                        repeat(md5(article_ref || ':' || ?), 2), 'READY', embedding_artifact_id, 1, 1, ?
                    FROM story_article_inputs WHERE superseded_at = ?
                    """, cycle, ts(now), ts(now));
        });
    }

    private StorySnapshotService service(Instant now) {
        var repository = new StorySnapshotRepository(jdbc);
        var transactions = new DataSourceTransactionManager(dataSource);
        var service = new StorySnapshotService(repository, transactions, Clock.fixed(now, ZoneOffset.UTC),
                Duration.ofMinutes(30), new StorySnapshotMetrics(meters),
                new StoryPublisher(jdbc, repository, transactions, meters, new StoryLocationMaterializer(jdbc)));
        // This storage fixture processes all 1,012 replacements/additions in one publication.
        org.springframework.test.util.ReflectionTestUtils.setField(service, "maxChangedArticles", 1100);
        return service;
    }

    private void compact(Instant cutoff, int cycle) throws InterruptedException {
        int batches = 0;
        int preparationBatches = 0;
        int attempts = 0;
        int yieldedBatches = 0;
        int polls = 0;
        long maximumBatchMillis = 0;
        long maximumArchiveMillis = 0;
        long maximumFailedAttemptMillis = 0;
        // Preparation-only calls consume the same five-poll budget as deletion calls.
        // The large BACKFILL baseline stays protected; incremental assignment pages cover changed inputs.
        // Normal poll gaps are simulated; after a yielded poll, wait the real production fixed delay.
        polling:
        for (int poll = 1; poll <= 5; poll++) {
            boolean yielded = false;
            for (int attempt = 1; attempt <= MAX_BATCHES; attempt++) {
                // Reconstruct each worker: all progress must survive a service/process restart.
                var retention = new StorySnapshotRetention(jdbc, new DataSourceTransactionManager(dataSource),
                        Duration.ZERO, BATCH_SIZE, MAX_BATCHES, Duration.ofSeconds(2), Duration.ofMillis(250), Duration.ofSeconds(5));
                long started = System.nanoTime();
                StorySnapshotRetention.Batch batch;
                try {
                    batch = retention.compactBatch(version, cutoff);
                } catch (QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException exception) {
                    attempts++;
                    yieldedBatches++;
                    polls = poll;
                    long failedMillis = elapsed(started);
                    maximumFailedAttemptMillis = Math.max(maximumFailedAttemptMillis, failedMillis);
                    samples.add(Map.of("phase", "cleanup-yield-" + cycle, "poll", poll, "attempt", attempt,
                            "milliseconds", failedMillis, "error", exception.getClass().getSimpleName(),
                            "message", String.valueOf(exception.getMessage())));
                    System.out.printf("Retention scale yielded: cycle=%d poll=%d attempt=%d elapsedMs=%d reason=%s%n",
                            cycle, poll, attempt, failedMillis, exception.getClass().getSimpleName());
                    yielded = true;
                    break; // This version resumes in the next poll; unused attempts are not carried forward.
                }
                if (batch == null) break polling;
                attempts++;
                polls = poll;
                long batchMillis = elapsed(started);
                batches++;
                if (batch.removedPairs() == 0 && batch.removedMembers() == 0 && !batch.complete()) preparationBatches++;
                maximumBatchMillis = Math.max(maximumBatchMillis, batchMillis);
                maximumArchiveMillis = Math.max(maximumArchiveMillis, batch.archiveMillis());
                assertThat(batch.removedPairs()).isBetween(0, BATCH_SIZE);
                assertThat(batch.removedMembers()).isBetween(0, BATCH_SIZE);
                assertThat(batch.archiveMillis()).as("Archive preparation remains within the statement budget").isLessThan(2_000);
                assertThat(batchMillis).as("Version lock and transaction including commit remain within the transaction budget").isLessThan(5_000);
                if (!comparedDeletes && !batch.complete() && Boolean.getBoolean("it.retention.compare-delete")) {
                    compareDeletePlans(batch.snapshotId());
                    comparedDeletes = true;
                }
                samples.add(Map.of("phase", "cleanup-" + cycle, "milliseconds", batchMillis,
                        "archiveMilliseconds", batch.archiveMillis(),
                        "poll", poll, "snapshot", batch.snapshotId(), "removedPairs", batch.removedPairs(),
                        "removedMembers", batch.removedMembers(), "complete", batch.complete()));
            }
            if (yielded && poll < 5) Thread.sleep(60_000);
        }
        long backlog = jdbc.queryForObject("""
                SELECT COUNT(*) FROM story_processing_runs run
                JOIN story_publish_commits commit ON commit.run_id = run.id
                WHERE run.clustering_version_id = ? AND run.run_mode = 'INCREMENTAL'
                    AND run.status = 'SUCCEEDED' AND run.completed_at < ?
                    AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention archive
                        WHERE archive.snapshot_id = run.snapshot_id AND archive.completed_at IS NOT NULL)
                    AND commit.id NOT IN (SELECT id FROM story_publish_commits
                        WHERE clustering_version_id = ? ORDER BY id DESC LIMIT 3)
                """, Long.class, version, ts(cutoff), version);
        samples.add(Map.of("phase", "cleanup-budget-" + cycle, "batches", batches,
                "preparationBatches", preparationBatches,
                "attempts", attempts, "yieldedBatches", yieldedBatches, "polls", polls, "eligibleBacklog", backlog,
                "maximumFailedAttemptMilliseconds", maximumFailedAttemptMillis,
                "maximumBatchMilliseconds", maximumBatchMillis, "maximumArchiveMilliseconds", maximumArchiveMillis));
        assertThat(backlog).as("Cleanup must keep up within five configured polls per input cycle").isZero();
    }

    private void compareDeletePlans(long snapshot) {
        String candidates = """
                FROM story_snapshot_members member WHERE member.snapshot_id = ?
                  AND NOT EXISTS (SELECT 1 FROM story_assignment_decisions assignment
                    WHERE assignment.snapshot_id = member.snapshot_id AND assignment.article_input_id = member.article_input_id)
                  AND NOT EXISTS (SELECT 1 FROM story_pair_decisions pair
                    WHERE pair.snapshot_id = member.snapshot_id AND pair.left_article_input_id = member.article_input_id)
                  AND NOT EXISTS (SELECT 1 FROM story_pair_decisions pair
                    WHERE pair.snapshot_id = member.snapshot_id AND pair.right_article_input_id = member.article_input_id)
                LIMIT ?
                """;
        var diagnostic = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        diagnostic.setTimeout(30); // Isolated old/new comparison only; normal batches retain 2s/5s.
        long members = count("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = " + snapshot);
        comparingDeletes = true;
        try {
            for (String variant : List.of("previous", "ctid", "ctid", "previous")) {
                boolean previous = "previous".equals(variant);
                String sql = previous
                        ? "DELETE FROM story_snapshot_members target WHERE target.snapshot_id = ? AND target.article_input_id IN (SELECT member.article_input_id " + candidates + ")"
                        : "DELETE FROM story_snapshot_members target USING (SELECT member.ctid " + candidates + ") doomed WHERE target.ctid = doomed.ctid";
                Object[] arguments = previous ? new Object[]{snapshot, snapshot, BATCH_SIZE} : new Object[]{snapshot, BATCH_SIZE};
                long started = System.nanoTime();
                try {
                    List<String> plan = diagnostic.execute(status -> {
                        status.setRollbackOnly();
                        jdbc.execute("SET LOCAL statement_timeout = '30s'");
                        jdbc.execute("SET LOCAL stories.snapshot_retention = 'on'");
                        assertThat(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, version)).isTrue();
                        return jdbc.queryForList("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF) " + sql, String.class, arguments);
                    });
                    samples.add(Map.of("phase", "delete-comparison", "variant", variant,
                            "milliseconds", elapsed(started), "snapshot", snapshot, "plan", plan));
                    if (!previous) assertThat(String.join("\n", plan)).contains("Tid Scan");
                } catch (org.springframework.dao.QueryTimeoutException | org.springframework.transaction.TransactionTimedOutException timeout) {
                    samples.add(Map.of("phase", "delete-comparison", "variant", variant,
                            "milliseconds", elapsed(started), "snapshot", snapshot, "error", timeout.getClass().getSimpleName()));
                    if (!previous) throw timeout;
                }
            }
        } finally {
            comparingDeletes = false;
        }
        assertThat(count("SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = " + snapshot)).isEqualTo(members);
    }

    private void assertNativeMaintenance() throws InterruptedException {
        long nativeRuns = nativeVacuumRuns();
        for (int second = 0; nativeRuns < 2 && second < 120; second++) {
            Thread.sleep(1000);
            nativeRuns = nativeVacuumRuns();
        }
        assertThat(nativeRuns).as("At least two actual autovacuum runs must finish without cyclic manual VACUUM").isGreaterThanOrEqualTo(2);
        sample("native-maintenance-final", 0);
        long initialHeap = ((Number) memberRelation("seed").get("heap_bytes")).longValue();
        long firstHeap = ((Number) memberRelation("published-1").get("heap_bytes")).longValue();
        long finalHeap = ((Number) memberRelation("native-maintenance-final").get("heap_bytes")).longValue();
        long firstCopyRows = jdbc.queryForObject("""
                SELECT read_article_count FROM story_processing_runs
                WHERE run_mode = 'INCREMENTAL' ORDER BY id LIMIT 1
                """, Long.class);
        long insertedRows = jdbc.queryForObject("""
                SELECT SUM(read_article_count) FROM story_processing_runs
                WHERE run_mode = 'INCREMENTAL' AND status = 'SUCCEEDED'
                """, Long.class);
        long estimatedUnreusedGrowth = (firstHeap - initialHeap) * insertedRows / firstCopyRows;
        long observedGrowth = finalHeap - initialHeap;
        samples.add(Map.of("phase", "native-reuse", "nativeVacuumRuns", nativeRuns,
                "insertedRows", insertedRows, "observedHeapGrowthBytes", observedGrowth,
                "estimatedUnreusedHeapGrowthBytes", estimatedUnreusedGrowth));
        assertThat(observedGrowth).as("New snapshots must measurably reuse heap pages after native maintenance")
                .isLessThan(estimatedUnreusedGrowth * 9 / 10);
    }

    private long nativeVacuumRuns() {
        return jdbc.queryForObject("""
                SELECT autovacuum_count FROM pg_stat_user_tables
                WHERE schemaname = current_schema() AND relname = 'story_snapshot_members'
                """, Long.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> memberRelation(String phase) {
        var sample = samples.stream().filter(item -> phase.equals(item.get("phase"))).findFirst().orElseThrow();
        return ((List<Map<String, Object>>) sample.get("relations")).stream()
                .filter(relation -> "story_snapshot_members".equals(relation.get("relname")))
                .findFirst().orElseThrow();
    }

    private void assertSnapshotStatistics() {
        assertThat(count("""
                SELECT COUNT(*) FROM story_snapshots snapshot WHERE EXISTS (
                    (SELECT article.id FROM articles article WHERE article.first_seen_at <= snapshot.snapshot_watermark
                     EXCEPT SELECT member.article_id FROM story_snapshot_statistics_members member
                         WHERE member.snapshot_id = snapshot.id)
                    UNION ALL
                    (SELECT member.article_id FROM story_snapshot_statistics_members member
                         WHERE member.snapshot_id = snapshot.id
                     EXCEPT SELECT article.id FROM articles article WHERE article.first_seen_at <= snapshot.snapshot_watermark))
                """)).as("Exact historical article sets survive each compaction cycle").isZero();
    }

    private void sample(String phase, long milliseconds) {
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("phase", phase);
        sample.put("milliseconds", milliseconds);
        sample.put("relations", jdbc.queryForList("""
                SELECT relname, pg_table_size(relid) AS table_bytes, pg_indexes_size(relid) AS index_bytes,
                    pg_relation_size(relid) AS heap_bytes, n_live_tup, n_dead_tup,
                    n_tup_ins, n_ins_since_vacuum, last_autovacuum, autovacuum_count FROM pg_stat_user_tables
                WHERE schemaname = current_schema() AND relname IN ('story_snapshot_members',
                    'story_pair_decisions', 'story_assignment_decisions', 'story_snapshot_retention') ORDER BY relname
                """));
        sample.put("members", count("SELECT COUNT(*) FROM story_snapshot_members"));
        sample.put("pairs", count("SELECT COUNT(*) FROM story_pair_decisions"));
        sample.put("archives", jdbc.queryForMap("""
                SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE completed_at IS NULL) AS incomplete,
                    COALESCE(SUM(pg_column_size(article_id_deltas)), 0) AS article_archive_bytes,
                    COALESCE(SUM(pg_column_size(kept_pair_ids)), 0) AS temporary_pair_archive_bytes
                FROM story_snapshot_retention
                """));
        samples.add(sample);
    }

    private org.springframework.context.ConfigurableApplicationContext application(String schema) {
        return new SpringApplicationBuilder(GlobalNewsEngineV1Application.class).run(
                "--server.address=127.0.0.1", "--server.port=0", "--spring.docker.compose.enabled=false",
                "--spring.datasource.url=" + dataSource.getUrl(),
                "--spring.datasource.username=" + dataSource.getUser(),
                "--spring.datasource.password=" + dataSource.getPassword(),
                "--spring.datasource.driver-class-name=org.postgresql.Driver", "--spring.jpa.hibernate.ddl-auto=none",
                "--spring.flyway.schemas=" + schema, "--spring.flyway.default-schema=" + schema,
                "--stories.visible-version=" + VERSION, "--gdelt.ingestion.enabled=false",
                "--gdelt.staging.enabled=false", "--gdelt.retention.enabled=false", "--articles.enabled=false",
                "--stories.embeddings.incremental.enabled=false", "--stories.embeddings.repair.enabled=false",
                "--stories.snapshots.incremental.enabled=false", "--stories.snapshots.backfill.enabled=false",
                "--stories.snapshots.article-sets.backfill.enabled=false",
                "--stories.snapshots.retention.enabled=false");
    }

    private void probe(HttpClient client, int port, AtomicBoolean stop, AtomicBoolean cleaning) {
        while (!stop.get()) {
            for (String endpoint : List.of("/articles?limit=1", "/stories?limit=1",
                    "/statistics?from=2026-11-01T12:00:00Z&to=2026-11-01T14:00:00Z")) {
                if (comparingDeletes) break; // The deliberately old query is measured separately from normal API acceptance.
                long started = System.nanoTime();
                boolean duringCleanup = cleaning.get();
                int status;
                String error = "";
                try {
                    status = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + endpoint))
                                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                } catch (Exception exception) {
                    status = -1;
                    error = exception.getClass().getSimpleName();
                }
                if (!comparingDeletes) requests.add(Map.of("endpoint", endpoint, "status", status,
                        "milliseconds", elapsed(started), "duringCleanup", duringCleanup, "error", error));
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void writeReport() throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("fixture", INPUTS + " READY inputs; protected singleton baseline; 8 actual incremental cycles; first adds1000dense inputs, subsequent cycles replace1000dense+4old inputs and add8new; old timestamps spaced25h");
        report.put("scope", "GEM-125 storage acceptance; not GEM-124 dense comparison or five-minute capacity acceptance");
        report.put("fixtureBatchLimit", 1100);
        report.put("batchLimitScope", "Isolated storage fixture only; production 500 and default 1000 are not throughput claims of this fixture");
        report.put("nativeVacuum", NATIVE_VACUUM);
        if (NATIVE_VACUUM) report.put("nativeVacuumScope", "Migration maintenance settings retained; fixture member delete factor0.01, absolute delete threshold270000 and insert threshold5500000 normalize the larger production table; no cyclic manual VACUUM or additional input/analyze tuning; smaller indexes remain a fixture limitation");
        report.put("resources", "PostgreSQL and Java cgroup bounds must be recorded with the invocation; JVM max heap bytes="
                + Runtime.getRuntime().maxMemory() + "; available processors=" + Runtime.getRuntime().availableProcessors());
        report.put("cleanupBudget", "At most five simulated one-minute polls of " + MAX_BATCHES + " batches of " + BATCH_SIZE
                + " per input cycle, including preparation-only and failed calls; a yield skips the rest of that poll and waits60s before the next, other poll gaps are simulated; age eligibility accelerated to0 for the fixture; production2s statement/250ms lock/5s transaction timeouts");
        report.put("samples", samples);
        report.put("requests", requests);
        report.put("phases", meters.find("stories.snapshot.phase.latency").timers().stream()
                .map(timer -> Map.of("phase", timer.getId().getTag("phase"), "count", timer.count(),
                        "totalMilliseconds", timer.totalTime(TimeUnit.MILLISECONDS),
                        "maximumMilliseconds", timer.max(TimeUnit.MILLISECONDS))).toList());
        Path output = Path.of("target/gem125-retention-scale.json");
        Files.createDirectories(output.getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
    }

    private long count(String sql) { return jdbc.queryForObject(sql, Long.class); }
    private static Timestamp ts(Instant instant) { return Timestamp.from(instant); }
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
    private static PGSimpleDataSource source(String url) {
        var source = new PGSimpleDataSource();
        source.setUrl(url);
        source.setUser(System.getProperty("it.postgres.username", "gne"));
        source.setPassword(System.getProperty("it.postgres.password", "gne"));
        return source;
    }
}
