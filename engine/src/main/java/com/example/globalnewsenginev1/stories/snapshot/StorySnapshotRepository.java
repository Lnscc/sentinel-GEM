package com.example.globalnewsenginev1.stories.snapshot;

import com.example.globalnewsenginev1.retention.RetentionWindow;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Repository
class StorySnapshotRepository {

    private final JdbcTemplate jdbcTemplate;

    StorySnapshotRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    List<ClusteringVersion> findProcessingVersions(int limit) {
        return jdbcTemplate.query("""
                SELECT id, version_key, embedding_dimension, candidate_window_hours,
                       candidate_similarity_threshold, candidate_search_mode,
                       pair_decision_rule_version
                FROM story_clustering_versions
                WHERE status IN ('SHADOW', 'ACTIVE')
                ORDER BY CASE WHEN status = 'ACTIVE' THEN 0 ELSE 1 END, id
                LIMIT ?
                """, (resultSet, rowNum) -> new ClusteringVersion(
                resultSet.getLong("id"),
                resultSet.getString("version_key"),
                resultSet.getInt("embedding_dimension"),
                resultSet.getInt("candidate_window_hours"),
                resultSet.getBigDecimal("candidate_similarity_threshold").setScale(6),
                resultSet.getString("candidate_search_mode"),
                resultSet.getString("pair_decision_rule_version")), limit);
    }

    List<ClusteringVersion> findActiveVersion() {
        return jdbcTemplate.query("""
                SELECT id, version_key, embedding_dimension, candidate_window_hours,
                       candidate_similarity_threshold, candidate_search_mode,
                       pair_decision_rule_version
                FROM story_clustering_versions
                WHERE status = 'ACTIVE'
                """, (resultSet, rowNum) -> new ClusteringVersion(
                resultSet.getLong("id"),
                resultSet.getString("version_key"),
                resultSet.getInt("embedding_dimension"),
                resultSet.getInt("candidate_window_hours"),
                resultSet.getBigDecimal("candidate_similarity_threshold").setScale(6),
                resultSet.getString("candidate_search_mode"),
                resultSet.getString("pair_decision_rule_version")));
    }

    Optional<ClusteringVersion> findProcessingVersion(long versionId) {
        return jdbcTemplate.query("""
                SELECT id, version_key, embedding_dimension, candidate_window_hours,
                       candidate_similarity_threshold, candidate_search_mode,
                       pair_decision_rule_version
                FROM story_clustering_versions
                WHERE id = ? AND status IN ('SHADOW', 'ACTIVE')
                """, (resultSet, rowNum) -> new ClusteringVersion(
                resultSet.getLong("id"),
                resultSet.getString("version_key"),
                resultSet.getInt("embedding_dimension"),
                resultSet.getInt("candidate_window_hours"),
                resultSet.getBigDecimal("candidate_similarity_threshold").setScale(6),
                resultSet.getString("candidate_search_mode"),
                resultSet.getString("pair_decision_rule_version")), versionId).stream().findFirst();
    }

    void lockVersion(long versionId) {
        jdbcTemplate.query("SELECT pg_advisory_xact_lock(?)", resultSet -> null, versionId);
        jdbcTemplate.queryForObject("""
                SELECT id FROM story_clustering_versions WHERE id = ? AND status IN ('SHADOW', 'ACTIVE') FOR SHARE
                """, Long.class, versionId);
    }

    Optional<RetrySnapshot> findRetryableSnapshot(
            long versionId,
            StorySnapshotService.RunMode mode,
            Instant now,
            Duration claimTimeout
    ) {
        return jdbcTemplate.query("""
                SELECT snapshot.id, snapshot.clustering_version_id,
                       snapshot.snapshot_key, snapshot.snapshot_watermark,
                       snapshot.snapshot_input_hash,
                       (SELECT COUNT(*) FROM story_snapshot_members member
                        WHERE member.snapshot_id = snapshot.id) AS member_count
                FROM story_processing_runs run
                JOIN story_snapshots snapshot ON snapshot.id = run.snapshot_id
                WHERE run.clustering_version_id = ?
                  AND run.run_mode = ?
                  AND snapshot.snapshot_watermark >= ?
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention archive
                                  WHERE archive.snapshot_id = run.snapshot_id)
                  AND (
                    run.status = 'FAILED'
                    OR (run.status = 'RUNNING' AND run.started_at <= ?)
                  )
                ORDER BY run.started_at, run.id
                LIMIT 1
                """, (resultSet, rowNum) -> new RetrySnapshot(
                new Snapshot(
                        resultSet.getLong("id"),
                        resultSet.getLong("clustering_version_id"),
                        resultSet.getString("snapshot_key"),
                        resultSet.getTimestamp("snapshot_watermark").toInstant(),
                        resultSet.getString("snapshot_input_hash"),
                        false),
                resultSet.getInt("member_count")),
                versionId, mode.name(), Timestamp.from(now.minus(RetentionWindow.PERIOD)),
                Timestamp.from(now.minus(claimTimeout)))
                .stream().findFirst();
    }

