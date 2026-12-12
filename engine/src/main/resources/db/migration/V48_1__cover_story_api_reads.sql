CREATE INDEX idx_story_memberships_current_story_article_cover
    ON story_memberships (story_id, clustering_version_id, article_id)
    WHERE current_marker = 1;

CREATE INDEX idx_articles_id_retention_cover
    ON articles (id) INCLUDE (first_seen_at);

CREATE INDEX idx_stories_retained_priority_cover
    ON stories (clustering_version_id, independent_report_count DESC, effective_to DESC, public_id)
    INCLUDE (id, state, effective_from, member_count)
    WHERE state <> 'SUPERSEDED';
