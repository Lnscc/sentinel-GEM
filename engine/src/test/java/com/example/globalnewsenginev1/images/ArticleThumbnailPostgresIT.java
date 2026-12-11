package com.example.globalnewsenginev1.images;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import com.example.globalnewsenginev1.stories.retention.DataRetentionService;
import com.example.globalnewsenginev1.stories.snapshot.StoryLocationMaterializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/** Real PostgreSQL SQL/array binding and retention; external image downloads use a fixed local fixture. */
class ArticleThumbnailPostgresIT {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    private static final String SOURCE = "https://example.test/shared.jpg";
    @TempDir Path directory;
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;
    private ImageDownloader downloader;
    private ThumbnailCache cache;
    private ThumbnailSourceRepository sources;
    private ThumbnailMaintenance maintenance;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        assertThat(url).matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/[a-zA-Z0-9_]+(?:\\?.*)?");
        var source = dataSource(url);
        try (var ignored = source.getConnection()) {
            // Fixture writes are confined to the following unique schema on a local database.
        } catch (Exception unavailable) {
            assumeTrue(false, "Dedicated local PostgreSQL must be explicitly available");
        }
        admin = new JdbcTemplate(source);
        schema = "gem117_it_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source.setCurrentSchema(schema);
        Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .schemas(schema).defaultSchema(schema).load().migrate();
        jdbc = new JdbcTemplate(source);
        jdbc.update("""
                INSERT INTO gdelt_import_files(id,dataset_type,source_file,source_url,source_timestamp,status,started_at,completed_at)
                VALUES(1,'GKG','thumbnail-test.gkg','https://example.test/thumbnail-test.gkg',?,'COMPLETED',?,?)
                """, ts(NOW), ts(NOW), ts(NOW));
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        downloader = mock(ImageDownloader.class);
        when(downloader.download(anyString())).thenReturn(bytes.toByteArray());
        cache = new ThumbnailCache(downloader, new ThumbnailRenderer(), directory.toString(), 1_000_000);
        window(NOW);
    }

    @AfterEach
    void cleanSchema() {
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void servesVersionedImagesAndBindsPostgresArraysForSharedSources() throws Exception {
        article(1, NOW, SOURCE);
        article(2, NOW, SOURCE);
        assertThat(sources.retained(Set.of(SOURCE, "https://example.test/unused.jpg"))).containsExactly(SOURCE);
        mvc.perform(get(path(1, SOURCE))).andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andExpect(header().string("ETag", '"' + ThumbnailCache.key(SOURCE) + '"'));
        mvc.perform(get(path(2, SOURCE))).andExpect(status().isOk());
        mvc.perform(get(path(1, SOURCE)).header("If-None-Match", '"' + ThumbnailCache.key(SOURCE) + '"'))
                .andExpect(status().isNotModified());
        verify(downloader, times(1)).download(SOURCE);
        assertThat(cache.sources()).containsExactly(SOURCE);
    }

    @Test
    void actualArticleRetentionKeepsSharedFileUntilLastReferenceIsRemoved() throws Exception {
        article(1, NOW.minus(Duration.ofDays(6)), SOURCE);
        article(2, NOW, SOURCE);
        mvc.perform(get(path(1, SOURCE))).andExpect(status().isOk());
        var file = directory.resolve(ThumbnailCache.key(SOURCE) + ".thumb");
        assertThat(file).exists();

        expireArticles(NOW.plus(Duration.ofDays(2)));
        assertThat(jdbc.queryForList("SELECT id FROM articles ORDER BY id", Long.class)).containsExactly(2L);
        maintenance.clean();
        assertThat(file).exists();
        mvc.perform(get(path(1, SOURCE))).andExpect(status().isNotFound());
        mvc.perform(get(path(2, SOURCE))).andExpect(status().isOk());

        expireArticles(NOW.plus(Duration.ofDays(8)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM articles", Long.class)).isZero();
        maintenance.clean();
        assertThat(file).doesNotExist();
        assertThat(cache.sources()).isEmpty();
        mvc.perform(get(path(2, SOURCE)).header("If-None-Match", "*"))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void rejectsExpiredArticlesBeforePhysicalCleanupAndHonoursExactSevenDayBoundary() throws Exception {
        article(1, NOW.minus(RetentionWindow.PERIOD), SOURCE);
        article(2, NOW.minus(RetentionWindow.PERIOD).minusSeconds(1), "https://example.test/expired.jpg");
        assertThat(sources.find(1)).contains(SOURCE);
        assertThat(sources.find(2)).isEmpty();
        mvc.perform(get(path(1, SOURCE))).andExpect(status().isOk());
        mvc.perform(get(path(2, "https://example.test/expired.jpg"))).andExpect(status().isNotFound());
        window(NOW.plusSeconds(1));
        mvc.perform(get(path(1, SOURCE)).header("If-None-Match", "*"))
                .andExpect(status().isNotFound());
        maintenance.clean();
        assertThat(cache.sources()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM articles", Long.class)).isEqualTo(2L);
        verify(downloader, times(1)).download(SOURCE);
    }

    @Test
    void sourceChangesInvalidateOldUrlAndRemoveUnreferencedPreview() throws Exception {
        article(1, NOW, SOURCE);
        mvc.perform(get(path(1, SOURCE))).andExpect(status().isOk());
        String updated = "https://example.test/updated.jpg";
        jdbc.update("UPDATE gdelt_gkg SET main_image_url=? WHERE article_id=1", updated);
        mvc.perform(get(path(1, SOURCE))).andExpect(status().isNotFound());
        mvc.perform(get(path(1, updated))).andExpect(status().isOk());
        maintenance.clean();
        assertThat(cache.sources()).containsExactly(updated);
        assertThat(directory.resolve(ThumbnailCache.key(SOURCE) + ".thumb")).doesNotExist();
        assertThat(directory.resolve(ThumbnailCache.key(updated) + ".thumb")).exists();
    }

    private void article(long id, Instant firstSeen, String image) {
        jdbc.update("""
                INSERT INTO articles(id,canonical_url,url_hash,domain,first_seen_at,created_at,updated_at)
                VALUES(?,?,?,'example.test',?,?,?)
                """, id, "https://example.test/" + id, "%064x".formatted(id), ts(firstSeen), ts(firstSeen), ts(firstSeen));
        jdbc.update("""
                INSERT INTO gdelt_gkg(id,import_file_id,source_file,source_timestamp,row_number,ingested_at,parsed_at,
                    gkg_record_id,article_id,themes,persons,organizations,locations,main_image_url,main_image_source,created_at)
                VALUES(?,1,'thumbnail-test.gkg',?,?,?,?,'thumbnail-test',?,ARRAY[]::text[],ARRAY[]::text[],
                    ARRAY[]::text[],'[]'::jsonb,?,'GKG_SHARING_IMAGE',?)
                """, id, ts(firstSeen), id, ts(firstSeen), ts(firstSeen), id, image, ts(firstSeen));
    }

    private void expireArticles(Instant now) {
        var retention = new DataRetentionService(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()),
                new StoryLocationMaterializer(jdbc), 100);
        var result = retention.clean(now);
        assertThat(result.busy()).isFalse();
        window(now);
    }

    private void window(Instant now) {
        sources = new ThumbnailSourceRepository(jdbc, new RetentionWindow(Clock.fixed(now, ZoneOffset.UTC)));
        maintenance = new ThumbnailMaintenance(cache, sources);
        mvc = standaloneSetup(new ArticleThumbnailController(sources, cache)).build();
    }

    private static String path(long id, String source) {
        return "/articles/" + id + "/thumbnail?v=" + ThumbnailCache.key(source);
    }

    private static Timestamp ts(Instant instant) { return Timestamp.from(instant); }

    private static PGSimpleDataSource dataSource(String url) {
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(System.getProperty("it.postgres.username", "gne"));
        source.setPassword(System.getProperty("it.postgres.password", "gne"));
        source.setConnectTimeout(3);
        return source;
    }
}
