-- Run only against the restored isolated copy. No source table is modified.
CREATE TABLE public.benchmark_source_snapshots AS
SELECT ROW_NUMBER() OVER (PARTITION BY clustering_version_id ORDER BY id)::INTEGER AS order_no,
       id AS snapshot_id, clustering_version_id AS version_id
FROM public.story_snapshots s
WHERE NOT EXISTS (SELECT 1 FROM public.story_snapshot_retention r WHERE r.snapshot_id=s.id);
ALTER TABLE public.benchmark_source_snapshots ADD PRIMARY KEY(snapshot_id);
CREATE VIEW public.benchmark_source_members AS
SELECT m.* FROM public.story_snapshot_members m
JOIN public.benchmark_source_snapshots s USING(snapshot_id);

-- Preserve every remaining row of already/partly compacted snapshots, plus all
-- physical member rows required by current assignment/pair foreign keys. These
-- bytes remain in the projected delta layout; they are not claimed as savings.
CREATE SCHEMA gem130_legacy;
CREATE TABLE gem130_legacy.members (LIKE public.story_snapshot_members INCLUDING ALL);
INSERT INTO gem130_legacy.members
SELECT member.* FROM public.story_snapshot_retention r
CROSS JOIN LATERAL (
    SELECT m.* FROM public.story_snapshot_members m
    WHERE m.snapshot_id=r.snapshot_id OFFSET 0
) member;

CREATE TEMP TABLE evidence_keys AS
SELECT snapshot_id,article_input_id FROM public.story_assignment_decisions
UNION SELECT snapshot_id,left_article_input_id FROM public.story_pair_decisions
UNION SELECT snapshot_id,right_article_input_id FROM public.story_pair_decisions;
CREATE UNIQUE INDEX ON evidence_keys(snapshot_id,article_input_id);
ANALYZE evidence_keys;
INSERT INTO gem130_legacy.members
SELECT member.* FROM evidence_keys k
CROSS JOIN LATERAL (
    SELECT m.* FROM public.story_snapshot_members m
    WHERE m.snapshot_id=k.snapshot_id AND m.article_input_id=k.article_input_id OFFSET 0
) member
WHERE NOT EXISTS (SELECT 1 FROM public.story_snapshot_retention r WHERE r.snapshot_id=k.snapshot_id);

DO $$ BEGIN
    IF EXISTS (SELECT snapshot_id,article_input_id FROM evidence_keys
               EXCEPT SELECT snapshot_id,article_input_id FROM gem130_legacy.members)
    THEN RAISE EXCEPTION 'Referenced physical evidence was lost'; END IF;
END $$;
ANALYZE public.benchmark_source_snapshots;
ANALYZE gem130_legacy.members;
SELECT json_build_object('completeSnapshots', (SELECT count(*) FROM public.benchmark_source_snapshots),
                         'retainedEvidenceRows', (SELECT count(*) FROM gem130_legacy.members),
                         'retainedEvidenceBytes', pg_total_relation_size('gem130_legacy.members'));
