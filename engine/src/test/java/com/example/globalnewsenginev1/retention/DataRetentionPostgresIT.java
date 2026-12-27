package com.example.globalnewsenginev1.retention;

import com.example.globalnewsenginev1.gdelt.GdeltDataset;
import com.example.globalnewsenginev1.stories.snapshot.StoryLocationMaterializer;
import com.example.globalnewsenginev1.stories.retention.DataRetentionService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DataRetentionPostgresIT {
    private static final Instant NOW = Instant.parse("2026-12-05T13:20:00Z");
    private static final UUID STORY = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID EMPTY = UUID.fromString("10000000-0000-0000-0000-000000000002");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;
    private long version;
    private DataRetentionService retention;

    @BeforeEach
    void setUp() {
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        assertThat(url).matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/[a-zA-Z0-9_]+(?:\\?.*)?");
        var source = source(url);
        try (var ignored = source.getConnection()) {
            // A unique schema protects the populated clone from fixture writes.
        } catch (Exception unavailable) {
            assumeTrue(false, "Dedicated local PostgreSQL must be explicitly available");
        }
        admin = new JdbcTemplate(source);
        schema = "gem131_it_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var fixtureSource = source(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        Flyway.configure().dataSource(fixtureSource).locations("classpath:db/migration")
                .schemas(schema).defaultSchema(schema).load().migrate();
        jdbc = new JdbcTemplate(fixtureSource);
        retention = new DataRetentionService(jdbc, new DataSourceTransactionManager(fixtureSource),
                new StoryLocationMaterializer(jdbc), 1);
        version = jdbc.queryForObject("SELECT min(id) FROM story_clustering_versions", Long.class);
        seed();
    }

    @AfterEach
    void cleanSchema() {
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void snapshotMetadataTimeoutKeepsCoreCleanupCommittedAndRetriesWithoutFalseCounts(boolean afterDelete) {
        Instant old=NOW.minus(Duration.ofDays(8));
        jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at) VALUES(2,?,?,?,?,?)",
                version,hash(210),ts(old),hash(211),ts(old));
        AtomicBoolean armed=new AtomicBoolean(true);
        AtomicBoolean budgetRestored=new AtomicBoolean();
        JdbcTemplate interrupted=new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public int update(String sql,Object... args) {
                boolean target=afterDelete
                        ? sql.equals("DELETE FROM data_retention_scope WHERE table_name=?") && args.length==1 && "story_snapshots".equals(args[0])
                        : sql.startsWith("INSERT INTO data_retention_scope") && sql.contains("SELECT snapshot.id::text FROM story_snapshots");
                if(target && armed.getAndSet(false)) super.execute("SELECT pg_sleep(2)");
                if(sql.startsWith("UPDATE data_retention_progress SET artifact_cursor"))
                    budgetRestored.set("10s".equals(super.queryForObject("SELECT current_setting('statement_timeout')",String.class)));
                return super.update(sql,args);
            }
        };
        var yielding=new DataRetentionService(interrupted,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(interrupted),1);
        var first=yielding.clean(NOW);
        assertThat(armed).isFalse(); // real PostgreSQL cancellation occurred, not an injected Java exception
        assertThat(budgetRestored).isTrue();
        assertThat(first.moreWork()).isTrue();
        assertThat(first.removed().getOrDefault("story_snapshots",0)).isZero();
        assertThat(first.removed().get("articles")).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(1);
        assertThat(count("story_memberships")).isEqualTo(1);
        assertThat(count("story_article_inputs")).isEqualTo(1);
        assertThat(count("story_embedding_artifacts")).isEqualTo(1); // later SQL also succeeded after rollback to savepoint
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshots WHERE id=2",Long.class)).isEqualTo(1);
        var retried=retention.clean(NOW);
        assertThat(retried.removed().get("story_snapshots")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshots WHERE id=2",Long.class)).isZero();
        assertThat(count("articles")).isEqualTo(1);
    }

    @Test
    void removesExpiredGraphAndKeepsMixedStoryConsistentAcrossRepeatedWindows() {
        assertThatThrownBy(() -> jdbc.update("DELETE FROM story_embedding_artifacts WHERE id=1"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.execute("SET data.retention='on'; DELETE FROM story_memberships WHERE id=1"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("cannot be deleted");
        jdbc.execute("RESET data.retention");

        var first = retention.clean(NOW);
        assertThat(first.articlesSelected()).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(1);
        assertThat(count("story_article_inputs")).isEqualTo(1);
        assertThat(count("story_memberships")).isEqualTo(1);
        assertThat(count("stories")).isEqualTo(1);
        assertThat(count("story_embedding_artifacts")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT representative_article_ref FROM stories WHERE id=?", String.class, STORY)).isEqualTo(hash(2));
        assertThat(jdbc.queryForObject("SELECT identity_anchor_article_ref FROM stories WHERE id=?", String.class, STORY)).isEqualTo(hash(2));
        assertThat(jdbc.queryForObject("SELECT previous_story_id FROM story_assignment_decisions WHERE id=2", UUID.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT member_count FROM stories WHERE id=?", Integer.class, STORY)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT source_count FROM stories WHERE id=?", Integer.class, STORY)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT independent_report_count FROM stories WHERE id=?", Integer.class, STORY)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT effective_from=effective_to FROM stories WHERE id=?", Boolean.class, STORY)).isTrue();
        assertThat(jdbc.queryForObject("SELECT representative_article_id FROM stories WHERE id=?", Long.class, STORY)).isEqualTo(2);
        assertThat(retention.clean(NOW).articlesSelected()).isZero();
        assertThat(count("articles")).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM story_memberships WHERE id=2"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("cannot be deleted");

        for (int i = 0; i < 5; i++) retention.clean(NOW.plus(Duration.ofDays(8)));
        for (String table : new String[]{"articles", "stories", "story_memberships", "story_assignment_decisions",
                "story_pair_decisions", "story_snapshot_members", "story_article_inputs", "story_embedding_artifacts", "story_embedding_attempts"})
            assertThat(count(table)).as(table).isZero();
        assertThat(count("story_processing_runs")).isLessThanOrEqualTo(1); // highest fencing anchor only
        assertThat(count("story_snapshots")).isLessThanOrEqualTo(1);
    }

    @Test
    void projectionSweepReachesOrphanBehindValidPagesAndFinishesWithArtifactSweep() {
        pinOldArticle();
        jdbc.update("DELETE FROM story_projection_dirty_sources");
        jdbc.update("""
                INSERT INTO story_projection_dirty_sources(source_key,article_id)
                SELECT 'a:' || lpad(id::text,5,'0'),2 FROM generate_series(1,5000) id
                """);
        jdbc.update("INSERT INTO story_projection_dirty_sources(source_key,article_id) VALUES('z:orphan',999)");
        var paged = new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),100,5000,1000);
        var noDelete=paged.clean(NOW);
        assertThat(noDelete.removed().get("projection_queue")).isZero();
        assertThat(noDelete.moreWork()).isTrue();
        assertThat(projectionCursor()).isEqualTo("a:05000");
        assertThat(count("story_projection_dirty_sources")).isEqualTo(5001);
        assertThat(cursor()).isZero(); // artifact sweep is complete and must now wait
        var completed=paged.clean(NOW);
        assertThat(completed.removed().get("projection_queue")).isEqualTo(1);
        assertThat(completed.moreWork()).isFalse();
        assertThat(count("story_projection_dirty_sources")).isEqualTo(5000);
        assertThat(cursor()).isZero();
        assertThat(projectionCursor()).isEmpty();
    }

    @Test
    void projectionSweepFailureRollsBackBothCursorsAndArticleCleanup() {
        jdbc.update("UPDATE data_retention_progress SET artifact_cursor=1,projection_cursor='a:1' WHERE singleton=1");
        jdbc.update("INSERT INTO story_projection_dirty_sources(source_key,article_id) VALUES('z:orphan',999)");
        jdbc.execute("""
                CREATE FUNCTION reject_retention_queue_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Injected after both cursor updates'; END $$;
                CREATE TRIGGER reject_retention_queue_delete BEFORE DELETE ON story_projection_dirty_sources
                  FOR EACH ROW EXECUTE FUNCTION reject_retention_queue_delete();
                """);
        assertThatThrownBy(() -> retention.clean(NOW)).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("Injected after both cursor updates");
        assertThat(cursor()).isEqualTo(1);
        assertThat(projectionCursor()).isEqualTo("a:1");
        assertThat(count("articles")).isEqualTo(2);
        assertThat(count("story_snapshot_members")).isEqualTo(2);
        assertThat(count("story_projection_dirty_sources")).isEqualTo(3);
    }

    @Test
    void artifactScanAdvancesPastReferencedPagesAndWrapsWithoutDeletes() {
        pinOldArticle();
        Instant old=NOW.minus(Duration.ofDays(8));
        jdbc.update("""
                INSERT INTO story_embedding_artifacts(id,embedding_model_id,embedding_model_version,embedding_dimension,title_normalization_version,title_input_hash,status,vector_bytes,vector_hash,vector_norm,ready_at,created_at,updated_at)
                VALUES(3,'test','test',1536,'test',?,'READY',?,?,1,?,?,?)
                """,hash(90),new byte[1536*4],hash(91),ts(old),ts(old),ts(old));
        var paged = new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),1,20_000,1);
        var noDelete = paged.clean(NOW);
        assertThat(noDelete.removed().get("story_embedding_artifacts")).isZero();
        assertThat(noDelete.moreWork()).isTrue();
        assertThat(cursor()).isEqualTo(1);
        assertThat(paged.clean(NOW).moreWork()).isTrue();
        assertThat(count("story_embedding_artifacts")).isEqualTo(2);
        assertThat(cursor()).isEqualTo(3);
        assertThat(paged.clean(NOW).moreWork()).isFalse();
        assertThat(cursor()).isZero();
        assertThat(count("articles")).isEqualTo(2);
        assertThat(count("data_retention_progress")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void artifactSweepSkipsFreshPrefixAndPagesOldReferences(boolean freshPrefix) {
        pinOldArticle();
        Instant old=NOW.minus(Duration.ofDays(8));
        jdbc.update("""
                INSERT INTO story_embedding_artifacts(id,embedding_model_id,embedding_model_version,embedding_dimension,
                  title_normalization_version,title_input_hash,status,vector_bytes,vector_hash,vector_norm,ready_at,created_at,updated_at)
                SELECT id,'test','test',1536,'test',lpad(to_hex(id+10000),64,'0'),'READY',?,
                  lpad(to_hex(id+20000),64,'0'),1,?,CASE WHEN id=204 OR NOT ? THEN ?::timestamptz ELSE ?::timestamptz END,?
                FROM generate_series(3,204) id
                """,new byte[1536*4],ts(NOW),freshPrefix,ts(old),ts(NOW),ts(NOW));
        if(!freshPrefix) jdbc.update("""
                INSERT INTO story_article_inputs(id,clustering_version_id,article_id,article_ref,effective_at,
                  effective_at_source,normalized_title,title_input_hash,title_usability,article_input_fingerprint,
                  embedding_status,embedding_artifact_id,current_marker,created_at,superseded_at)
                SELECT id,?,2,?,?,'FIRST_SEEN_AT','Example title',title_input_hash,'USABLE',
                  lpad(to_hex(id+30000),64,'0'),'READY',id,NULL,?,?
                FROM story_embedding_artifacts WHERE id BETWEEN 3 AND 203
                """,version,hash(2),ts(NOW),ts(NOW),ts(NOW));
        var paged = new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),100,5000,1000);
        for(long expectedCursor : freshPrefix ? new long[]{} : new long[]{101,201}) {
            var result=paged.clean(NOW);
            assertThat(result.moreWork()).isTrue();
            assertThat(result.removed().get("story_embedding_artifacts")).isZero();
            assertThat(cursor()).isEqualTo(expectedCursor);
            assertThat(count("story_embedding_artifacts")).isEqualTo(204);
        }
        var completed=paged.clean(NOW);
        assertThat(completed.removed().get("story_embedding_artifacts")).isEqualTo(1);
        assertThat(completed.moreWork()).isFalse();
        assertThat(cursor()).isZero();
        assertThat(count("story_embedding_artifacts")).isEqualTo(203);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_embedding_artifacts WHERE id BETWEEN 3 AND 203",Long.class))
                .isEqualTo(201);
        assertThat(count("articles")).isEqualTo(2);
    }

    @Test
    void artifactCursorRollsBackWhenALaterSourceCleanupFails() {
        insertOldImport();
        jdbc.update("UPDATE data_retention_progress SET artifact_cursor=1 WHERE singleton=1");
        jdbc.execute("""
                CREATE FUNCTION reject_retention_import_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Injected after cursor update'; END $$;
                CREATE TRIGGER reject_retention_import_delete BEFORE DELETE ON gdelt_import_files
                  FOR EACH ROW EXECUTE FUNCTION reject_retention_import_delete();
                """);
        assertThatThrownBy(() -> retention.clean(NOW)).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("Injected after cursor update");
        assertThat(cursor()).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(2);
        assertThat(count("story_snapshot_members")).isEqualTo(2);
        assertThat(count("gdelt_import_files")).isEqualTo(1);
    }

    @Test
    void pairDependenciesDrainBeforeFrozenMembersAndInputParents() {
        for(int id=1;id<=2;id++) jdbc.update("""
                INSERT INTO story_pair_decisions(id,decision_hash,clustering_version_id,run_id,snapshot_id,
                  left_article_input_id,right_article_input_id,left_article_ref,right_article_ref,
                  left_article_input_fingerprint,right_article_input_fingerprint,left_effective_at,right_effective_at,
                  left_effective_at_source,right_effective_at_source,left_title_input_hash,right_title_input_hash,
                  left_embedding_artifact_id,right_embedding_artifact_id,left_vector_hash,right_vector_hash,
                  cosine_similarity,time_distance_seconds,candidate_window_hours,similarity_threshold,
                  pair_rule_version,result,triggered_rule,created_at)
                VALUES(?,?,?,1,1,1,2,?,?,?,?,?,?,'FIRST_SEEN_AT','FIRST_SEEN_AT',?,?,1,2,?,?,0.9,0,24,0.7,?,'SAME_STORY','test',?)
                """,id,hash(id+70),version,hash(1),hash(2),hash(21),hash(22),ts(NOW.minus(Duration.ofDays(8))),ts(NOW.minus(Duration.ofDays(6))),
                hash(11),hash(12),hash(101),hash(102),"test-"+id,ts(NOW.minus(Duration.ofDays(5))));
        var chunked = new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),1,20_000,1);
        assertThat(chunked.clean(NOW).moreWork()).isTrue();
        assertThat(count("story_pair_decisions")).isEqualTo(1);
        assertThat(count("story_snapshot_members")).isEqualTo(2);
        assertThat(count("story_article_inputs")).isEqualTo(2);
        assertThat(count("articles")).isEqualTo(2);
        chunked.clean(NOW);
        assertThat(count("story_pair_decisions")).isZero();
        assertThat(count("story_article_inputs")).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(GdeltDataset.class)
    void unparsedPayloadExpiresStrictlyAfter168HoursBySourceTime(GdeltDataset dataset) {
        Instant cutoff = NOW.minus(Duration.ofHours(168));
        for (int delta = -1; delta <= 1; delta++) {
            String file = (delta + 2) + "." + dataset.fileSuffix();
            Timestamp source = ts(cutoff.plusSeconds(delta));
            Long fileId = jdbc.queryForObject("""
                    INSERT INTO gdelt_import_files(dataset_type,source_file,source_url,source_timestamp,status,started_at,completed_at)
                    VALUES(?,?,?,?,'COMPLETED',?,?) RETURNING id
                    """, Long.class, dataset.name(), file, "https://example.test/" + file, source, ts(NOW), ts(NOW));
            jdbc.update("""
                    INSERT INTO %s(import_file_id,source_file,source_timestamp,row_number,raw_tsv,ingested_at)
                    VALUES(?,?,?,1,'unparsed',?)
                    """.formatted(dataset.tableName()), fileId, file, source, ts(NOW));
        }

        retention.clean(NOW);

        assertThat(jdbc.queryForList("SELECT source_timestamp FROM " + dataset.tableName()
                + " ORDER BY source_timestamp", Timestamp.class))
                .containsExactly(ts(cutoff), ts(cutoff.plusSeconds(1)));
        assertThat(jdbc.queryForList("SELECT id FROM articles ORDER BY id", Long.class)).containsExactly(2L);
    }

    @Test
    void recentRawPayloadOfAnExpiredArticleCannotBecomePendingAgain() {
        Instant recent=NOW.minus(Duration.ofDays(1));
        insertOldImport();
        jdbc.update("UPDATE gdelt_import_files SET source_timestamp=?,started_at=?,completed_at=? WHERE id=1",ts(recent),ts(recent),ts(recent));
        jdbc.update("""
                INSERT INTO gdelt_event_payloads(id,import_file_id,source_file,source_timestamp,row_number,raw_tsv,ingested_at)
                VALUES(1,1,'old.events',?,1,'already parsed original',?)
                """,ts(recent),ts(recent));
        jdbc.update("""
                INSERT INTO gdelt_events(id,import_file_id,source_file,source_timestamp,row_number,ingested_at,parsed_at,article_id,global_event_id)
                VALUES(1,1,'old.events',?,1,?,?,1,100)
                """,ts(recent),ts(recent),ts(recent));
        var result=retention.clean(NOW);
        assertThat(result.removed().get("gdelt_event_payloads")).isEqualTo(1);
        assertThat(count("gdelt_events")).isZero();
        assertThat(count("gdelt_event_payloads")).isZero();
        assertThat(count("articles")).isEqualTo(1);
        assertThat(count("gdelt_import_files")).isEqualTo(1); // recent completed import still prevents redownload
        retention.clean(NOW);
        assertThat(count("articles")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gdelt_event_payloads payload WHERE NOT EXISTS (SELECT 1 FROM gdelt_events source WHERE source.id=payload.id)",Long.class)).isZero();
    }

    @Test
    void sourceDependenciesDrainBeforeTheirArticleParent() {
        insertOldImport();
        Instant old=NOW.minus(Duration.ofDays(8));
        for(int id=1;id<=2;id++) jdbc.update("""
                INSERT INTO gdelt_events(id,import_file_id,source_file,source_timestamp,row_number,ingested_at,parsed_at,article_id,global_event_id)
                VALUES(?,1,'old.events',?,?,?,?,1,?)
                """,id,ts(old),id,ts(old),ts(old),id);
        var chunked = new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),1,20_000,1);
        assertThat(chunked.clean(NOW).moreWork()).isTrue();
        assertThat(count("gdelt_events")).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(2);
        assertThat(count("story_article_inputs")).isEqualTo(1);
        chunked.clean(NOW);
        assertThat(count("gdelt_events")).isZero();
        assertThat(count("articles")).isEqualTo(1);
    }

    @Test
    void highFanoutMembersCommitInSmallChunksBeforeDeletingTheirParents() {
        jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at) VALUES(2,?,?,?,?,?)",
                version,hash(60),ts(NOW.minus(Duration.ofDays(5))),hash(61),ts(NOW.minus(Duration.ofDays(5))));
        jdbc.update("""
                INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
                SELECT 2,clustering_version_id,id,article_ref,article_input_fingerprint,embedding_artifact_id,?,normalized_title
                FROM story_article_inputs WHERE id=1
                """,hash(101));
        var chunked = new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),1,1);
        var partial = chunked.clean(NOW);
        assertThat(partial.removed().get("story_snapshot_members")).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(2);
        assertThat(count("story_article_inputs")).isEqualTo(2);
        assertThat(count("story_snapshot_members")).isEqualTo(2);
        assertThat(count("story_memberships")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT representative_article_ref FROM stories WHERE id=?",String.class,STORY))
                .isEqualTo(hash(2));
        var completed = chunked.clean(NOW);
        assertThat(completed.removed().get("articles")).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(1);
        assertThat(count("story_article_inputs")).isEqualTo(1);
        assertThat(count("story_snapshot_members")).isEqualTo(1);
        assertThat(chunked.clean(NOW).articlesSelected()).isZero();
    }

    @Test
    void allExpiredStoryCanBeRemovedAcrossArticleBatchBoundaries() {
        jdbc.update("UPDATE articles SET first_seen_at=? WHERE id=2",ts(NOW.minus(Duration.ofDays(8)).plusSeconds(3600)));
        assertThat(retention.clean(NOW).articlesSelected()).isEqualTo(1);
        assertThat(count("articles")).isEqualTo(1);
        // The second expired article has not been selected yet: keep a valid
        // physical anchor until its own batch, rather than deleting protected rows.
        assertThat(jdbc.queryForObject("SELECT identity_anchor_article_ref FROM stories WHERE id=?",String.class,STORY))
                .isEqualTo(hash(2));
        assertThat(retention.clean(NOW).articlesSelected()).isEqualTo(1);
        assertThat(count("articles")).isZero();
        assertThat(count("stories")).isZero();
    }

    @Test
    void failingBatchRollsBackItsEntireGraphAndDoesNotLeaveDeletePrivilegesBehind() {
        jdbc.execute("""
                CREATE FUNCTION reject_retention_fixture_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Injected interruption'; END $$;
                CREATE TRIGGER reject_retention_fixture_delete BEFORE DELETE ON articles
                  FOR EACH ROW EXECUTE FUNCTION reject_retention_fixture_delete();
                """);
        assertThatThrownBy(() -> retention.clean(NOW)).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("Injected interruption");
        assertThat(count("articles")).isEqualTo(2);
        assertThat(count("stories")).isEqualTo(2);
        assertThat(count("story_memberships")).isEqualTo(2);
        assertThat(count("story_article_inputs")).isEqualTo(2);
        assertThat(count("story_snapshot_members")).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM story_memberships WHERE id=1"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("cannot be deleted");
        jdbc.execute("DROP TRIGGER reject_retention_fixture_delete ON articles");
        assertThat(retention.clean(NOW).articlesSelected()).isEqualTo(1);
    }

    @Test
    void configuredOneHourSnapshotLeaseProtectsFortyMinuteOldWork() {
        pinOldArticle();
        jdbc.update("UPDATE story_processing_runs SET started_at=? WHERE id=2",ts(NOW.minus(Duration.ofMinutes(40))));
        var longLease=new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),1,20_000,Duration.ofHours(1));
        assertThat(longLease.clean(NOW).articlesSelected()).isZero();
        assertThat(count("articles")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM story_processing_runs WHERE id=2",String.class)).isEqualTo("RUNNING");
        assertThat(longLease.clean(NOW.plus(Duration.ofMinutes(21))).articlesSelected()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM story_processing_runs WHERE id=2",String.class)).isEqualTo("FAILED");
        assertThat(count("articles")).isEqualTo(1);
    }

    @Test
    void retryDoesNotRenewSnapshotAgeButFreshEmptyRunKeepsItsConfiguredLease() {
        Instant old=NOW.minus(Duration.ofDays(8));
        jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at) VALUES(2,?,?,?,?,?)",
                version,hash(120),ts(old),hash(121),ts(old));
        jdbc.update("INSERT INTO story_processing_runs(id,run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,started_at) VALUES(2,?,?,2,'INCREMENTAL','RUNNING',2,?)",
                hash(122),version,ts(NOW.minus(Duration.ofMinutes(40))));
        jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at) VALUES(3,?,?,?,?,?)",
                version,hash(130),ts(NOW),hash(131),ts(NOW));
        jdbc.update("INSERT INTO story_processing_runs(id,run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,started_at,completed_at) VALUES(3,?,?,3,'INCREMENTAL','FAILED',3,?,?)",
                hash(132),version,ts(NOW.minus(Duration.ofMinutes(10))),ts(NOW.minus(Duration.ofMinutes(10))));
        var longLease=new DataRetentionService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc),1,20_000,Duration.ofHours(1));
        longLease.clean(NOW);
        assertThat(jdbc.queryForObject("SELECT status FROM story_processing_runs WHERE id=2",String.class)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshots WHERE id=2",Long.class)).isEqualTo(1);
        longLease.clean(NOW.plus(Duration.ofMinutes(21)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_processing_runs WHERE id=2",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_snapshots WHERE id=2",Long.class)).isZero();
    }

    @Test
    void activeLeasePinsRowsOnlyUntilItExpires() {
        pinOldArticle();
        assertThat(retention.clean(NOW).articlesSelected()).isZero();
        assertThat(count("articles")).isEqualTo(2);
        assertThat(retention.clean(NOW.plus(Duration.ofMinutes(31))).articlesSelected()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM story_processing_runs WHERE id=2",String.class)).isEqualTo("FAILED");
        assertThat(count("articles")).isEqualTo(1);
    }

    private void pinOldArticle() {
        jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at) VALUES(2,?,?,?,?,?)", version,hash(22),ts(NOW),hash(23),ts(NOW));
        jdbc.update("""
                INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
                SELECT 2,clustering_version_id,id,article_ref,article_input_fingerprint,embedding_artifact_id,?,normalized_title FROM story_article_inputs WHERE id=1
                """,hash(101));
        jdbc.update("INSERT INTO story_processing_runs(id,run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,started_at) VALUES(2,?,?,2,'INCREMENTAL','RUNNING',2,?)",hash(24),version,ts(NOW));
    }

    private long cursor() { return jdbc.queryForObject("SELECT artifact_cursor FROM data_retention_progress WHERE singleton=1",Long.class); }
    private String projectionCursor() { return jdbc.queryForObject("SELECT projection_cursor FROM data_retention_progress WHERE singleton=1",String.class); }

    private void insertOldImport() {
        Instant old=NOW.minus(Duration.ofDays(8));
        jdbc.update("""
                INSERT INTO gdelt_import_files(id,dataset_type,source_file,source_url,source_timestamp,status,started_at,completed_at)
                VALUES(1,'EVENTS','old.events','https://example.test/old.events',?,'COMPLETED',?,?)
                """,ts(old),ts(old),ts(old));
    }

    private void seed() {
        for (int id = 1; id <= 2; id++) {
            Instant at = NOW.minus(Duration.ofDays(id == 1 ? 8 : 6));
            jdbc.update("INSERT INTO articles(id,canonical_url,url_hash,domain,first_seen_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?)",id,"https://example.test/"+id,hash(id),"example.test",ts(at),ts(at),ts(at));
            jdbc.update("""
                    INSERT INTO story_embedding_artifacts(id,embedding_model_id,embedding_model_version,embedding_dimension,title_normalization_version,title_input_hash,status,vector_bytes,vector_hash,vector_norm,ready_at,created_at,updated_at)
                    VALUES(?,'test','test',1536,'test',?,'READY',?,?,1,?,?,?)
                    """,id,hash(id+10),new byte[1536*4],hash(id+100),ts(at),ts(at),ts(at));
            jdbc.update("""
                    INSERT INTO story_article_inputs(id,clustering_version_id,article_id,article_ref,effective_at,effective_at_source,normalized_title,title_input_hash,title_usability,article_input_fingerprint,embedding_status,embedding_artifact_id,current_marker,created_at)
                    VALUES(?,?,?,?,?,'FIRST_SEEN_AT','Example title',?,'USABLE',?,'READY',?,1,?)
                    """,id,version,id,hash(id),ts(at),hash(id+10),hash(id+20),id,ts(at));
        }
        Instant at = NOW.minus(Duration.ofDays(5));
        jdbc.update("INSERT INTO story_snapshots(id,clustering_version_id,snapshot_key,snapshot_watermark,snapshot_input_hash,created_at) VALUES(1,?,?,?,?,?)",version,hash(30),ts(at),hash(31),ts(at));
        jdbc.update("""
                INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
                SELECT 1,input.clustering_version_id,input.id,input.article_ref,input.article_input_fingerprint,input.embedding_artifact_id,artifact.vector_hash,input.normalized_title
                FROM story_article_inputs input JOIN story_embedding_artifacts artifact ON artifact.id=input.embedding_artifact_id
                """);
        jdbc.update("INSERT INTO story_processing_runs(id,run_key,clustering_version_id,snapshot_id,run_mode,status,fencing_token,started_at,completed_at) VALUES(1,?,?,1,'INCREMENTAL','SUCCEEDED',1,?,?)",hash(32),version,ts(at),ts(at));
        for (UUID id : new UUID[]{STORY,EMPTY}) {
            jdbc.update("""
                    INSERT INTO stories(id,public_id,clustering_version_id,identity_anchor_article_ref,representative_article_ref,state,effective_from,effective_to,created_by_run_id,last_changed_by_run_id,created_at,updated_at)
                    VALUES(?,?,?,?,?,'ACTIVE',?,?,1,1,?,?)
                    """,id,id,version,hash(1),hash(1),ts(at),ts(at),ts(at),ts(at));
        }
        for (int id = 1; id <= 2; id++) {
            jdbc.update("""
                    INSERT INTO story_assignment_decisions(id,decision_hash,clustering_version_id,run_id,snapshot_id,article_input_id,article_ref,article_input_fingerprint,previous_story_id,resulting_story_id,result,assignment_reason,component_rule_version,created_at)
                    VALUES(?,?,?,1,1,?,?,?,?,?,'ASSIGNED','test','test',?)
                    """,id,hash(id+40),version,id,hash(id),hash(id+20),id==2?EMPTY:null,STORY,ts(at));
            jdbc.update("""
                    INSERT INTO story_memberships(id,story_id,clustering_version_id,article_id,article_ref,article_input_fingerprint,valid_from_run_id,decision_id,assignment_reason,current_marker,created_at)
                    VALUES(?,?,?,?,?,?,1,?,'test',1,?)
                    """,id,STORY,version,id,hash(id),hash(id+20),id,ts(at));
        }
        jdbc.update("INSERT INTO story_embedding_attempts(embedding_artifact_id,attempt_number,status,started_at,completed_at) VALUES(1,1,'READY',?,?)",ts(NOW.minus(Duration.ofDays(8))),ts(NOW.minus(Duration.ofDays(8))));
    }

    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table,Long.class); }
    private static String hash(int value) { return "%064x".formatted(value); }
    private static Timestamp ts(Instant value) { return Timestamp.from(value); }
    private static PGSimpleDataSource source(String url) {
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(System.getProperty("it.postgres.username", "gne"));
        source.setPassword(System.getProperty("it.postgres.password", "gne"));
        return source;
    }
}
