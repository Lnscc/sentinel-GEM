package db.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class StoryQueryIndexesPostgresIT {

    private DataSource admin;
    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private String schema;

    @BeforeEach
    void setUp() {
        admin = postgres(null);
        Assumptions.assumeTrue(canConnect(admin), "PostgreSQL is required for the story query index migration");
        schema = "story_indexes_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
        dataSource = postgres(schema);
        jdbc = new JdbcTemplate(dataSource);
        flyway("48").migrate();
    }

    @AfterEach
    void tearDown() {
        if (admin != null && schema != null) {
            new JdbcTemplate(admin).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void upgradesV48WithCoveringIndexesAndRemainsCompatibleWithLaterMigrations() {
        OffsetDateTime timestamp = OffsetDateTime.parse("2026-12-12T12:00:00Z");
        jdbc.update("""
                INSERT INTO articles(canonical_url, url_hash, domain, first_seen_at, created_at, updated_at)
                VALUES ('https://example.org/retained', 'retained-index-fixture', 'example.org', ?, ?, ?)
                """, timestamp, timestamp, timestamp);
        var articleBefore = jdbc.queryForMap("SELECT * FROM articles WHERE url_hash = 'retained-index-fixture'");
        var versionsBefore = jdbc.queryForList("SELECT * FROM story_clustering_versions ORDER BY id");
        var historyBefore = jdbc.queryForList("SELECT * FROM story_clustering_version_status_history ORDER BY id");
        String activeBefore = jdbc.queryForObject(
                "SELECT version_key FROM story_clustering_versions WHERE status = 'ACTIVE'", String.class);

        flyway("48.1").migrate();

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version = '48.1' AND success
                """, Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT * FROM story_clustering_versions ORDER BY id")).isEqualTo(versionsBefore);
        assertThat(jdbc.queryForList("SELECT * FROM story_clustering_version_status_history ORDER BY id")).isEqualTo(historyBefore);
        assertCoveringIndexes();

        flyway(null).migrate();

        assertThat(jdbc.queryForMap("SELECT * FROM articles WHERE url_hash = 'retained-index-fixture'"))
                .isEqualTo(articleBefore);
        assertThat(jdbc.queryForObject(
                "SELECT version_key FROM story_clustering_versions WHERE status = 'ACTIVE'", String.class))
                .isEqualTo(activeBefore);
        assertThat(jdbc.queryForList("SELECT * FROM story_clustering_versions ORDER BY id"))
                .containsAll(versionsBefore);
        assertCoveringIndexes();
    }

    private void assertCoveringIndexes() {
        assertIndex("idx_story_memberships_current_story_article_cover", 3,
                List.of("story_id", "clustering_version_id", "article_id"), "current_marker = 1");
        assertIndex("idx_articles_id_retention_cover", 1, List.of("id", "first_seen_at"), null);
        assertIndex("idx_stories_retained_priority_cover", 4,
                List.of("clustering_version_id", "independent_report_count", "effective_to", "public_id",
                        "id", "state", "effective_from", "member_count"), "state <> 'SUPERSEDED'");
        assertThat(jdbc.queryForObject("SELECT pg_get_indexdef(?::regclass)", String.class,
                "idx_stories_retained_priority_cover"))
                .contains("independent_report_count DESC, effective_to DESC, public_id");
    }

    private void assertIndex(String name, int keyCount, List<String> columns, String predicate) {
        assertThat(jdbc.queryForObject("""
                SELECT indisvalid AND indisready FROM pg_index WHERE indexrelid = ?::regclass
                """, Boolean.class, name)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT indnkeyatts FROM pg_index WHERE indexrelid = ?::regclass
                """, Integer.class, name)).isEqualTo(keyCount);
        assertThat(jdbc.queryForList("""
                SELECT attribute.attname FROM pg_index idx
                CROSS JOIN LATERAL unnest(idx.indkey) WITH ORDINALITY AS col(attnum, ordinal)
                JOIN pg_attribute attribute ON attribute.attrelid = idx.indrelid AND attribute.attnum = col.attnum
                WHERE idx.indexrelid = ?::regclass ORDER BY col.ordinal
                """, String.class, name)).containsExactlyElementsOf(columns);
        String actualPredicate = jdbc.queryForObject("""
                SELECT pg_get_expr(indpred, indrelid) FROM pg_index WHERE indexrelid = ?::regclass
                """, String.class, name);
        if (predicate == null) {
            assertThat(actualPredicate).isNull();
        } else {
            assertThat(actualPredicate.replace("::text", "").replace("(", "").replace(")", ""))
                    .isEqualTo(predicate);
        }
    }

    private Flyway flyway(String target) {
        var configuration = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas(schema).defaultSchema(schema);
        if (target != null) configuration.target(MigrationVersion.fromVersion(target));
        return configuration.load();
    }

    private DataSource postgres(String currentSchema) {
        PGSimpleDataSource source = new PGSimpleDataSource();
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        if (currentSchema != null) url += (url.contains("?") ? "&" : "?") + "currentSchema=" + currentSchema;
        source.setUrl(url);
        source.setUser(System.getProperty("it.postgres.username", "gne"));
        source.setPassword(System.getProperty("it.postgres.password", "gne"));
        return source;
    }

    private boolean canConnect(DataSource source) {
        try (Connection connection = source.getConnection()) {
            return connection.isValid(2);
        } catch (SQLException ignored) {
            return false;
        }
    }
}
