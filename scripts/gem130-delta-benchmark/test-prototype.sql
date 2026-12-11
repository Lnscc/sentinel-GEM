-- Run after prototype.sql but BEFORE creating the real corpus source views.
-- Test source tables and all test data roll back; the empty prototype remains.
BEGIN;
CREATE TABLE public.benchmark_source_snapshots(order_no INTEGER, snapshot_id BIGINT PRIMARY KEY, version_id BIGINT);
CREATE TABLE public.benchmark_source_members (
    snapshot_id BIGINT, clustering_version_id BIGINT, article_input_id BIGINT,
    article_ref VARCHAR(64), article_input_fingerprint VARCHAR(64),
    embedding_artifact_id BIGINT, vector_hash VARCHAR(64), normalized_title TEXT,
    PRIMARY KEY(snapshot_id, article_input_id), UNIQUE(snapshot_id, article_ref)
);
INSERT INTO public.benchmark_source_snapshots VALUES
    (1,1,1),(2,2,1),(3,3,1),(4,4,1),(5,5,1),(1,6,2),(6,7,1);
INSERT INTO public.benchmark_source_members VALUES
    (1,1,1,'a','fp1',11,'v11','original frozen title'),(1,1,2,'b','fp2',NULL,NULL,'pending'),
    (2,1,3,'a','fp3',13,'v13','revised title'),(2,1,2,'b','fp2',12,'v12','pending'),(2,1,4,'c','fp4',14,'v14','new'),
    (3,1,3,'a','fp3',13,'v13','revised title'),(3,1,4,'c','fp4',NULL,NULL,NULL),(3,1,5,'d','fp5',15,'v15','new d'),
    (4,1,1,'a','fp1',11,'v11','original frozen title'),(4,1,6,'b','fp6',NULL,NULL,'re-added'),(4,1,5,'d','fp5',15,'v15','new d'),
    (6,2,9,'a','fp9',19,'v19','other version'),(7,1,1,'a','fp1',11,'v11','original frozen title');
DO $$
DECLARE id BIGINT;
BEGIN
    FOREACH id IN ARRAY ARRAY[1,2,3,4,5,6,7]::BIGINT[] LOOP
        PERFORM gem130_delta.load_snapshot(id,3);
        IF EXISTS (
            (SELECT clustering_version_id, article_input_id, article_ref, article_input_fingerprint,
                    embedding_artifact_id, vector_hash, normalized_title
             FROM public.benchmark_source_members WHERE snapshot_id=id
             EXCEPT ALL SELECT * FROM gem130_delta.reconstruct(id))
            UNION ALL
            (SELECT * FROM gem130_delta.reconstruct(id)
             EXCEPT ALL SELECT clustering_version_id, article_input_id, article_ref, article_input_fingerprint,
                    embedding_artifact_id, vector_hash, normalized_title
             FROM public.benchmark_source_members WHERE snapshot_id=id)
        ) THEN RAISE EXCEPTION 'Reconstruction differs for %',id; END IF;
    END LOOP;
    -- Recheck an early state after replacement, deletion, empty state and re-add.
    IF (SELECT normalized_title FROM gem130_delta.reconstruct(1) WHERE article_ref='a')
       <> 'original frozen title' THEN RAISE EXCEPTION 'Frozen title was lost'; END IF;
    BEGIN
        PERFORM gem130_delta.reconstruct(999);
        RAISE EXCEPTION 'Missing snapshot was accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    BEGIN
        DELETE FROM gem130_delta.snapshots WHERE snapshot_id=1;
        RAISE EXCEPTION 'Parent deletion was accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL; END;
    BEGIN
        PERFORM gem130_delta.load_snapshot(4,3);
        RAISE EXCEPTION 'Out-of-order snapshot was accepted';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM <> 'Out-of-order snapshot or changed checkpoint interval' THEN RAISE; END IF;
    END;
END $$;
SELECT 'prototype self-check passed' AS result;
ROLLBACK;
