package com.example.globalnewsenginev1.stories.query;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.core.io.ClassPathResource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class StoryQueryServicePostgresIT {

    private static final Clock QUERY_CLOCK = Clock.fixed(Instant.parse("2026-09-02T12:00:00Z"), ZoneOffset.UTC);

    private DataSource adminDataSource;
    private JdbcTemplate jdbc;
    private String schema;

    @BeforeEach
    void setUp() {
        adminDataSource = dataSource(null);
        Assumptions.assumeTrue(canConnect(adminDataSource),
                "PostgreSQL is not available for story API integration tests");
        schema = "story_api_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(adminDataSource).execute("CREATE SCHEMA " + schema);
        jdbc = new JdbcTemplate(dataSource(schema));
        jdbc.execute("CREATE TABLE story_projection_dirty_sources(source_key TEXT PRIMARY KEY,article_id BIGINT,read_invalidated BOOLEAN DEFAULT false)");
        jdbc.execute("CREATE TABLE story_read_certificates(story_id UUID PRIMARY KEY,retention_floor TIMESTAMP WITH TIME ZONE)");
        jdbc.execute("CREATE TABLE story_clustering_versions (id BIGINT PRIMARY KEY, version_key VARCHAR(128), status VARCHAR(16))");
        jdbc.execute("""
                CREATE TABLE articles (id BIGINT PRIMARY KEY, canonical_url TEXT, url_hash VARCHAR(64),
                    domain TEXT, first_seen_at TIMESTAMP WITH TIME ZONE)
                """);
        jdbc.execute("""
                CREATE TABLE gdelt_gkg (id BIGINT PRIMARY KEY, article_id BIGINT,
                    source_timestamp TIMESTAMP WITH TIME ZONE, page_title TEXT,
                    page_precise_pub_timestamp TIMESTAMP WITH TIME ZONE, main_image_url TEXT,
                    locations JSONB)
                """);
        jdbc.execute("""
                CREATE TABLE gdelt_events (id BIGINT PRIMARY KEY, article_id BIGINT,
                    action_geo_type INTEGER, action_geo_name TEXT, action_geo_country_code VARCHAR(16),
                    action_geo_adm1_code VARCHAR(32), action_geo_latitude DOUBLE PRECISION,
                    action_geo_longitude DOUBLE PRECISION, action_geo_feature_id VARCHAR(255))
                """);
        jdbc.execute("""
                CREATE TABLE stories (id UUID PRIMARY KEY, public_id UUID, clustering_version_id BIGINT,
                    representative_article_ref VARCHAR(64), state VARCHAR(16),
                    effective_from TIMESTAMP WITH TIME ZONE, effective_to TIMESTAMP WITH TIME ZONE,
                    representative_article_id BIGINT, representative_canonical_url TEXT,
                    representative_domain TEXT, representative_first_seen_at TIMESTAMP WITH TIME ZONE,
                    representative_title TEXT, representative_published_at TIMESTAMP WITH TIME ZONE,
                    representative_main_image_url TEXT, member_count INTEGER DEFAULT 0,
                    source_count INTEGER DEFAULT 0, independent_report_count INTEGER DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE story_memberships (story_id UUID, clustering_version_id BIGINT,
                    article_id BIGINT, current_marker SMALLINT, assignment_reason TEXT,
                    article_ref TEXT, article_input_fingerprint TEXT)
                """);
        jdbc.execute("""
                CREATE TABLE story_article_inputs(clustering_version_id BIGINT,article_ref TEXT,
                    article_input_fingerprint TEXT,effective_at TIMESTAMPTZ,title_input_hash TEXT,normalized_title TEXT,
                    PRIMARY KEY(clustering_version_id,article_ref,article_input_fingerprint))
                """);
        jdbc.execute("""
                CREATE TABLE story_locations (story_id UUID, rank INTEGER, name TEXT,
                    country_code VARCHAR(16), region_code VARCHAR(32), latitude DOUBLE PRECISION,
                    longitude DOUBLE PRECISION, source VARCHAR(64), confidence INTEGER,
                    supporting_articles INTEGER, supporting_domains INTEGER)
                """);
    }

    @AfterEach
    void tearDown() {
        if (schema != null) {
            new JdbcTemplate(adminDataSource).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void readsTheConfiguredVersionAndRejectsReplacedIds() {
        UUID reused = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID replaced = UUID.fromString("10000000-0000-0000-0000-000000000002");
        jdbc.update("""
                INSERT INTO story_clustering_versions VALUES
                  (1, 'old-version', 'RETIRED'),
                  (2, 'visible-version', 'ACTIVE'),
                  (3, 'other-version', 'ACTIVE')
                """);
        jdbc.update("""
                INSERT INTO articles VALUES
                  (1, 'https://example.org/old', 'old', 'example.org', ?),
                  (2, 'https://example.org/current', 'current', 'example.org', ?)
                """, time("2026-09-01T10:00:00Z"), time("2026-09-02T10:00:00Z"));
        jdbc.update("""
                INSERT INTO stories (
                  id, public_id, clustering_version_id, representative_article_ref, state,
                  effective_from, effective_to) VALUES
                  (?, ?, 1, 'old', 'ACTIVE', ?, ?),
                  (?, ?, 2, 'current', 'ACTIVE', ?, ?),
                  (?, ?, 2, 'old', 'SUPERSEDED', ?, ?),
                  (?, ?, 3, 'old', 'ACTIVE', ?, ?)
                """,
                UUID.randomUUID(), reused, time("2026-09-01T10:00:00Z"), time("2026-09-01T10:00:00Z"),
                UUID.randomUUID(), reused, time("2026-09-02T10:00:00Z"), time("2026-09-02T10:00:00Z"),
                UUID.randomUUID(), replaced, time("2026-09-01T10:00:00Z"), time("2026-09-01T10:00:00Z"),
                UUID.randomUUID(), UUID.randomUUID(), time("2026-09-03T10:00:00Z"), time("2026-09-03T10:00:00Z"));
        UUID internal = jdbc.queryForObject(
                "SELECT id FROM stories WHERE clustering_version_id = 2 AND public_id = ?", UUID.class, reused);
        jdbc.update("INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason) VALUES (?, 2, 1, NULL, 'OLD')", internal);
        jdbc.update("INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason) VALUES (?, 2, 2, 1, 'MATCHED_COMPONENT')", internal);
        jdbc.update("""
                UPDATE stories story
                SET representative_article_id = article.id,
                    representative_canonical_url = article.canonical_url,
                    representative_domain = article.domain,
                    representative_first_seen_at = article.first_seen_at,
                    member_count = CASE WHEN story.id = ? THEN 1 ELSE 0 END
                FROM articles article
                WHERE article.url_hash = story.representative_article_ref
                """, internal);

        completeMembershipInputs();
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));

        assertThat(service.stories(0, 20, "time", "desc").stories())
                .extracting(StorySummary::id).containsExactly(reused);
        StoryDetail detail = service.story(reused).orElseThrow();
        assertThat(detail.representativeArticle().canonicalUrl()).endsWith("/current");
        assertThat(detail.members()).extracting(member -> member.article().id()).containsExactly(2L);
        assertThat(service.story(replaced)).isEmpty();
    }

    @Test
    void searchesBeyondTheFirstHundredStoriesBeforePagination() {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible-version', 'ACTIVE')");
        jdbc.execute("""
                INSERT INTO stories (
                  id, public_id, clustering_version_id, representative_article_ref, state,
                  effective_from, effective_to, representative_article_id,
                  representative_canonical_url, representative_domain, representative_first_seen_at,
                  representative_title, member_count, source_count, independent_report_count)
                SELECT
                  ('10000000-0000-0000-0000-' || LPAD(number::text, 12, '0'))::uuid,
                  ('20000000-0000-0000-0000-' || LPAD(number::text, 12, '0'))::uuid,
                  1, 'story-' || number, 'ACTIVE',
                  TIMESTAMPTZ '2026-09-01T10:00:00Z' + number * INTERVAL '1 second',
                  TIMESTAMPTZ '2026-09-01T11:00:00Z' + number * INTERVAL '1 second',
                  number, 'https://example.org/' || number, 'example.org',
                  TIMESTAMPTZ '2026-09-01T10:00:00Z' + number * INTERVAL '1 second',
                  CASE WHEN number = 121 THEN 'Needle beyond first hundred' ELSE 'Ordinary story ' || number END,
                  1, 1, 1000 - number
                FROM generate_series(1, 121) AS number
                """);
        jdbc.execute("""
                INSERT INTO articles
                SELECT representative_article_id,representative_canonical_url,representative_article_ref,
                       representative_domain,representative_first_seen_at FROM stories
                """);
        jdbc.execute("""
                INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason)
                SELECT id,clustering_version_id,representative_article_id,1,'CURRENT' FROM stories
                """);
        UUID expected = UUID.fromString("20000000-0000-0000-0000-000000000121");
        completeMembershipInputs();
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));

        assertThat(service.stories(100, 21, "priority", "desc").stories())
                .extracting(StorySummary::id).endsWith(expected);

        StoryPage filtered = service.stories(0, 20, "priority", "desc", new StorySearchCriteria(
                null, null, "needle beyond first hundred", null, null, null, null));

        assertThat(filtered.total()).isOne();
        assertThat(filtered.stories()).extracting(StorySummary::id).containsExactly(expected);
    }

    @Test
    void exploresLocationlessStoriesAndMatchesOverlappingStoryIntervals() {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible-version', 'ACTIVE'), (2, 'old', 'RETIRED')");
        jdbc.execute("""
                INSERT INTO stories (
                    id, public_id, clustering_version_id, state, effective_from, effective_to,
                    representative_title, representative_domain, member_count)
                SELECT
                    ('10000000-0000-0000-0000-' || LPAD(number::text, 12, '0'))::uuid,
                    ('20000000-0000-0000-0000-' || LPAD(number::text, 12, '0'))::uuid,
                    CASE WHEN number = 123 THEN 2 ELSE 1 END,
                    CASE WHEN number = 124 THEN 'SUPERSEDED' ELSE 'ACTIVE' END,
                    TIMESTAMPTZ '2026-09-01T09:00:00Z',
                    CASE WHEN number = 122 THEN TIMESTAMPTZ '2026-09-01T11:59:59Z'
                         ELSE TIMESTAMPTZ '2026-09-01T12:00:00Z' END,
                    CASE WHEN number = 121 THEN 'Percent %_ report (İstanbul)' ELSE 'Ordinary story' END,
                    'representative.org', 2
                FROM generate_series(1, 124) AS number
                """);
        UUID internal = UUID.fromString("10000000-0000-0000-0000-000000000121");
        UUID publicId = UUID.fromString("20000000-0000-0000-0000-000000000121");
        jdbc.update("INSERT INTO articles VALUES (1, 'https://source.org/a', 'one', 'source.org', ?)",
                time("2026-09-01T10:00:00Z"));
        jdbc.update("INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason) VALUES (?, 1, 1, 1, 'CURRENT')", internal);
        jdbc.update("INSERT INTO story_locations (story_id, rank, name, country_code) VALUES (?, 1, 'Berlin', 'GM')",
                internal);

        jdbc.execute("""
                INSERT INTO articles
                SELECT 1000+number,'https://unrelated.example/' || number,'fixture-' || number,'unrelated.example',
                       TIMESTAMPTZ '2026-09-01T10:00:00Z'
                FROM generate_series(1,124) number
                """);
        jdbc.update("""
                INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason)
                SELECT story.id,story.clustering_version_id,article.id,1,'CURRENT'
                FROM stories story JOIN articles article
                  ON article.url_hash='fixture-' || RIGHT(story.id::text,12)::bigint
                WHERE story.id<>?
                """,internal);
        ExploreQueryService service = explorer();
        var defaultPage = service.stories("24h", null, null, null, 1);
        assertThat(defaultPage.total()).isEqualTo(121);
        assertThat(defaultPage.items()).hasSize(50);
        assertThat(defaultPage.items().getFirst().locationName()).isNull();
        assertThat(defaultPage.availableFrom()).isEqualTo(Instant.parse("2026-09-01T09:00:00Z"));
        var thirdPage = service.stories("24h", null, null, null, 3);
        assertThat(thirdPage.items()).hasSize(21);
        assertThat(thirdPage.items().getLast().id()).isEqualTo(publicId);
        assertThat(service.stories("24h", null, null, null, 4).total()).isEqualTo(121);
        assertThat(service.stories("24h", null, null, null, 4).items()).isEmpty();
        assertThat(service.stories("7d", null, null, null, 1).total()).isEqualTo(122);
        assertThat(service.stories("24h", "  PERCENT %_  ", "GM", "source.org", 1).items())
                .extracting(ExploreQueryService.StoryResult::id).containsExactly(publicId);
        assertThat(service.stories("24h", "İSTANBUL", null, null, 1).items())
                .extracting(ExploreQueryService.StoryResult::id).containsExactly(publicId);
        assertThat(service.stories("24h", null, null, "representative.org", 1).total()).isZero();
        assertThat(service.countries("stories")).containsExactly(new StoryCountry("GM", "Deutschland"));
    }

    @Test
    void exploresUnassignedArticlesAndFiltersOnlyTheirRecordedGkgCountries() {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible-version', 'ACTIVE'), (2, 'old', 'RETIRED')");
        jdbc.update("""
                INSERT INTO articles (id, canonical_url, domain, first_seen_at) VALUES
                  (1, 'https://unassigned.org/first', 'unassigned.org', ?),
                  (2, 'https://source.org/second', 'source.org', ?),
                  (3, 'https://source.org/old', 'source.org', ?)
                """, time("2026-09-02T10:00:00Z"), time("2026-09-02T10:00:00Z"), time("2026-08-30T10:00:00Z"));
        jdbc.update("""
                INSERT INTO gdelt_gkg (id, article_id, source_timestamp, page_title, locations) VALUES
                (1, 2, ?, 'Article %_ title', '[{"name":"Berlin","countryCode":"GM"},
                                                 {"name":"Amsterdam","countryCode":"NL"},
                                                 {"name":"Berlin","countryCode":"GM"}]'::jsonb),
                (2, 3, ?, null, '[{"name":"Paris","countryCode":"FR"}]'::jsonb),
                (3, null, ?, null, '[{"name":"London","countryCode":"UK"}]'::jsonb)
                """, time("2026-09-02T10:00:00Z"), time("2026-08-30T10:00:00Z"), time("2026-09-02T10:00:00Z"));
        UUID internal = new UUID(1, 1);
        UUID publicId = new UUID(2, 2);
        UUID oldStory = new UUID(3, 3);
        jdbc.update("""
                INSERT INTO stories (id, public_id, clustering_version_id, state)
                VALUES (?, ?, 1, 'ACTIVE'), (?, ?, 2, 'ACTIVE')
                """, internal, publicId, oldStory, new UUID(4, 4));
        jdbc.update("""
                INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason) VALUES (?, 2, 1, 1, 'OLD'), (?, 1, 1, NULL, 'PAST'),
                    (?, 1, 2, 1, 'CURRENT')
                """, oldStory, internal, internal);

        ExploreQueryService service = explorer();
        var page = service.articles("24h", null, null, null, 1);
        assertThat(page.items()).extracting(ExploreQueryService.ArticleResult::id).containsExactly(1L, 2L);
        assertThat(page.items().getFirst().storyId()).isNull();
        assertThat(page.items().getFirst().title()).isNull();
        assertThat(page.items().getFirst().mentionedCountries()).isEmpty();
        assertThat(page.items().getLast().storyId()).isEqualTo(publicId);
        assertThat(page.availableFrom()).isEqualTo(Instant.parse("2026-08-30T10:00:00Z"));
        assertThat(service.articles("24h", "  AMSTERDAM  ", "GM", "source.org", 1).items())
                .extracting(ExploreQueryService.ArticleResult::id).containsExactly(2L);
        assertThat(service.articles("24h", "%_", null, null, 1).items().getFirst().mentionedCountries())
                .extracting(StoryCountry::code).containsExactly("GM", "NL");
        assertThat(service.articles("24h", "unassigned.org/FIRST", null, null, 1).items())
                .extracting(ExploreQueryService.ArticleResult::id).containsExactly(1L);
        assertThat(service.articles("7d", null, "FR", null, 1).items())
                .extracting(ExploreQueryService.ArticleResult::id).containsExactly(3L);
        assertThat(service.countries("articles")).extracting(StoryCountry::code).containsExactly("FR", "GM", "NL");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "SHADOW", "RETIRED", "UNKNOWN"})
    void explorerOnlyPublishesActiveStoriesAndArticleStoryLinks(String status) {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible-version', ?)",
                "UNKNOWN".equals(status) ? "SHADOW" : status);
        jdbc.update("INSERT INTO articles VALUES (1, 'https://example.org/a', 'a', 'example.org', ?)",
                time("2026-09-02T10:00:00Z"));
        UUID internal = new UUID(1, 1);
        UUID publicId = new UUID(2, 1);
        jdbc.update("""
                INSERT INTO stories (id, public_id, clustering_version_id, state, effective_from, effective_to)
                VALUES (?, ?, 1, 'ACTIVE', ?, ?)
                """, internal, publicId, time("2026-09-02T10:00:00Z"), time("2026-09-02T11:00:00Z"));
        jdbc.update("INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason) VALUES (?, 1, 1, 1, 'CURRENT')", internal);
        jdbc.update("INSERT INTO story_locations (story_id, rank, name, country_code) VALUES (?, 1, 'Berlin', 'GM')",
                internal);
        completeMembershipInputs();
        ExploreQueryService service = new ExploreQueryService(jdbc,
                "UNKNOWN".equals(status) ? "missing-version" : "visible-version",
                QUERY_CLOCK);

        boolean active = "ACTIVE".equals(status);
        var stories = service.stories("7d", null, null, null, 1);
        assertThat(stories.total()).isEqualTo(active ? 1 : 0);
        assertThat(stories.items()).hasSize(active ? 1 : 0);
        assertThat(stories.availableFrom()).isEqualTo(active ? Instant.parse("2026-09-02T10:00:00Z") : null);
        assertThat(stories.availableTo()).isEqualTo(active ? Instant.parse("2026-09-02T11:00:00Z") : null);
        assertThat(service.countries("stories")).hasSize(active ? 1 : 0);
        var articles = service.articles("7d", null, null, null, 1);
        assertThat(articles.total()).isOne();
        assertThat(articles.items()).singleElement().satisfies(article ->
                assertThat(article.storyId()).isEqualTo(active ? publicId : null));
    }

    @Test
    void selectsRetainedPagesBeforeHydrationWithoutLosingFallbackVisibilityOrTotals() {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible-version', 'ACTIVE')");
        jdbc.execute("""
                INSERT INTO articles
                SELECT n, 'https://example.org/' || n, 'article-' || n, 'example.org',
                       TIMESTAMPTZ '2026-09-01T10:00:00Z' FROM generate_series(1, 6) n;
                INSERT INTO articles VALUES (7, 'https://old.org/7', 'expired', 'old.org', TIMESTAMPTZ '2026-08-25T10:00:00Z');
                INSERT INTO stories(id, public_id, clustering_version_id, state, effective_from, effective_to,
                                    representative_article_id, representative_title, member_count, independent_report_count)
                SELECT ('00000000-0000-0000-0000-' || LPAD(n::text, 12, '0'))::uuid,
                       ('00000000-0000-0001-0000-' || LPAD(n::text, 12, '0'))::uuid,
                       1, 'ACTIVE', TIMESTAMPTZ '2026-09-01T10:00:00Z', TIMESTAMPTZ '2026-09-01T10:00:00Z',
                       n, 'Cached ' || n, 1, 6-n FROM generate_series(1, 6) n;
                INSERT INTO story_memberships(story_id, clustering_version_id, article_id, current_marker)
                SELECT id, 1, representative_article_id, 1 FROM stories;
                INSERT INTO story_memberships(story_id, clustering_version_id, article_id, current_marker)
                SELECT id, 1, 7, 1 FROM stories WHERE representative_article_id = 1;
                INSERT INTO story_locations(story_id, rank, name, country_code, latitude, longitude)
                SELECT id, 1, 'Berlin', 'GM', 52, 13 FROM stories;
                INSERT INTO gdelt_gkg(id, article_id, source_timestamp, page_title)
                VALUES (3, 3, TIMESTAMPTZ '2026-09-01T10:00:00Z', 'Replacement headline');
                """);
        completeMembershipInputs();
        jdbc.execute("""
                UPDATE stories SET representative_article_id = 999 WHERE representative_article_id = 2;
                UPDATE story_memberships SET article_id = 3, article_ref = 'article-3', article_input_fingerprint = 'article-3'
                WHERE article_id = 2;
                UPDATE story_memberships SET current_marker = NULL WHERE story_id = '00000000-0000-0000-0000-000000000003';
                INSERT INTO story_memberships(story_id, clustering_version_id, article_id, current_marker, article_ref, article_input_fingerprint)
                VALUES ('00000000-0000-0000-0000-000000000003', 1, 4, 1, 'article-4', 'article-4');
                DELETE FROM story_memberships WHERE story_id = '00000000-0000-0000-0000-000000000004';
                UPDATE story_memberships SET article_ref = 'invalid' WHERE article_id = 6;
                UPDATE stories SET independent_report_count = 999 WHERE representative_article_id = 1;
                """);
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));

        StoryPage all = service.stories(0, 10, "priority", "desc");
        assertThat(all.total()).isEqualTo(5);
        assertThat(all.stories()).extracting(StorySummary::id).containsExactly(
                new UUID(1, 2), new UUID(1, 3), new UUID(1, 1), new UUID(1, 5), new UUID(1, 6));
        assertThat(service.stories(1, 2, "priority", "desc").stories()).extracting(StorySummary::id)
                .containsExactly(new UUID(1, 3), new UUID(1, 1));
        StoryPage beyondEnd = service.stories(20, 2, "priority", "desc");
        assertThat(beyondEnd.total()).isEqualTo(5);
        assertThat(beyondEnd.stories()).isEmpty();
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).extracting(StoryMapPosition::id)
                .containsExactly(new UUID(1, 2), new UUID(1, 3), new UUID(1, 5), new UUID(1, 6));
        assertThat(service.stories(0, 10, "priority", "desc", new StorySearchCriteria(
                null, null, "replacement headline", null, null, null, null)).stories())
                .extracting(StorySummary::id).containsExactly(new UUID(1, 2));
    }

    @Test
    void certifiedReadsRemainExactAcrossExpirySourceChangesMembershipChangesAndActivation() throws Exception {
        seedReadCertificates(3);
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        assertCertifiedEquivalent("2026-09-01T10:00:00Z"); // Inclusive boundary.
        assertCertifiedEquivalent("2026-09-01T10:00:00.000001Z"); // Expiry needs no writer/job.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_read_certificates WHERE retention_floor IS NOT NULL", Integer.class))
                .isEqualTo(3);
        jdbc.execute("UPDATE articles SET first_seen_at = first_seen_at");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_read_certificates WHERE retention_floor IS NOT NULL", Integer.class))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_projection_dirty_sources WHERE read_invalidated", Integer.class))
                .isZero();

        jdbc.update("UPDATE articles SET first_seen_at = ? WHERE id = 1", time("2026-08-25T10:00:00Z"));
        assertThat(jdbc.queryForObject("SELECT retention_floor FROM story_read_certificates WHERE story_id = ?",
                OffsetDateTime.class, new UUID(0, 1))).isNull();
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        jdbc.update("UPDATE articles SET canonical_url = 'https://changed.example/2', domain = 'changed.example' WHERE id = 2");
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        jdbc.update("UPDATE story_memberships SET current_marker = NULL WHERE article_id = 3");
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");

        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));
        StoryPage all = service.stories(0, 2, "priority", "desc");
        assertThat(all.total()).isEqualTo(3);
        assertThat(service.stories(100, 2, "priority", "desc").total()).isEqualTo(3);
        assertThat(service.stories(0, 20, "priority", "desc", new StorySearchCriteria(
                null, null, "gkg headline 4", null, null, null, null)).stories())
                .extracting(StorySummary::id).containsExactly(new UUID(1, 1));
        jdbc.update("UPDATE story_clustering_versions SET status = 'RETIRED' WHERE id = 1");
        assertThat(service.stories(0, 2, "priority", "desc").total()).isZero();
        jdbc.update("UPDATE story_clustering_versions SET status = 'ACTIVE' WHERE id = 1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_read_certificates WHERE retention_floor IS NOT NULL", Integer.class))
                .isZero();
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
    }

    @Test
    void missingCertificateInvalidationSerializesBeforeConcurrentCertification() throws Exception {
        seedReadCertificates(1);
        jdbc.execute("DELETE FROM story_read_certificates");
        try (var mutator = dataSource(schema).getConnection(); var executor = Executors.newSingleThreadExecutor()) {
            mutator.setAutoCommit(false);
            mutator.createStatement().execute("UPDATE story_memberships SET current_marker = NULL WHERE article_id = 1");
            var certification = executor.submit(() -> {
                try (var connection = dataSource(schema).getConnection()) {
                    connection.createStatement().execute("SET statement_timeout = '5s'");
                    connection.createStatement().execute("SET application_name = 'gem145-certify'");
                    connection.createStatement().execute("UPDATE stories SET representative_article_id = representative_article_id");
                }
                return true;
            });
            awaitCertificateLock("gem145-certify");
            mutator.commit();
            assertThat(certification.get(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT retention_floor FROM story_read_certificates", OffsetDateTime.class)).isNull();
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
    }

    @Test
    void invalidationWinsAfterConcurrentCertificationWhenCertificateWasMissing() throws Exception {
        seedReadCertificates(1);
        jdbc.execute("DELETE FROM story_read_certificates");
        try (var publisher = dataSource(schema).getConnection(); var executor = Executors.newSingleThreadExecutor()) {
            publisher.setAutoCommit(false);
            publisher.createStatement().execute("UPDATE stories SET representative_article_id = representative_article_id");
            var invalidation = executor.submit(() -> {
                try (var connection = dataSource(schema).getConnection()) {
                    connection.createStatement().execute("SET statement_timeout = '5s'");
                    connection.createStatement().execute("SET application_name = 'gem145-invalidate'");
                    connection.createStatement().execute("UPDATE story_memberships SET current_marker = NULL WHERE article_id = 1");
                }
                return true;
            });
            awaitCertificateLock("gem145-invalidate");
            publisher.commit();
            assertThat(invalidation.get(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT retention_floor FROM story_read_certificates", OffsetDateTime.class)).isNull();
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
    }

    @Test
    void standardViewKeepsExactTotalPriorityTiesAndAllMapPositions() throws Exception {
        seedReadCertificates(101);
        jdbc.execute("INSERT INTO story_projection_dirty_sources VALUES ('unrelated', 999999, TRUE)");
        assertThat(jdbc.queryForObject(StandardStorySql.GUARD, Boolean.class,
                time("2026-08-26T11:00:00Z"), "visible-version")).isTrue();
        jdbc.execute("UPDATE stories SET independent_report_count = 3 WHERE representative_article_id = 101");
        var service = standardViewService();
        var criteria = new StorySearchCriteria(null, null, null, null, null, null, null, 24);
        var page = service.stories(0, 100, "priority", "desc", criteria);
        assertThat(page.total()).isEqualTo(101);
        var ids = jdbc.queryForList("SELECT public_id FROM stories ORDER BY public_id", UUID.class);
        assertThat(service.mapPositions(criteria)).extracting(StoryMapPosition::id).containsExactlyElementsOf(ids);
        ids.add(0, ids.remove(100));
        assertThat(page.stories()).extracting(StorySummary::id).containsExactlyElementsOf(ids.subList(0, 100));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "dirty", "expired", "null"})
    void standardViewRejectsStaleStoredRowsWhenCertificationFails(String reason) throws Exception {
        seedReadCertificates(2);
        jdbc.execute("UPDATE articles SET first_seen_at = TIMESTAMPTZ '2026-08-25T10:00:00Z' WHERE id IN (1, 3)");
        // Isolate each guard condition even though normal writes can invalidate multiple signals.
        jdbc.execute("DELETE FROM story_projection_dirty_sources");
        switch (reason) {
            case "missing" -> jdbc.update("DELETE FROM story_read_certificates WHERE story_id = ?", new UUID(0, 1));
            case "dirty" -> {
                jdbc.execute("UPDATE story_read_certificates SET retention_floor = TIMESTAMPTZ '2026-09-01T10:00:00Z'");
                jdbc.execute("INSERT INTO story_projection_dirty_sources VALUES ('source', 1, TRUE)");
            }
            case "expired" -> jdbc.update("UPDATE story_read_certificates SET retention_floor = ? WHERE story_id = ?",
                    time("2026-08-25T10:00:00Z"), new UUID(0, 1));
            case "null" -> { /* Article updates already cleared the floor. */ }
            default -> throw new AssertionError(reason);
        }
        var service = standardViewService();
        var criteria = new StorySearchCriteria(null, null, null, null, null, null, null, 24);
        var page = service.stories(0, 100, "priority", "desc", criteria);
        assertThat(page.total()).isOne();
        assertThat(page.stories()).extracting(StorySummary::id).containsExactly(new UUID(1, 2));
        assertThat(service.mapPositions(criteria)).extracting(StoryMapPosition::id).containsExactly(new UUID(1, 2));
    }

    @Test
    void boundsPageAndEmptyPageCountStayUnnamedOnReusedConnection() throws Exception {
        seedReadCertificates(2);
        jdbc.update("UPDATE story_locations SET latitude = 49 WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 2)");
        try (var connection = dataSource(schema).getConnection()) {
            connection.unwrap(org.postgresql.PGConnection.class).setPrepareThreshold(2);
            jdbc = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true));
            int pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            var service = standardViewService();
            var bounded = new StorySearchCriteria(null, null, null, null, null, null,
                    new StorySearchCriteria.Bounds(12, 51, 14, 53), 24);
            var global = new StorySearchCriteria(null, null, null, null, null, null, null, 24);
            for (int i = 0; i < 3; i++) {
                assertThat(service.stories(0, 100, "priority", "desc", global).total()).isEqualTo(2);
                var page = service.stories(0, 100, "priority", "desc", bounded);
                assertThat(page.stories()).hasSize(1);
                var empty = service.stories(100, 100, "priority", "desc", bounded);
                assertThat(empty.stories()).isEmpty();
                assertThat(empty.total()).isEqualTo(1);
            }
            assertThat(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(pid);
            var statements = jdbc.queryForList("SELECT statement FROM pg_prepared_statements WHERE NOT from_sql", String.class);
            assertThat(statements).anyMatch(sql -> sql.contains("filtered_total") && !sql.contains("primary_location.latitude >="));
            assertThat(statements).noneMatch(sql -> sql.contains("primary_location.latitude >="));
        }
    }

    private StoryQueryService standardViewService() {
        // The seeded stories end exactly 24 hours before this clock.
        var clock = Clock.fixed(Instant.parse("2026-09-02T11:00:00Z"), ZoneOffset.UTC);
        return new StoryQueryService(jdbc, "visible-version", new RetentionWindow(clock));
    }

    @Test
    void certifiedListPreviewsAreAnExactSubsetOfMapPositionsAndMarkerRevisions() throws Exception {
        seedReadCertificates(8);
        String image = "https://bilder.example/世界/überblick.jpg";
        jdbc.update("UPDATE stories SET representative_main_image_url = ? WHERE representative_article_id = 1", image);
        jdbc.execute("UPDATE stories SET representative_main_image_url = '  ' WHERE representative_article_id = 2");
        jdbc.execute("UPDATE story_locations SET latitude = -90, longitude = 180 WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 3)");
        jdbc.execute("UPDATE story_locations SET longitude = NULL WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 4)");
        jdbc.execute("UPDATE story_locations SET latitude = 91 WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 5)");
        jdbc.execute("UPDATE story_locations SET latitude = 'NaN'::double precision, longitude = 'Infinity'::double precision WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 6)");
        jdbc.execute("UPDATE story_locations SET rank = 2 WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 7)");
        jdbc.execute("UPDATE story_locations SET latitude = NULL WHERE story_id = (SELECT id FROM stories WHERE representative_article_id = 8)");
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));
        var page = service.stories(0, 20, "time", "asc");
        var positions = service.mapPositions(StorySearchCriteria.defaults());
        var markers = service.mapMarkers(page.stories().stream().map(StorySummary::id).toList());
        assertThat(page.stories()).hasSize(8);
        assertThat(positions).hasSize(3);
        for (StorySummary story : page.stories()) {
            var position = positions.stream().filter(value -> value.id().equals(story.id())).findFirst();
            if (position.isEmpty()) assertThat(story.mapPreview()).isNull();
            else {
                var markerValue = markers.stream().filter(value -> value.id().equals(story.id())).findFirst().orElseThrow();
                assertThat(story.mapPreview()).isEqualTo(new StoryMapPreview(position.orElseThrow().latitude(), position.orElseThrow().longitude(), markerValue.imageUrl()));
            }
        }
        StorySummary first = page.stories().stream().filter(story -> story.representativeArticle().id() == 1).findFirst().orElseThrow();
        assertThat(first.mapPreview().imageUrl()).isEqualTo(com.example.globalnewsenginev1.images.ThumbnailUrls.forArticle(1, image));
        StorySummary secondaryOnly = page.stories().stream().filter(story -> story.representativeArticle().id() == 7).findFirst().orElseThrow();
        assertThat(secondaryOnly.location()).isNotNull();
        assertThat(secondaryOnly.mapPreview()).isNull();
    }

    @Test
    void uncertifiedReplacementDoesNotPublishGkgMetadataAsAnExactMapSeed() throws Exception {
        seedReadCertificates(1);
        jdbc.execute("DELETE FROM story_memberships WHERE article_id = 1");
        jdbc.execute("DELETE FROM story_read_certificates");
        jdbc.execute("UPDATE gdelt_gkg SET main_image_url = 'https://example.org/replacement.jpg' WHERE article_id = 2");
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));
        StorySummary result = service.stories(0, 20, "time", "desc").stories().getFirst();
        assertThat(result.representativeArticle().id()).isEqualTo(2);
        assertThat(result.representativeArticle().mainImageUrl()).isEqualTo("https://example.org/replacement.jpg");
        assertThat(result.mapPreview()).isNull();
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).extracting(StoryMapPosition::id).containsExactly(result.id());
        assertThat(service.mapMarkers(java.util.List.of(result.id())).getFirst().imageUrl()).isNull();
    }

    @Test
    void markerAndDetailReadsOnlyClassifyTheirRequestedStories() throws Exception {
        seedReadCertificates(10_000);
        UUID first = UUID.fromString("00000000-0000-0001-0000-000000000001");
        UUID second = UUID.fromString("00000000-0000-0001-0000-000000000002");
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));
        assertThat(service.mapMarkers(java.util.List.of(second, first, first)))
                .extracting(StoryMapMarker::id).containsExactly(first, second);
        assertThat(service.story(first)).isPresent();
        String markerPlan = jdbc.queryForObject("EXPLAIN (ANALYZE, FORMAT JSON) SELECT story.public_id "
                + RetainedStorySql.markersFrom(2), String.class,
                time("2026-08-26T12:00:00Z"), "visible-version", first, second, first, second);
        String detailPlan = jdbc.queryForObject("EXPLAIN (ANALYZE, FORMAT JSON) SELECT story.public_id "
                + RetainedStorySql.DETAIL_FROM, String.class,
                time("2026-08-26T12:00:00Z"), "visible-version", first, first);
        JsonNode marker = new ObjectMapper().readTree(markerPlan).get(0).get("Plan");
        JsonNode detail = new ObjectMapper().readTree(detailPlan).get(0).get("Plan");
        assertThat(classifiedRows(marker)).as("Marker reads must not classify unrelated stories").isLessThanOrEqualTo(2);
        assertThat(classifiedRows(detail)).as("Detail reads must not classify unrelated stories").isLessThanOrEqualTo(1);
        assertThat(membershipRows(marker)).isZero();
        assertThat(membershipRows(detail)).isZero();
    }

    @Test
    void standardWindowMatchesUnscopedProjectionForMixedAndExpiredStories() throws Exception {
        seedReadCertificates(4);
        jdbc.execute("""
                UPDATE articles SET first_seen_at = TIMESTAMPTZ '2026-08-25T10:00:00Z' WHERE id IN (1, 2, 6);
                UPDATE story_article_inputs SET effective_at = NULL, title_input_hash = NULL
                  WHERE article_ref = 'article-5';
                """);
        var service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));
        var window = new StorySearchCriteria(QUERY_CLOCK.instant().minusSeconds(2 * 86400),
                QUERY_CLOCK.instant(), null, null, null, null, null);
        var expected = service.stories(0, 10, "priority", "desc");
        assertThat(expected.total()).isEqualTo(3);
        assertThat(service.stories(0, 10, "priority", "desc", window)).isEqualTo(expected);
        assertThat(service.stories(0, 2, "priority", "desc", window).stories())
                .isEqualTo(expected.stories().subList(0, 2));
        assertThat(service.stories(2, 2, "priority", "desc", window).stories())
                .isEqualTo(expected.stories().subList(2, 3));

        // Without matching input, the remaining article's first-seen time sets the boundary.
        jdbc.update("UPDATE story_article_inputs SET article_input_fingerprint = 'other' WHERE article_ref = 'article-5'");
        jdbc.update("UPDATE articles SET first_seen_at = TIMESTAMPTZ '2026-09-01T12:00:00Z' WHERE id = 5");
        var day = new StorySearchCriteria(QUERY_CLOCK.instant().minusSeconds(86400),
                QUERY_CLOCK.instant(), null, null, null, null, null);
        var page = service.stories(0, 10, "priority", "desc", day);
        assertThat(page.total()).isOne();
        assertThat(page.stories().getFirst().representativeArticle().id()).isEqualTo(5);
        jdbc.update("UPDATE articles SET first_seen_at = first_seen_at - interval '1 microsecond' WHERE id = 5");
        assertThat(service.stories(0, 10, "priority", "desc", day).total()).isZero();
    }

    @Test
    void scopedReadsPreserveMissingDirtyAndExpiredCertificateFallbacks() throws Exception {
        seedReadCertificates(4);
        UUID first = UUID.fromString("00000000-0000-0001-0000-000000000001");
        UUID second = UUID.fromString("00000000-0000-0001-0000-000000000002");
        UUID third = UUID.fromString("00000000-0000-0001-0000-000000000003");
        UUID fourth = UUID.fromString("00000000-0000-0001-0000-000000000004");
        jdbc.update("DELETE FROM story_read_certificates WHERE story_id = (SELECT id FROM stories WHERE public_id = ?)", first);
        jdbc.execute("UPDATE articles SET first_seen_at = TIMESTAMPTZ '2026-08-25T10:00:00Z' WHERE id = 2");
        jdbc.execute("UPDATE articles SET canonical_url = 'https://updated.example.org/current' WHERE id = 3");
        jdbc.update("UPDATE stories SET state = 'SUPERSEDED' WHERE public_id = ?", fourth);
        StoryQueryService service = new StoryQueryService(jdbc, "visible-version", new RetentionWindow(QUERY_CLOCK));
        var expected = jdbc.query("SELECT story.public_id, story.representative_title, story.representative_article_id, "
                        + "story.representative_main_image_url " + RetainedStorySql.LEGACY_MAP_FROM + " ORDER BY story.public_id",
                (rs, row) -> new StoryMapMarker(rs.getObject("public_id", UUID.class), rs.getString("representative_title"),
                        com.example.globalnewsenginev1.images.ThumbnailUrls.forArticle(rs.getLong("representative_article_id"),
                                rs.getString("representative_main_image_url"))),
                time("2026-08-26T12:00:00Z"), "visible-version");
        assertThat(service.mapMarkers(java.util.List.of(first, second, third, fourth))).isEqualTo(expected);
        assertThat(service.story(first)).isPresent();
        assertThat(service.story(second).orElseThrow().representativeArticle().id()).isEqualTo(6);
        assertThat(service.stories(0, 20, "time", "asc").stories().stream().filter(value -> value.id().equals(second))
                .findFirst().orElseThrow().mapPreview()).isNull();
        assertThat(service.story(third).orElseThrow().representativeArticle().canonicalUrl())
                .isEqualTo("https://updated.example.org/current");
        assertThat(service.story(fourth)).isEmpty();
        jdbc.execute("UPDATE story_clustering_versions SET status = 'RETIRED'");
        assertThat(service.mapMarkers(java.util.List.of(first, second))).isEmpty();
        assertThat(service.story(first)).isEmpty();
    }

    private long classifiedRows(JsonNode plan) {
        long rows = plan.path("Subplan Name").asText().matches("CTE (certified|uncertified)")
                ? plan.path("Actual Rows").asLong() : 0;
        for (JsonNode child : plan.path("Plans")) rows = Math.max(rows, classifiedRows(child));
        return rows;
    }

    @Test
    void cleanTenThousandStoryReadAvoidsAllMembershipValidationWork() throws Exception {
        seedReadCertificates(10_000);
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        String plan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT count(*) "
                + RetainedStorySql.FROM, String.class, time("2026-08-26T12:00:00Z"), "visible-version");
        JsonNode parsed = new ObjectMapper().readTree(plan);
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/gem145-clean-plan.json"), plan);
        assertThat(membershipRows(parsed.get(0).get("Plan"))).isZero();
        assertThat(relationRows(parsed.get(0).get("Plan"), "articles")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_read_certificates WHERE retention_floor IS NOT NULL", Integer.class))
                .isEqualTo(10_000);
        System.out.println("GEM-145 certified 10000-story count: " + parsed.get(0).get("Execution Time") + " ms; membership rows=0");
        reportCountPlan("clean-legacy", RetainedStorySql.LEGACY_FROM);

        String pagePlan = jdbc.queryForObject("""
                EXPLAIN (ANALYZE, FORMAT JSON)
                WITH selected_page AS (SELECT public_id FROM stories ORDER BY public_id LIMIT 20)
                SELECT story.public_id
                """ + RetainedStorySql.PAGE_FROM, String.class,
                time("2026-08-26T12:00:00Z"), "visible-version");
        JsonNode page = new ObjectMapper().readTree(pagePlan).get(0).get("Plan");
        assertThat(page.path("Actual Rows").asInt()).isEqualTo(20);
        assertThat(largestAppend(page)).as("Hydration only visits the selected page").isLessThanOrEqualTo(20);

        jdbc.execute("UPDATE articles SET first_seen_at = TIMESTAMPTZ '2026-08-25T10:00:00Z' WHERE id <= 100");
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        String mixedPlan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT count(*) "
                + RetainedStorySql.FROM, String.class, time("2026-08-26T12:00:00Z"), "visible-version");
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/gem145-mixed-plan.json"), mixedPlan);
        JsonNode mixed = new ObjectMapper().readTree(mixedPlan).get(0);
        assertThat(relationRows(mixed.get("Plan"), "articles")).isLessThanOrEqualTo(1_000);
        System.out.println("GEM-145 1% expired/dirty count: " + mixed.get("Execution Time")
                + " ms; article rows=" + relationRows(mixed.get("Plan"), "articles"));
        reportCountPlan("mixed-legacy", RetainedStorySql.LEGACY_FROM);

        jdbc.execute("UPDATE story_read_certificates SET retention_floor = NULL WHERE story_id::text < '00000000-0000-0000-0000-000000005001'");
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        reportCountPlan("half-uncertified", RetainedStorySql.FROM);
        jdbc.execute("UPDATE story_read_certificates SET retention_floor = NULL WHERE story_id::text < '00000000-0000-0000-0000-000000009901'");
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        reportCountPlan("99-percent-uncertified", RetainedStorySql.FROM);

        jdbc.execute("UPDATE story_read_certificates SET retention_floor = NULL");
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
        String fallbackPlan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT count(*) "
                + RetainedStorySql.FROM, String.class, time("2026-08-26T12:00:00Z"), "visible-version");
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/gem145-fallback-plan.json"), fallbackPlan);
        System.out.println("GEM-145 all uncertified count: " + new ObjectMapper().readTree(fallbackPlan).get(0).get("Execution Time") + " ms");
    }

    private void reportCountPlan(String label, String from) throws Exception {
        String plan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT count(*) "
                + from, String.class, time("2026-08-26T12:00:00Z"), "visible-version");
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/gem145-" + label + "-plan.json"), plan);
        JsonNode parsed = new ObjectMapper().readTree(plan).get(0);
        System.out.println("GEM-145 " + label + " count: " + parsed.get("Execution Time") + " ms");
    }

    @Test
    void migrationCreatesPersistentTombstoneForInitiallyInvalidRepresentative() throws Exception {
        seedReadCertificates(1, true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM story_read_certificates", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT retention_floor FROM story_read_certificates", OffsetDateTime.class)).isNull();
        assertCertifiedEquivalent("2026-08-26T12:00:00Z");
    }

    private void awaitCertificateLock(String application) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity
                    WHERE application_name = ? AND wait_event_type = 'Lock')
                    """, Boolean.class, application))) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Concurrent certificate operation did not block on its fence");
    }

    private long membershipRows(JsonNode plan) {
        return relationRows(plan, "story_memberships");
    }

    private long largestAppend(JsonNode plan) {
        long rows = "Append".equals(plan.path("Node Type").asText())
                ? plan.path("Actual Rows").asLong() : 0;
        for (JsonNode child : plan.path("Plans")) rows = Math.max(rows, largestAppend(child));
        return rows;
    }

    private long relationRows(JsonNode plan, String relation) {
        long rows = relation.equals(plan.path("Relation Name").asText())
                ? plan.path("Actual Rows").asLong() * plan.path("Actual Loops").asLong() : 0;
        for (JsonNode child : plan.path("Plans")) rows += relationRows(child, relation);
        return rows;
    }

    private void seedReadCertificates(int count) throws Exception {
        seedReadCertificates(count, false);
    }

    private void seedReadCertificates(int count, boolean invalidRepresentative) throws Exception {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (1, 'visible-version', 'ACTIVE')");
        jdbc.execute("""
                INSERT INTO articles SELECT n, 'https://example.org/' || n, 'article-' || n, 'example.org',
                  TIMESTAMPTZ '2026-09-01T10:00:00Z' + CASE WHEN n > %1$d THEN INTERVAL '1 hour' ELSE INTERVAL '0' END
                  FROM generate_series(1, %1$d * 2) n;
                INSERT INTO stories(id, public_id, clustering_version_id, state, effective_from, effective_to,
                  representative_article_id, representative_canonical_url, representative_domain, representative_first_seen_at,
                  representative_title, member_count, source_count, independent_report_count)
                SELECT ('00000000-0000-0000-0000-' || lpad(id::text,12,'0'))::uuid,
                  ('00000000-0000-0001-0000-' || lpad(id::text,12,'0'))::uuid, 1, 'ACTIVE',
                  first_seen_at, first_seen_at + INTERVAL '1 hour', id, canonical_url, domain, first_seen_at,
                  'Stored headline ' || id, 2, 1, 2 FROM articles WHERE id <= %1$d;
                INSERT INTO story_memberships(story_id, clustering_version_id, article_id, current_marker, article_ref, article_input_fingerprint)
                SELECT ('00000000-0000-0000-0000-' || lpad((((id-1) %% %1$d)+1)::text,12,'0'))::uuid,
                  1, id, 1, url_hash, url_hash FROM articles;
                INSERT INTO story_article_inputs SELECT 1, url_hash, url_hash, first_seen_at, url_hash,
                  'Normalized headline ' || id FROM articles;
                INSERT INTO gdelt_gkg(id, article_id, source_timestamp, page_title)
                SELECT id, id, first_seen_at, 'GKG headline ' || id FROM articles;
                INSERT INTO story_locations(story_id, rank, name, country_code, latitude, longitude)
                SELECT id, 1, 'Berlin', 'GM', 52, 13 FROM stories;
                """.formatted(count));
        if (invalidRepresentative) jdbc.execute("UPDATE stories SET representative_article_id = 999999");
        jdbc.execute("DROP TABLE story_read_certificates");
        jdbc.execute("ALTER TABLE story_projection_dirty_sources DROP COLUMN read_invalidated");
        jdbc.execute(new ClassPathResource("db/migration/V48_1__cover_story_api_reads.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        jdbc.execute(new ClassPathResource("db/migration/V48_2__certify_current_story_reads.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        jdbc.execute("CREATE UNIQUE INDEX story_locations_primary ON story_locations(story_id, rank)");
        jdbc.execute("CREATE INDEX idx_articles_first_seen ON articles(first_seen_at)");
        jdbc.execute("CREATE INDEX idx_current_member_article ON story_memberships(article_id,story_id) WHERE current_marker=1");
        jdbc.execute("CREATE INDEX idx_gkg_article ON gdelt_gkg(article_id)");
        jdbc.execute("ANALYZE articles; ANALYZE stories; ANALYZE story_memberships; ANALYZE story_read_certificates; ANALYZE story_projection_dirty_sources");
    }

    private void assertCertifiedEquivalent(String cutoff) {
        String columns = "SELECT story.public_id, story.representative_article_id, story.representative_canonical_url, "
                + "story.representative_domain, story.representative_first_seen_at, story.representative_title, "
                + "story.effective_from, story.effective_to, story.member_count, story.source_count, "
                + "story.independent_report_count, primary_location.country_code ";
        String order = " ORDER BY story.public_id";
        assertThat(jdbc.queryForList(columns + RetainedStorySql.FROM + order, time(cutoff), "visible-version"))
                .isEqualTo(jdbc.queryForList(columns + RetainedStorySql.LEGACY_FROM + order, time(cutoff), "visible-version"));
        assertThat(jdbc.queryForList(columns + RetainedStorySql.MAP_FROM + order, time(cutoff), "visible-version"))
                .isEqualTo(jdbc.queryForList(columns + RetainedStorySql.LEGACY_MAP_FROM + order, time(cutoff), "visible-version"));
    }

    private void completeMembershipInputs() {
        jdbc.execute("""
                UPDATE story_memberships member
                SET article_ref=COALESCE(article.url_hash,'fixture-article-' || article.id),
                    article_input_fingerprint=COALESCE(article.url_hash,'fixture-article-' || article.id)
                FROM articles article WHERE article.id=member.article_id
                """);
        jdbc.execute("""
                INSERT INTO story_article_inputs
                SELECT DISTINCT member.clustering_version_id,member.article_ref,member.article_input_fingerprint,
                       article.first_seen_at,member.article_ref,NULL
                FROM story_memberships member JOIN articles article ON article.id=member.article_id
                ON CONFLICT DO NOTHING
                """);
        jdbc.execute("""
                UPDATE stories story SET representative_article_ref=article.url_hash,
                    representative_article_id=article.id,representative_canonical_url=article.canonical_url,
                    representative_domain=article.domain,representative_first_seen_at=article.first_seen_at
                FROM story_memberships member JOIN articles article ON article.id=member.article_id
                WHERE member.story_id=story.id AND member.clustering_version_id=story.clustering_version_id
                  AND member.current_marker=1 AND story.representative_article_id IS NULL
                """);
    }

    private ExploreQueryService explorer() {
        completeMembershipInputs();
        return new ExploreQueryService(jdbc, "visible-version",
                QUERY_CLOCK);
    }

    private OffsetDateTime time(String value) {
        return OffsetDateTime.parse(value);
    }

    private DataSource dataSource(String currentSchema) {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        if (currentSchema != null) {
            url += (url.contains("?") ? "&" : "?") + "currentSchema=" + currentSchema;
        }
        postgres.setUrl(url);
        postgres.setOptions("-c jit=off -c statement_timeout=5000");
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
