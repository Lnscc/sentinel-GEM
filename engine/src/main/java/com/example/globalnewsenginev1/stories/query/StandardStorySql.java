package com.example.globalnewsenginev1.stories.query;

/** Only for unfiltered time windows, after checking the same repeatable-read snapshot. */
final class StandardStorySql {
    private StandardStorySql() {}

    // Check the whole certificate set with an aggregate. With NOT EXISTS the VPS planner
    // chose a separate primary-key lookup per story when all certificates were valid.
    static final String GUARD = """
            WITH bounds AS (
                SELECT CAST(? AS TIMESTAMP WITH TIME ZONE) AS cutoff, id AS version_id
                FROM story_clustering_versions WHERE version_key = ? AND status = 'ACTIVE'
            )
            SELECT NOT EXISTS (
                   SELECT 1 FROM story_projection_dirty_sources dirty
                   JOIN story_memberships member ON member.article_id = dirty.article_id AND member.current_marker = 1
                   JOIN bounds b ON b.version_id = member.clustering_version_id
                   WHERE dirty.read_invalidated
               )
               AND (
                   SELECT COUNT(*) = 0 FROM stories s JOIN bounds b ON b.version_id = s.clustering_version_id
                   LEFT JOIN story_read_certificates c ON c.story_id = s.id
                   WHERE s.state <> 'SUPERSEDED'
                     AND (c.retention_floor IS NULL OR c.retention_floor < b.cutoff)
               )
            """;

    private static final String ACTIVE = """
            WHERE story.clustering_version_id = (
                SELECT id FROM story_clustering_versions WHERE version_key = ? AND status = 'ACTIVE'
            ) AND story.state <> 'SUPERSEDED'
            """;

    private static final String LOCATION = """
            LEFT JOIN story_locations primary_location
              ON primary_location.story_id = story.id AND primary_location.rank = 1
            """;

    static final String MAP_FROM = " FROM stories story " + LOCATION + ACTIVE;

    static String list(String columns, String filters, String order) {
        String matches = " FROM stories story " + ACTIVE + filters;
        // Count separately so the priority index can stop at the end of the page.
        return columns + ", (SELECT COUNT(*)" + matches + ") AS filtered_total "
                + "FROM (SELECT story.*, TRUE AS representative_is_stored" + matches
                + order + " LIMIT ? OFFSET ?) story " + LOCATION + order;
    }
}
