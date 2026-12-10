import com.example.globalnewsenginev1.stories.retention.DataRetentionService;
import com.example.globalnewsenginev1.stories.snapshot.StoryLocationMaterializer;
import com.example.globalnewsenginev1.stories.snapshot.SnapshotArticleSets;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.migration.V46__allow_bounded_data_retention;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Explicit disposable-copy runner. No remote URL or production database accepted. */
public class RetentionCopyRunner {
    private static final String DATABASE = "gem131_test_20261206";
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (Exception failure) {
            failure.printStackTrace(System.out);
            System.out.flush();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("mode and fixed simulation time required");
        Instant now = Instant.parse(args[1]);
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL("jdbc:postgresql://127.0.0.1:5432/" + DATABASE);
        source.setUser("gne");
        source.setPassword("gem130-disposable-local");
        ProfilingJdbc jdbc = new ProfilingJdbc(source);
        if (!DATABASE.equals(jdbc.queryForObject("SELECT current_database()", String.class)))
            throw new IllegalStateException("Wrong database");
        switch (args[0]) {
            case "inventory" -> emit(inventory(jdbc, now));
            case "cohort-ready" -> {
                long cohort = Long.parseLong(args[2]);
                prepareReplayArchives(source, cohort);
                long offset = 1_000_000_000_000L + cohort * 1_000_000_000L;
                var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
                var sets = new SnapshotArticleSets(jdbc);
                var snapshots = jdbc.queryForList("SELECT id FROM story_snapshots WHERE id>? AND id<? ORDER BY id",
                        Long.class, offset, offset + 1_000_000_000L);
                for (long id : snapshots) {
                    while (!Boolean.TRUE.equals(tx.execute(status -> sets.prepareBatch(id, 10000)))) { }
                }
                var stories = jdbc.queryForList("SELECT DISTINCT story_id FROM story_memberships WHERE id>? AND id<? ORDER BY story_id",
                        java.util.UUID.class, offset, offset + 1_000_000_000L);
                var locations = new StoryLocationMaterializer(jdbc);
                for (int start = 0; start < stories.size(); start += 500) {
                    var page = new java.util.HashSet<>(stories.subList(start, Math.min(start + 500, stories.size())));
                    tx.executeWithoutResult(status -> locations.refresh(4, page));
                }
                emit(Map.of("phase", "cohort-ready", "snapshots", snapshots.size(), "stories", stories.size()));
            }
            case "migrate" -> {
                long started = System.nanoTime();
                var result = Flyway.configure().dataSource(source).locations("classpath:gem131-no-sql")
                        .ignoreMigrationPatterns("*:missing")
                        .javaMigrations(new V46__allow_bounded_data_retention()).load().migrate();
                emit(Map.of("phase", "migrate", "migrations", result.migrationsExecuted,
                        "seconds", (System.nanoTime() - started) / 1e9));
            }
            case "clean" -> {
                int batchSize = args.length > 2 ? Integer.parseInt(args[2]) : 100;
                int limit = args.length > 3 ? Integer.parseInt(args[3]) : 1;
                int members = args.length > 4 ? Integer.parseInt(args[4]) : 5000;
                int dependencies = args.length > 5 ? Integer.parseInt(args[5]) : 1000;
                boolean vacuumAfterCore = args.length > 6 && "--vacuum-after-core".equals(args[6]);
                if (args.length > 7 || (args.length > 6 && !vacuumAfterCore))
                    throw new IllegalArgumentException("Only --vacuum-after-core is accepted after cleanup limits");
                var service = new DataRetentionService(jdbc, new DataSourceTransactionManager(source),
                        new StoryLocationMaterializer(jdbc), batchSize, members, dependencies);
                boolean complete = false;
                boolean hadSelectedArticles = false, vacuumDone = false;
                for (int batch = 0; batch < limit; batch++) {
                    jdbc.timings.clear();
                    long started = System.nanoTime();
                    DataRetentionService.Result result;
                    try {
                        result = service.clean(now);
                    } catch (RuntimeException failure) {
                        emit(Map.of("phase", "failed-batch", "batch", batch,
                                "seconds", (System.nanoTime() - started) / 1e9,
                                "slowStatements", jdbc.slowest()));
                        throw failure;
                    }
                    emit(Map.of("phase", "clean", "batch", batch, "atUtc", now.toString(),
                            "seconds", (System.nanoTime() - started) / 1e9, "busy", result.busy(),
                            "articlesSelected", result.articlesSelected(), "removed", result.removed(),
                            "removedRows", result.removedRows(), "moreWork", result.moreWork(),
                            "slowStatements", jdbc.slowest()));
                    if (result.busy()) throw new IllegalStateException("Cleanup yielded; convergence not proven");
                    hadSelectedArticles |= result.articlesSelected() > 0;
                    if (vacuumAfterCore && hadSelectedArticles && !vacuumDone && result.articlesSelected() == 0) {
                        ordinaryVacuumAfterCore(source);
                        vacuumDone = true;
                    }
                    if (result.removedRows() == 0 && !result.moreWork()) {
                        complete = true;
                        break;
                    }
                }
                if (!complete) throw new IllegalStateException("Batch limit reached; convergence not proven");
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
    }

    /** Benchmark maintenance only: ordinary VACUUM runs on a separate autocommit connection. */
    private static void ordinaryVacuumAfterCore(PGSimpleDataSource source) throws Exception {
        long started = System.nanoTime();
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(true);
            try (var row = statement.executeQuery("SELECT current_database()")) {
                if (!row.next() || !DATABASE.equals(row.getString(1)))
                    throw new IllegalStateException("Wrong database for benchmark vacuum");
            }
            statement.execute("SET statement_timeout='120s'");
            statement.execute("SET lock_timeout='250ms'");
            var tables = new java.util.ArrayList<String>();
            try (var rows = statement.executeQuery("""
                    SELECT format('%I.%I',n.nspname,c.relname)
                    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                    WHERE n.nspname='public' AND c.relkind='r' ORDER BY c.relname
                    """)) {
                while (rows.next()) tables.add(rows.getString(1));
            }
            for (String table : tables) statement.execute("VACUUM (ANALYZE, SKIP_LOCKED) " + table);
            emit(Map.of("phase", "ordinary-vacuum-after-core", "seconds", (System.nanoTime() - started) / 1e9,
                    "tableCount", tables.size(), "skipLocked", true));
        }
    }

    private record ReplayArticle(long id, long firstSeenMicros, long effectiveMicros, boolean published) { }

    /** Exact archive format, using the same fixed-window predicate as the SQL oracle. */
    private static void prepareReplayArchives(PGSimpleDataSource source, long cohort) throws Exception {
        if (cohort < 1 || cohort > 60) throw new IllegalArgumentException("Invalid replay cohort");
        long offset = 1_000_000_000_000L + cohort * 1_000_000_000L;
        long started = System.nanoTime();
        int calls = 0;
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                // The appender truncates this workset before updating its marker.
                // Lock in that same order, so a concurrent append cannot mix cohorts.
                try (var lock = connection.createStatement()) {
                    lock.execute("LOCK TABLE gem131_seed.replay_corpus IN SHARE MODE");
                }
                try (var marker = connection.createStatement();
                     var row = marker.executeQuery("SELECT cohort FROM gem131_seed.replay_corpus_marker WHERE singleton=1")) {
                    if (!row.next() || row.getLong(1) != cohort || row.next())
                        throw new IllegalStateException("Replay workset belongs to another cohort");
                }
                var corpus = new java.util.ArrayList<ReplayArticle>();
                try (var load = connection.createStatement()) {
                    load.setFetchSize(2048);
                    try (var rows = load.executeQuery("""
                            SELECT article_id,first_seen_epoch_us,effective_epoch_us,published_provenance
                            FROM gem131_seed.replay_corpus ORDER BY article_id
                            """)) {
                        while (rows.next()) corpus.add(new ReplayArticle(rows.getLong(1),rows.getLong(2),
                                rows.getLong(3),rows.getBoolean(4)));
                    }
                }
                try (var publications = connection.prepareStatement("""
                        SELECT snapshot.id,snapshot.snapshot_watermark,snapshot.created_at,run.read_article_count
                        FROM story_publish_commits publication
                        JOIN story_snapshots snapshot ON snapshot.id=publication.snapshot_id
                        JOIN story_processing_runs run ON run.id=publication.run_id
                        WHERE publication.id IN (
                          SELECT ? + slot.n*1000000 + seed.id
                          FROM generate_series(1,288) slot(n)
                          CROSS JOIN gem131_seed.story_publish_commits seed)
                        ORDER BY snapshot.snapshot_watermark,snapshot.id
                        """);
                     var existing = connection.prepareStatement("SELECT article_id_deltas,completed_at FROM story_snapshot_retention WHERE snapshot_id=?");
                     var insert = connection.prepareStatement("INSERT INTO story_snapshot_retention(snapshot_id,article_id_deltas,completed_at) VALUES(?,?,?)")) {
                    publications.setLong(1,offset);
                    try (var snapshots = publications.executeQuery()) {
                        while (snapshots.next()) {
                            long snapshot = snapshots.getLong(1);
                            Instant watermark = snapshots.getTimestamp(2).toInstant();
                            var createdAt = snapshots.getTimestamp(3);
                            long end = Math.addExact(Math.multiplyExact(watermark.getEpochSecond(),1_000_000L),watermark.getNano()/1000);
                            long start = end-168L*60*60*1_000_000;
                            Long[] deltas = new Long[corpus.size()];
                            int count = 0;
                            long previous = 0;
                            for (var article : corpus) {
                                if (article.firstSeenMicros() >= start && article.firstSeenMicros() <= end
                                        && (article.effectiveMicros() <= end || article.published())) {
                                    deltas[count++] = article.id()-previous;
                                    previous = article.id();
                                }
                            }
                            if (count != snapshots.getLong(4))
                                throw new IllegalStateException("Java archive cardinality differs from SQL read-count oracle");
                            if (count != deltas.length) deltas = java.util.Arrays.copyOf(deltas,count);
                            existing.setLong(1,snapshot);
                            boolean present;
                            try (var row = existing.executeQuery()) {
                                present = row.next();
                                if (present) {
                                    var array = row.getArray(1);
                                    try {
                                        Object[] stored = array == null ? null : (Object[])array.getArray();
                                        if (stored == null || stored.length != count || row.getTimestamp(2) == null
                                                || !createdAt.toInstant().equals(row.getTimestamp(2).toInstant()))
                                            throw new IllegalStateException("Existing replay archive differs from exact expected archive");
                                        for (int index=0;index<count;index++) {
                                            if (!(stored[index] instanceof Number number)
                                                    || number.longValue()!=deltas[index].longValue())
                                                throw new IllegalStateException("Existing replay archive differs from exact expected archive");
                                        }
                                    } finally { if (array != null) array.free(); }
                                }
                            }
                            if (!present) {
                                var array = connection.createArrayOf("int8",deltas);
                                try {
                                    insert.setLong(1,snapshot);
                                    insert.setArray(2,array);
                                    insert.setTimestamp(3,createdAt);
                                    insert.executeUpdate();
                                } finally { array.free(); }
                            }
                            calls++;
                        }
                    }
                }
                if (calls != 288) throw new IllegalStateException("Expected exactly 288 replay publications");
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
        emit(Map.of("phase","archives-ready","calls",calls,"seconds",(System.nanoTime()-started)/1e9));
    }

    private static Map<String, Object> inventory(JdbcTemplate jdbc, Instant now) {
        var result = new LinkedHashMap<String, Object>();
        result.put("phase", "inventory");
        result.put("atUtc", now.toString());
        result.put("databaseBytes", jdbc.queryForObject("SELECT pg_database_size(current_database())", Long.class));
        result.put("applicationRelationBytes", jdbc.queryForObject("""
                SELECT coalesce(sum(pg_total_relation_size(relid)),0)
                FROM pg_stat_user_tables WHERE schemaname='public'
                """, Long.class));
        result.put("auxiliarySchemas", jdbc.queryForList("""
                SELECT schemaname,sum(pg_total_relation_size(relid)) AS bytes
                FROM pg_stat_user_tables WHERE schemaname<>'public' GROUP BY schemaname ORDER BY schemaname
                """));
        result.put("relations", jdbc.queryForList("""
                SELECT relname,pg_total_relation_size(relid) AS bytes,n_live_tup,n_dead_tup
                FROM pg_stat_user_tables WHERE schemaname='public' ORDER BY relname
                """));
        var cutoff = java.sql.Timestamp.from(now.minus(java.time.Duration.ofDays(7)));
        result.put("articles", jdbc.queryForMap("""
                SELECT count(*) AS total,count(*) FILTER(WHERE first_seen_at < ?) AS expired,
                count(*) FILTER(WHERE first_seen_at >= ?) AS retained,
                sum(hashtextextended(id::text || ':' || url_hash,0)::numeric)
                  FILTER(WHERE first_seen_at >= ?) AS retained_identity_checksum FROM articles
                """, cutoff, cutoff, cutoff));
        result.put("currentMemberships", jdbc.queryForMap("""
                SELECT count(*) AS retained,
                  sum(hashtextextended(member.article_id::text || ':' || member.story_id::text,0)::numeric) AS checksum
                FROM story_memberships member JOIN articles article ON article.id=member.article_id
                WHERE member.current_marker=1 AND article.first_seen_at >= ?
                """, cutoff));
        result.put("invalidStories", jdbc.queryForObject("""
                SELECT count(*) FROM stories story WHERE story.state <> 'SUPERSEDED'
                  AND EXISTS (SELECT 1 FROM story_memberships member JOIN articles article ON article.id=member.article_id
                              WHERE member.story_id=story.id AND member.current_marker=1 AND article.first_seen_at >= ?)
                  AND NOT EXISTS (SELECT 1 FROM story_memberships member JOIN articles article ON article.id=member.article_id
                                  WHERE member.story_id=story.id AND member.current_marker=1
                                    AND article.url_hash=story.representative_article_ref AND article.first_seen_at >= ?)
                """, Long.class, cutoff, cutoff));
        result.put("walLsn", jdbc.queryForObject("SELECT pg_current_wal_insert_lsn()::text", String.class));
        return result;
    }

    private static void emit(Object value) throws Exception {
        System.out.println(JSON.writeValueAsString(value));
        System.out.flush();
    }

    private static class ProfilingJdbc extends JdbcTemplate {
        final Map<String, Double> timings = new LinkedHashMap<>();
        ProfilingJdbc(PGSimpleDataSource source) { super(source); }
        @Override public int update(String sql, Object... args) {
            long start = System.nanoTime();
            try { return super.update(sql, args); }
            finally { timings.merge(sql, (System.nanoTime() - start) / 1e9, Double::sum); }
        }
        @Override public int update(String sql) {
            long start = System.nanoTime();
            try { return super.update(sql); }
            finally { timings.merge(sql, (System.nanoTime() - start) / 1e9, Double::sum); }
        }
        Object slowest() {
            return timings.entrySet().stream().sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .limit(6).map(e -> Map.of("sql", e.getKey().replaceAll("\\s+", " "), "seconds", e.getValue())).toList();
        }
    }
}
