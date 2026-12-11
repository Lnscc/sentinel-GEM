-- Research only. Run in a disposable local database; never install in production.
-- Inputs: public.benchmark_source_snapshots(order_no, snapshot_id, version_id)
-- and public.benchmark_source_members with the frozen production member columns.
-- The source must contain complete states, never partially compacted snapshots.
-- load_snapshot(id, K) returns counters; reconstruct(id) returns the seven logical
-- member fields, excluding snapshot_id. Recreate this schema for each K variant.
-- This derives deltas from full source states, not an integrated delta publisher.
CREATE SCHEMA gem130_delta;

CREATE TABLE gem130_delta.snapshots (
    snapshot_id BIGINT PRIMARY KEY,
    version_id BIGINT NOT NULL,
    seq_no INTEGER NOT NULL,
    source_order INTEGER NOT NULL,
    parent_id BIGINT REFERENCES gem130_delta.snapshots(snapshot_id),
    checkpoint_id BIGINT NOT NULL REFERENCES gem130_delta.snapshots(snapshot_id),
    checkpoint_every INTEGER NOT NULL CHECK (checkpoint_every > 0),
    UNIQUE (version_id, seq_no)
);
CREATE TABLE gem130_delta.member_delta (
    snapshot_id BIGINT NOT NULL REFERENCES gem130_delta.snapshots(snapshot_id),
    clustering_version_id BIGINT NOT NULL,
    article_input_id BIGINT,
    article_ref VARCHAR(64) NOT NULL,
    article_input_fingerprint VARCHAR(64),
    embedding_artifact_id BIGINT,
    vector_hash VARCHAR(64),
    normalized_title TEXT,
    deleted BOOLEAN NOT NULL,
    PRIMARY KEY (snapshot_id, article_ref),
    UNIQUE (snapshot_id, article_input_id),
    CHECK (deleted OR (article_input_id IS NOT NULL AND article_input_fingerprint IS NOT NULL))
);
CREATE INDEX member_delta_embedding ON gem130_delta.member_delta(embedding_artifact_id);
-- Include this mutable full-state cache in physical storage/WAL measurements.
CREATE TABLE gem130_delta.working_state (
    clustering_version_id BIGINT NOT NULL,
    article_input_id BIGINT NOT NULL,
    article_ref VARCHAR(64) NOT NULL,
    article_input_fingerprint VARCHAR(64) NOT NULL,
    embedding_artifact_id BIGINT,
    vector_hash VARCHAR(64),
    normalized_title TEXT,
    PRIMARY KEY (clustering_version_id, article_ref)
);

CREATE FUNCTION gem130_delta.load_snapshot(p_id BIGINT, p_every INTEGER)
RETURNS JSONB LANGUAGE plpgsql AS $$
DECLARE
    source RECORD;
    previous gem130_delta.snapshots%ROWTYPE;
    sequence_no INTEGER;
    checkpoint BOOLEAN;
    written INTEGER;
    removed INTEGER := 0;
