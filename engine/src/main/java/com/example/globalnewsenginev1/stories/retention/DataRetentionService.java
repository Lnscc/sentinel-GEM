package com.example.globalnewsenginev1.stories.retention;

import com.example.globalnewsenginev1.retention.RetentionWindow;

import com.example.globalnewsenginev1.stories.snapshot.StoryLocationMaterializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One restartable transaction; no table rebuild, reset, or unbounded delete. */
@Service
public class DataRetentionService {
    private static final long LOCK = 71_131_007;
    private static final Duration PROVIDER_GRACE = Duration.ofMinutes(30);
    private static final int PROJECTION_PAGE_SIZE = 5000;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final StoryLocationMaterializer locations;
    private final int batchSize;
    private final int dependencyBatchSize;
    private final int memberBatchSize;
    private final Duration snapshotLease;

    public DataRetentionService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                StoryLocationMaterializer locations, int batchSize) {
        this(jdbc, manager, locations, batchSize, 5_000);
    }

    public DataRetentionService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                StoryLocationMaterializer locations,
                                int batchSize,int memberBatchSize) {
        this(jdbc,manager,locations,batchSize,memberBatchSize,Math.min(batchSize*10,5000));
    }

    public DataRetentionService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                StoryLocationMaterializer locations,int batchSize,
                                int memberBatchSize,int dependencyBatchSize) {
        this(jdbc,manager,locations,batchSize,memberBatchSize,dependencyBatchSize,Duration.ofMinutes(30));
    }

    @Autowired
    public DataRetentionService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                StoryLocationMaterializer locations,
                                @Value("${data.retention.batch-size:100}") int batchSize,
                                @Value("${data.retention.member-batch-size:5000}") int memberBatchSize,
                                @Value("${stories.snapshots.claim-timeout:PT30M}") Duration snapshotLease) {
        this(jdbc,manager,locations,batchSize,memberBatchSize,Math.min(batchSize*10,5000),snapshotLease);
    }

    public DataRetentionService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                StoryLocationMaterializer locations,int batchSize,
                                int memberBatchSize,int dependencyBatchSize,Duration snapshotLease) {
        if (batchSize < 1 || batchSize > 5000) throw new IllegalArgumentException("Invalid retention batch size");
        if (memberBatchSize < 1 || memberBatchSize > 50_000) throw new IllegalArgumentException("Invalid snapshot member batch size");
        if (dependencyBatchSize < 1 || dependencyBatchSize > 5000) throw new IllegalArgumentException("Invalid dependency batch size");
        if (snapshotLease == null || snapshotLease.isZero() || snapshotLease.isNegative()) throw new IllegalArgumentException("Invalid snapshot claim timeout");
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(60);
        this.locations = locations;
        this.batchSize = batchSize;
        this.dependencyBatchSize = dependencyBatchSize;
        this.memberBatchSize = memberBatchSize;
        this.snapshotLease = snapshotLease;
    }

    public Result clean(Instant now) {
        if (now == null) throw new IllegalArgumentException("now is required");
        return transaction.execute(status -> cleanLocked(now));
    }

    private Result cleanLocked(Instant now) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, LOCK)))
            return new Result(true, 0, Map.of());
        for (Long version : jdbc.queryForList("SELECT id FROM story_clustering_versions ORDER BY id", Long.class)) {
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, version)))
                return new Result(true, 0, Map.of());
        }
        jdbc.execute("SET LOCAL statement_timeout = '10s'");
        jdbc.execute("SET LOCAL lock_timeout = '250ms'");
        jdbc.execute("SET LOCAL data.retention = 'on'");
        jdbc.execute("CREATE TEMP TABLE data_retention_scope (table_name TEXT, row_key TEXT, PRIMARY KEY(table_name,row_key)) ON COMMIT DROP");
        Instant cutoff = now.minus(RetentionWindow.PERIOD);
        var counts = new LinkedHashMap<String, Integer>();
        counts.put("stale_runs", jdbc.update("UPDATE story_processing_runs SET status='FAILED',completed_at=? WHERE id IN (SELECT id FROM story_processing_runs WHERE status IN ('PENDING','RUNNING') AND started_at < ? ORDER BY id LIMIT ?)", ts(now), ts(now.minus(snapshotLease)),batchSize));
        jdbc.execute("CREATE TEMP TABLE retention_articles (id BIGINT PRIMARY KEY, ref TEXT UNIQUE) ON COMMIT DROP");
        int articles = jdbc.update("""
                INSERT INTO retention_articles
                SELECT article.id, article.url_hash FROM articles article
                WHERE article.first_seen_at < ? AND NOT EXISTS (
                    SELECT 1 FROM story_article_inputs input
                    JOIN story_snapshot_members member ON member.article_input_id = input.id
                    JOIN story_processing_runs run ON run.snapshot_id = member.snapshot_id
                    WHERE input.article_id = article.id AND run.status IN ('PENDING','RUNNING')
                      AND run.started_at >= ?)
                  AND NOT EXISTS (
                    SELECT 1 FROM story_article_inputs input
                    JOIN story_embedding_attempts attempt ON attempt.embedding_artifact_id = input.embedding_artifact_id
                    WHERE input.article_id = article.id AND attempt.status = 'PENDING' AND attempt.started_at >= ?)
                ORDER BY article.first_seen_at, article.id LIMIT ? FOR UPDATE OF article SKIP LOCKED
                """, ts(cutoff), ts(now.minus(snapshotLease)), ts(now.minus(PROVIDER_GRACE)), batchSize);
        jdbc.execute("CREATE TEMP TABLE retention_inputs ON COMMIT DROP AS SELECT input.id FROM story_article_inputs input JOIN retention_articles article ON article.id=input.article_id");
        jdbc.execute("CREATE UNIQUE INDEX ON retention_inputs(id)");
        jdbc.execute("ANALYZE retention_inputs");
        // All members of these expired input IDs are eligible; do not materialize one
        // temporary string key for each duplicated membership in historical snapshots.
        register("story_article_inputs", "SELECT id::text FROM retention_inputs");
        jdbc.execute("""
                CREATE TEMP TABLE retention_stories ON COMMIT DROP AS
                SELECT story.id, story.clustering_version_id FROM stories story WHERE
                    EXISTS (SELECT 1 FROM story_memberships member JOIN retention_articles article ON article.id=member.article_id WHERE member.story_id=story.id)
                    OR story.identity_anchor_article_ref IN (SELECT ref FROM retention_articles)
                    OR story.representative_article_ref IN (SELECT ref FROM retention_articles)
                """);
        jdbc.execute("CREATE UNIQUE INDEX ON retention_stories(id)");
        jdbc.execute("""
                CREATE TEMP TABLE retention_empty_stories ON COMMIT DROP AS
                SELECT story.id FROM retention_stories story WHERE NOT EXISTS (
                    SELECT 1 FROM story_memberships member WHERE member.story_id=story.id AND member.current_marker=1
                        AND NOT EXISTS (SELECT 1 FROM retention_articles article WHERE article.id=member.article_id))
                """);
        jdbc.execute("CREATE UNIQUE INDEX ON retention_empty_stories(id)");

        register("story_assignment_decisions", "SELECT id::text FROM story_assignment_decisions WHERE article_input_id IN (SELECT id FROM retention_inputs) OR resulting_story_id IN (SELECT id FROM retention_empty_stories)");
        register("story_memberships", "SELECT id::text FROM story_memberships WHERE article_id IN (SELECT id FROM retention_articles) OR story_id IN (SELECT id FROM retention_empty_stories) OR decision_id IN (SELECT row_key::bigint FROM data_retention_scope WHERE table_name='story_assignment_decisions')");
        remove("story_memberships", counts);
        remove("story_assignment_decisions", counts);
        // A retained assignment may mention a now-expired predecessor. Its actual assignment stays unchanged.
        register("story_assignment_decisions", "SELECT id::text FROM story_assignment_decisions WHERE previous_story_id IN (SELECT id FROM retention_empty_stories)");
        jdbc.update("UPDATE story_assignment_decisions SET previous_story_id=NULL WHERE previous_story_id IN (SELECT id FROM retention_empty_stories)");
        jdbc.update("DELETE FROM data_retention_scope WHERE table_name='story_assignment_decisions'");
        register("story_pair_decisions", "SELECT id::text FROM story_pair_decisions WHERE left_article_input_id IN (SELECT id FROM retention_inputs) OR right_article_input_id IN (SELECT id FROM retention_inputs) ORDER BY id LIMIT ?",dependencyBatchSize);
        deletePreparedPairs();
        remove("story_pair_decisions", counts);
        register("story_lineage", "SELECT id::text FROM story_lineage WHERE predecessor_story_id IN (SELECT id FROM retention_empty_stories) OR successor_story_id IN (SELECT id FROM retention_empty_stories)");
        register("story_state_changes", "SELECT id::text FROM story_state_changes WHERE story_id IN (SELECT id FROM retention_empty_stories)");
        remove("story_lineage", counts);
        remove("story_state_changes", counts);
        counts.put("stories", jdbc.update("DELETE FROM stories WHERE id IN (SELECT id FROM retention_empty_stories)"));
        refreshStories(now, cutoff);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM retention_inputs input CROSS JOIN LATERAL (
                    SELECT 1 FROM story_pair_decisions pair WHERE pair.left_article_input_id=input.id
                    UNION ALL SELECT 1 FROM story_pair_decisions pair WHERE pair.right_article_input_id=input.id
                    LIMIT 1
                ) remaining)
                """,Boolean.class))) return new Result(false,articles,Map.copyOf(counts),true);
        removeMembers(counts);
        // High-fanout historical copies are drained before their input/article parents.
        // Commit this progress instead of repeatedly rolling the whole graph back at timeout.
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM retention_inputs input CROSS JOIN LATERAL (
                    SELECT 1 FROM story_snapshot_members member WHERE member.article_input_id=input.id LIMIT 1
                ) remaining)
                """,Boolean.class))) return new Result(false,articles,Map.copyOf(counts),true);
        counts.put("story_hnsw_shadow_embeddings", jdbc.update("DELETE FROM story_hnsw_shadow_embeddings WHERE article_ref IN (SELECT ref FROM retention_articles)"));
        counts.put("story_article_inputs", jdbc.update("DELETE FROM story_article_inputs WHERE id IN (SELECT id FROM retention_inputs)"));
        boolean sourcesRemain = false;
        for (String table : new String[]{"gdelt_events", "gdelt_mentions", "gdelt_gkg"}) {
            String payload = switch (table) {
                case "gdelt_events" -> "gdelt_event_payloads";
                case "gdelt_mentions" -> "gdelt_mention_payloads";
                default -> "gdelt_gkg_payloads";
            };
            // A recent raw row of an expired article must not become pending again
            // after its parsed domain row disappears. Remove both representations.
            Map<String,Object> deleted=jdbc.queryForMap("WITH victims AS MATERIALIZED (SELECT source.id FROM " + table
                    + " source JOIN retention_articles article ON article.id=source.article_id LIMIT ?), "
                    + "raw_removed AS (DELETE FROM " + payload + " target USING victims WHERE target.id=victims.id RETURNING 1), "
                    + "domain_removed AS (DELETE FROM " + table + " target USING victims WHERE target.id=victims.id RETURNING 1) "
                    + "SELECT (SELECT count(*) FROM raw_removed) payload_rows,(SELECT count(*) FROM domain_removed) domain_rows",dependencyBatchSize);
            counts.merge(payload,((Number)deleted.get("payload_rows")).intValue(),Integer::sum);
            counts.put(table,((Number)deleted.get("domain_rows")).intValue());
            sourcesRemain |= Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM retention_articles article CROSS JOIN LATERAL (SELECT 1 FROM "
                    + table + " source WHERE source.article_id=article.id LIMIT 1) remaining)",Boolean.class));
        }
        if (sourcesRemain) return new Result(false,articles,Map.copyOf(counts),true);
        counts.put("articles", jdbc.update("DELETE FROM articles WHERE id IN (SELECT id FROM retention_articles)"));
        boolean startSweep = Boolean.TRUE.equals(jdbc.queryForObject("SELECT artifact_cursor=0 AND projection_cursor='' FROM data_retention_progress WHERE singleton=1 FOR UPDATE",Boolean.class));
        boolean moreWork = pruneHistory(cutoff, now, counts,startSweep);
        pruneSources(cutoff, now, counts);
        moreWork |= pruneProjectionQueue(counts,startSweep);
        return new Result(false, articles, Map.copyOf(counts),moreWork);
    }

    private void refreshStories(Instant now, Instant cutoff) {
        jdbc.update("""
                UPDATE stories story SET
                    representative_article_ref=chosen.ref,
                    identity_anchor_article_ref=CASE WHEN story.identity_anchor_article_ref IN (SELECT ref FROM retention_articles) THEN chosen.ref ELSE story.identity_anchor_article_ref END,
                    effective_from=chosen.first_at, effective_to=chosen.last_at,
                    optimistic_version=story.optimistic_version+1, updated_at=?
                FROM (
                    SELECT affected.id,
                      (SELECT article.url_hash FROM story_memberships member JOIN articles article ON article.id=member.article_id
                       WHERE member.story_id=affected.id AND member.current_marker=1
                       ORDER BY (article.url_hash=original.representative_article_ref AND article.first_seen_at>=?) DESC,
                           (article.first_seen_at>=?) DESC,article.first_seen_at,article.id LIMIT 1) ref,
                      MIN(input.effective_at) first_at,MAX(input.effective_at) last_at
                    FROM retention_stories affected JOIN stories original ON original.id=affected.id
                    JOIN story_memberships member ON member.story_id=affected.id AND member.current_marker=1
                    JOIN story_article_inputs input ON input.clustering_version_id=member.clustering_version_id
                      AND input.article_ref=member.article_ref AND input.article_input_fingerprint=member.article_input_fingerprint
                    GROUP BY affected.id,original.representative_article_ref
                ) chosen WHERE story.id=chosen.id
                """, ts(now), ts(cutoff), ts(cutoff));
        jdbc.update("""
                UPDATE stories story SET representative_article_id=article.id,
                  representative_canonical_url=article.canonical_url,representative_domain=article.domain,
                  representative_first_seen_at=article.first_seen_at,
                  representative_title=(SELECT page_title FROM gdelt_gkg WHERE article_id=article.id AND page_title IS NOT NULL AND trim(page_title)<>'' ORDER BY source_timestamp,id LIMIT 1),
                  representative_published_at=(SELECT page_precise_pub_timestamp FROM gdelt_gkg WHERE article_id=article.id AND page_precise_pub_timestamp IS NOT NULL ORDER BY source_timestamp,id LIMIT 1),
                  representative_main_image_url=(SELECT main_image_url FROM gdelt_gkg WHERE article_id=article.id AND main_image_url IS NOT NULL ORDER BY source_timestamp,id LIMIT 1),
                  member_count=members.n,source_count=members.sources,independent_report_count=members.reports
                FROM articles article, (
                  SELECT member.story_id,count(*)::integer n,count(DISTINCT source.domain)::integer sources,
                    count(DISTINCT input.title_input_hash)::integer reports
                  FROM retention_stories affected JOIN story_memberships member ON member.story_id=affected.id AND member.current_marker=1
                  JOIN articles source ON source.id=member.article_id
                  JOIN story_article_inputs input ON input.clustering_version_id=member.clustering_version_id
                    AND input.article_ref=member.article_ref AND input.article_input_fingerprint=member.article_input_fingerprint
                  GROUP BY member.story_id
                ) members WHERE story.id=members.story_id AND article.url_hash=story.representative_article_ref
                """);
        Map<Long, Set<UUID>> byVersion = new LinkedHashMap<>();
        jdbc.query("SELECT id,clustering_version_id FROM retention_stories WHERE id NOT IN (SELECT id FROM retention_empty_stories)",
                (RowCallbackHandler) rs -> byVersion.computeIfAbsent(rs.getLong("clustering_version_id"),
                        ignored -> new HashSet<>()).add(rs.getObject("id", UUID.class)));
        byVersion.forEach(locations::refresh);
    }

    private boolean pruneHistory(Instant cutoff, Instant now, Map<String, Integer> counts,boolean startSweep) {
        int limit = dependencyBatchSize;
        register("story_memberships", "SELECT id::text FROM story_memberships WHERE current_marker IS NULL AND created_at < ? ORDER BY id LIMIT ?", ts(cutoff), limit);
        remove("story_memberships", counts);
        register("story_assignment_decisions", "SELECT id::text FROM story_assignment_decisions decision WHERE created_at < ? AND NOT EXISTS (SELECT 1 FROM story_memberships member WHERE member.decision_id=decision.id) ORDER BY id LIMIT ?", ts(cutoff), limit);
        remove("story_assignment_decisions", counts);
        register("story_pair_decisions", "SELECT id::text FROM story_pair_decisions WHERE created_at < ? ORDER BY id LIMIT ?", ts(cutoff), limit);
        deletePreparedPairs();
        remove("story_pair_decisions", counts);
        for (String table : new String[]{"story_lineage", "story_state_changes"}) {
            register(table, "SELECT id::text FROM " + table + " WHERE created_at < ? ORDER BY id LIMIT ?", ts(cutoff), limit);
            remove(table, counts);
        }
        // Article expiry removes its members from every snapshot. Scanning old snapshots
        // again would repeatedly visit their protected evidence without making progress.
        jdbc.update("""
                CREATE TEMP TABLE retention_archive_snapshots ON COMMIT DROP AS
                SELECT snapshot.id FROM story_snapshots snapshot WHERE snapshot.created_at < ?
                  AND NOT EXISTS (SELECT 1 FROM story_processing_runs run WHERE run.snapshot_id=snapshot.id AND run.status IN ('PENDING','RUNNING') AND run.started_at>=?)
                  AND (EXISTS (SELECT 1 FROM story_snapshot_article_sets x WHERE x.snapshot_id=snapshot.id)
                    OR EXISTS (SELECT 1 FROM story_snapshot_retention x WHERE x.snapshot_id=snapshot.id)
                    OR EXISTS (SELECT 1 FROM story_snapshot_retention_preparation x WHERE x.snapshot_id=snapshot.id))
                ORDER BY snapshot.id LIMIT ?
                """, ts(cutoff), ts(now.minus(snapshotLease)), batchSize);
        counts.put("story_snapshot_article_set_chunks",jdbc.update("""
                DELETE FROM story_snapshot_article_set_chunks WHERE (snapshot_id,last_input_id) IN (
                  SELECT snapshot_id,last_input_id FROM story_snapshot_article_set_chunks
                  WHERE snapshot_id IN (SELECT id FROM retention_archive_snapshots) LIMIT ?)
                """,limit));
        register("story_snapshot_article_sets", "SELECT snapshot_id::text FROM story_snapshot_article_sets x WHERE snapshot_id IN (SELECT id FROM retention_archive_snapshots) AND NOT EXISTS (SELECT 1 FROM story_snapshot_article_set_chunks chunk WHERE chunk.snapshot_id=x.snapshot_id)");
        counts.merge("story_snapshot_article_sets", jdbc.update("DELETE FROM story_snapshot_article_sets WHERE snapshot_id IN (SELECT row_key::bigint FROM data_retention_scope WHERE table_name='story_snapshot_article_sets')"), Integer::sum);
        counts.put("story_snapshot_retention_prepared_pairs",jdbc.update("""
                DELETE FROM story_snapshot_retention_prepared_pairs WHERE (snapshot_id,pair_id) IN (
                  SELECT snapshot_id,pair_id FROM story_snapshot_retention_prepared_pairs
                  WHERE snapshot_id IN (SELECT id FROM retention_archive_snapshots) LIMIT ?)
                """,limit));
        counts.put("story_snapshot_retention_preparation",jdbc.update("DELETE FROM story_snapshot_retention_preparation prep WHERE snapshot_id IN (SELECT id FROM retention_archive_snapshots) AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention_prepared_pairs pair WHERE pair.snapshot_id=prep.snapshot_id)"));
        counts.put("story_snapshot_retention",jdbc.update("DELETE FROM story_snapshot_retention WHERE snapshot_id IN (SELECT id FROM retention_archive_snapshots)"));
        register("story_publish_commits", "SELECT id::text FROM story_publish_commits commit WHERE published_at < ? AND id <> (SELECT max(other.id) FROM story_publish_commits other WHERE other.clustering_version_id=commit.clustering_version_id) ORDER BY id LIMIT ?", ts(cutoff),batchSize);
        remove("story_publish_commits", counts);
        counts.put("retry_links",jdbc.update("""
                UPDATE story_processing_runs SET retry_of_run_id=NULL WHERE id IN (
                  SELECT retry.id FROM story_processing_runs retry WHERE retry.retry_of_run_id IN (
                    SELECT previous.id FROM story_processing_runs previous JOIN story_snapshots snapshot ON snapshot.id=previous.snapshot_id
                    WHERE snapshot.created_at < ?)
                  AND NOT (retry.status IN ('PENDING','RUNNING') AND retry.started_at>=?)
                  ORDER BY retry.id LIMIT ?)
                """, ts(cutoff),ts(now.minus(snapshotLease)),limit));
        jdbc.execute("""
                CREATE TEMP TABLE retention_runs ON COMMIT DROP AS
                SELECT run.id,run.snapshot_id FROM story_processing_runs run
                JOIN story_snapshots snapshot ON snapshot.id=run.snapshot_id
                WHERE snapshot.created_at < TIMESTAMPTZ '%s'
                  AND NOT (run.status IN ('PENDING','RUNNING') AND run.started_at>=TIMESTAMPTZ '%s')
                  AND run.id <> (SELECT max(other.id) FROM story_processing_runs other WHERE other.clustering_version_id=run.clustering_version_id)
                  AND NOT EXISTS (SELECT 1 FROM stories story WHERE story.created_by_run_id=run.id OR story.last_changed_by_run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_memberships member WHERE member.valid_from_run_id=run.id OR member.valid_to_run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_assignment_decisions decision WHERE decision.run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_pair_decisions pair WHERE pair.run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_lineage lineage WHERE lineage.run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_state_changes change WHERE change.run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_publish_commits commit WHERE commit.run_id=run.id)
                  AND NOT EXISTS (SELECT 1 FROM story_processing_runs retry WHERE retry.retry_of_run_id=run.id)
                ORDER BY run.id LIMIT %d
                """.formatted(cutoff,now.minus(snapshotLease),batchSize));
        jdbc.update("DELETE FROM story_hnsw_shadow_runs WHERE story_run_id IN (SELECT id FROM retention_runs)");
        counts.put("story_processing_runs", jdbc.update("DELETE FROM story_processing_runs WHERE id IN (SELECT id FROM retention_runs)"));
        boolean snapshotMetadataDeferred=pruneSnapshotMetadata(cutoff,counts);
        long cursor = jdbc.queryForObject("SELECT artifact_cursor FROM data_retention_progress WHERE singleton=1 FOR UPDATE",Long.class);
        boolean moreArtifacts = false;
        // A completed family waits for the other cursor before another sweep starts.
        // Otherwise independently restarting cursors can require many full rescans.
        if (startSweep || cursor != 0) {
            // Cold reference probes cost more than source-row deletes; cap their candidate page separately.
            int artifactPageSize = Math.min(dependencyBatchSize,100);
            jdbc.update("CREATE TEMP TABLE retention_artifact_candidates ON COMMIT DROP AS SELECT id,created_at FROM story_embedding_artifacts WHERE id>? AND created_at<? ORDER BY id LIMIT ?",cursor,ts(cutoff),artifactPageSize);
            jdbc.execute("ANALYZE retention_artifact_candidates");
            int examined = jdbc.queryForObject("SELECT count(*) FROM retention_artifact_candidates",Integer.class);
            long next = examined == artifactPageSize ? jdbc.queryForObject("SELECT max(id) FROM retention_artifact_candidates",Long.class) : 0;
            jdbc.update("UPDATE data_retention_progress SET artifact_cursor=? WHERE singleton=1",next);
            register("story_embedding_artifacts", """
                SELECT artifact.id::text FROM retention_artifact_candidates artifact
                LEFT JOIN LATERAL (SELECT 1 found FROM story_article_inputs input WHERE input.embedding_artifact_id=artifact.id LIMIT 1 OFFSET 0) input_ref ON true
                LEFT JOIN LATERAL (SELECT 1 found FROM story_snapshot_members member WHERE member.embedding_artifact_id=artifact.id LIMIT 1 OFFSET 0) member_ref ON input_ref.found IS NULL
                LEFT JOIN LATERAL (SELECT 1 found FROM story_pair_decisions pair WHERE pair.left_embedding_artifact_id=artifact.id LIMIT 1 OFFSET 0) left_ref ON input_ref.found IS NULL AND member_ref.found IS NULL
                LEFT JOIN LATERAL (SELECT 1 found FROM story_pair_decisions pair WHERE pair.right_embedding_artifact_id=artifact.id LIMIT 1 OFFSET 0) right_ref ON input_ref.found IS NULL AND member_ref.found IS NULL AND left_ref.found IS NULL
                LEFT JOIN LATERAL (SELECT 1 found FROM story_embedding_attempts attempt WHERE attempt.embedding_artifact_id=artifact.id AND attempt.status='PENDING' AND attempt.started_at>=? LIMIT 1 OFFSET 0) pending_ref ON input_ref.found IS NULL AND member_ref.found IS NULL AND left_ref.found IS NULL AND right_ref.found IS NULL
                WHERE artifact.created_at < ? AND input_ref.found IS NULL AND member_ref.found IS NULL
                  AND left_ref.found IS NULL AND right_ref.found IS NULL AND pending_ref.found IS NULL
                    """,ts(now.minus(PROVIDER_GRACE)),ts(cutoff));
            moreArtifacts = examined == artifactPageSize;
        }
        register("story_embedding_attempts", "SELECT id::text FROM story_embedding_attempts WHERE embedding_artifact_id IN (SELECT row_key::bigint FROM data_retention_scope WHERE table_name='story_embedding_artifacts') OR started_at < ? ORDER BY id LIMIT ?", ts(cutoff), limit);
        remove("story_embedding_attempts", counts);
        jdbc.update("DELETE FROM data_retention_scope scope WHERE scope.table_name='story_embedding_artifacts' AND EXISTS (SELECT 1 FROM story_embedding_attempts attempt WHERE attempt.embedding_artifact_id=scope.row_key::bigint)");
        remove("story_embedding_artifacts", counts);
        return moreArtifacts || snapshotMetadataDeferred;
    }

    private boolean pruneSnapshotMetadata(Instant cutoff,Map<String,Integer> counts) {
        Map<String,Integer> snapshotCounts=new LinkedHashMap<>();
        Boolean completed=jdbc.execute((ConnectionCallback<Boolean>) connection -> {
            var savepoint=connection.setSavepoint();
            try {
                jdbc.execute("SET LOCAL statement_timeout = '1s'");
                register("story_snapshots", """
                SELECT snapshot.id::text FROM story_snapshots snapshot WHERE created_at < ?
                  AND NOT EXISTS (SELECT 1 FROM story_processing_runs run WHERE run.snapshot_id=snapshot.id)
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_members member WHERE member.snapshot_id=snapshot.id)
                  AND NOT EXISTS (SELECT 1 FROM story_hnsw_shadow_runs shadow WHERE shadow.snapshot_id=snapshot.id)
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_article_sets archive WHERE archive.snapshot_id=snapshot.id)
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention archive WHERE archive.snapshot_id=snapshot.id)
                  AND NOT EXISTS (SELECT 1 FROM story_snapshot_retention_preparation archive WHERE archive.snapshot_id=snapshot.id)
                ORDER BY id LIMIT ?
                    """, ts(cutoff), batchSize);
                remove("story_snapshots",snapshotCounts);
                return true;
            } catch (QueryTimeoutException | CannotAcquireLockException deferred) {
                // PostgreSQL has aborted this subtransaction; restore it before issuing
                // further SQL so completed article/source cleanup can still commit.
                connection.rollback(savepoint);
                return false;
            } catch (RuntimeException unexpected) {
                connection.rollback(savepoint);
                throw unexpected;
            } finally {
                jdbc.execute("SET LOCAL statement_timeout = '10s'");
                connection.releaseSavepoint(savepoint);
            }
        });
        if (Boolean.TRUE.equals(completed)) {
            snapshotCounts.forEach((table,removed) -> counts.merge(table,removed,Integer::sum));
            return false;
        }
        return true;
    }

    private boolean pruneProjectionQueue(Map<String,Integer> counts,boolean startSweep) {
        String cursor=jdbc.queryForObject("SELECT projection_cursor FROM data_retention_progress WHERE singleton=1 FOR UPDATE",String.class);
        if (!startSweep && cursor.isEmpty()) return false;
        jdbc.update("""
                CREATE TEMP TABLE retention_projection_candidates ON COMMIT DROP AS
                SELECT source_key,article_id,global_event_id,mention_identifier
                FROM story_projection_dirty_sources WHERE source_key > ? ORDER BY source_key LIMIT ?
                """,cursor,PROJECTION_PAGE_SIZE);
        jdbc.execute("ANALYZE retention_projection_candidates");
        int examined=jdbc.queryForObject("SELECT count(*) FROM retention_projection_candidates",Integer.class);
        String next=examined == PROJECTION_PAGE_SIZE
                ? jdbc.queryForObject("SELECT max(source_key) FROM retention_projection_candidates",String.class) : "";
        jdbc.update("UPDATE data_retention_progress SET projection_cursor=? WHERE singleton=1",next);
        counts.put("projection_queue",jdbc.update("""
                DELETE FROM story_projection_dirty_sources target USING (
                  SELECT candidate.source_key FROM retention_projection_candidates candidate
                  LEFT JOIN LATERAL (SELECT 1 found FROM articles article WHERE article.id=candidate.article_id LIMIT 1 OFFSET 0) article_ref
                    ON candidate.article_id IS NOT NULL
                  LEFT JOIN LATERAL (SELECT 1 found FROM gdelt_mentions mention
                    WHERE mention.global_event_id=candidate.global_event_id AND mention.mention_identifier=candidate.mention_identifier LIMIT 1 OFFSET 0) mention_ref
                    ON candidate.global_event_id IS NOT NULL
                  LEFT JOIN LATERAL (SELECT 1 found FROM gdelt_events event
                    WHERE event.global_event_id=candidate.global_event_id AND event.source_url=candidate.mention_identifier LIMIT 1 OFFSET 0) event_ref
                    ON candidate.global_event_id IS NOT NULL AND mention_ref.found IS NULL
                  WHERE (candidate.article_id IS NOT NULL AND article_ref.found IS NULL)
                    OR (candidate.global_event_id IS NOT NULL AND mention_ref.found IS NULL AND event_ref.found IS NULL)
                ) orphan WHERE target.source_key=orphan.source_key
                """));
        return examined == PROJECTION_PAGE_SIZE;
    }

    private void pruneSources(Instant cutoff, Instant now, Map<String, Integer> counts) {
        for (String table : new String[]{"gdelt_events", "gdelt_mentions", "gdelt_gkg"}) {
            counts.merge(table, jdbc.update("DELETE FROM " + table + " WHERE id IN (SELECT id FROM " + table + " WHERE article_id IS NULL AND source_timestamp < ? ORDER BY id LIMIT ?)", ts(cutoff), dependencyBatchSize), Integer::sum);
        }
        for (String table : new String[]{"gdelt_event_payloads", "gdelt_mention_payloads", "gdelt_gkg_payloads", "gdelt_processing_errors", "article_extraction_errors"}) {
            counts.merge(table, jdbc.update("DELETE FROM " + table + " WHERE id IN (SELECT id FROM " + table + " WHERE source_timestamp < ? ORDER BY id LIMIT ?)", ts(cutoff), dependencyBatchSize),Integer::sum);
        }
        counts.put("gdelt_import_files", jdbc.update("""
                DELETE FROM gdelt_import_files WHERE id IN (
                  SELECT file.id FROM gdelt_import_files file WHERE source_timestamp < ? AND started_at < ?
                    AND NOT EXISTS (SELECT 1 FROM gdelt_events x WHERE x.import_file_id=file.id)
                    AND NOT EXISTS (SELECT 1 FROM gdelt_mentions x WHERE x.import_file_id=file.id)
                    AND NOT EXISTS (SELECT 1 FROM gdelt_gkg x WHERE x.import_file_id=file.id)
                    AND NOT EXISTS (SELECT 1 FROM gdelt_event_payloads x WHERE x.import_file_id=file.id)
                    AND NOT EXISTS (SELECT 1 FROM gdelt_mention_payloads x WHERE x.import_file_id=file.id)
                    AND NOT EXISTS (SELECT 1 FROM gdelt_gkg_payloads x WHERE x.import_file_id=file.id)
                    AND NOT EXISTS (SELECT 1 FROM gdelt_processing_errors x WHERE x.import_file_id=file.id)
                  ORDER BY file.id LIMIT ? FOR UPDATE OF file SKIP LOCKED)
                """, ts(cutoff), ts(now.minus(PROVIDER_GRACE)), batchSize));
    }

    private void register(String table, String select, Object... args) {
        jdbc.update("INSERT INTO data_retention_scope SELECT '" + table + "', selected.row_key FROM (" + select + ") selected(row_key) ON CONFLICT DO NOTHING", args);
    }

    private void remove(String table, Map<String, Integer> counts) {
        counts.merge(table, jdbc.update("DELETE FROM " + table + " WHERE id IN (SELECT row_key::bigint FROM data_retention_scope WHERE table_name='" + table + "')"), Integer::sum);
        jdbc.update("DELETE FROM data_retention_scope WHERE table_name=?", table);
    }

    private void removeMembers(Map<String, Integer> counts) {
        counts.merge("story_snapshot_members", jdbc.update("""
                DELETE FROM story_snapshot_members WHERE ctid IN (
                  SELECT member.ctid FROM retention_inputs input
                  JOIN story_snapshot_members member ON member.article_input_id=input.id
                  LIMIT ?)
                """,memberBatchSize), Integer::sum);
        jdbc.update("DELETE FROM data_retention_scope WHERE table_name='story_snapshot_members'");
    }

    private void deletePreparedPairs() {
        jdbc.update("DELETE FROM story_snapshot_retention_prepared_pairs WHERE pair_id IN (SELECT row_key::bigint FROM data_retention_scope WHERE table_name='story_pair_decisions')");
    }

    private static Timestamp ts(Instant value) { return Timestamp.from(value); }

    public record Result(boolean busy, int articlesSelected, Map<String, Integer> removed, boolean moreWork) {
        public Result(boolean busy,int articlesSelected,Map<String,Integer> removed) {
            this(busy,articlesSelected,removed,false);
        }
        public int removedRows() { return removed.values().stream().mapToInt(Integer::intValue).sum(); }
    }
}