    boolean hasFreshRunningRun(
            long versionId,
            Instant now,
            Duration claimTimeout
    ) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM story_processing_runs
                    WHERE clustering_version_id = ?
                      AND status = 'RUNNING'
                      AND started_at > ?
                )
                """, Boolean.class, versionId,
                Timestamp.from(now.minus(claimTimeout))));
    }

    List<SnapshotInput> findSnapshotInputs(long versionId, Instant watermark) {
        return findSnapshotInputs(versionId, watermark, watermark.minus(RetentionWindow.PERIOD));
    }

    List<SnapshotInput> findSnapshotInputs(long versionId, Instant watermark, Instant cutoff) {
        return jdbcTemplate.query("""
                SELECT input.id AS article_input_id, input.article_id, input.article_ref,
                       input.article_input_fingerprint, input.effective_at,
                       input.effective_at_source, input.normalized_title, input.title_input_hash,
                       artifact.id AS embedding_artifact_id, artifact.vector_hash,
                       artifact.embedding_dimension
                FROM story_article_inputs input
                LEFT JOIN story_embedding_artifacts artifact
                  ON artifact.id = input.embedding_artifact_id
                 AND input.embedding_status = 'READY' AND artifact.status = 'READY'
                 AND input.effective_at <= ?
                WHERE input.clustering_version_id = ?
                  AND EXISTS (SELECT 1 FROM articles article
                              WHERE article.id = input.article_id AND article.first_seen_at >= ?)
                  AND input.current_marker = 1
                  AND input.input_disposition = 'INCLUDE'
                  AND (input.effective_at <= ? OR EXISTS (
                      SELECT 1 FROM story_memberships membership
                      WHERE membership.clustering_version_id = input.clustering_version_id
                        AND membership.article_ref = input.article_ref AND membership.current_marker = 1))
                ORDER BY input.effective_at, input.article_ref
                """, (resultSet, rowNum) -> new SnapshotInput(
                resultSet.getLong("article_input_id"),
                resultSet.getString("article_ref"),
                resultSet.getString("article_input_fingerprint"),
                resultSet.getTimestamp("effective_at").toInstant(),
                resultSet.getString("effective_at_source"),
                resultSet.getString("normalized_title"),
                resultSet.getString("title_input_hash"),
                resultSet.getLong("embedding_artifact_id"),
                resultSet.getString("vector_hash"),
                null,
                resultSet.getInt("embedding_dimension"), null, resultSet.getLong("article_id")),
                Timestamp.from(watermark), versionId, Timestamp.from(cutoff), Timestamp.from(watermark));
    }

    List<SnapshotInput> findIncrementalSnapshotInputs(long versionId, Instant watermark, int maxChanges) {
        return findIncrementalSnapshotInputs(versionId, watermark, maxChanges,
                watermark.minus(RetentionWindow.PERIOD));
    }

    List<SnapshotInput> findIncrementalSnapshotInputs(long versionId, Instant watermark, int maxChanges,
                                                     Instant cutoff) {
        if (maxChanges <= 0) throw new IllegalArgumentException("maxChanges must be positive");
        return jdbcTemplate.query(connection -> {
            var statement = connection.prepareStatement("""
                WITH changes AS MATERIALIZED (
                    SELECT input.id, input.article_ref, input.article_input_fingerprint,
                           input.normalized_title, input.embedding_artifact_id, artifact.vector_hash
                    FROM story_article_inputs input
                    JOIN story_embedding_artifacts artifact ON artifact.id = input.embedding_artifact_id
                    LEFT JOIN story_memberships membership
                      ON membership.clustering_version_id = input.clustering_version_id
                     AND membership.article_ref = input.article_ref AND membership.current_marker = 1
                    WHERE input.clustering_version_id = ? AND input.current_marker = 1
                      AND EXISTS (SELECT 1 FROM articles article
                                  WHERE article.id = input.article_id AND article.first_seen_at >= ?)
                      AND input.input_disposition = 'INCLUDE' AND input.embedding_status = 'READY'
                      AND artifact.status = 'READY' AND input.effective_at <= ?
                      AND (membership.id IS NULL
                        OR membership.article_input_fingerprint <> input.article_input_fingerprint)
                    ORDER BY input.effective_at DESC, input.article_ref DESC LIMIT ?
                ), frozen AS (
                    SELECT id AS article_input_id, article_ref, article_input_fingerprint,
                           normalized_title, embedding_artifact_id, vector_hash FROM changes
                    UNION ALL
                    SELECT member.article_input_id, member.article_ref, member.article_input_fingerprint,
                           member.normalized_title, member.embedding_artifact_id, member.vector_hash
                    FROM story_memberships membership
                    JOIN story_assignment_decisions decision ON decision.id = membership.decision_id
                    JOIN story_snapshot_members member
                      ON member.snapshot_id = decision.snapshot_id
                     AND member.article_input_id = decision.article_input_id
                    WHERE membership.clustering_version_id = ? AND membership.current_marker = 1
                      AND NOT EXISTS (SELECT 1 FROM changes WHERE changes.article_ref = membership.article_ref)
                    UNION ALL
                    SELECT input.id, input.article_ref, input.article_input_fingerprint,
                           input.normalized_title, NULL::bigint, NULL::varchar
                    FROM story_article_inputs input
                    LEFT JOIN story_embedding_artifacts artifact ON artifact.id = input.embedding_artifact_id
                    WHERE input.clustering_version_id = ? AND input.current_marker = 1
                      AND input.input_disposition = 'INCLUDE' AND input.effective_at <= ?
                      AND (input.embedding_status <> 'READY' OR artifact.status IS DISTINCT FROM 'READY')
                      AND NOT EXISTS (SELECT 1 FROM story_memberships membership
                        WHERE membership.clustering_version_id = input.clustering_version_id
                          AND membership.article_ref = input.article_ref AND membership.current_marker = 1)
                )
                SELECT input.id AS article_input_id, input.article_id, frozen.article_ref,
                       frozen.article_input_fingerprint, input.effective_at, input.effective_at_source,
                       frozen.normalized_title, input.title_input_hash,
                       frozen.embedding_artifact_id, frozen.vector_hash, artifact.embedding_dimension
                FROM frozen JOIN story_article_inputs input ON input.id = frozen.article_input_id
                LEFT JOIN story_embedding_artifacts artifact ON artifact.id = frozen.embedding_artifact_id
                WHERE EXISTS (SELECT 1 FROM articles article
                              WHERE article.id = input.article_id AND article.first_seen_at >= ?)
                ORDER BY input.effective_at, frozen.article_ref
                """);
            statement.setLong(1, versionId);
            statement.setTimestamp(2, Timestamp.from(cutoff));
            statement.setTimestamp(3, Timestamp.from(watermark));
            statement.setInt(4, maxChanges);
            statement.setLong(5, versionId);
            statement.setLong(6, versionId);
            statement.setTimestamp(7, Timestamp.from(watermark));
            statement.setTimestamp(8, Timestamp.from(cutoff));
            statement.setFetchSize(256);
            return statement;
        }, (row, index) -> new SnapshotInput(row.getLong("article_input_id"),
                row.getString("article_ref"), row.getString("article_input_fingerprint"),
                row.getTimestamp("effective_at").toInstant(), row.getString("effective_at_source"),
                row.getString("normalized_title"), row.getString("title_input_hash"),
                row.getLong("embedding_artifact_id"), row.getString("vector_hash"), null,
                row.getInt("embedding_dimension"), null, row.getLong("article_id")));
    }

    Snapshot ensureSnapshot(
            ClusteringVersion version,
            Instant watermark,
            String snapshotKey,
            String inputHash,
            List<SnapshotInput> inputs,
            Instant now
    ) {
        int inserted = jdbcTemplate.update("""
                INSERT INTO story_snapshots (
                    clustering_version_id, snapshot_key, snapshot_watermark,
                    snapshot_input_hash, created_at
                ) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, version.id(), snapshotKey, Timestamp.from(watermark), inputHash,
                Timestamp.from(now));
        Snapshot snapshot = jdbcTemplate.queryForObject("""
                SELECT id, clustering_version_id, snapshot_key, snapshot_watermark,
                       snapshot_input_hash
                FROM story_snapshots
                WHERE clustering_version_id = ? AND snapshot_key = ?
                """, (resultSet, rowNum) -> new Snapshot(
                resultSet.getLong("id"),
                resultSet.getLong("clustering_version_id"),
                resultSet.getString("snapshot_key"),
                resultSet.getTimestamp("snapshot_watermark").toInstant(),
                resultSet.getString("snapshot_input_hash"),
                inserted == 1), version.id(), snapshotKey);
        if (!snapshot.inputHash().equals(inputHash)
                || !snapshot.watermark().equals(watermark)) {
            throw new IllegalStateException("Snapshot key collision detected");
        }
        if (!snapshot.created() && isCompacted(snapshot.id())) return snapshot;
        int memberCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?
                """, Integer.class, snapshot.id());
        if (memberCount != inputs.size()) {
            jdbcTemplate.batchUpdate("""
                        INSERT INTO story_snapshot_members (
                            snapshot_id, clustering_version_id, article_input_id,
                            article_ref, article_input_fingerprint,
                            embedding_artifact_id, vector_hash, normalized_title
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """, inputs, 512, (statement, input) -> {
                statement.setLong(1, snapshot.id());
                statement.setLong(2, version.id());
                statement.setLong(3, input.articleInputId());
                statement.setString(4, input.articleRef());
                statement.setString(5, input.articleInputFingerprint());
                if (input.embeddingArtifactId() == 0) {
                    statement.setNull(6, Types.BIGINT);
                } else {
                    statement.setLong(6, input.embeddingArtifactId());
                }
                statement.setString(7, input.vectorHash());
                statement.setString(8, input.normalizedTitle());
            });
            memberCount = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM story_snapshot_members WHERE snapshot_id = ?
                    """, Integer.class, snapshot.id());
        }
        if (memberCount != inputs.size()) {
            throw new IllegalStateException(
                    "Snapshot member count differs from its canonical input");
        }
        var articleSets = new SnapshotArticleSets(jdbcTemplate);
        if (snapshot.created() && inputs.stream().allMatch(input -> input.articleId() > 0)) {
            // These IDs came from the canonical input query: avoid rereading every new member.
            articleSets.create(snapshot.id(), inputs.stream().mapToLong(SnapshotInput::articleId).toArray());
        } else {
            while (!articleSets.prepareBatch(snapshot.id(), 5000)) {
                // Retry and legacy callers retain resumable preparation from immutable members.
            }
        }
        return snapshot;
    }

    boolean isCompacted(long snapshotId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM story_snapshot_retention WHERE snapshot_id = ?)
                """, Boolean.class, snapshotId));
    }

    Optional<RunClaim> claimRun(
            ClusteringVersion version,
            Snapshot snapshot,
            StorySnapshotService.RunMode mode,
            String runKey,
            Instant now,
            Duration claimTimeout
    ) {
        jdbcTemplate.query("SELECT pg_advisory_xact_lock(?)", resultSet -> null, version.id());
        long fencingToken = jdbcTemplate.queryForObject("""
                SELECT COALESCE(MAX(fencing_token), -1) + 1
                FROM story_processing_runs
                WHERE clustering_version_id = ?
                """, Long.class, version.id());
        jdbcTemplate.update("""
                INSERT INTO story_processing_runs (
                    run_key, clustering_version_id, snapshot_id, run_mode,
                    status, fencing_token, started_at
                ) VALUES (?, ?, ?, ?, 'RUNNING', ?, ?)
                ON CONFLICT (run_key) DO NOTHING
                """, runKey, version.id(), snapshot.id(), mode.name(),
                fencingToken, Timestamp.from(now));
        List<RunState> states = jdbcTemplate.query("""
                SELECT id, status, started_at, fencing_token
                FROM story_processing_runs
                WHERE run_key = ?
                FOR UPDATE
                """, (resultSet, rowNum) -> new RunState(
                resultSet.getLong("id"),
                resultSet.getString("status"),
                resultSet.getTimestamp("started_at").toInstant(),
                resultSet.getLong("fencing_token")), runKey);
        if (states.isEmpty()) {
            return Optional.empty();
        }
        RunState state = states.getFirst();
        boolean newlyInserted = state.fencingToken() == fencingToken
                && "RUNNING".equals(state.status())
                && state.startedAt().equals(now);
        boolean stale = "RUNNING".equals(state.status())
                && !state.startedAt().plus(claimTimeout).isAfter(now);
        boolean unpublished = "SUCCEEDED".equals(state.status())
                && Boolean.FALSE.equals(jdbcTemplate.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM story_publish_commits WHERE snapshot_id = ?)
                    """, Boolean.class, snapshot.id()));
        boolean retryable = "FAILED".equals(state.status()) || stale || unpublished;
        if (!newlyInserted && !retryable) {
            return Optional.empty();
        }
        if (retryable) {
            fencingToken = jdbcTemplate.queryForObject("""
                    SELECT COALESCE(MAX(fencing_token), -1) + 1
                    FROM story_processing_runs
                    WHERE clustering_version_id = ?
                    """, Long.class, version.id());
            jdbcTemplate.update("""
                    UPDATE story_processing_runs
                    SET status = 'RUNNING', fencing_token = ?, started_at = ?,
                        completed_at = NULL, read_article_count = 0,
                        changed_article_count = 0, skipped_article_count = 0,
                        failed_article_count = 0, candidate_count = 0
                    WHERE id = ?
                    """, fencingToken, Timestamp.from(now), state.id());
        }
        return Optional.of(new RunClaim(state.id(), fencingToken));
    }

    StoryPartitionService.SnapshotRules loadPartitionRules(long snapshotId) {
        return jdbcTemplate.queryForObject("""
                SELECT snapshot.id, snapshot.snapshot_key, snapshot.snapshot_input_hash,
                       version.version_key, version.embedding_dimension,
                       version.candidate_window_hours, version.candidate_similarity_threshold,
                       version.candidate_search_mode, version.component_rule_version
                FROM story_snapshots snapshot
                JOIN story_clustering_versions version ON version.id = snapshot.clustering_version_id
                WHERE snapshot.id = ?
                  AND EXISTS (SELECT 1 FROM story_processing_runs run WHERE run.snapshot_id = snapshot.id)
                """, (resultSet, rowNum) -> new StoryPartitionService.SnapshotRules(
                resultSet.getLong("id"), resultSet.getString("snapshot_key"),
                resultSet.getString("snapshot_input_hash"), resultSet.getString("version_key"),
                resultSet.getInt("embedding_dimension"), resultSet.getInt("candidate_window_hours"),
                resultSet.getBigDecimal("candidate_similarity_threshold"),
                resultSet.getString("candidate_search_mode"), resultSet.getString("component_rule_version")),
                snapshotId);
    }

    List<SnapshotInput> loadSnapshotInputs(long snapshotId) {
        return loadSnapshotInputs(snapshotId, false);
    }

    List<SnapshotInput> loadIncrementalSnapshotInputs(long snapshotId) {
        return loadSnapshotInputs(snapshotId, true);
    }

    List<SnapshotInput> loadIncrementalSnapshotInputs(long snapshotId, Set<String> changedArticleRefs,
            List<ExistingAssignment> assignments, int windowHours) {
        // Keep the complete frozen logical input, including unrelated historical metadata.
        List<SnapshotInput> inputs = loadSnapshotInputs(snapshotId, false, false);
        Duration window = Duration.ofHours(windowHours);
        List<Instant> changedTimes = inputs.stream()
                .filter(input -> changedArticleRefs.contains(input.articleRef()))
                .map(SnapshotInput::effectiveAt).toList();
        Set<String> vectorRefs = new HashSet<>();
        int nextChange = 0;
        for (var input : inputs) {
            while (nextChange < changedTimes.size()
                    && input.effectiveAt().isAfter(changedTimes.get(nextChange).plus(window))) nextChange++;
            if (nextChange < changedTimes.size()
                    && !input.effectiveAt().isBefore(changedTimes.get(nextChange).minus(window))) {
                vectorRefs.add(input.articleRef());
            }
        }
        Set<UUID> groups = new HashSet<>();
        for (var assignment : assignments) {
            if (changedArticleRefs.contains(assignment.articleRef()) || vectorRefs.contains(assignment.articleRef())) {
                groups.add(assignment.storyId());
            }
        }
        // Coherence and representative evidence use complete source/possible target groups,
        // including members beyond the changed inputs' candidate windows.
        for (var assignment : assignments) {
            if (groups.contains(assignment.storyId())) vectorRefs.add(assignment.articleRef());
        }
        if (vectorRefs.isEmpty()) return inputs;
        Long[] ids = inputs.stream().filter(input -> vectorRefs.contains(input.articleRef()))
                .map(SnapshotInput::articleInputId).toArray(Long[]::new);
        // A 1536-dimensional vector takes 6 KiB before Java object overhead.
        // Keep small worksets eager, but never allocate the entire dense window.
        if (ids.length > 8192) {
            return new PagedInputs(inputs, ids, page -> loadVectorPage(snapshotId, page));
        }
        Map<Long, float[]> vectors = loadVectorPage(snapshotId, ids);
        return inputs.stream().map(input -> new SnapshotInput(input.articleInputId(), input.articleRef(),
                input.articleInputFingerprint(), input.effectiveAt(), input.effectiveAtSource(), input.normalizedTitle(),
                input.titleInputHash(), input.embeddingArtifactId(), input.vectorHash(), null,
                input.embeddingDimension(), vectors.get(input.articleInputId()), input.articleId())).toList();
    }

    static final class PagedInputs extends java.util.AbstractList<SnapshotInput> {
        private final List<SnapshotInput> inputs;
        final Long[] vectorIds;
        final java.util.function.Function<Long[], Map<Long, float[]>> loader;

        PagedInputs(List<SnapshotInput> inputs, Long[] vectorIds,
                    java.util.function.Function<Long[], Map<Long, float[]>> loader) {
            this.inputs = inputs;
            this.vectorIds = vectorIds;
            this.loader = loader;
        }

        @Override public SnapshotInput get(int index) { return inputs.get(index); }
        @Override public int size() { return inputs.size(); }
    }

    private Map<Long, float[]> loadVectorPage(long snapshotId, Long[] ids) {
        Map<Long, float[]> vectors = new HashMap<>();
        jdbcTemplate.query(connection -> {
            var statement = connection.prepareStatement("""
                    SELECT member.article_input_id, artifact.vector_bytes,
                           member.vector_hash, artifact.embedding_dimension
                    FROM story_snapshot_members member
                    JOIN story_embedding_artifacts artifact
                      ON artifact.id = member.embedding_artifact_id AND artifact.vector_hash = member.vector_hash
                    WHERE member.snapshot_id = ? AND member.article_input_id = ANY (?)
                    """);
            statement.setLong(1, snapshotId);
            statement.setArray(2, connection.createArrayOf("bigint", ids));
            statement.setFetchSize(256);
            return statement;
        }, (org.springframework.jdbc.core.RowCallbackHandler) row -> vectors.put(row.getLong("article_input_id"),
                ExactCosine.decode(row.getBytes("vector_bytes"), row.getInt("embedding_dimension"),
                        row.getString("vector_hash"))));
        if (vectors.size() != ids.length) {
            throw new IllegalStateException("Incomplete immutable snapshot vector page");
        }
        return vectors;
    }

    private List<SnapshotInput> loadSnapshotInputs(long snapshotId, boolean decodeVectors) {
        return loadSnapshotInputs(snapshotId, decodeVectors, true);
    }

    private List<SnapshotInput> loadSnapshotInputs(long snapshotId, boolean decodeVectors, boolean loadVectors) {
        return jdbcTemplate.query(connection -> {
            var statement = connection.prepareStatement("""
                SELECT input.id AS article_input_id, input.article_id, input.article_ref,
                       member.article_input_fingerprint, input.effective_at,
                       input.effective_at_source, member.normalized_title, input.title_input_hash,
                       artifact.id AS embedding_artifact_id, member.vector_hash,
                       %s AS vector_bytes, artifact.embedding_dimension
                FROM story_snapshot_members member
                JOIN story_article_inputs input ON input.id = member.article_input_id
                JOIN story_embedding_artifacts artifact
                  ON artifact.id = member.embedding_artifact_id
                 AND artifact.vector_hash = member.vector_hash
                WHERE member.snapshot_id = ?
                ORDER BY input.effective_at, input.article_ref
                """.formatted(loadVectors ? "artifact.vector_bytes" : "NULL::bytea"));
            statement.setLong(1, snapshotId);
            statement.setFetchSize(256);
            return statement;
        }, (resultSet, rowNum) -> {
            byte[] bytes = resultSet.getBytes("vector_bytes");
            String hash = resultSet.getString("vector_hash");
            int dimension = resultSet.getInt("embedding_dimension");
            return new SnapshotInput(
                    resultSet.getLong("article_input_id"),
                    resultSet.getString("article_ref"),
                    resultSet.getString("article_input_fingerprint"),
                    resultSet.getTimestamp("effective_at").toInstant(),
                    resultSet.getString("effective_at_source"),
                    resultSet.getString("normalized_title"),
                    resultSet.getString("title_input_hash"),
                    resultSet.getLong("embedding_artifact_id"),
                    hash, decodeVectors ? null : bytes, dimension,
                    decodeVectors ? ExactCosine.decode(bytes, dimension, hash) : null, resultSet.getLong("article_id"));
        });
    }

    Set<String> findChangedArticleRefs(long snapshotId) {
        return jdbcTemplate.queryForList("""
                SELECT member.article_ref
                FROM story_snapshot_members member
                LEFT JOIN story_memberships membership
                  ON membership.clustering_version_id = member.clustering_version_id
                 AND membership.article_ref = member.article_ref
                 AND membership.current_marker = 1
                WHERE member.snapshot_id = ?
                  AND member.embedding_artifact_id IS NOT NULL
                  AND (membership.id IS NULL
                    OR membership.article_input_fingerprint <> member.article_input_fingerprint)
                """, String.class, snapshotId).stream().collect(Collectors.toSet());
    }

    List<ExistingAssignment> findExistingAssignments(long versionId) {
        return findExistingAssignments(versionId, Instant.EPOCH);
    }

    List<ExistingAssignment> findExistingAssignments(long versionId, Instant cutoff) {
        return jdbcTemplate.query("""
                SELECT membership.article_ref, membership.story_id,
                       COALESCE(
                       (SELECT preferred.article_ref FROM story_memberships preferred
                        JOIN articles retained ON retained.id = preferred.article_id
                        WHERE preferred.story_id = story.id AND preferred.current_marker = 1
                          AND preferred.article_ref = story.representative_article_ref
                          AND retained.first_seen_at >= ? LIMIT 1),
                       (SELECT candidate.article_ref FROM story_memberships candidate
                        JOIN articles retained ON retained.id = candidate.article_id
                        WHERE candidate.story_id = story.id AND candidate.current_marker = 1
                          AND retained.first_seen_at >= ?
                        ORDER BY retained.first_seen_at, candidate.article_ref LIMIT 1))
                           AS representative_article_ref
                FROM story_memberships membership
                JOIN stories story ON story.id = membership.story_id
                JOIN articles article ON article.id = membership.article_id
                WHERE membership.clustering_version_id = ?
                  AND article.first_seen_at >= ?
                  AND membership.current_marker = 1
                  AND story.state <> 'SUPERSEDED'
                ORDER BY membership.article_ref
                """, (resultSet, rowNum) -> new ExistingAssignment(
                resultSet.getString("article_ref"),
                resultSet.getObject("story_id", UUID.class),
                resultSet.getString("representative_article_ref")),
                Timestamp.from(cutoff), Timestamp.from(cutoff), versionId, Timestamp.from(cutoff));
    }

    void insertDecision(
            ClusteringVersion version,
            Snapshot snapshot,
            RunClaim run,
            StorySnapshotService.PairDecision decision,
            String decisionHash,
            Instant now
    ) {
        SnapshotInput left = decision.left();
        SnapshotInput right = decision.right();
        jdbcTemplate.update("""
                INSERT INTO story_pair_decisions (
                    decision_hash, clustering_version_id, run_id, snapshot_id,
                    left_article_input_id, right_article_input_id,
                    left_article_ref, right_article_ref,
                    left_article_input_fingerprint, right_article_input_fingerprint,
                    left_effective_at, right_effective_at,
                    left_effective_at_source, right_effective_at_source,
                    left_title_input_hash, right_title_input_hash,
                    left_embedding_artifact_id, right_embedding_artifact_id,
                    left_vector_hash, right_vector_hash, cosine_similarity,
                    time_distance_seconds, candidate_rank, candidate_window_hours,
                    similarity_threshold, pair_rule_version, result,
                    triggered_rule, top_one_below_threshold, non_decisive_evidence,
                    created_at
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                )
                ON CONFLICT DO NOTHING
                """, decisionHash, version.id(), run.id(), snapshot.id(),
                left.articleInputId(), right.articleInputId(),
                left.articleRef(), right.articleRef(),
                left.articleInputFingerprint(), right.articleInputFingerprint(),
                Timestamp.from(left.effectiveAt()), Timestamp.from(right.effectiveAt()),
                left.effectiveAtSource(), right.effectiveAtSource(),
                left.titleInputHash(), right.titleInputHash(),
                left.embeddingArtifactId(), right.embeddingArtifactId(),
                left.vectorHash(), right.vectorHash(), decision.similarity(),
                decision.timeDistanceSeconds(), decision.rank(), version.windowHours(),
                version.threshold(), version.pairRuleVersion(), decision.result(),
                decision.triggeredRule(), decision.topOneBelowThreshold(),
                "{\"non_decisive\":true,\"search_mode\":\""
                        + version.searchMode() + "\"}",
                Timestamp.from(now));
    }

    void completeRun(
            RunClaim claim,
            int readArticles,
            int changedArticles,
            int skippedArticles,
            long candidateCount,
            Instant now
    ) {
        int updated = jdbcTemplate.update("""
                UPDATE story_processing_runs
                SET status = 'SUCCEEDED', completed_at = ?, read_article_count = ?,
                    changed_article_count = ?, skipped_article_count = ?,
                    failed_article_count = 0, candidate_count = ?
                WHERE id = ? AND status = 'RUNNING' AND fencing_token = ?
                """, Timestamp.from(now), readArticles, changedArticles, skippedArticles,
                candidateCount, claim.id(), claim.fencingToken());
        if (updated != 1) {
            throw new IllegalStateException("Story run lost its fencing token");
        }
    }

    void failRun(RunClaim claim, int failedArticles, Instant now) {
        jdbcTemplate.update("""
                UPDATE story_processing_runs
                SET status = 'FAILED', completed_at = ?, failed_article_count = ?
                WHERE id = ? AND status = 'RUNNING' AND fencing_token = ?
                """, Timestamp.from(now), failedArticles, claim.id(), claim.fencingToken());
    }

    void discardRun(RunClaim claim, Instant now) {
        jdbcTemplate.update("""
                UPDATE story_processing_runs SET status = 'DISCARDED', completed_at = ?
                WHERE id = ? AND status = 'RUNNING' AND fencing_token = ?
                """, Timestamp.from(now), claim.id(), claim.fencingToken());
    }

    record ClusteringVersion(
            long id,
            String key,
            int dimension,
            int windowHours,
            BigDecimal threshold,
            String searchMode,
            String pairRuleVersion
    ) {
    }

    record SnapshotInput(
            long articleInputId,
            String articleRef,
            String articleInputFingerprint,
            Instant effectiveAt,
            String effectiveAtSource,
            String normalizedTitle,
            String titleInputHash,
            long embeddingArtifactId,
            String vectorHash,
            byte[] vectorBytes,
            int embeddingDimension,
            float[] decodedVector,
            long articleId
    ) {
        SnapshotInput(long articleInputId, String articleRef, String articleInputFingerprint,
                      Instant effectiveAt, String effectiveAtSource, String normalizedTitle, String titleInputHash,
                      long embeddingArtifactId, String vectorHash, byte[] vectorBytes, int embeddingDimension,
                      float[] decodedVector) {
            this(articleInputId, articleRef, articleInputFingerprint, effectiveAt, effectiveAtSource,
                    normalizedTitle, titleInputHash, embeddingArtifactId, vectorHash, vectorBytes,
                    embeddingDimension, decodedVector, 0);
        }

        SnapshotInput(long articleInputId, String articleRef, String articleInputFingerprint,
                      Instant effectiveAt, String effectiveAtSource, String normalizedTitle, String titleInputHash,
                      long embeddingArtifactId, String vectorHash, byte[] vectorBytes, int embeddingDimension) {
            this(articleInputId, articleRef, articleInputFingerprint, effectiveAt, effectiveAtSource,
                    normalizedTitle, titleInputHash, embeddingArtifactId, vectorHash, vectorBytes,
                    embeddingDimension, null);
        }

        SnapshotInput(long articleInputId, String articleRef, String articleInputFingerprint,
                      Instant effectiveAt, String effectiveAtSource, String titleInputHash,
                      long embeddingArtifactId, String vectorHash, byte[] vectorBytes,
                      int embeddingDimension) {
            this(articleInputId, articleRef, articleInputFingerprint, effectiveAt, effectiveAtSource,
                    null, titleInputHash, embeddingArtifactId, vectorHash, vectorBytes,
                    embeddingDimension);
        }
    }

    record ExistingAssignment(String articleRef, UUID storyId, String representativeArticleRef) { }

    record Snapshot(
            long id,
            long versionId,
            String key,
            Instant watermark,
            String inputHash,
            boolean created
    ) {
    }

    record RunClaim(long id, long fencingToken) {
    }

    record RetrySnapshot(Snapshot snapshot, int memberCount) {
    }

    private record RunState(long id, String status, Instant startedAt, long fencingToken) {
    }
}
