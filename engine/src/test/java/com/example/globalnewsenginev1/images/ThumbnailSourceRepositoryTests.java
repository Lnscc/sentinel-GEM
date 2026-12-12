package com.example.globalnewsenginev1.images;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ThumbnailSourceRepositoryTests {
    @TempDir java.nio.file.Path directory;
    private JdbcTemplate jdbc;
    private ThumbnailSourceRepository sources;

    @BeforeEach
    void setUp() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:thumbnails-" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE TABLE articles(id BIGINT PRIMARY KEY, first_seen_at TIMESTAMP WITH TIME ZONE)");
        jdbc.execute("CREATE TABLE gdelt_gkg(id BIGINT PRIMARY KEY, article_id BIGINT, main_image_url TEXT, source_timestamp TIMESTAMP WITH TIME ZONE)");
        sources = new ThumbnailSourceRepository(jdbc,
                new RetentionWindow(Clock.fixed(Instant.parse("2026-12-11T12:00:00Z"), ZoneOffset.UTC)));
    }

    private void article(long id, String time, String source) {
        jdbc.update("INSERT INTO articles VALUES(?, ?)", id, java.time.OffsetDateTime.parse(time));
        jdbc.update("INSERT INTO gdelt_gkg VALUES(?, ?, ?, ?)", id, id, source, java.time.OffsetDateTime.parse(time));
    }

    @Test
    void preparationSelectsRetainedActiveImagesBeforeApplyingLimit() {
        jdbc.execute("CREATE TABLE story_clustering_versions(id BIGINT PRIMARY KEY, status TEXT)");
        jdbc.execute("CREATE TABLE stories(id BIGINT PRIMARY KEY, clustering_version_id BIGINT, representative_article_id BIGINT, member_count INT, effective_to TIMESTAMP WITH TIME ZONE, state TEXT)");
        jdbc.update("INSERT INTO story_clustering_versions VALUES(1, 'ACTIVE'), (2, 'SHADOW')");
        article(1, "2026-12-10T12:00:00Z", "");
        article(2, "2026-12-10T12:00:00Z", "https://example.com/image.jpg");
        article(3, "2026-12-01T12:00:00Z", "https://example.com/expired.jpg");
        jdbc.update("INSERT INTO stories VALUES(1,1,1,100,'2026-12-10T12:00:00Z','ACTIVE'), (2,1,2,2,'2026-12-10T12:00:00Z','ACTIVE'), (3,1,3,200,'2026-12-10T12:00:00Z','ACTIVE')");
        assertThat(sources.preparationCandidates(1)).containsExactly(2L);
        jdbc.update("UPDATE story_clustering_versions SET status='SHADOW'");
        assertThat(sources.preparationCandidates(1)).isEmpty();
    }

    @Test
    void keepsSharedSourceUntilLastRetainedArticleIsDeleted() {
        article(1, "2026-12-10T12:00:00Z", "https://example.com/shared.jpg");
        article(2, "2026-12-09T12:00:00Z", "https://example.com/shared.jpg");
        var cached = Set.of("https://example.com/shared.jpg", "https://example.com/orphan.jpg");
        assertThat(sources.retained(cached)).containsExactly("https://example.com/shared.jpg");
        jdbc.update("DELETE FROM articles WHERE id = 1");
        assertThat(sources.find(1)).isEmpty();
        assertThat(sources.retained(cached)).containsExactly("https://example.com/shared.jpg");
        jdbc.update("DELETE FROM articles WHERE id = 2");
        assertThat(sources.retained(cached)).isEmpty();
    }

    @Test
    void expiresByArticleAgeEvenBeforePhysicalDeletionAndAcceptsBoundary() {
        article(1, "2026-12-04T11:59:59Z", "https://example.com/expired.jpg");
        article(2, "2026-12-04T12:00:00Z", "https://example.com/boundary.jpg");
        assertThat(sources.find(1)).isEmpty();
        assertThat(sources.find(2)).contains("https://example.com/boundary.jpg");
        assertThat(sources.retained(Set.of("https://example.com/expired.jpg", "https://example.com/boundary.jpg")))
                .containsExactly("https://example.com/boundary.jpg");
        assertThat(sources.retained(Set.of())).isEmpty();
    }

    @Test
    void selectsFirstUsableImageDeterministicallyAndReflectsChanges() {
        article(1, "2026-12-10T12:00:00Z", "");
        jdbc.update("INSERT INTO gdelt_gkg VALUES(2,1,'https://example.com/image.jpg','2026-12-10T13:00:00Z')");
        assertThat(sources.find(1)).contains("https://example.com/image.jpg");
        jdbc.update("UPDATE gdelt_gkg SET main_image_url='https://example.com/updated.jpg' WHERE id=2");
        assertThat(sources.find(1)).contains("https://example.com/updated.jpg");
    }

    @Test
    void cleanupRemovesActualCachedFileOnlyAfterLastArticleDisappears() throws Exception {
        String source = "https://example.com/shared.jpg";
        article(1, "2026-12-10T12:00:00Z", source);
        article(2, "2026-12-09T12:00:00Z", source);
        var image = new java.awt.image.BufferedImage(320, 200, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", bytes);
        var downloader = org.mockito.Mockito.mock(ImageDownloader.class);
        org.mockito.Mockito.when(downloader.download(source)).thenReturn(bytes.toByteArray());
        var cache = new ThumbnailCache(downloader, new ThumbnailRenderer(), directory.toString(), 1_000_000);
        var cleanup = new ThumbnailMaintenance(cache, sources);
        cache.get(source);
        var file = directory.resolve(ThumbnailCache.key(source) + ".thumb");
        assertThat(file).exists();
        jdbc.update("DELETE FROM articles WHERE id = 1");
        cleanup.clean();
        assertThat(file).exists();
        jdbc.update("DELETE FROM articles WHERE id = 2");
        cleanup.clean();
        assertThat(file).doesNotExist();
        assertThat(cache.sources()).isEmpty();
    }
}
