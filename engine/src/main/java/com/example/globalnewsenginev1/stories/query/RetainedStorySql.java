package com.example.globalnewsenginev1.stories.query;

/** Current public projection, including the interval before physical cleanup. */
final class RetainedStorySql {
    private RetainedStorySql() {}

    // The first parameter is the fixed article first-seen cutoff; version follows.
    static final String LEGACY_FROM = from(true);
    static final String LEGACY_MAP_FROM = from(false);
    static final String FROM = certifiedFrom(true);
    static final String MAP_FROM = certifiedFrom(false);
    static final String STANDARD_FROM = certifiedFrom(true, "", true);
    static final String STANDARD_MAP_FROM = certifiedFrom(false, "", true);
    static final String SELECTION_FROM = FROM;
    static final String PAGE_FROM = certifiedFrom(true,
            " AND stored.public_id IN (SELECT public_id FROM selected_page)");
    static final String DETAIL_FROM = certifiedFrom(true, " AND stored.public_id = ?");

    static String markersFrom(int count) {
        String placeholders = String.join(",", java.util.Collections.nCopies(count, "?"));
        return certifiedFrom(false, " AND stored.public_id IN (" + placeholders + ")");
    }

    // Both branches use the retained COUNT types, so PostgreSQL can prune
    // unrequested article payload columns from page/count selection.
    private static String certifiedFrom(boolean details) {
        return certifiedFrom(details, "");
    }

    private static String certifiedFrom(boolean details, String scope) {
        return certifiedFrom(details, scope, false);
    }

    private static String certifiedFrom(boolean details, String scope, boolean standard) {
        String fallback = indexedProjection(details, standard && details, """
                WHERE stored.clustering_version_id = (SELECT version_id FROM read_bounds)
                  AND stored.id IN (SELECT id FROM uncertified)
                """).replace("?", "(SELECT cutoff FROM read_bounds)");
        // Standard reads only need the exception set. Its IDs are non-null story primary keys.
        String eligibility = standard ? """
              ), uncertified AS MATERIALIZED (
                SELECT stored.id
                FROM stories stored
                JOIN read_bounds ON read_bounds.version_id = stored.clustering_version_id
                LEFT JOIN story_read_certificates certificate ON certificate.story_id = stored.id
                LEFT JOIN dirty_stories dirty ON dirty.story_id = stored.id
                WHERE stored.state <> 'SUPERSEDED'
                  AND (certificate.retention_floor IS NULL OR certificate.retention_floor < read_bounds.cutoff
                       OR dirty.story_id IS NOT NULL)
              )
            """ : """
              ), certified AS (
                SELECT stored.id
                FROM stories stored
                JOIN read_bounds ON read_bounds.version_id = stored.clustering_version_id
                JOIN story_read_certificates certificate ON certificate.story_id = stored.id
                LEFT JOIN dirty_stories dirty ON dirty.story_id = stored.id
                WHERE certificate.retention_floor >= read_bounds.cutoff AND dirty.story_id IS NULL
                  AND stored.state <> 'SUPERSEDED'
                  %s
              ), uncertified AS (
                SELECT stored.id
                FROM stories stored
                JOIN read_bounds ON read_bounds.version_id = stored.clustering_version_id
                LEFT JOIN certified ON certified.id = stored.id
                WHERE certified.id IS NULL AND stored.state <> 'SUPERSEDED'
                  %s
              )
            """.formatted(scope, scope);
        String eligibleRows = standard ? """
              JOIN read_bounds ON read_bounds.version_id = stored.clustering_version_id
              WHERE stored.state <> 'SUPERSEDED' AND stored.id NOT IN (SELECT id FROM uncertified)
            """ : """
              JOIN certified ON certified.id = stored.id
              CROSS JOIN read_bounds
            """;
        return """
            FROM (
              WITH read_bounds AS (
                SELECT CAST(? AS TIMESTAMP WITH TIME ZONE) AS cutoff, version.id AS version_id
                FROM story_clustering_versions version
                WHERE version.version_key = ? AND version.status = 'ACTIVE'
              ), dirty_stories AS (
                SELECT DISTINCT member.story_id
                FROM story_projection_dirty_sources dirty
                JOIN story_memberships member ON member.article_id = dirty.article_id AND member.current_marker = 1
                JOIN read_bounds ON read_bounds.version_id = member.clustering_version_id
                WHERE dirty.read_invalidated
              %s
              SELECT stored.id, stored.public_id, stored.clustering_version_id, stored.state,
                     stored.effective_from, stored.effective_to,
                     CAST(stored.member_count AS BIGINT) AS member_count,
                     CAST(stored.source_count AS BIGINT) AS source_count,
                     CAST(stored.independent_report_count AS BIGINT) AS independent_report_count,
                     0 AS expired_member_count, read_bounds.cutoff AS retention_cutoff,
                     stored.representative_article_id, stored.representative_canonical_url,
                     stored.representative_domain, stored.representative_first_seen_at,
                     stored.representative_title, stored.representative_published_at, stored.representative_main_image_url,
                     TRUE AS representative_is_stored
              FROM stories stored
              %s
              UNION ALL
              SELECT story.*
            """.formatted(eligibility, eligibleRows) + fallback + """
              WHERE (SELECT EXISTS(SELECT 1 FROM uncertified))
            ) story
            LEFT JOIN story_locations primary_location
              ON primary_location.story_id = story.id AND primary_location.rank = 1
             AND story.expired_member_count = 0
            WHERE story.state <> 'SUPERSEDED'
            """;
    }

