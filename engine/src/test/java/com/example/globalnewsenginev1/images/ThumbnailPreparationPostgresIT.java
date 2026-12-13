package com.example.globalnewsenginev1.images;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class ThumbnailPreparationPostgresIT {
    @TempDir Path directory;
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;
    private ThumbnailSourceRepository sources;

    @BeforeEach
    void setUp() throws Exception {
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        assertThat(url).matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/[a-zA-Z0-9_]+(?:\\?.*)?");
        var db = new PGSimpleDataSource();
        db.setURL(url);
        db.setUser(System.getProperty("it.postgres.username", "gne"));
        db.setPassword(System.getProperty("it.postgres.password", "gne"));
        db.setConnectTimeout(3);
        try (var ignored = db.getConnection()) {
            // All fixture writes use a unique schema in an explicitly local database.
        } catch (Exception unavailable) {
            assumeTrue(false, "Dedicated local PostgreSQL must be explicitly available");
        }
        admin = new JdbcTemplate(db);
        schema = "thumbnail_preparation_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        db.setCurrentSchema(schema);
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE articles(id BIGINT PRIMARY KEY, first_seen_at TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE gdelt_gkg(id BIGINT PRIMARY KEY, article_id BIGINT, main_image_url TEXT, source_timestamp TIMESTAMPTZ)");
        jdbc.execute("CREATE TABLE story_clustering_versions(id BIGINT PRIMARY KEY, status TEXT)");
        jdbc.execute("CREATE TABLE stories(id UUID PRIMARY KEY, clustering_version_id BIGINT, representative_article_id BIGINT, member_count INT, effective_to TIMESTAMPTZ, state TEXT)");
        jdbc.update("INSERT INTO story_clustering_versions VALUES(1, 'ACTIVE'), (2, 'SHADOW'), (3, 'RETIRED')");
        sources = new ThumbnailSourceRepository(jdbc,
                new RetentionWindow(Clock.fixed(Instant.parse("2026-12-11T12:00:00Z"), ZoneOffset.UTC)));
    }

    @AfterEach
    void tearDown() {
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void filtersRetentionStateAndImageEligibilityBeforeTheLimit() {
        article(1, "2026-12-10T12:00:00Z", "");
        article(2, "2026-12-10T12:00:00Z", "https://example.test/valid.jpg");
        article(3, "2026-12-04T11:59:59Z", "https://example.test/expired.jpg");
        article(4, "2026-12-10T12:00:00Z", null);
        article(5, "2026-12-10T12:00:00Z", "  ");
        article(6, "2026-12-10T12:00:00Z", "https://example.test/shadow.jpg");
        article(7, "2026-12-10T12:00:00Z", "https://example.test/superseded.jpg");
        article(8, "2026-12-04T12:00:00Z", "https://example.test/boundary.jpg");
        article(9, "2026-12-10T12:00:00Z", "https://example.test/missing.jpg");
        jdbc.update("DELETE FROM gdelt_gkg WHERE article_id=9");
        for (long id : new long[]{1, 3, 4, 5, 9}) story(id, 1, id, 100, "2026-12-10T12:00:00Z", "ACTIVE");
        story(2, 1, 2, 2, "2026-12-10T12:00:00Z", "ACTIVE");
        story(6, 2, 6, 100, "2026-12-10T12:00:00Z", "ACTIVE");
        story(7, 1, 7, 100, "2026-12-10T12:00:00Z", "SUPERSEDED");
        story(8, 1, 8, 3, "2026-12-10T12:00:00Z", "CLOSED");
        assertThat(sources.preparationCandidates(1)).containsExactly(8L);
        assertThat(sources.preparationCandidates(10)).containsExactly(8L, 2L);
        jdbc.update("UPDATE story_clustering_versions SET status='SHADOW'");
        assertThat(sources.preparationCandidates(10)).isEmpty();
    }

    @Test
    void mergesActiveVersionsByPriorityTimeAndIdWithoutDuplicatingGkgRows() {
        jdbc.update("UPDATE story_clustering_versions SET status='ACTIVE' WHERE id=2");
        for (long id = 1; id <= 4; id++) article(id, "2026-12-10T12:00:00Z", "https://example.test/" + id + ".jpg");
        jdbc.update("INSERT INTO gdelt_gkg VALUES(100,3,'https://example.test/extra.jpg','2026-12-10T13:00:00Z')");
        story(1, 1, 1, 100, "2026-12-10T11:00:00Z", "ACTIVE");
        story(2, 1, 2, 100, "2026-12-10T12:00:00Z", "ACTIVE");
        story(3, 2, 3, 100, "2026-12-10T12:00:00Z", "ACTIVE");
        story(4, 2, 4, 200, "2026-12-10T10:00:00Z", "ACTIVE");
        story(5, 1, 1, 50, "2026-12-10T12:00:00Z", "ACTIVE");
        story(6, 3, 4, 1000, "2026-12-10T12:00:00Z", "ACTIVE");
        assertThat(sources.preparationCandidates(2)).containsExactly(4L, 3L);
        assertThat(sources.preparationCandidates(10)).containsExactly(4L, 3L, 2L, 1L, 1L);
        assertThat(sources.preparationCandidates(0)).isEmpty();
    }

    @Test
    void preparesPrioritizedCurrentImagesWithoutAThumbnailRequest() throws Exception {
        String imageUrl = "https://example.test/prepared.jpg";
        article(1, "2026-12-10T12:00:00Z", imageUrl);
        story(1, 1, 1, 10, "2026-12-10T12:00:00Z", "ACTIVE");
        var image = new java.awt.image.BufferedImage(320, 200, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", bytes);
        var downloader = mock(ImageDownloader.class);
        when(downloader.download(imageUrl)).thenReturn(bytes.toByteArray());
        var cache = new ThumbnailCache(downloader, new ThumbnailRenderer(), directory.toString(), 1_000_000);
        var preparation = new ThumbnailPreparation(cache, sources, 1, java.time.Duration.ofSeconds(12));

        preparation.prepare();

        assertThat(Files.size(directory.resolve(ThumbnailCache.key(imageUrl) + ".thumb"))).isPositive();
        assertThat(cache.sources()).containsExactly(imageUrl);
        preparation.prepare();
        verify(downloader, times(1)).download(imageUrl);
    }

    private void article(long id, String time, String image) {
        jdbc.update("INSERT INTO articles VALUES(?, ?)", id, OffsetDateTime.parse(time));
        jdbc.update("INSERT INTO gdelt_gkg VALUES(?, ?, ?, ?)", id, id, image, OffsetDateTime.parse(time));
    }

    private void story(long id, long version, long article, int members, String time, String state) {
        jdbc.update("INSERT INTO stories VALUES(?, ?, ?, ?, ?, ?)", new UUID(0, id), version, article,
                members, OffsetDateTime.parse(time), state);
    }
}
