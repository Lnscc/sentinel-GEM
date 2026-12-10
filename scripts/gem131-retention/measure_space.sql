\set ON_ERROR_STOP on
DO $$ BEGIN
 IF current_database()<>'gem131_test_20261206' THEN RAISE EXCEPTION 'Disposable GEM-131 database required'; END IF;
END $$;
CREATE EXTENSION IF NOT EXISTS pg_freespacemap WITH SCHEMA public;

-- Run after ordinary VACUUM, with the copy idle. FSM estimates are rounded and
-- may lag writes; index values identify wholly unused pages, not leaf density.
-- https://www.postgresql.org/docs/17/pgfreespacemap.html
WITH heap_targets AS MATERIALIZED (
 SELECT c.oid,c.relname AS parent,c.oid::regclass::text AS relation,'heap' AS kind
 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
 WHERE n.nspname='public' AND c.relkind='r'
 UNION ALL
 SELECT c.reltoastrelid,c.relname,c.reltoastrelid::regclass::text,'toast'
 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
 WHERE n.nspname='public' AND c.relkind='r' AND c.reltoastrelid<>0
), targets AS (
 SELECT * FROM heap_targets
 UNION ALL
 SELECT indexrel.oid,heap.parent,indexrel.oid::regclass::text,'btree'
 FROM heap_targets heap JOIN pg_index idx ON idx.indrelid=heap.oid
 JOIN pg_class indexrel ON indexrel.oid=idx.indexrelid
 JOIN pg_am method ON method.oid=indexrel.relam AND method.amname='btree'
), measured AS (
 SELECT target.*,pg_relation_size(target.oid) AS main_fork_bytes,
   CASE WHEN target.kind='btree' THEN free.empty_pages*current_setting('block_size')::bigint
        ELSE free.free_bytes END AS reusable_bytes_estimate
 FROM targets target CROSS JOIN LATERAL (
   SELECT coalesce(sum(avail),0)::bigint AS free_bytes,
     count(*) FILTER(WHERE avail>0) AS empty_pages
   FROM public.pg_freespace(target.oid::regclass)
 ) free
)
SELECT jsonb_build_object(
 'phase','space-map','recordedAtUtc',clock_timestamp(),
 'applicationRelationBytes',(SELECT sum(pg_total_relation_size(relid)) FROM pg_stat_user_tables WHERE schemaname='public'),
 'reusableHeapAndToastBytesEstimate',sum(reusable_bytes_estimate) FILTER(WHERE kind<>'btree'),
 'reusableWholeBtreePageBytesEstimate',sum(reusable_bytes_estimate) FILTER(WHERE kind='btree'),
 'method','FSM estimates after VACUUM; not filesystem free bytes or all index fragmentation',
 'relations',jsonb_agg(jsonb_build_object('relation',relation,'parent',parent,'kind',kind,
   'mainForkBytes',main_fork_bytes,'reusableBytesEstimate',reusable_bytes_estimate) ORDER BY parent,kind,relation)
) FROM measured;
