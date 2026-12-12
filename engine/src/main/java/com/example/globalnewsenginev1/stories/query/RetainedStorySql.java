package com.example.globalnewsenginev1.stories.query;

/** Current public projection, including the interval before physical cleanup. */
final class RetainedStorySql {
    private RetainedStorySql() {}

    // The first parameter is the fixed article first-seen cutoff; version follows.
    static final String FROM = from(true);
    static final String MAP_FROM = from(false);
    static final String SELECTION_FROM = selectionFrom();

    // Selection only needs membership visibility and the retained sort/filter values.
    // Representative metadata is resolved after pagination, or before text search.
    private static String selectionFrom() {
        return """
            FROM (
              SELECT stored.id, stored.public_id, stored.clustering_version_id, stored.state,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.effective_from END AS effective_from,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.effective_to END AS effective_to,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.member_count END AS member_count,
                     CASE WHEN stored.expired_member_count > 0 THEN %s ELSE stored.independent_report_count END AS independent_report_count,
                     stored.expired_member_count, stored.retention_cutoff
              FROM (
                WITH bounds AS (SELECT CAST(? AS TIMESTAMP WITH TIME ZONE) AS cutoff),
                expired AS (
                  SELECT DISTINCT member.story_id, member.clustering_version_id
                  FROM articles article
                  JOIN story_memberships member ON member.article_id = article.id
                  CROSS JOIN bounds
                  WHERE article.first_seen_at < bounds.cutoff AND member.current_marker = 1
                )
                SELECT stored.*, bounds.cutoff AS retention_cutoff,
                       CASE WHEN expired.story_id IS NOT NULL THEN 1 ELSE 0 END AS expired_member_count
                FROM stories stored
                CROSS JOIN bounds
                LEFT JOIN expired ON expired.story_id = stored.id
                  AND expired.clustering_version_id = stored.clustering_version_id
              ) stored
            ) story
            JOIN story_clustering_versions version
              ON version.id = story.clustering_version_id AND version.version_key = ? AND version.status = 'ACTIVE'
            LEFT JOIN story_locations primary_location
              ON primary_location.story_id = story.id AND primary_location.rank = 1
             AND story.expired_member_count = 0
            WHERE story.state <> 'SUPERSEDED'
              AND EXISTS (
                SELECT 1 FROM story_memberships member
                JOIN articles article ON article.id = member.article_id
                WHERE member.story_id = story.id AND member.clustering_version_id = story.clustering_version_id
                  AND member.current_marker = 1 AND article.first_seen_at >= story.retention_cutoff
              )
            """.formatted(retained("MIN(COALESCE(input.effective_at, article.first_seen_at))", true),
                retained("MAX(COALESCE(input.effective_at, article.first_seen_at))", true),
                retained("COUNT(*)", false), retained("COUNT(DISTINCT input.title_input_hash)", true));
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
                       %s END AS representative_main_image_url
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
              ) stored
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
            JOIN story_clustering_versions version
              ON version.id = story.clustering_version_id AND version.version_key = ? AND version.status = 'ACTIVE'
            LEFT JOIN story_locations primary_location
              ON primary_location.story_id = story.id AND primary_location.rank = 1
             AND story.expired_member_count = 0
            WHERE story.state <> 'SUPERSEDED'
            """.formatted(retained("MIN(COALESCE(input.effective_at, article.first_seen_at))",true),
                    retained("MAX(COALESCE(input.effective_at, article.first_seen_at))",true),
                    retained("COUNT(*)",false), retained("COUNT(DISTINCT article.domain)",false),
                    retained("COUNT(DISTINCT input.title_input_hash)",true), title, published, image);
    }
}