    private static String indexedProjection(boolean details, boolean combineAggregates, String filter) {
        return projection(details, filter, combineAggregates)
                .replace("LEFT JOIN articles preferred_article ON preferred_article.id=stored.representative_article_id\n"
                        + "    AND preferred_article.first_seen_at>=stored.retention_cutoff",
                        "LEFT JOIN LATERAL (SELECT article.* FROM articles article"
                        + " WHERE article.id=stored.representative_article_id"
                        + " AND article.first_seen_at>=stored.retention_cutoff OFFSET 0) preferred_article ON TRUE")
                .replace("JOIN articles representative ON representative.id = COALESCE(",
                        "JOIN LATERAL (SELECT article.* FROM articles article WHERE article.id = COALESCE(")
                .replace("ORDER BY candidate.first_seen_at, candidate.id LIMIT 1))",
                        "ORDER BY candidate.first_seen_at, candidate.id LIMIT 1)) OFFSET 0) representative ON TRUE");
    }

    private static String retained(String expression, boolean inputs) {
        return """
                (SELECT %s FROM story_memberships member
                 JOIN articles article ON article.id=member.article_id
                 %s
                 WHERE member.story_id=stored.id AND member.clustering_version_id=stored.clustering_version_id
                   AND member.current_marker=1 AND article.first_seen_at>=stored.retention_cutoff)
                """.formatted(expression, inputs ? """
                    LEFT JOIN story_article_inputs input ON input.clustering_version_id=member.clustering_version_id
                      AND input.article_ref=member.article_ref
                      AND input.article_input_fingerprint=member.article_input_fingerprint
                    """ : "");
    }

    private static String from(boolean details) {
        return projection(details, "", false) + """
            JOIN story_clustering_versions version
              ON version.id = story.clustering_version_id AND version.version_key = ? AND version.status = 'ACTIVE'
            LEFT JOIN story_locations primary_location
              ON primary_location.story_id = story.id AND primary_location.rank = 1
             AND story.expired_member_count = 0
            WHERE story.state <> 'SUPERSEDED'
            """;
    }

