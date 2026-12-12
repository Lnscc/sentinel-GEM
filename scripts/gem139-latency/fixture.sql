ALTER TABLE stories ADD COLUMN storage_padding TEXT DEFAULT repeat('x',240);
INSERT INTO story_clustering_versions VALUES(1,'story-mvp-title-embedding-24h-v1.1.0','ACTIVE');
INSERT INTO articles SELECT i,'https://example.test/article/'||i,md5(i::text),'example.test',TIMESTAMPTZ '2026-12-12 13:00:00Z'-(i%9600)*interval '18 seconds' FROM generate_series(1,160000)i;
INSERT INTO stories(id,public_id,clustering_version_id,representative_article_ref,state,effective_from,effective_to,representative_article_id,representative_canonical_url,representative_domain,representative_first_seen_at,representative_title,member_count,source_count,independent_report_count)
SELECT md5('story-'||i)::uuid,md5('public-'||i)::uuid,1,md5(i::text),'ACTIVE',a.first_seen_at,a.first_seen_at,i,a.canonical_url,a.domain,a.first_seen_at,repeat('Representative news title ',8),2,1,i%12 FROM generate_series(1,60000)i JOIN articles a ON a.id=i;
INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason,article_ref,article_input_fingerprint)
SELECT md5('story-'||i)::uuid,1,i,1,'MATCHED_COMPONENT',md5(i::text),md5(i::text) FROM generate_series(1,60000)i;
INSERT INTO story_memberships(story_id,clustering_version_id,article_id,current_marker,assignment_reason,article_ref,article_input_fingerprint)
SELECT md5('story-'||((i-60001)%60000+1))::uuid,1,i,1,'MATCHED_COMPONENT',md5(i::text),md5(i::text) FROM generate_series(60001,133000)i;
INSERT INTO story_article_inputs SELECT 1,md5(i::text),md5(i::text),a.first_seen_at,md5(i::text),'News '||i FROM generate_series(1,133000)i JOIN articles a ON a.id=i;
INSERT INTO story_locations(story_id,rank,name,country_code,region_code,latitude,longitude,source,confidence,supporting_articles,supporting_domains)
SELECT md5('story-'||i)::uuid,1,'Berlin','GM','GM16',52,13,'GKG',100,1,1 FROM generate_series(1,60000)i WHERE i%3=0;
CREATE UNIQUE INDEX story_locations_pkey ON story_locations(story_id,rank);
CREATE UNIQUE INDEX uq_stories_public_version ON stories(clustering_version_id,public_id);
CREATE INDEX idx_story_memberships_story ON story_memberships(story_id,current_marker);
CREATE INDEX idx_story_memberships_current_article ON story_memberships(article_id,story_id) WHERE current_marker=1;
CREATE INDEX idx_retention_story_memberships_article_id ON story_memberships(article_id);
CREATE INDEX idx_articles_first_seen_at ON articles(first_seen_at);
CREATE INDEX idx_retention_articles_expiry ON articles(first_seen_at,id);
CREATE INDEX idx_stories_list_priority ON stories(clustering_version_id,independent_report_count DESC,effective_to DESC,public_id);
CREATE INDEX idx_stories_list_time ON stories(clustering_version_id,effective_to DESC,public_id);
CREATE INDEX idx_stories_list_member_count ON stories(clustering_version_id,member_count DESC,public_id);
CREATE INDEX idx_story_locations_primary_country_region ON story_locations(country_code,region_code,rank,story_id);
VACUUM ANALYZE;
