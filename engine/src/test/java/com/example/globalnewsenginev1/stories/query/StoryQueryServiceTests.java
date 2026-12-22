package com.example.globalnewsenginev1.stories.query;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.List;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class StoryQueryServiceTests {

    private JdbcTemplate jdbc;
    private StoryQueryService service;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:story-queries-" + System.nanoTime()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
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
                    locations JSON)
                """);
        jdbc.execute("""
                CREATE TABLE gdelt_events (id BIGINT PRIMARY KEY, article_id BIGINT,
                    global_event_id BIGINT, source_url TEXT,
                    action_geo_type INTEGER, action_geo_name TEXT, action_geo_country_code VARCHAR(16),
                    action_geo_adm1_code VARCHAR(32), action_geo_latitude DOUBLE PRECISION,
                    action_geo_longitude DOUBLE PRECISION, action_geo_feature_id VARCHAR(255))
                """);
        jdbc.execute("""
                CREATE TABLE gdelt_mentions (id BIGINT PRIMARY KEY, global_event_id BIGINT,
                    mention_identifier TEXT, confidence INTEGER)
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
                CREATE TABLE story_locations (story_id UUID, rank INTEGER, name TEXT,
                    country_code VARCHAR(16), region_code VARCHAR(32), latitude DOUBLE PRECISION,
                    longitude DOUBLE PRECISION, source VARCHAR(64), confidence INTEGER,
                    supporting_articles INTEGER, supporting_domains INTEGER)
                """);
        jdbc.execute("""
                CREATE TABLE story_article_inputs(clustering_version_id BIGINT, article_ref TEXT,
                    article_input_fingerprint TEXT, effective_at TIMESTAMP WITH TIME ZONE, title_input_hash TEXT, normalized_title TEXT,
                    PRIMARY KEY(clustering_version_id,article_ref,article_input_fingerprint))
                """);
        service = new StoryQueryService(jdbc, "visible-version", new com.example.globalnewsenginev1.retention.RetentionWindow(
                java.time.Clock.fixed(Instant.parse("2026-09-05T00:00:00Z"), ZoneOffset.UTC)));
    }

    @Test
    void returnsAllValidPrimaryMapPositionsBeyondTheListLimitWithRetainedMemberships() {
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).isEmpty();
        seedVersion(1, "visible-version", "ACTIVE");
        seedVersion(2, "other-version", "SHADOW");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        for (int i = 1; i <= 102; i++) {
            seedStory(i, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
            seedLocation(i, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        }
        seedLocation(1, 2, "Secondary", "FR", "FR11", 48, 2, 90, 1, 1);
        for (int i = 103; i <= 110; i++) {
            seedStory(i, i == 104 ? 2 : 1, "a", i == 103 ? "SUPERSEDED" : "ACTIVE", "2026-09-01T10:00:00Z");
        }
        seedLocation(103, "Old", "GM", "GM16", 52, 13, 100, 1, 1);
        seedLocation(104, "Other version", "GM", "GM16", 52, 13, 100, 1, 1);
        seedLocation(106, "Invalid latitude", "GM", "GM16", 91, 13, 100, 1, 1);
        seedLocation(107, "Invalid longitude", "GM", "GM16", 52, -181, 100, 1, 1);
        seedLocation(108, "Null coordinate", "GM", "GM16", 52, 13, 100, 1, 1);
        jdbc.update("UPDATE story_locations SET latitude = NULL WHERE story_id = ?", new UUID(0, 108));
        seedLocation(109, 2, "Only secondary", "GM", "GM16", 52, 13, 100, 1, 1);
        seedLocation(110, "Not finite", "GM", "GM16", Double.NaN, Double.POSITIVE_INFINITY, 100, 1, 1);
        seedLocation(105, "Null longitude", "GM", "GM16", 52, 13, 100, 1, 1);
        jdbc.update("UPDATE story_locations SET longitude = NULL WHERE story_id = ?", new UUID(0, 105));
        jdbc.execute("DROP TABLE gdelt_events");

        List<StoryMapPosition> positions = service.mapPositions(StorySearchCriteria.defaults());
        assertThat(positions).hasSize(102);
        assertThat(positions).extracting(StoryMapPosition::id)
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1, 102)
                        .mapToObj(id -> new UUID(1, id)).toList());
        assertThat(positions).allSatisfy(position -> {
            assertThat(position.latitude()).isEqualTo(52);
            assertThat(position.longitude()).isEqualTo(13);
        });
        var all = new ArrayList<>(service.stories(0, 100, "time", "asc").stories());
        all.addAll(service.stories(100, 100, "time", "asc").stories());
        for (StorySummary story : all) {
            var position = positions.stream().filter(value -> value.id().equals(story.id())).findFirst();
            if (position.isEmpty()) assertThat(story.mapPreview()).isNull();
            else {
                assertThat(story.mapPreview()).isNotNull();
                assertThat(story.mapPreview().latitude()).isEqualTo(position.orElseThrow().latitude());
                assertThat(story.mapPreview().longitude()).isEqualTo(position.orElseThrow().longitude());
            }
        }
        StorySummary secondaryOnly = all.stream().filter(story -> story.id().equals(new UUID(1, 109))).findFirst().orElseThrow();
        assertThat(secondaryOnly.location()).isNotNull();
        assertThat(secondaryOnly.mapPreview()).isNull();
    }

    @Test
    void listMapPreviewUsesTheSameImageRevisionAndInclusiveCoordinatesAsMarkers() {
        seedVersion(1, "visible-version", "ACTIVE");
        String[] images = {"https://bilder.example/世界/überblick.jpg", null, "", "  "};
        for (int i = 1; i <= images.length; i++) {
            seedArticle(i, "image-" + i, "2026-09-01T10:00:00Z");
            seedStory(i, 1, "image-" + i, "ACTIVE", "2026-09-01T10:00:00Z");
            seedLocation(i, "Location " + i, "GM", "GM16", i == 2 ? -90 : 52, i == 2 ? 180 : 13, 100, 1, 1);
            jdbc.update("UPDATE stories SET representative_main_image_url = ? WHERE id = ?", images[i - 1], new UUID(0, i));
        }
        var page = service.stories(0, 20, "time", "asc");
        var positions = service.mapPositions(StorySearchCriteria.defaults());
        var markers = service.mapMarkers(page.stories().stream().map(StorySummary::id).toList());
        assertThat(page.stories()).hasSize(4);
        for (StorySummary story : page.stories()) {
            var position = positions.stream().filter(value -> value.id().equals(story.id())).findFirst().orElseThrow();
            var marker = markers.stream().filter(value -> value.id().equals(story.id())).findFirst().orElseThrow();
            assertThat(story.mapPreview()).isEqualTo(new StoryMapPreview(position.latitude(), position.longitude(), marker.imageUrl()));
            if (!story.id().equals(new UUID(1, 1))) assertThat(story.mapPreview().imageUrl()).isNull();
        }
        assertThat(page.stories().getFirst().mapPreview().imageUrl()).isEqualTo(
                com.example.globalnewsenginev1.images.ThumbnailUrls.forArticle(1, images[0]));
        StorySummary first = page.stories().getFirst();
        assertThat(new StorySummary(first.id(), first.state(), first.effectiveFrom(), first.effectiveTo(),
                first.location(), first.locations(), first.representativeArticle(), first.memberCount(), first.sourceCount()).mapPreview()).isNull();
    }

    @Test
    void removedStoredRepresentativeDoesNotSeedDifferentFallbackMetadata() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "stored", "2026-09-01T10:00:00Z");
        seedArticle(2, "replacement", "2026-09-02T10:00:00Z");
        UUID id = seedStory(1, 1, "stored", "ACTIVE", "2026-09-02T10:00:00Z");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        jdbc.update("DELETE FROM story_memberships WHERE article_id = 1");
        seedGkg(2, 2, "Replacement GKG headline", "[]");
        jdbc.update("UPDATE gdelt_gkg SET main_image_url = 'https://example.org/replacement.jpg' WHERE article_id = 2");
        seedLocation(1, "Still located", "GM", "GM16", 52, 13, 100, 1, 1);
        StorySummary result = service.stories(0, 20, "time", "desc").stories().getFirst();
        assertThat(result.representativeArticle().id()).isEqualTo(2);
        assertThat(result.representativeArticle().mainImageUrl()).isEqualTo("https://example.org/replacement.jpg");
        assertThat(result.mapPreview()).isNull();
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).extracting(StoryMapPosition::id).containsExactly(id);
        assertThat(service.mapMarkers(List.of(id)).getFirst().imageUrl()).isNull();
    }

    @Test
    void appliesTheSameSearchTimeCountryRegionAndDomainFiltersToMapPositions() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "publisher.example", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "member.example", "2026-09-01T10:00:00Z");
        UUID included = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z", "2026-09-01T12:00:00Z");
        seedLocation(1, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        seedStory(2, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z", "2026-09-01T12:00:00Z");
        seedLocation(2, "Paris", "FR", "FR11", 48, 2, 100, 1, 1);
        seedStory(3, 1, "a", "ACTIVE", "2026-08-01T10:00:00Z", "2026-08-01T12:00:00Z");
        seedLocation(3, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        StorySearchCriteria criteria = new StorySearchCriteria(Instant.parse("2026-09-01T12:00:00Z"),
                Instant.parse("2026-09-02T00:00:00Z"), "BERLIN", "member.example", "GM", "GM16", null);

        assertThat(service.mapPositions(criteria)).containsExactly(new StoryMapPosition(included, 52, 13));
        assertThat(service.mapPositions(criteria)).extracting(StoryMapPosition::id)
                .containsExactlyElementsOf(service.stories(0, 100, "priority", "desc", criteria).stories()
                        .stream().map(StorySummary::id).toList());
        assertThat(service.mapPositions(new StorySearchCriteria(null, Instant.parse("2026-09-01T10:00:00Z"),
                null, null, "FR", null, null))).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> service.mapPositions(
                new StorySearchCriteria(null, null, null, null, null, null, new StorySearchCriteria.Bounds(-180, -90, 180, 90))));
        assertThatIllegalArgumentException().isThrownBy(() -> service.mapPositions(
                new StorySearchCriteria(null, null, "x".repeat(201), null, null, null, null)));
    }

    @Test
    void returnsOnlyRequestedRetainedMarkerMetadataInBoundedBatches() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedVersion(2, "other-version", "SHADOW");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        List<UUID> ids = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            ids.add(seedStory(i, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z"));
        }
        UUID superseded = seedStory(101, 1, "a", "SUPERSEDED", "2026-09-01T10:00:00Z");
        UUID otherVersion = seedStory(102, 2, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        jdbc.update("UPDATE stories SET representative_title = 'Published title', representative_main_image_url = 'https://example.org/map.jpg' WHERE public_id = ?", ids.getFirst());

        assertThat(service.mapMarkers(ids)).hasSize(100);
        assertThat(service.mapMarkers(List.of(ids.getFirst(), ids.getFirst(), superseded, otherVersion, new UUID(9, 9))))
                .containsExactly(new StoryMapMarker(ids.getFirst(), "Published title",
                        com.example.globalnewsenginev1.images.ThumbnailUrls.forArticle(1, "https://example.org/map.jpg")));
        assertThat(service.mapMarkers(List.of(ids.get(1))))
                .containsExactly(new StoryMapMarker(ids.get(1), null, null));
        assertThat(service.mapMarkers(List.of(new UUID(9, 9)))).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> service.mapMarkers(List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> service.mapMarkers(null));
        assertThatIllegalArgumentException().isThrownBy(() -> service.mapMarkers(java.util.Arrays.asList((UUID) null)));
        ids.add(superseded);
        assertThatIllegalArgumentException().isThrownBy(() -> service.mapMarkers(ids));
    }

    @Test
    void listsCountriesAcrossAllPagesOfTheVisibleDataset() {
        assertThat(service.countries()).isEmpty();
        seedVersion(1, "visible-version", "ACTIVE");
        seedVersion(2, "other-version", "SHADOW");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        for (int i = 1; i <= 102; i++) {
            seedStory(i, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
            seedLocation(i, "Berlin", i == 102 ? "UP" : "GM", "GM16", 52, 13, 100, 1, 1);
        }
        seedStory(103, 1, "a", "SUPERSEDED", "2026-09-01T10:00:00Z");
        seedLocation(103, "Paris", "FR", "FR11", 48, 2, 100, 1, 1);
        seedStory(104, 2, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        seedLocation(104, "London", "UK", "UK00", 51, 0, 100, 1, 1);
        seedStory(105, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        seedLocation(105, "Unknown", null, null, 0, 0, 100, 1, 1);
        assertThat(service.countries()).containsExactly(
                new StoryCountry("GM", "Deutschland"), new StoryCountry("UP", "Ukraine"));
        assertThat(service.stories(0, 100, "time", "asc").stories()).hasSize(100);
        assertThat(CountryNames.name("CH")).isEqualTo("China");
        assertThat(CountryNames.name("SZ")).isEqualTo("Schweiz");
    }

    @Test
    void returnsOnlyCurrentVisibleStoriesWithStablePagination() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedVersion(2, "other-version", "ACTIVE");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "2026-09-02T10:00:00Z");
        seedArticle(3, "c", "2026-09-03T10:00:00Z");
        UUID older = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        UUID newer = seedStory(2, 1, "b", "CLOSED", "2026-09-02T10:00:00Z");
        seedStory(3, 1, "c", "SUPERSEDED", "2026-09-03T10:00:00Z");
        seedStory(4, 2, "c", "ACTIVE", "2026-09-04T10:00:00Z");
        seedMember(2, 1, 2, 1, "NEW_COMPONENT");

        StoryPage first = service.stories(0, 1, "time", "desc");
        StoryPage second = service.stories(1, 1, "time", "desc");
        StoryPage empty = service.stories(2, 1, "time", "desc");

        assertThat(first.total()).isEqualTo(2);
        assertThat(first.stories()).extracting(StorySummary::id).containsExactly(newer);
        assertThat(first.stories().getFirst().memberCount()).isOne();
        assertThat(second.stories()).extracting(StorySummary::id).containsExactly(older);
        assertThat(empty.stories()).isEmpty();
        assertThat(empty.total()).isEqualTo(2);
    }

    @Test
    void readsRepresentativeMetadataAndCountFromThePublishedProjection() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "publisher.example", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "member.example", "2026-09-01T11:00:00Z");
        UUID storyId = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        seedMember(1, 1, 1, 1, "NEW_COMPONENT");
        jdbc.update("""
                UPDATE stories
                SET representative_title = 'Published title',
                    representative_published_at = ?,
                    representative_main_image_url = 'https://publisher.example/image.jpg',
                    source_count = 1
                WHERE public_id = ?
                """, utc("2026-09-01T09:00:00Z"), storyId);
        jdbc.update("INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason) VALUES (?, 1, 2, 1, 'MATCHED_COMPONENT')",
                new UUID(0, 1));

        StorySummary story = service.stories(0, 20, "articleCount", "desc").stories().getFirst();

        assertThat(story.memberCount()).isOne();
        assertThat(story.sourceCount()).isOne();
        assertThat(story.representativeArticle().title()).isEqualTo("Published title");
        assertThat(story.representativeArticle().publishedAt())
                .isEqualTo(Instant.parse("2026-09-01T09:00:00Z"));
        assertThat(story.representativeArticle().mainImageUrl())
                .isEqualTo("https://publisher.example/image.jpg");
        assertThat(story.representativeArticle().domain()).isEqualTo("publisher.example");
    }

    @Test
    void sortsTheCompleteResultByTimeOrArticleCount() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "2026-09-02T10:00:00Z");
        seedArticle(3, "c", "2026-09-03T10:00:00Z");
        UUID first = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        UUID last = seedStory(2, 1, "b", "ACTIVE", "2026-09-03T10:00:00Z");
        UUID middle = seedStory(3, 1, "c", "ACTIVE", "2026-09-02T10:00:00Z");
        seedMember(1, 1, 1, 1, "MATCHED_COMPONENT");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        seedMember(3, 1, 3, 1, "MATCHED_COMPONENT");

        assertThat(service.stories(0, 20, "time", "asc").stories())
                .extracting(StorySummary::id).containsExactly(first, middle, last);
        assertThat(service.stories(0, 20, "time", "desc").stories())
                .extracting(StorySummary::id).containsExactly(last, middle, first);
        assertThat(service.stories(0, 20, "articleCount", "asc").stories())
                .extracting(StorySummary::id).containsExactly(last, middle, first);
        assertThat(service.stories(0, 20, "articleCount", "desc").stories())
                .extracting(StorySummary::id).containsExactly(first, last, middle);
    }

    @Test
    void prioritizesIndependentUkraineCoverageOverSyndicatedOutlookCopiesDeterministically() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "outlook", "syndication.example", "2026-09-01T12:00:00Z");
        seedArticle(2, "ukraine-a", "independent-a.example", "2026-09-01T11:00:00Z");
        seedArticle(3, "ukraine-b", "independent-b.example", "2026-09-01T11:00:00Z");
        UUID outlook = seedStory(1, 1, "outlook", "ACTIVE", "2026-09-01T12:00:00Z");
        UUID firstUkraine = seedStory(2, 1, "ukraine-a", "ACTIVE", "2026-09-01T11:00:00Z");
        UUID secondUkraine = seedStory(3, 1, "ukraine-b", "ACTIVE", "2026-09-01T11:00:00Z");
        seedProjectionCounts(1, 12, 12, 1);
        seedProjectionCounts(2, 3, 3, 3);
        seedProjectionCounts(3, 3, 3, 3);

        assertThat(service.stories(0, 20, "priority", "desc").stories())
                .extracting(StorySummary::id)
                .containsExactly(firstUkraine, secondUkraine, outlook);
    }

    @Test
    void filtersByOverlappingTimeRangeAndCurrentMemberDomain() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "representative.org", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "source.org", "2026-09-01T11:00:00Z");
        seedArticle(3, "c", "other.org", "2026-09-03T10:00:00Z");
        UUID matching = seedStory(1, 1, "a", "ACTIVE",
                "2026-09-01T10:00:00Z", "2026-09-02T10:00:00Z");
        seedStory(2, 1, "c", "ACTIVE",
                "2026-09-03T10:00:00Z", "2026-09-04T10:00:00Z");
        seedMember(1, 1, 1, 1, "NEW_COMPONENT");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        seedMember(2, 1, 3, 1, "NEW_COMPONENT");

        StoryPage page = service.stories(0, 1, "articleCount", "desc", new StorySearchCriteria(
                Instant.parse("2026-09-02T00:00:00Z"),
                Instant.parse("2026-09-03T00:00:00Z"), null, "source.org", null, null, null));

        assertThat(page.total()).isOne();
        assertThat(page.stories()).extracting(StorySummary::id).containsExactly(matching);
    }

    @Test
    void filtersByPrimaryLocationBeforePagination() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "berlin-one.org", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "potsdam-one.org", "2026-09-02T10:00:00Z");
        seedArticle(3, "c", "london-one.org", "2026-09-03T10:00:00Z");
        seedArticle(4, "d", "berlin-two.org", "2026-09-01T11:00:00Z");
        seedArticle(5, "e", "potsdam-two.org", "2026-09-02T11:00:00Z");
        seedArticle(6, "f", "london-two.org", "2026-09-03T11:00:00Z");
        seedStory(1, 1, "a", "ACTIVE", "2026-09-01T10:00:00Z");
        UUID secondGermanStory = seedStory(2, 1, "b", "ACTIVE", "2026-09-02T10:00:00Z");
        seedStory(3, 1, "c", "ACTIVE", "2026-09-03T10:00:00Z");
        seedMember(1, 1, 1, 1, "NEW_COMPONENT");
        seedMember(1, 1, 4, 1, "MATCHED_COMPONENT");
        seedMember(2, 1, 2, 1, "NEW_COMPONENT");
        seedMember(2, 1, 5, 1, "MATCHED_COMPONENT");
        seedMember(3, 1, 3, 1, "NEW_COMPONENT");
        seedMember(3, 1, 6, 1, "MATCHED_COMPONENT");
        seedEvent(1, 1, 4, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, "-1746443");
        seedEvent(2, 4, 4, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, "-1746443");
        seedEvent(3, 2, 4, "Potsdam, Germany", "GM", "GM16", 52.39, 13.06, "-1743137");
        seedEvent(4, 5, 4, "Potsdam, Germany", "GM", "GM16", 52.39, 13.06, "-1743137");
        seedEvent(5, 3, 4, "London, United Kingdom", "UK", "UKI", 51.5, -0.12, "2643743");
        seedEvent(6, 6, 4, "London, United Kingdom", "UK", "UKI", 51.5, -0.12, "2643743");
        seedEvidence(1, 1, "Berlin incident");
        seedEvidence(2, 4, "Incident confirmed in Berlin");
        seedEvidence(3, 2, "Potsdam incident");
        seedEvidence(4, 5, "Incident confirmed in Potsdam");
        seedEvidence(5, 3, "London incident");
        seedEvidence(6, 6, "Incident confirmed in London");
        seedLocation(1, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, 100, 2, 2);
        seedLocation(2, "Potsdam, Germany", "GM", "GM16", 52.39, 13.06, 100, 2, 2);
        seedLocation(3, "London, United Kingdom", "UK", "UKI", 51.5, -0.12, 100, 2, 2);

        StoryPage page = service.stories(1, 1, "time", "asc",
                new StorySearchCriteria(null, null, null, null, "GM", "GM16", null));

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.stories()).extracting(StorySummary::id).containsExactly(secondGermanStory);
        assertThat(page.stories().getFirst().location().regionCode()).isEqualTo("GM16");
    }

    @Test
    void combinesTextTimeRegionAndMapBoundsBeforeCountingAndPagination() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "matching-berlin", "2026-09-01T10:00:00Z");
        seedArticle(2, "other-berlin", "2026-09-01T11:00:00Z");
        seedArticle(3, "matching-paris", "2026-09-01T12:00:00Z");
        UUID matching = seedStory(1, 1, "matching-berlin", "ACTIVE", "2026-09-01T10:00:00Z");
        seedStory(2, 1, "other-berlin", "ACTIVE", "2026-09-01T11:00:00Z");
        seedStory(3, 1, "matching-paris", "ACTIVE", "2026-09-01T12:00:00Z");
        jdbc.update("UPDATE stories SET representative_title = 'Matching event' WHERE id IN (?, ?)",
                new UUID(0, 1), new UUID(0, 3));
        jdbc.update("UPDATE stories SET representative_title = 'Other event' WHERE id = ?", new UUID(0, 2));
        seedLocation(1, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, 100, 1, 1);
        seedLocation(2, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, 100, 1, 1);
        seedLocation(3, "Paris, France", "FR", "FR11", 48.85, 2.35, 100, 1, 1);

        StoryPage page = service.stories(0, 1, "priority", "desc", new StorySearchCriteria(
                Instant.parse("2026-09-01T00:00:00Z"), Instant.parse("2026-09-02T00:00:00Z"),
                "matching", null, "GM", "GM16", new StorySearchCriteria.Bounds(5, 47, 16, 55)));

        assertThat(page.total()).isOne();
        assertThat(page.stories()).extracting(StorySummary::id).containsExactly(matching);
    }

    @Test
    void filtersAcrossTheDateLine() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "east", "2026-09-01T10:00:00Z");
        seedArticle(2, "west", "2026-09-01T11:00:00Z");
        seedArticle(3, "central", "2026-09-01T12:00:00Z");
        UUID east = seedStory(1, 1, "east", "ACTIVE", "2026-09-01T10:00:00Z");
        UUID west = seedStory(2, 1, "west", "ACTIVE", "2026-09-01T11:00:00Z");
        seedStory(3, 1, "central", "ACTIVE", "2026-09-01T12:00:00Z");
        seedLocation(1, "East of date line", null, null, 10, 175, 100, 1, 1);
        seedLocation(2, "West of date line", null, null, 10, -175, 100, 1, 1);
        seedLocation(3, "Central", null, null, 10, 0, 100, 1, 1);

        StoryPage page = service.stories(0, 20, "time", "asc", new StorySearchCriteria(
                null, null, null, null, null, null, new StorySearchCriteria.Bounds(170, -20, -170, 20)));

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.stories()).extracting(StorySummary::id).containsExactly(east, west);
    }

    @Test
    void returnsCurrentMembersAndHidesSupersededIds() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "2026-09-01T11:00:00Z");
        UUID visible = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T11:00:00Z");
        UUID replaced = seedStory(2, 1, "b", "SUPERSEDED", "2026-09-01T12:00:00Z");
        seedMember(1, 1, 1, null, "OLD");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");

        StoryDetail detail = service.story(visible).orElseThrow();

        assertThat(detail.members()).hasSize(1);
        assertThat(detail.members().getFirst().article().id()).isEqualTo(2);
        assertThat(detail.members().getFirst().assignmentReason()).isEqualTo("MATCHED_COMPONENT");
        assertThat(service.story(replaced)).isEmpty();
        assertThat(service.story(UUID.randomUUID())).isEmpty();
    }

    @Test
    void selectsTheSameDeterministicPrimaryLocationForListAndDetail() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "a", "first.org", "2026-09-01T10:00:00Z");
        seedArticle(2, "b", "second.org", "2026-09-01T11:00:00Z");
        seedArticle(3, "c", "2026-09-01T12:00:00Z");
        UUID located = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T11:00:00Z");
        UUID unlocated = seedStory(2, 1, "c", "ACTIVE", "2026-09-01T12:00:00Z");
        seedMember(1, 1, 1, 1, "MATCHED_COMPONENT");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        seedMember(2, 1, 3, 1, "NEW_COMPONENT");
        seedEvidence(1, 1, "Fire in Berlin");
        seedEvidence(2, 2, "Berlin fire confirmed");
        seedGkg(3, 3, "Outlook outage", """
                [{"type":1,"name":"Canada","countryCode":"CA","adm1Code":"CA",
                  "latitude":60.0,"longitude":-96.0,"featureId":"CA"}]
                """);
        seedEvent(1, 1, 4, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, "-1746443");
        seedEvent(2, 2, 4, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, "-1746443");
        seedLocation(1, "Berlin, Germany", "GM", "GM16", 52.52, 13.405, 100, 2, 2);

        StoryPage page = service.stories(0, 20, "time", "desc");
        StoryLocation listLocation = page.stories().stream()
                .filter(story -> story.id().equals(located)).findFirst().orElseThrow().location();
        StoryLocation detailLocation = service.story(located).orElseThrow().location();

        assertThat(listLocation).isEqualTo(new StoryLocation(
                "Berlin, Germany", "GM", "GM16", 52.52, 13.405, "GDELT_EVENT_ACTION",
                100, 2, 2));
        assertThat(detailLocation).isEqualTo(listLocation);
        assertThat(service.story(located).orElseThrow().locations()).containsExactly(listLocation);
        assertThat(page.stories().stream()
                .filter(story -> story.id().equals(unlocated)).findFirst().orElseThrow().location()).isNull();
    }

    @Test
    void keepsAllEventLocationsAndUsesTheHighestConfidenceAsPrimary() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "outlook", "bbc.co.uk", "2026-09-01T10:00:00Z");
        seedArticle(2, "ukraine", "adn.com", "2026-09-01T11:00:00Z");
        UUID outlook = seedStory(1, 1, "outlook", "ACTIVE", "2026-09-01T10:00:00Z");
        UUID ukraine = seedStory(2, 1, "ukraine", "ACTIVE", "2026-09-01T11:00:00Z");
        seedMember(1, 1, 1, 1, "NEW_COMPONENT");
        seedMember(2, 1, 2, 1, "NEW_COMPONENT");
        seedGkg(1, 1, "Microsoft Outlook outage", "[]");
        seedGkg(2, 2, "Ukraine launches drones at Russia", "[]");
        seedEvent(1, 1, 1, "United Kingdom", "UK", null, 54, -4, "UK");
        seedEvent(2, 2, 4, "Kharkiv, Ukraine", "UP", "UP07", 49.9808, 36.2527, "-1041944");
        seedEvent(3, 2, 4, "Moscow, Russia", "RS", "RS48", 55.7522, 37.6156, "-2960561");
        seedMention(1, 50);
        seedMention(2, 100);
        seedMention(3, 90);
        seedLocation(1, "United Kingdom", "UK", null, 54, -4, 50, 1, 1);
        seedLocation(2, "Kharkiv, Ukraine", "UP", "UP07", 49.9808, 36.2527, 100, 1, 1);
        seedLocation(2, 2, "Moscow, Russia", "RS", "RS48", 55.7522, 37.6156, 90, 1, 1);

        StoryDetail outlookDetail = service.story(outlook).orElseThrow();
        assertThat(outlookDetail.location().name()).isEqualTo("United Kingdom");
        assertThat(outlookDetail.locations()).singleElement().satisfies(location -> {
            assertThat(location.name()).isEqualTo("United Kingdom");
            assertThat(location.confidence()).isEqualTo(50);
        });

        StoryDetail ukraineDetail = service.story(ukraine).orElseThrow();
        assertThat(ukraineDetail.location().name()).isEqualTo("Kharkiv, Ukraine");
        assertThat(ukraineDetail.locations()).extracting(StoryLocation::name)
                .containsExactly("Kharkiv, Ukraine", "Moscow, Russia");
    }

    @Test
    void rejectsInvalidListParameters() {
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(-1, 20, "time", "desc"));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 0, "time", "desc"));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 101, "time", "desc"));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "unknown", "desc"));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "time", "unknown"));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(Instant.parse("2026-09-02T00:00:00Z"),
                        Instant.parse("2026-09-01T00:00:00Z"), null, null, null, null, null)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(null, null, null, null, "GM!", null, null)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(null, null, "x".repeat(201), null, null, null, null)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(null, null, null, null, null, null,
                        new StorySearchCriteria.Bounds(5, 55, 16, 47))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "SHADOW", "RETIRED", "UNKNOWN"})
    void requiresTheConfiguredVersionToBeActiveForEveryPublicStoryQuery(String status) {
        seedVersion(1, "visible-version", "UNKNOWN".equals(status) ? "SHADOW" : status);
        seedVersion(2, "another-active-version", "ACTIVE");
        seedArticle(1, "a", "2026-09-01T10:00:00Z");
        UUID id = seedStory(1, 1, "a", "ACTIVE", "2026-09-01T11:00:00Z");
        UUID other = seedStory(2, 2, "a", "ACTIVE", "2026-09-01T11:00:00Z");
        seedMember(1, 1, 1, 1, "NEW_COMPONENT");
        seedLocation(1, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        if ("UNKNOWN".equals(status)) service = new StoryQueryService(jdbc, "missing-version");

        boolean active = "ACTIVE".equals(status);
        StoryPage page = service.stories(0, 20, "time", "desc");
        assertThat(page.total()).isEqualTo(active ? 1 : 0);
        assertThat(page.stories()).hasSize(active ? 1 : 0);
        assertThat(service.stories(20, 20, "time", "desc").total()).isEqualTo(active ? 1 : 0);
        assertThat(service.countries()).hasSize(active ? 1 : 0);
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).hasSize(active ? 1 : 0);
        assertThat(service.mapMarkers(List.of(id, other))).hasSize(active ? 1 : 0);
        assertThat(service.story(other)).isEmpty();
        var detail = service.story(id);
        assertThat(detail.isPresent()).isEqualTo(active);
        if (active) assertThat(detail.orElseThrow().members()).hasSize(1);
    }

    private void seedVersion(long id, String versionKey, String status) {
        jdbc.update("INSERT INTO story_clustering_versions VALUES (?, ?, ?)", id, versionKey, status);
    }

    @Test
    void cleanStoryUsesPublishedProjectionAndKeepsItsValidRepresentative() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "older", "2026-09-01T10:00:00Z");
        seedArticle(2, "representative", "2026-09-02T10:00:00Z");
        UUID id=seedStory(1,1,"representative","ACTIVE","2026-09-04T10:00:00Z");
        seedMember(1,1,1,1,"MATCHED_COMPONENT");
        seedProjectionCounts(1,2,2,2);
        jdbc.update("UPDATE stories SET representative_title='Published representative' WHERE id=?",new UUID(0,1));
        // Clean groups need no input-derived reconstruction, even if an old input payload is absent.
        jdbc.update("DELETE FROM story_article_inputs");
        StorySummary result=service.stories(0,20,"time","desc").stories().getFirst();
        assertThat(result.id()).isEqualTo(id);
        assertThat(result.memberCount()).isEqualTo(2);
        assertThat(result.sourceCount()).isEqualTo(2);
        assertThat(result.effectiveTo()).isEqualTo(Instant.parse("2026-09-04T10:00:00Z"));
        assertThat(result.representativeArticle().id()).isEqualTo(2);
        assertThat(result.representativeArticle().title()).isEqualTo("Published representative");
    }

    @Test
    void mixedStoryKeepsValidRepresentativeWhileReconstructingRetainedProjection() {
        seedVersion(1,"visible-version","ACTIVE");
        seedArticle(1,"expired","old.example","2026-08-28T23:59:59Z");
        seedArticle(2,"representative","new.example","2026-09-02T10:00:00Z");
        seedArticle(3,"earlier-retained","other.example","2026-09-01T10:00:00Z");
        UUID id=seedStory(1,1,"representative","ACTIVE","2026-09-04T10:00:00Z");
        seedMember(1,1,1,1,"MATCHED_COMPONENT");
        seedMember(1,1,3,1,"MATCHED_COMPONENT");
        seedProjectionCounts(1,3,3,3);
        StorySummary result=service.stories(0,20,"time","desc").stories().getFirst();
        assertThat(result.id()).isEqualTo(id);
        assertThat(result.memberCount()).isEqualTo(2);
        assertThat(result.sourceCount()).isEqualTo(2);
        assertThat(result.representativeArticle().id()).isEqualTo(2);
        assertThat(result.effectiveFrom()).isEqualTo(Instant.parse("2026-09-01T10:00:00Z"));
        assertThat(result.effectiveTo()).isEqualTo(Instant.parse("2026-09-02T10:00:00Z"));
    }

    @Test
    void emptyStoryIsHiddenAndNonMemberRepresentativeFallsBackToRetainedMember() {
        seedVersion(1,"visible-version","ACTIVE");
        seedArticle(1,"not-a-member","2026-09-01T10:00:00Z");
        seedArticle(2,"retained","2026-09-02T10:00:00Z");
        UUID empty=seedStory(1,1,"not-a-member","ACTIVE","2026-09-02T10:00:00Z");
        UUID fallback=seedStory(2,1,"not-a-member","ACTIVE","2026-09-02T10:00:00Z");
        jdbc.update("DELETE FROM story_memberships WHERE article_id=1");
        seedMember(2,1,2,1,"MATCHED_COMPONENT");
        seedGkg(2,2,"Fallback headline","[]");
        StoryPage result=service.stories(0,20,"time","desc");
        assertThat(result.stories()).hasSize(1);
        assertThat(result.stories().getFirst().id()).isEqualTo(fallback);
        assertThat(result.stories().getFirst().representativeArticle().id()).isEqualTo(2);
        assertThat(result.stories().getFirst().representativeArticle().title()).isEqualTo("Fallback headline");
        assertThat(service.story(empty)).isEmpty();
    }

    @Test
    void projectsOnlyRetainedMembersAndReplacesAnExpiredRepresentativeBeforeCleanup() {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "expired", "old.example", "2026-08-28T23:59:59Z");
        seedArticle(2, "retained", "new.example", "2026-09-01T10:00:00Z");
        UUID mixed = seedStory(1, 1, "expired", "ACTIVE", "2026-08-28T23:59:59Z");
        UUID oldOnly = seedStory(2, 1, "expired", "ACTIVE", "2026-08-28T23:59:59Z");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        seedGkg(2, 2, "Retained headline", "[]");
        // This cached location could be supported solely by the expired member.
        seedLocation(1, "Expired evidence", "GM", "GM16", 52, 13, 100, 1, 1);

        StorySummary result = service.stories(0, 20, "time", "desc").stories().getFirst();
        assertThat(result.id()).isEqualTo(mixed);
        assertThat(result.memberCount()).isOne();
        assertThat(result.sourceCount()).isOne();
        assertThat(result.representativeArticle().id()).isEqualTo(2);
        assertThat(result.effectiveFrom()).isEqualTo(Instant.parse("2026-09-01T10:00:00Z"));
        assertThat(result.location()).isNull();
        assertThat(result.mapPreview()).isNull();
        assertThat(result.locations()).isEmpty();
        assertThat(service.story(mixed).orElseThrow().members()).hasSize(1);
        assertThat(service.story(mixed).orElseThrow().locations()).isEmpty();
        assertThat(service.story(oldOnly)).isEmpty();
        assertThat(service.mapMarkers(List.of(mixed, oldOnly))).hasSize(1);
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).isEmpty();
        assertThat(service.countries()).isEmpty();
        assertThat(service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(null, null, null, null, "GM", null, null)).stories()).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(null, null, null, null, null, null, null, 169)));
        assertThat(service.stories(0, 20, "time", "desc",
                new StorySearchCriteria(null, null, null, null, null, null, null, 168)).stories()).hasSize(1);
    }

    @Test
    void selectsExactPagesAndMapVisibilityBeforeHydratingFallbackRepresentatives() {
        seedVersion(1, "visible-version", "ACTIVE");
        for (int id = 1; id <= 6; id++) {
            seedArticle(id, "article-" + id, "2026-09-01T10:00:00Z");
            seedStory(id, 1, "article-" + id, "ACTIVE", "2026-09-01T10:00:00Z");
            seedLocation(id, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        }
        seedArticle(7, "expired", "2026-08-28T23:59:59Z");
        seedMember(1, 1, 7, 1, "OLD_MEMBER");
        seedProjectionCounts(1, 2, 2, 999);
        // Missing and non-current preferred representatives still have retained fallback members.
        jdbc.update("UPDATE stories SET representative_article_id = 999 WHERE id = ?", new UUID(0, 2));
        jdbc.update("DELETE FROM story_memberships WHERE story_id = ?", new UUID(0, 2));
        seedMember(2, 1, 3, 1, "FALLBACK");
        jdbc.update("UPDATE story_memberships SET current_marker = NULL WHERE story_id = ?", new UUID(0, 3));
        seedMember(3, 1, 4, 1, "FALLBACK");
        jdbc.update("DELETE FROM story_memberships WHERE story_id = ?", new UUID(0, 4));
        jdbc.update("UPDATE story_memberships SET article_ref = 'invalid-reference' WHERE story_id = ?", new UUID(0, 6));
        seedGkg(3, 3, "Replacement headline", "[]");
        seedProjectionCounts(2, 1, 1, 4);
        seedProjectionCounts(3, 1, 1, 3);
        seedProjectionCounts(5, 1, 1, 5);
        seedProjectionCounts(6, 1, 1, 2);

        StoryPage page = service.stories(2, 2, "priority", "desc");
        assertThat(page.total()).isEqualTo(5);
        assertThat(page.stories()).extracting(StorySummary::id)
                .containsExactly(new UUID(1, 3), new UUID(1, 6));
        assertThat(page.stories().getFirst().representativeArticle().id()).isEqualTo(4);
        assertThat(service.stories(20, 2, "priority", "desc").total()).isEqualTo(5);
        assertThat(service.stories(20, 2, "priority", "desc").stories()).isEmpty();
        assertThat(service.stories(0, 10, "priority", "desc").stories())
                .extracting(StorySummary::id).containsExactly(new UUID(1, 5), new UUID(1, 2),
                        new UUID(1, 3), new UUID(1, 6), new UUID(1, 1));
        assertThat(service.mapPositions(StorySearchCriteria.defaults())).extracting(StoryMapPosition::id)
                .containsExactly(new UUID(1, 2), new UUID(1, 3), new UUID(1, 5), new UUID(1, 6));
        StoryPage country = service.stories(0, 10, "priority", "desc",
                new StorySearchCriteria(null, null, null, null, "GM", null, null));
        assertThat(country.total()).isEqualTo(4);
        StoryPage search = service.stories(0, 10, "priority", "desc",
                new StorySearchCriteria(null, null, "replacement headline", null, null, null, null));
        assertThat(search.total()).isOne();
        assertThat(search.stories()).extracting(StorySummary::id).containsExactly(new UUID(1, 2));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void mapUsesOneInstantForCoincidentRetentionAndSearchBoundaries(int startMillis) {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "old", "2026-09-01T10:00:00Z");
        seedArticle(2, "recent", "2026-09-08T09:00:00Z");
        seedArticle(3, "day", "2026-09-07T10:00:00Z");
        var mixed = seedStory(1, 1, "recent", "ACTIVE", "2026-09-01T10:00:00Z", "2026-09-08T09:00:00Z");
        var day = seedStory(2, 1, "day", "ACTIVE", "2026-09-07T10:00:00Z");
        seedMember(1, 1, 1, 1, "MATCHED_COMPONENT");
        seedProjectionCounts(1, 2, 1, 2);
        seedLocation(1, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        seedLocation(2, "Paris", "FR", "FR11", 48, 2, 100, 1, 1);
        Instant boundary = Instant.parse("2026-09-08T10:00:00Z");
        var clock = new java.time.Clock() {
            int reads;
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public java.time.Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            public Instant instant() { return boundary.plusMillis(reads++ == 0 ? startMillis : 1); }
        };
        var query = new StoryQueryService(jdbc, "visible-version",
                new com.example.globalnewsenginev1.retention.RetentionWindow(clock));
        var window = new StorySearchCriteria(null, null, null, null, null, null, null, 24);
        var positions = query.mapPositions(window);
        if (startMillis <= 0) {
            assertThat(positions).extracting(StoryMapPosition::id).containsExactly(mixed, day);
        } else {
            assertThat(positions).isEmpty();
        }
        assertThat(clock.reads).isOne();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void detailKeepsTheRepresentativeAndMembersAtOneCutoff(int startOffsetMillis) {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "boundary", "2026-09-01T10:00:00Z");
        seedArticle(2, "recent", "2026-09-08T09:00:00Z");
        var id = seedStory(1, 1, "boundary", "ACTIVE", "2026-09-01T10:00:00Z", "2026-09-08T09:00:00Z");
        seedMember(1, 1, 2, 1, "MATCHED_COMPONENT");
        seedLocation(1, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);
        var clock = new java.time.Clock() {
            int reads;
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public java.time.Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            public Instant instant() {
                return Instant.parse("2026-09-08T10:00:00Z").plusMillis(++reads == 1 ? startOffsetMillis : 1);
            }
        };
        var detail = new StoryQueryService(jdbc, "visible-version",
                new com.example.globalnewsenginev1.retention.RetentionWindow(clock)).story(id).orElseThrow();
        assertThat(clock.reads).isOne();
        if (startOffsetMillis > 0) {
            assertThat(detail.representativeArticle().id()).isEqualTo(2);
            assertThat(detail.members()).extracting(m -> m.article().id()).containsExactly(2L);
            assertThat(detail.location()).isNull();
            assertThat(detail.locations()).isEmpty();
            return;
        }
        assertThat(detail.representativeArticle().id()).isEqualTo(1);
        assertThat(detail.members()).extracting(m -> m.article().id()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(detail.location().name()).isEqualTo("Berlin");
        assertThat(detail.locations()).containsExactly(detail.location());
    }

    private void seedArticle(long id, String ref, String seenAt) {
        seedArticle(id, ref, "example.org", seenAt);
    }

    private void seedArticle(long id, String ref, String domain, String seenAt) {
        jdbc.update("INSERT INTO articles VALUES (?, ?, ?, ?, ?)", id,
                "https://" + domain + "/" + ref, ref, domain, utc(seenAt));
    }

    private UUID seedStory(long seed, long version, String representative, String state, String effectiveTo) {
        return seedStory(seed, version, representative, state, "2026-09-01T10:00:00Z", effectiveTo);
    }

    private UUID seedStory(long seed, long version, String representative, String state,
                           String effectiveFrom, String effectiveTo) {
        UUID internalId = new UUID(0, seed);
        UUID publicId = new UUID(1, seed);
        jdbc.update("""
                INSERT INTO stories (
                    id, public_id, clustering_version_id, representative_article_ref, state,
                    effective_from, effective_to, representative_article_id,
                    representative_canonical_url, representative_domain,
                    representative_first_seen_at, member_count)
                SELECT ?, ?, ?, ?, ?, ?, ?, article.id, article.canonical_url, article.domain,
                       article.first_seen_at, 0
                FROM articles article WHERE article.url_hash = ?
                """, internalId, publicId, version, representative, state,
                utc(effectiveFrom), utc(effectiveTo), representative);
        Long articleId = jdbc.queryForObject("SELECT id FROM articles WHERE url_hash = ?", Long.class, representative);
        seedMember(seed, version, articleId, 1, "NEW_COMPONENT");
        return publicId;
    }

    private void seedMember(long storySeed, long version, long article, Integer current, String reason) {
        UUID storyId = new UUID(0, storySeed);
        jdbc.update("DELETE FROM story_memberships WHERE story_id=? AND article_id=?", storyId, article);
        jdbc.update("""
                INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,
                    assignment_reason,article_ref,article_input_fingerprint)
                SELECT ?,?,?,?, ?,url_hash,url_hash FROM articles WHERE id=?
                """, storyId,version,article,current,reason,article);
        jdbc.update("""
                MERGE INTO story_article_inputs(clustering_version_id,article_ref,article_input_fingerprint,effective_at,title_input_hash)
                KEY(clustering_version_id,article_ref,article_input_fingerprint)
                SELECT ?,url_hash,url_hash,first_seen_at,url_hash FROM articles WHERE id=?
                """,version,article);
        jdbc.update("UPDATE stories SET member_count=(SELECT COUNT(*) FROM story_memberships WHERE story_id=? AND current_marker=1) WHERE id=?",storyId,storyId);
    }

    private void seedProjectionCounts(long storySeed, int members, int sources, int independentReports) {
        jdbc.update("""
                UPDATE stories
                SET member_count = ?, source_count = ?, independent_report_count = ?
                WHERE id = ?
                """, members, sources, independentReports, new UUID(0, storySeed));
    }

    private void seedEvent(long id, long articleId, int type, String name, String countryCode,
                           String regionCode, double latitude, double longitude, String featureId) {
        jdbc.update("""
                INSERT INTO gdelt_events (
                    id, article_id, global_event_id, source_url,
                    action_geo_type, action_geo_name, action_geo_country_code,
                    action_geo_adm1_code, action_geo_latitude, action_geo_longitude, action_geo_feature_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, articleId, id, "https://source/" + id, type, name, countryCode,
                regionCode, latitude, longitude, featureId);
    }

    private void seedEvidence(long eventId, long articleId, String title) {
        seedGkg(eventId, articleId, title, "[]");
        seedMention(eventId, 100);
    }

    private void seedLocation(long storySeed, String name, String country, String region,
                              double latitude, double longitude, int confidence, int articles, int domains) {
        seedLocation(storySeed, 1, name, country, region, latitude, longitude, confidence, articles, domains);
    }

    private void seedLocation(long storySeed, int rank, String name, String country, String region,
                              double latitude, double longitude, int confidence, int articles, int domains) {
        jdbc.update("INSERT INTO story_locations VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                new UUID(0, storySeed), rank, name, country, region, latitude, longitude,
                "GDELT_EVENT_ACTION", confidence, articles, domains);
    }

    private void seedMention(long eventId, int confidence) {
        jdbc.update("INSERT INTO gdelt_mentions VALUES (?, ?, ?, ?)", eventId, eventId,
                "https://source/" + eventId, confidence);
    }

    private void seedGkg(long id, long articleId, String title, String locations) {
        jdbc.update("""
                INSERT INTO gdelt_gkg (id, article_id, source_timestamp, page_title, locations)
                VALUES (?, ?, ?, ?, CAST(? AS JSON))
                """, id, articleId, utc("2026-09-01T10:00:00Z"), title, locations);
    }

    private OffsetDateTime utc(String instant) {
        return Instant.parse(instant).atOffset(ZoneOffset.UTC);
    }
    @Test
    void listUsesOneRetentionInstantForMembersAndLocations() throws Exception {
        seedVersion(1, "visible-version", "ACTIVE");
        seedArticle(1, "boundary", "2026-09-01T10:00:00Z");
        seedArticle(2, "recent", "2026-09-08T09:00:00Z");
        seedArticle(3, "other", "2026-09-08T08:00:00Z");
        UUID mixed = seedStory(1, 1, "recent", "ACTIVE", "2026-09-01T10:00:00Z", "2026-09-08T09:00:00Z");
        UUID other = seedStory(2, 1, "other", "ACTIVE", "2026-09-08T08:00:00Z");
        seedMember(1, 1, 1, 1, "MATCHED_COMPONENT");
        seedProjectionCounts(1, 2, 1, 2);
        seedProjectionCounts(2, 1, 1, 1);
        seedLocation(1, "Berlin", "GM", "GM16", 52, 13, 100, 1, 1);

        Instant boundary = Instant.parse("2026-09-08T10:00:00Z");
        Instant before = boundary.minusMillis(1);
        Instant after = boundary.plusMillis(1);
        var early = listAt(before, before, mixed, other);
        var late = listAt(after, after, mixed, other);
        var crossing = listAt(before, after, mixed, other);
        assertThat(early.path("memberCount").asInt()).isEqualTo(2);
        assertThat(early.path("location").path("name").asText()).isEqualTo("Berlin");
        assertThat(early.path("locations").size()).isOne();
        assertThat(early.hasNonNull("mapPreview")).isTrue();
        assertThat(late.path("memberCount").asInt()).isOne();
        assertThat(late.hasNonNull("location")).isFalse();
        assertThat(late.path("locations").size()).isZero();
        assertThat(late.hasNonNull("mapPreview")).isFalse();
        assertThat(crossing).isEqualTo(early);
    }

    private com.fasterxml.jackson.databind.JsonNode listAt(Instant start, Instant hydration, UUID first, UUID second)
            throws Exception {
        // The original list read observed the clock for validation, selection, then location hydration.
        var clock = new java.time.Clock() {
            int calls;
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public java.time.Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            public Instant instant() { return ++calls <= 2 ? start : hydration; }
        };
        var query = new StoryQueryService(jdbc, "visible-version",
                new com.example.globalnewsenginev1.retention.RetentionWindow(clock));
        var api = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.example.globalnewsenginev1.stories.api.StoryController(query)).build();
        var result = api.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/stories?offset=0&limit=100&sort=priority&direction=desc&hours=24"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse();
        assertThat(clock.calls).as("clock reads per story list request").isOne();
        var page = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.getContentAsByteArray());
        assertThat(page.path("total").asInt()).isEqualTo(2);
        assertThat(page.at("/stories/0/id").asText()).isEqualTo(first.toString());
        assertThat(page.at("/stories/1/id").asText()).isEqualTo(second.toString());
        return page.at("/stories/0");
    }
}
