CREATE TABLE story_read_certificates (
    story_id UUID PRIMARY KEY REFERENCES stories(id) ON DELETE CASCADE,
    retention_floor TIMESTAMP WITH TIME ZONE
);

CREATE INDEX idx_story_read_certificates_retention ON story_read_certificates(retention_floor, story_id);
ALTER TABLE story_projection_dirty_sources ADD COLUMN read_invalidated BOOLEAN NOT NULL DEFAULT false;
CREATE INDEX idx_story_projection_read_invalidated ON story_projection_dirty_sources(article_id)
    WHERE read_invalidated;

-- Only certify a live current preferred member whose stored metadata is exact.
-- The floor allows the read query to enforce the inclusive first-seen cutoff.
CREATE FUNCTION certify_story_read() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Lock before reading members. An invalidation must win either before this
    -- source snapshot or after certification, including when no row existed yet.
    INSERT INTO story_read_certificates(story_id, retention_floor) VALUES (NEW.id, NULL)
    ON CONFLICT (story_id) DO UPDATE SET retention_floor = NULL;
    UPDATE story_read_certificates SET retention_floor = (
    SELECT MIN(article.first_seen_at)
    FROM story_memberships member JOIN articles article ON article.id = member.article_id
    WHERE member.story_id = NEW.id AND member.clustering_version_id = NEW.clustering_version_id
      AND member.current_marker = 1
    HAVING MIN(article.first_seen_at) IS NOT NULL AND EXISTS (
        SELECT 1 FROM articles preferred
        JOIN story_memberships current_member ON current_member.article_id = preferred.id
          AND current_member.article_ref = preferred.url_hash AND current_member.current_marker = 1
          AND current_member.story_id = NEW.id AND current_member.clustering_version_id = NEW.clustering_version_id
        WHERE preferred.id = NEW.representative_article_id AND preferred.first_seen_at IS NOT NULL
          AND preferred.canonical_url IS NOT DISTINCT FROM NEW.representative_canonical_url
          AND preferred.domain IS NOT DISTINCT FROM NEW.representative_domain
          AND preferred.first_seen_at IS NOT DISTINCT FROM NEW.representative_first_seen_at
    )) WHERE story_id = NEW.id;
    RETURN NULL;
END;
$$;

CREATE TRIGGER certify_story_read
AFTER INSERT OR UPDATE OF clustering_version_id, representative_article_id,
    representative_canonical_url, representative_domain, representative_first_seen_at ON stories
FOR EACH ROW EXECUTE FUNCTION certify_story_read();

CREATE FUNCTION invalidate_story_membership_read() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO story_read_certificates(story_id, retention_floor)
    SELECT story.id, NULL::TIMESTAMP WITH TIME ZONE FROM stories story
    WHERE story.id IN (
      CASE WHEN TG_OP <> 'INSERT' THEN OLD.story_id END,
      CASE WHEN TG_OP <> 'DELETE' THEN NEW.story_id END)
    ORDER BY story.id
    ON CONFLICT (story_id) DO UPDATE SET retention_floor = NULL;
    RETURN NULL;
END;
$$;

CREATE TRIGGER invalidate_story_membership_read
AFTER INSERT OR UPDATE OR DELETE ON story_memberships
FOR EACH ROW EXECUTE FUNCTION invalidate_story_membership_read();

-- V39 consumes source rows under a row lock in the same transaction that
-- refreshes stored values. The flag also fences concurrent source/publication work.
CREATE FUNCTION invalidate_story_article_read() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    previous_id BIGINT;
    next_id BIGINT;
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.id = NEW.id
       AND OLD.first_seen_at IS NOT DISTINCT FROM NEW.first_seen_at
       AND OLD.canonical_url IS NOT DISTINCT FROM NEW.canonical_url
       AND OLD.domain IS NOT DISTINCT FROM NEW.domain
       AND OLD.url_hash IS NOT DISTINCT FROM NEW.url_hash THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' THEN previous_id := OLD.id; END IF;
    IF TG_OP <> 'DELETE' THEN next_id := NEW.id; END IF;
    INSERT INTO story_projection_dirty_sources(source_key, article_id, read_invalidated)
    SELECT 'a:' || changed.id, changed.id, true
    FROM (SELECT DISTINCT id FROM (VALUES (previous_id), (next_id)) ids(id) WHERE id IS NOT NULL) changed
    ORDER BY changed.id
    ON CONFLICT (source_key) DO UPDATE SET read_invalidated = true;
    INSERT INTO story_read_certificates(story_id, retention_floor)
    SELECT DISTINCT member.story_id, NULL::TIMESTAMP WITH TIME ZONE FROM story_memberships member
    WHERE member.current_marker = 1 AND member.article_id IN (previous_id, next_id)
    ORDER BY member.story_id
    ON CONFLICT (story_id) DO UPDATE SET retention_floor = NULL;
    RETURN NULL;
END;
$$;

CREATE TRIGGER invalidate_story_article_read
AFTER INSERT OR UPDATE OF id, first_seen_at, canonical_url, domain, url_hash OR DELETE ON articles
FOR EACH ROW EXECUTE FUNCTION invalidate_story_article_read();

CREATE FUNCTION invalidate_activated_story_reads() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    UPDATE story_read_certificates certificate SET retention_floor = NULL FROM stories story
    WHERE certificate.story_id = story.id AND story.clustering_version_id = NEW.id;
    RETURN NULL;
END;
$$;

-- PostgreSQL fires same-event triggers alphabetically. Run after V39's
-- track_story_projection_activation so promotion and article invalidation both
-- acquire dirty-source locks before read-certificate locks.
CREATE TRIGGER track_story_read_activation
AFTER UPDATE OF status ON story_clustering_versions
FOR EACH ROW WHEN (NEW.status = 'ACTIVE' AND OLD.status <> NEW.status)
EXECUTE FUNCTION invalidate_activated_story_reads();

-- Seed the new, disposable read certificates without rewriting existing stories.
-- Every story receives a persistent tombstone, including invalid representatives;
-- later invalidation can update it without taking a new parent foreign-key lock.
INSERT INTO story_read_certificates(story_id, retention_floor) SELECT id, NULL FROM stories;

INSERT INTO story_read_certificates(story_id, retention_floor)
SELECT stored.id, MIN(article.first_seen_at)
FROM stories stored
JOIN story_memberships member ON member.story_id = stored.id
  AND member.clustering_version_id = stored.clustering_version_id AND member.current_marker = 1
JOIN articles article ON article.id = member.article_id
JOIN articles preferred ON preferred.id = stored.representative_article_id
  AND preferred.canonical_url IS NOT DISTINCT FROM stored.representative_canonical_url
  AND preferred.domain IS NOT DISTINCT FROM stored.representative_domain
  AND preferred.first_seen_at IS NOT DISTINCT FROM stored.representative_first_seen_at
WHERE preferred.first_seen_at IS NOT NULL AND EXISTS (
    SELECT 1 FROM story_memberships current_member
    WHERE current_member.story_id = stored.id AND current_member.clustering_version_id = stored.clustering_version_id
      AND current_member.current_marker = 1 AND current_member.article_id = preferred.id
      AND current_member.article_ref = preferred.url_hash
)
GROUP BY stored.id
ON CONFLICT (story_id) DO UPDATE SET retention_floor = EXCLUDED.retention_floor;