BEGIN
    IF p_every < 1 OR p_every IS NULL THEN RAISE EXCEPTION 'Invalid checkpoint interval'; END IF;
    SELECT * INTO STRICT source FROM public.benchmark_source_snapshots WHERE snapshot_id = p_id;
    -- Single writer per benchmark. The lock also makes an accidental parallel call safe.
    PERFORM pg_advisory_xact_lock(source.version_id);
    SELECT * INTO previous FROM gem130_delta.snapshots WHERE version_id = source.version_id
        ORDER BY seq_no DESC LIMIT 1;
    IF previous.snapshot_id IS NOT NULL AND
       (source.order_no <= previous.source_order OR p_every <> previous.checkpoint_every) THEN
        RAISE EXCEPTION 'Out-of-order snapshot or changed checkpoint interval';
    END IF;
    IF EXISTS (SELECT 1 FROM public.benchmark_source_members
               WHERE snapshot_id = p_id AND clustering_version_id <> source.version_id) THEN
        RAISE EXCEPTION 'Source version mismatch';
    END IF;
    sequence_no := COALESCE(previous.seq_no, 0) + 1;
    checkpoint := (sequence_no - 1) % p_every = 0;
    INSERT INTO gem130_delta.snapshots VALUES
        (p_id, source.version_id, sequence_no, source.order_no, previous.snapshot_id,
         CASE WHEN checkpoint THEN p_id ELSE previous.checkpoint_id END, p_every);

    INSERT INTO gem130_delta.member_delta
    SELECT p_id, s.clustering_version_id, s.article_input_id, s.article_ref,
           s.article_input_fingerprint, s.embedding_artifact_id, s.vector_hash,
           s.normalized_title, false
    FROM public.benchmark_source_members s
    LEFT JOIN gem130_delta.working_state old
      ON old.clustering_version_id = source.version_id AND old.article_ref = s.article_ref
    WHERE s.snapshot_id = p_id AND (checkpoint OR old.article_ref IS NULL OR
          ROW(s.article_input_id, s.article_input_fingerprint, s.embedding_artifact_id,
              s.vector_hash, s.normalized_title) IS DISTINCT FROM
          ROW(old.article_input_id, old.article_input_fingerprint, old.embedding_artifact_id,
              old.vector_hash, old.normalized_title));
    GET DIAGNOSTICS written = ROW_COUNT;
    IF NOT checkpoint THEN
        INSERT INTO gem130_delta.member_delta
        SELECT p_id, source.version_id, NULL, old.article_ref, NULL, NULL, NULL, NULL, true
        FROM gem130_delta.working_state old
        WHERE old.clustering_version_id = source.version_id AND NOT EXISTS
            (SELECT 1 FROM public.benchmark_source_members s
             WHERE s.snapshot_id = p_id AND s.article_ref = old.article_ref);
        GET DIAGNOSTICS removed = ROW_COUNT;
    END IF;
    DELETE FROM gem130_delta.working_state old
    WHERE old.clustering_version_id = source.version_id AND NOT EXISTS
        (SELECT 1 FROM public.benchmark_source_members s
         WHERE s.snapshot_id = p_id AND s.article_ref = old.article_ref);
    INSERT INTO gem130_delta.working_state AS old
    SELECT clustering_version_id, article_input_id, article_ref,
           article_input_fingerprint, embedding_artifact_id, vector_hash, normalized_title
    FROM gem130_delta.member_delta WHERE snapshot_id = p_id AND NOT deleted
    ON CONFLICT (clustering_version_id, article_ref) DO UPDATE SET
        article_input_id = EXCLUDED.article_input_id,
        article_input_fingerprint = EXCLUDED.article_input_fingerprint,
        embedding_artifact_id = EXCLUDED.embedding_artifact_id,
        vector_hash = EXCLUDED.vector_hash,
        normalized_title = EXCLUDED.normalized_title
    WHERE ROW(old.article_input_id, old.article_input_fingerprint, old.embedding_artifact_id,
              old.vector_hash, old.normalized_title) IS DISTINCT FROM
          ROW(EXCLUDED.article_input_id, EXCLUDED.article_input_fingerprint, EXCLUDED.embedding_artifact_id,
              EXCLUDED.vector_hash, EXCLUDED.normalized_title);
    RETURN jsonb_build_object('snapshotId', p_id, 'sequence', sequence_no,
        'checkpoint', checkpoint, 'writtenMembers', written, 'tombstones', removed);
END $$;

CREATE FUNCTION gem130_delta.reconstruct(p_id BIGINT)
RETURNS TABLE (
    clustering_version_id BIGINT, article_input_id BIGINT, article_ref VARCHAR(64),
    article_input_fingerprint VARCHAR(64), embedding_artifact_id BIGINT,
    vector_hash VARCHAR(64), normalized_title TEXT
) LANGUAGE plpgsql STABLE AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM gem130_delta.snapshots WHERE snapshot_id = p_id) THEN
        RAISE EXCEPTION 'Unknown delta snapshot %', p_id USING ERRCODE = 'P0002';
    END IF;
    RETURN QUERY
    SELECT latest.clustering_version_id, latest.article_input_id, latest.article_ref,
           latest.article_input_fingerprint, latest.embedding_artifact_id,
           latest.vector_hash, latest.normalized_title
    FROM (
        SELECT DISTINCT ON (d.article_ref) d.*
        FROM gem130_delta.member_delta d
        JOIN gem130_delta.snapshots s ON s.snapshot_id = d.snapshot_id
        JOIN gem130_delta.snapshots target ON target.snapshot_id = p_id
        JOIN gem130_delta.snapshots base ON base.snapshot_id = target.checkpoint_id
        WHERE s.version_id = target.version_id AND s.seq_no BETWEEN base.seq_no AND target.seq_no
        ORDER BY d.article_ref, s.seq_no DESC
    ) latest WHERE NOT latest.deleted;
END $$;