    private static String projection(boolean details, String storedFilter, boolean combineAggregates) {
        String title = details ? """
                (SELECT g.page_title FROM gdelt_gkg g WHERE g.article_id = representative.id
                 AND NULLIF(TRIM(g.page_title), '') IS NOT NULL
                 ORDER BY g.source_timestamp, g.id LIMIT 1)
                """ : """
                (SELECT input.normalized_title FROM story_memberships member
                 JOIN story_article_inputs input ON input.clustering_version_id=member.clustering_version_id
                   AND input.article_ref=member.article_ref
                   AND input.article_input_fingerprint=member.article_input_fingerprint
                 WHERE member.story_id=stored.id AND member.article_id=representative.id
                   AND member.current_marker=1 LIMIT 1)
                """;
        String published = details ? """
                (SELECT g.page_precise_pub_timestamp FROM gdelt_gkg g WHERE g.article_id = representative.id
                 AND g.page_precise_pub_timestamp IS NOT NULL
                 ORDER BY g.source_timestamp, g.id LIMIT 1)
                """ : "NULL";
        String image = details ? """
                (SELECT g.main_image_url FROM gdelt_gkg g WHERE g.article_id = representative.id
                 AND g.main_image_url IS NOT NULL
                 ORDER BY g.source_timestamp, g.id LIMIT 1)
                """ : "NULL";
        return """
            FROM (
              SELECT stored.id, stored.public_id, stored.clustering_version_id, stored.state,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.effective_from END AS effective_from,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.effective_to END AS effective_to,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.member_count END AS member_count,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.source_count END AS source_count,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.independent_report_count END AS independent_report_count,
                     stored.expired_member_count,
                     stored.retention_cutoff,
                     representative.id AS representative_article_id,
                     representative.canonical_url AS representative_canonical_url,
                     representative.domain AS representative_domain,
                     representative.first_seen_at AS representative_first_seen_at,
                     CASE WHEN representative.id = stored.representative_article_id
                       THEN stored.representative_title ELSE
                       %s END AS representative_title,
                     CASE WHEN representative.id = stored.representative_article_id
                       THEN stored.representative_published_at ELSE
                       %s END AS representative_published_at,
                     CASE WHEN representative.id = stored.representative_article_id
                       THEN stored.representative_main_image_url ELSE
                       %s END AS representative_main_image_url,
                     representative.id = stored.representative_article_id AS representative_is_stored
              FROM (
                WITH bounds AS (SELECT CAST(? AS TIMESTAMP WITH TIME ZONE) AS cutoff),
                expired AS (
                  SELECT DISTINCT member.story_id, member.clustering_version_id
                  FROM articles article JOIN story_memberships member ON member.article_id=article.id
                  CROSS JOIN bounds
                  WHERE article.first_seen_at<bounds.cutoff AND member.current_marker=1
                )
                SELECT stored.*, bounds.cutoff AS retention_cutoff,
                       CASE WHEN expired.story_id IS NOT NULL THEN 1 ELSE 0 END AS expired_member_count
                FROM stories stored
                CROSS JOIN bounds
                LEFT JOIN expired ON expired.story_id=stored.id AND expired.clustering_version_id=stored.clustering_version_id
                %s
              ) stored
              %s
              LEFT JOIN articles preferred_article ON preferred_article.id=stored.representative_article_id
                AND preferred_article.first_seen_at>=stored.retention_cutoff
              LEFT JOIN story_memberships preferred_member ON preferred_member.story_id=stored.id
                AND preferred_member.clustering_version_id=stored.clustering_version_id
                AND preferred_member.current_marker=1 AND preferred_member.article_id=preferred_article.id
                AND preferred_member.article_ref=preferred_article.url_hash
              JOIN articles representative ON representative.id = COALESCE(
                CASE WHEN preferred_member.story_id IS NOT NULL THEN preferred_article.id END, (
                SELECT candidate.id FROM story_memberships member
                JOIN articles candidate ON candidate.id = member.article_id
                WHERE member.story_id = stored.id AND member.clustering_version_id = stored.clustering_version_id
                  AND member.current_marker = 1 AND candidate.first_seen_at >= stored.retention_cutoff
                ORDER BY candidate.first_seen_at, candidate.id LIMIT 1))
            ) story
            """.formatted(combineAggregates ? "kept.first_at" : retained("MIN(COALESCE(input.effective_at, article.first_seen_at))",true),
                    combineAggregates ? "kept.last_at" : retained("MAX(COALESCE(input.effective_at, article.first_seen_at))",true),
                    combineAggregates ? "kept.members" : retained("COUNT(*)",false),
                    combineAggregates ? "kept.domains" : retained("COUNT(DISTINCT article.domain)",false),
                    combineAggregates ? "kept.reports" : retained("COUNT(DISTINCT input.title_input_hash)",true),
                    title, published, image, storedFilter,
                    combineAggregates ? retainedAggregates() : "");
    }

    // The input key (version, article ref, fingerprint) is unique, so the left join
    // preserves members without an input and cannot multiply the article count.
    private static String retainedAggregates() {
        return """
            LEFT JOIN LATERAL (
              SELECT MIN(COALESCE(input.effective_at, article.first_seen_at)) AS first_at,
                     MAX(COALESCE(input.effective_at, article.first_seen_at)) AS last_at,
                     COUNT(*) AS members, COUNT(DISTINCT article.domain) AS domains,
                     COUNT(DISTINCT input.title_input_hash) AS reports
              FROM story_memberships member
              JOIN articles article ON article.id = member.article_id
              LEFT JOIN story_article_inputs input ON input.clustering_version_id = member.clustering_version_id
                AND input.article_ref = member.article_ref
                AND input.article_input_fingerprint = member.article_input_fingerprint
              WHERE stored.expired_member_count > 0 AND member.story_id = stored.id
                AND member.clustering_version_id = stored.clustering_version_id
                AND member.current_marker = 1 AND article.first_seen_at >= stored.retention_cutoff
            ) kept ON TRUE
            """;
    }
}
