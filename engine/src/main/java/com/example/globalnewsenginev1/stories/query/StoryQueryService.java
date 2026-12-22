package com.example.globalnewsenginev1.stories.query;

import org.springframework.beans.factory.annotation.Value;
import org.postgresql.PGStatement;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.globalnewsenginev1.retention.RetentionWindow;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class StoryQueryService {

    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_MAP_MARKERS = 100;

    private static final String ARTICLE_COLUMNS = """
            article.id AS article_id,
            article.canonical_url,
            article.domain,
            article.first_seen_at,
            (SELECT g.page_title FROM gdelt_gkg g
             WHERE g.article_id = article.id AND g.page_title IS NOT NULL AND TRIM(g.page_title) <> ''
             ORDER BY g.source_timestamp, g.id LIMIT 1) AS title,
            (SELECT g.page_precise_pub_timestamp FROM gdelt_gkg g
             WHERE g.article_id = article.id AND g.page_precise_pub_timestamp IS NOT NULL
             ORDER BY g.source_timestamp, g.id LIMIT 1) AS published_at,
            (SELECT g.main_image_url FROM gdelt_gkg g
             WHERE g.article_id = article.id AND g.main_image_url IS NOT NULL
             ORDER BY g.source_timestamp, g.id LIMIT 1) AS main_image_url
            """;

    private static final String STORY_ARTICLE_COLUMNS = """
            story.representative_article_id AS article_id,
            story.representative_canonical_url AS canonical_url,
            story.representative_domain AS domain,
            story.representative_first_seen_at AS first_seen_at,
            story.representative_title AS title,
            story.representative_published_at AS published_at,
            story.representative_main_image_url AS main_image_url
            """;

    static final String VISIBLE_STORY = RetainedStorySql.FROM;

    static final String STORY_COUNTRIES = "SELECT DISTINCT primary_location.country_code " + RetainedStorySql.SELECTION_FROM
            + " AND primary_location.country_code IS NOT NULL AND TRIM(primary_location.country_code) <> ''"
            + " ORDER BY primary_location.country_code";

    private static final String STORY_COLUMNS = """
            SELECT story.public_id, story.state, story.effective_from, story.effective_to,
                   primary_location.name AS location_name,
                   primary_location.country_code, primary_location.region_code,
                   primary_location.latitude, primary_location.longitude,
                   primary_location.source, primary_location.confidence,
                   primary_location.supporting_articles, primary_location.supporting_domains,
            """ + STORY_ARTICLE_COLUMNS + """
            , story.member_count, story.source_count, story.representative_is_stored
            """;

    private static final String STORY_SELECT = STORY_COLUMNS + ", COUNT(*) OVER() AS filtered_total " + VISIBLE_STORY;

    private static final String MEMBER_SELECT = """
            SELECT
            """ + ARTICLE_COLUMNS + """
            , member.assignment_reason
            FROM story_memberships member
            JOIN stories story
              ON story.id = member.story_id
             AND story.clustering_version_id = member.clustering_version_id
            JOIN story_clustering_versions version
              ON version.id = story.clustering_version_id AND version.version_key = ? AND version.status = 'ACTIVE'
            JOIN articles article ON article.id = member.article_id
            WHERE story.public_id = ? AND story.state <> 'SUPERSEDED'
              AND member.current_marker = 1 AND article.first_seen_at >= ?
            ORDER BY article.first_seen_at ASC, article.id ASC
            """;

    private final JdbcTemplate jdbcTemplate;
    private final PublicReadQueries reads;
    private final String visibleVersion;
    private final RetentionWindow retention;
    private final String storyFrom;
    private final String mapFrom;
    private final String storySelect;
    private final String countriesSql;
    private final String pageFrom;
    private final boolean postgres;

    public StoryQueryService(JdbcTemplate jdbcTemplate, String visibleVersion) {
        this(jdbcTemplate, visibleVersion, new RetentionWindow());
    }

    public StoryQueryService(JdbcTemplate jdbcTemplate, String visibleVersion, RetentionWindow retention) {
        this(jdbcTemplate, visibleVersion, retention, new PublicReadQueries(jdbcTemplate));
    }

    @Autowired
    public StoryQueryService(JdbcTemplate jdbcTemplate,
                             @Value("${stories.visible-version}") String visibleVersion, RetentionWindow retention,
                             PublicReadQueries reads) {
        this.retention = retention;
        this.reads = reads;
        this.jdbcTemplate = reads.jdbc();
        this.visibleVersion = visibleVersion;
        this.postgres = isPostgres(jdbcTemplate);
        this.storyFrom = postgres ? VISIBLE_STORY : RetainedStorySql.LEGACY_FROM;
        this.mapFrom = postgres ? RetainedStorySql.MAP_FROM : RetainedStorySql.LEGACY_MAP_FROM;
        this.storySelect = STORY_COLUMNS + ", COUNT(*) OVER() AS filtered_total " + storyFrom;
        this.countriesSql = countriesSql(storyFrom);
        this.pageFrom = postgres ? RetainedStorySql.PAGE_FROM : storyFrom;
    }

    static boolean isPostgres(JdbcTemplate jdbc) {
        return jdbc.getDataSource() != null && Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())));
    }

    static String countriesSql(String from) {
        return "SELECT DISTINCT primary_location.country_code " + from
                + " AND primary_location.country_code IS NOT NULL AND TRIM(primary_location.country_code) <> ''"
                + " ORDER BY primary_location.country_code";
    }

    public StoryPage stories(int offset, int limit, String sort, String direction) {
        return stories(offset, limit, sort, direction, StorySearchCriteria.defaults());
    }

    public List<StoryCountry> countries() {
        return reads.read(() -> jdbcTemplate.query(countriesSql,
                (rs, row) -> new StoryCountry(rs.getString(1), CountryNames.name(rs.getString(1))), Timestamp.from(retention.cutoff()), visibleVersion));
    }

    public List<StoryMapPosition> mapPositions(StorySearchCriteria criteria) {
        criteria = validateCriteria(criteria, retention.now());
        if (criteria.bounds() != null) throw new IllegalArgumentException("map positions do not accept bounds");
        List<Object> parameters = new ArrayList<>();
        parameters.add(Timestamp.from(retention.cutoff()));
        parameters.add(visibleVersion);
        String filters = filterClause(criteria, parameters);
        boolean standard = standardWindow(criteria);
        return reads.read(() -> {
            boolean direct = standard && allCertified(parameters);
            String from = direct ? StandardStorySql.MAP_FROM
                    : standard ? RetainedStorySql.STANDARD_MAP_FROM : mapFrom;
            return jdbcTemplate.query("SELECT story.public_id, primary_location.latitude, primary_location.longitude "
                            + from + filters + """
                             AND primary_location.latitude BETWEEN -90 AND 90
                             AND primary_location.longitude BETWEEN -180 AND 180
                             ORDER BY story.public_id
                            """,
                    (rs, row) -> new StoryMapPosition(rs.getObject("public_id", UUID.class),
                            rs.getDouble("latitude"), rs.getDouble("longitude")),
                    direct ? parameters.subList(1, parameters.size()).toArray() : parameters.toArray());
        });
    }

    private boolean standardWindow(StorySearchCriteria criteria) {
        return postgres && criteria.from() != null && criteria.to() != null
                && (criteria.query() == null || criteria.query().isBlank())
                && criteria.domain() == null && criteria.country() == null
                && criteria.region() == null && criteria.bounds() == null;
    }

    private boolean allCertified(List<Object> parameters) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(StandardStorySql.GUARD, Boolean.class,
                parameters.getFirst(), visibleVersion));
    }

    public List<StoryMapMarker> mapMarkers(List<UUID> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_MAP_MARKERS || ids.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("ids must contain 1 to " + MAX_MAP_MARKERS + " UUIDs");
        }
        List<UUID> uniqueIds = ids.stream().distinct().toList();
        List<Object> parameters = new ArrayList<>();
        parameters.add(Timestamp.from(retention.cutoff()));
        parameters.add(visibleVersion);
        String placeholders = String.join(",", java.util.Collections.nCopies(uniqueIds.size(), "?"));
        String from = mapFrom + " AND story.public_id IN (" + placeholders + ")";
        if (postgres) {
            from = RetainedStorySql.markersFrom(uniqueIds.size());
            parameters.addAll(uniqueIds);
        }
        parameters.addAll(uniqueIds);
        String sql = "SELECT story.public_id, story.representative_title, story.representative_main_image_url, story.representative_article_id "
                + from + " ORDER BY story.public_id";
        return reads.read(() -> jdbcTemplate.query(sql,
                (rs, row) -> new StoryMapMarker(rs.getObject("public_id", UUID.class),
                        rs.getString("representative_title"),
                        com.example.globalnewsenginev1.images.ThumbnailUrls.forArticle(
                                rs.getLong("representative_article_id"), rs.getString("representative_main_image_url"))),
                parameters.toArray()));
    }

    public StoryPage stories(int offset, int limit, String sort, String direction,
                             StorySearchCriteria criteria) {
        validatePagination(offset, limit);
        Instant now = retention.now();
        criteria = validateCriteria(criteria, now);
        Timestamp cutoff = Timestamp.from(now.minus(RetentionWindow.PERIOD));
        String sortDirection = switch (direction) {
            case "asc" -> "ASC";
            case "desc" -> "DESC";
            default -> throw new IllegalArgumentException("direction must be asc or desc");
        };
        String order = switch (sort) {
            case "time" -> "\nORDER BY story.effective_to " + sortDirection + ", story.public_id ASC";
            case "articleCount" -> "\nORDER BY story.member_count " + sortDirection + ", story.public_id ASC";
            case "priority" -> "\nORDER BY story.independent_report_count " + sortDirection
                    + ", story.effective_to " + sortDirection + ", story.public_id ASC";
            default -> throw new IllegalArgumentException("sort must be time, articleCount or priority");
        };
        List<Object> filterParameters = new ArrayList<>();
        filterParameters.add(cutoff);
        filterParameters.add(visibleVersion);
        String filters = filterClause(criteria, filterParameters);
        List<Object> pageParameters = new ArrayList<>(filterParameters);
        pageParameters.add(limit);
        pageParameters.add(offset);
        boolean selectBeforeHydration = criteria.query() == null || criteria.query().isBlank();
        boolean standard = standardWindow(criteria) && offset == 0 && sort.equals("priority") && direction.equals("desc");
        boolean bounded = postgres && criteria.bounds() != null;
        String selectionFrom = standard ? RetainedStorySql.STANDARD_FROM : storyFrom;
        String sql;
        if (selectBeforeHydration) {
            sql = "WITH selected_page AS (SELECT story.public_id, COUNT(*) OVER() AS filtered_total "
                    + selectionFrom + filters + order + "\nLIMIT ? OFFSET ?) "
                    + STORY_COLUMNS + ", (SELECT selected_page.filtered_total FROM selected_page"
                    + " WHERE selected_page.public_id = story.public_id) AS filtered_total "
                    + pageFrom + " AND story.public_id IN (SELECT public_id FROM selected_page) " + order;
            pageParameters.addAll(List.of(filterParameters.get(0), visibleVersion));
        } else {
            sql = storySelect + filters + order + "\nLIMIT ? OFFSET ?";
        }
        return reads.read(() -> {
            boolean direct = standard && allCertified(filterParameters);
            List<Object> bindings = pageParameters;
            if (direct) {
                var window = filterParameters.subList(1, filterParameters.size());
                bindings = new ArrayList<>(window);
                bindings.addAll(window);
                bindings.add(limit);
                bindings.add(offset);
            }
            List<StoryRow> rows = jdbcTemplate.query(
                    direct ? StandardStorySql.list(STORY_COLUMNS, filters, order) : sql,
                    listParameters(bindings, bounded),
                    (resultSet, rowNum) -> new StoryRow(summary(resultSet), resultSet.getLong("filtered_total")));
            List<StorySummary> stories = withLocations(rows.stream().map(StoryRow::story).toList(), cutoff);
            long total = rows.isEmpty() ? 0 : rows.getFirst().total();
            if (rows.isEmpty() && offset > 0) {
                total = jdbcTemplate.query("SELECT COUNT(*) " + selectionFrom + filters,
                        listParameters(filterParameters, bounded), result -> {
                            result.next();
                            return result.getLong(1);
                        });
            }
            return new StoryPage(stories, offset, limit, total);
        });
    }

    private static PreparedStatementSetter listParameters(List<Object> bindings, boolean bounded) {
        var parameters = new ArgumentPreparedStatementSetter(bindings.toArray());
        if (!bounded) return parameters;
        // Both page and empty-page count need plans based on the actual coordinates.
        return statement -> {
            statement.unwrap(PGStatement.class).setPrepareThreshold(0);
            parameters.setValues(statement);
        };
    }

    private List<StorySummary> withLocations(List<StorySummary> stories, Timestamp cutoff) {
        Map<UUID, StoryLocations> locations = locations(stories.stream().map(StorySummary::id).toList(), cutoff);
        return stories.stream().map(story -> new StorySummary(
                story.id(), story.state(), story.effectiveFrom(), story.effectiveTo(),
                locations.getOrDefault(story.id(), StoryLocations.EMPTY).primary(),
                locations.getOrDefault(story.id(), StoryLocations.EMPTY).all(),
                story.representativeArticle(), story.memberCount(), story.sourceCount(), story.mapPreview())).toList();
    }

    private String filterClause(StorySearchCriteria criteria, List<Object> parameters) {
        return filterClause(criteria, parameters, false);
    }

    static String filterClause(StorySearchCriteria criteria, List<Object> parameters, boolean lowerInDatabase) {
        StringBuilder filters = new StringBuilder();
        if (criteria.from() != null) {
            filters.append(" AND story.effective_to >= ?");
            parameters.add(Timestamp.from(criteria.from()));
        }
        if (criteria.to() != null) {
            filters.append(" AND story.effective_from < ?");
            parameters.add(Timestamp.from(criteria.to()));
        }
        if (criteria.query() != null && !criteria.query().isBlank()) {
            String query = criteria.query().trim();
            String pattern = "%" + escapeLike(lowerInDatabase ? query : query.toLowerCase(Locale.ROOT)) + "%";
            String patternParameter = lowerInDatabase ? "LOWER(?)" : "?";
            filters.append("""
                     AND (LOWER(COALESCE(story.representative_title, '')) LIKE %1$s ESCAPE '\\'
                       OR LOWER(COALESCE(story.representative_domain, '')) LIKE %1$s ESCAPE '\\'
                       OR LOWER(COALESCE(primary_location.name, '')) LIKE %1$s ESCAPE '\\'
                       OR LOWER(COALESCE(primary_location.country_code, '')) LIKE %1$s ESCAPE '\\'
                       OR LOWER(COALESCE(primary_location.region_code, '')) LIKE %1$s ESCAPE '\\')
                    """.formatted(patternParameter));
            parameters.addAll(java.util.Collections.nCopies(5, pattern));
        }
        if (criteria.domain() != null && !criteria.domain().isBlank()) {
            filters.append("""
                     AND EXISTS (
                       SELECT 1
                       FROM story_memberships filtered_member
                       JOIN articles filtered_article ON filtered_article.id = filtered_member.article_id
                       WHERE filtered_member.story_id = story.id
                         AND filtered_member.clustering_version_id = story.clustering_version_id
                         AND filtered_member.current_marker = 1
                         AND filtered_article.first_seen_at >= story.retention_cutoff
                         AND filtered_article.domain = ?)
                    """);
            parameters.add(criteria.domain().trim());
        }
        if (criteria.country() != null) {
            filters.append(" AND primary_location.country_code = ?");
            parameters.add(criteria.country());
        }
        if (criteria.region() != null) {
            filters.append(" AND primary_location.region_code = ?");
            parameters.add(criteria.region());
        }
        if (criteria.bounds() != null) {
            StorySearchCriteria.Bounds bounds = criteria.bounds();
            filters.append(" AND primary_location.latitude >= ? AND primary_location.latitude <= ?");
            parameters.add(bounds.south());
            parameters.add(bounds.north());
            if (bounds.west() < bounds.east()) {
                filters.append(" AND primary_location.longitude >= ? AND primary_location.longitude <= ?");
            } else {
                filters.append(" AND (primary_location.longitude >= ? OR primary_location.longitude <= ?)");
            }
            parameters.add(bounds.west());
            parameters.add(bounds.east());
        }
        return filters.toString();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private StorySearchCriteria validateCriteria(StorySearchCriteria criteria, Instant now) {
        if (criteria == null) throw new IllegalArgumentException("search criteria must not be null");
        if (criteria.hours() != null) {
            if (criteria.from() != null || criteria.to() != null || criteria.hours() < 1 || criteria.hours() > 168) {
                throw new IllegalArgumentException("hours must be between 1 and 168 and cannot be combined with from/to");
            }
            criteria = new StorySearchCriteria(now.minus(Duration.ofHours(criteria.hours())), now,
                    criteria.query(), criteria.domain(), criteria.country(), criteria.region(), criteria.bounds());
        }
        retention.requireRange(criteria.from(), criteria.to(), now);
        if (criteria.from() != null && criteria.to() != null && !criteria.from().isBefore(criteria.to())) {
            throw new IllegalArgumentException("from must be before to");
        }
        if (criteria.query() != null && criteria.query().length() > 200) {
            throw new IllegalArgumentException("q must not exceed 200 characters");
        }
        validateLocationCode("country", criteria.country());
        validateLocationCode("region", criteria.region());
        validateBounds(criteria.bounds());
        return criteria;
    }

    private void validateBounds(StorySearchCriteria.Bounds bounds) {
        if (bounds == null) return;
        if (!Double.isFinite(bounds.west()) || !Double.isFinite(bounds.south())
                || !Double.isFinite(bounds.east()) || !Double.isFinite(bounds.north())
                || bounds.west() < -180 || bounds.west() > 180
                || bounds.east() < -180 || bounds.east() > 180
                || bounds.south() < -90 || bounds.north() > 90
                || bounds.south() >= bounds.north() || bounds.west() == bounds.east()) {
            throw new IllegalArgumentException("bounds must describe a valid map area");
        }
    }

    private void validateLocationCode(String parameter, String value) {
        if (value != null && !value.matches("[A-Za-z0-9]{1,32}")) {
            throw new IllegalArgumentException(parameter + " must contain 1 to 32 letters or digits");
        }
    }

    public Optional<StoryDetail> story(UUID id) {
        return reads.read(() -> readStory(id));
    }

    private Optional<StoryDetail> readStory(UUID id) {
        String sql = postgres ? STORY_COLUMNS + RetainedStorySql.DETAIL_FROM
                : storySelect + " AND story.public_id = ?";
        Object[] parameters = postgres
                ? new Object[]{Timestamp.from(retention.cutoff()), visibleVersion, id, id}
                : new Object[]{Timestamp.from(retention.cutoff()), visibleVersion, id};
        List<StorySummary> stories = jdbcTemplate.query(sql,
                (resultSet, rowNum) -> summary(resultSet), parameters);
        if (stories.isEmpty()) {
            return Optional.empty();
        }
        StorySummary story = stories.getFirst();
        StoryLocations locations = locations(List.of(id), Timestamp.from(retention.cutoff())).getOrDefault(id, StoryLocations.EMPTY);
        List<StoryMember> members = jdbcTemplate.query(MEMBER_SELECT, (resultSet, rowNum) -> new StoryMember(
                        article(resultSet), resultSet.getString("assignment_reason")), visibleVersion, id, Timestamp.from(retention.cutoff()));
        return Optional.of(new StoryDetail(
                story.id(), story.state(), story.effectiveFrom(), story.effectiveTo(),
                locations.primary(), locations.all(), story.representativeArticle(), members));
    }

    private StorySummary summary(ResultSet resultSet) throws SQLException {
        return new StorySummary(
                resultSet.getObject("public_id", UUID.class),
                resultSet.getString("state"),
                instant(resultSet, "effective_from"),
                instant(resultSet, "effective_to"),
                location(resultSet),
                List.of(),
                article(resultSet),
                resultSet.getLong("member_count"),
                resultSet.getLong("source_count"),
                mapPreview(resultSet));
    }

    private StoryMapPreview mapPreview(ResultSet resultSet) throws SQLException {
        if (!resultSet.getBoolean("representative_is_stored")) return null;
        Double latitude = nullableDouble(resultSet, "latitude");
        Double longitude = nullableDouble(resultSet, "longitude");
        if (latitude == null || longitude == null || !Double.isFinite(latitude) || !Double.isFinite(longitude)
                || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) return null;
        return new StoryMapPreview(latitude, longitude,
                com.example.globalnewsenginev1.images.ThumbnailUrls.forArticle(resultSet.getLong("article_id"),
                        resultSet.getString("main_image_url")));
    }

    private Map<UUID, StoryLocations> locations(List<UUID> storyIds, Timestamp cutoff) {
        if (storyIds.isEmpty()) return Map.of();
        String placeholders = String.join(", ", java.util.Collections.nCopies(storyIds.size(), "?"));
        String sql = """
                SELECT story.public_id, location.name AS location_name,
                       location.country_code, location.region_code, location.latitude,
                       location.longitude, location.source, location.confidence,
                       location.supporting_articles, location.supporting_domains
                FROM stories story
                JOIN story_clustering_versions version
                  ON version.id = story.clustering_version_id AND version.version_key = ? AND version.status = 'ACTIVE'
                JOIN story_locations location ON location.story_id = story.id
                WHERE story.state <> 'SUPERSEDED' AND story.public_id IN (%s)
                  AND NOT EXISTS (
                    SELECT 1 FROM story_memberships expired_member
                    JOIN articles expired_article ON expired_article.id = expired_member.article_id
                    WHERE expired_member.story_id = story.id
                      AND expired_member.clustering_version_id = story.clustering_version_id
                      AND expired_member.current_marker = 1 AND expired_article.first_seen_at < ?)
                ORDER BY story.public_id, location.rank
                """.formatted(placeholders);
        List<Object> parameters = new ArrayList<>(List.of(visibleVersion));
        parameters.addAll(storyIds);
        parameters.add(cutoff);
        Map<UUID, List<StoryLocation>> locations = new HashMap<>();
        jdbcTemplate.query(sql, resultSet -> {
            UUID storyId = resultSet.getObject("public_id", UUID.class);
            StoryLocation location = location(resultSet);
            if (location != null) locations.computeIfAbsent(storyId, ignored -> new ArrayList<>()).add(location);
        }, parameters.toArray());
        Map<UUID, StoryLocations> selected = new HashMap<>();
        locations.forEach((storyId, values) -> selected.put(storyId, new StoryLocations(values.getFirst(), values)));
        return selected;
    }

    private record StoryRow(StorySummary story, long total) {
    }

    private StoryLocation location(ResultSet resultSet) throws SQLException {
        Double latitude = nullableDouble(resultSet, "latitude");
        if (latitude == null) return null;
        return new StoryLocation(resultSet.getString("location_name"), resultSet.getString("country_code"),
                resultSet.getString("region_code"), latitude, resultSet.getDouble("longitude"),
                resultSet.getString("source"), resultSet.getInt("confidence"),
                resultSet.getInt("supporting_articles"), resultSet.getInt("supporting_domains"));
    }

    private Double nullableDouble(ResultSet resultSet, String column) throws SQLException {
        double value = resultSet.getDouble(column);
        return resultSet.wasNull() ? null : value;
    }

    private record StoryLocations(StoryLocation primary, List<StoryLocation> all) {
        private static final StoryLocations EMPTY = new StoryLocations(null, List.of());

        private StoryLocations {
            all = List.copyOf(all);
        }
    }

    private StoryArticle article(ResultSet resultSet) throws SQLException {
        return new StoryArticle(
                resultSet.getLong("article_id"),
                resultSet.getString("canonical_url"),
                resultSet.getString("domain"),
                instant(resultSet, "first_seen_at"),
                resultSet.getString("title"),
                nullableInstant(resultSet, "published_at"),
                resultSet.getString("main_image_url"));
    }

    private java.time.Instant instant(ResultSet resultSet, String column) throws SQLException {
        return resultSet.getObject(column, OffsetDateTime.class).toInstant();
    }

    private java.time.Instant nullableInstant(ResultSet resultSet, String column) throws SQLException {
        OffsetDateTime value = resultSet.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private void validatePagination(int offset, int limit) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative");
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
