"""Emit storage-replay SQL for the disposable GEM-131 database (never execute it here).

Usage: python cohort.py seed > seed.sql
       python cohort.py index-seed > seed-indexes.sql  # upgrade an existing seed
       python cohort.py append 1 > day-1.sql

The seed is a full 2026-12-02 source-day, not a row sample. Appended cohorts
preserve real payload/vector bytes and field widths, but remap identities.
Each synthetic watermark covers the whole available seven-day public input
corpus, not only the new source-day. New-day published frozen provenance is
preferred over deferred replacements so cloned assignment/pair references stay
valid. The metadata cadence is 288 publication states/day at five-minute
spacing. A full member snapshot is stored once daily; the other 287 publications
are compact exact-ID archives. Every seeded pair evaluation is retained in its
original snapshot group under additional synthetic evidence-only snapshot/run
anchors (no publication commits). Those anchors contain only the frozen members
needed by their pair foreign keys. This is a storage/GC replay, not a real
publication execution or a provider/parser/clustering throughput measurement.
"""
import argparse
from datetime import date

DATABASE = "gem131_test_20261206"
SOURCE_DAY = date(2026, 12, 2)


def guard():
    return rf"""\set ON_ERROR_STOP on
DO $$ BEGIN
 IF current_database() <> '{DATABASE}' THEN RAISE EXCEPTION 'Disposable GEM-131 database required'; END IF;
END $$;
"""


def seed_indexes():
    return guard() + """
BEGIN;
DO $$ DECLARE source record;
BEGIN
 IF to_regclass('gem131_seed.articles') IS NULL THEN RAISE EXCEPTION 'Seed first'; END IF;
 FOR source IN
   SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
   WHERE n.nspname='gem131_seed' AND c.relkind='r'
     AND EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid=c.oid
                 AND a.attname='id' AND NOT a.attisdropped)
 LOOP
   EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS %I ON gem131_seed.%I(id)',
                  'idx_seed_'||source.relname||'_id',source.relname);
 END LOOP;
END $$;
CREATE INDEX IF NOT EXISTS idx_seed_articles_first_seen ON gem131_seed.articles(first_seen_at,id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_seed_frozen_ref ON gem131_seed.frozen_inputs(article_ref);
CREATE INDEX IF NOT EXISTS idx_seed_frozen_article ON gem131_seed.frozen_inputs(article_id);
CREATE INDEX IF NOT EXISTS idx_seed_inputs_article ON gem131_seed.story_article_inputs(article_id);
CREATE INDEX IF NOT EXISTS idx_seed_inputs_artifact ON gem131_seed.story_article_inputs(embedding_artifact_id);
CREATE INDEX IF NOT EXISTS idx_seed_memberships_story ON gem131_seed.story_memberships(story_id,article_ref);
CREATE INDEX IF NOT EXISTS idx_seed_memberships_article ON gem131_seed.story_memberships(article_id);
CREATE INDEX IF NOT EXISTS idx_seed_assignments_input ON gem131_seed.story_assignment_decisions(article_input_id);
CREATE INDEX IF NOT EXISTS idx_seed_gkg_article_time ON gem131_seed.gdelt_gkg(article_id,source_timestamp,id);
DO $$ DECLARE source record;
BEGIN
 FOR source IN SELECT relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
   WHERE n.nspname='gem131_seed' AND c.relkind='r'
 LOOP EXECUTE format('ANALYZE gem131_seed.%I',source.relname); END LOOP;
END $$;
COMMIT;
SELECT 'seed_indexes_ready',count(*) FROM pg_indexes WHERE schemaname='gem131_seed';
"""


def seed():
    start = SOURCE_DAY.isoformat()
    end = date(2026, 12, 3).isoformat()
    statements = [guard(), "BEGIN; SET LOCAL TIME ZONE 'UTC'; CREATE SCHEMA gem131_seed;",
                  "CREATE TABLE gem131_seed.config(source_day date, version_id bigint);",
                  f"INSERT INTO gem131_seed.config VALUES ('{start}',4);"]
    def capture(table, condition="TRUE", suffix=""):
        statements.append(f"CREATE TABLE gem131_seed.{table} AS SELECT * FROM public.{table} WHERE {condition} {suffix};")
    span = f"source_timestamp >= TIMESTAMPTZ '{start}' AND source_timestamp < TIMESTAMPTZ '{end}'"
    capture("articles", f"first_seen_at >= TIMESTAMPTZ '{start}' AND first_seen_at < TIMESTAMPTZ '{end}'")
    statements.append("DO $$ BEGIN IF (SELECT count(*) FROM gem131_seed.articles)<50000 THEN RAISE EXCEPTION 'Full seed day is unavailable; do not silently downsample'; END IF; END $$;")
    capture("story_article_inputs", "article_id IN (SELECT id FROM gem131_seed.articles) AND clustering_version_id=4")
    capture("story_memberships", "article_id IN (SELECT id FROM gem131_seed.articles) AND clustering_version_id=4 AND current_marker=1 AND story_id IN (SELECT id FROM stories WHERE state<>'SUPERSEDED')")
    capture("story_assignment_decisions", "id IN (SELECT decision_id FROM gem131_seed.story_memberships)")
    statements.append("""CREATE TABLE gem131_seed.frozen_inputs AS
 SELECT DISTINCT ON (input.article_ref) input.* FROM gem131_seed.story_article_inputs input
 LEFT JOIN gem131_seed.story_assignment_decisions decision ON decision.article_input_id=input.id
 ORDER BY input.article_ref,(decision.id IS NOT NULL) DESC,(input.current_marker=1) DESC,input.id DESC;""")
    capture("story_pair_decisions", "clustering_version_id=4 AND left_article_input_id IN (SELECT id FROM gem131_seed.frozen_inputs) AND right_article_input_id IN (SELECT id FROM gem131_seed.frozen_inputs)")
    capture("story_embedding_artifacts", "id IN (SELECT embedding_artifact_id FROM gem131_seed.story_article_inputs)")
    capture("story_embedding_attempts", "embedding_artifact_id IN (SELECT id FROM gem131_seed.story_embedding_artifacts)")
    capture("stories", "id IN (SELECT story_id FROM gem131_seed.story_memberships)")
    for table in ("story_snapshots", "story_processing_runs", "story_publish_commits"):
        capture(table, "clustering_version_id=4", "ORDER BY id DESC LIMIT 1")
    # Audit evidence is a valid, finite representative chain for the generated groups.
    statements.append("""CREATE TABLE gem131_seed.story_state_changes AS
 SELECT DISTINCT ON (story_id) * FROM public.story_state_changes
 WHERE story_id IN (SELECT id FROM gem131_seed.stories) ORDER BY story_id,id DESC;
 CREATE TABLE gem131_seed.story_lineage AS
 SELECT DISTINCT ON (predecessor_story_id,successor_story_id,reason) * FROM public.story_lineage
 WHERE predecessor_story_id IN (SELECT id FROM gem131_seed.stories)
   AND successor_story_id IN (SELECT id FROM gem131_seed.stories)
 ORDER BY predecessor_story_id,successor_story_id,reason,id DESC;""")
    for table in ("gdelt_events", "gdelt_mentions", "gdelt_gkg", "gdelt_event_payloads",
                  "gdelt_mention_payloads", "gdelt_gkg_payloads", "gdelt_processing_errors", "article_extraction_errors"):
        capture(table, span)
    capture("gdelt_import_files", span)
    statements.append("""CREATE FUNCTION gem131_seed.hash(value text, cohort bigint) RETURNS text
 LANGUAGE sql IMMUTABLE STRICT AS $$ SELECT encode(sha256(convert_to(cohort::text||':'||value,'UTF8')),'hex') $$;
 CREATE FUNCTION gem131_seed.uuid(value uuid, cohort bigint) RETURNS uuid
 LANGUAGE sql IMMUTABLE STRICT AS $$ SELECT md5(cohort::text||':'||value::text)::uuid $$;
 -- Build timestamp overrides only; large unchanged bytea/text values never round-trip through JSON.
 CREATE FUNCTION gem131_seed.copy_rows(table_name text, overrides text, delta interval, extra_from text DEFAULT '')
 RETURNS bigint LANGUAGE plpgsql AS $$
 DECLARE timestamps text; affected bigint;
 BEGIN
   SELECT string_agg(format('%L, seed.%I + %L::interval',a.attname,a.attname,delta),', ')
   INTO timestamps FROM pg_attribute a
   WHERE a.attrelid=format('gem131_seed.%I',table_name)::regclass AND a.attnum>0 AND NOT a.attisdropped
     AND a.atttypid IN ('timestamptz'::regtype,'timestamp'::regtype);
   -- OFFSET 0 prevents composite expansion from recalculating the row once per column.
   EXECUTE format('INSERT INTO public.%I SELECT (generated.row).* FROM gem131_seed.%I seed %s CROSS JOIN LATERAL (SELECT jsonb_populate_record(seed, jsonb_build_object(%s) || (%s)) AS row OFFSET 0) generated',
       table_name,table_name,extra_from,coalesce(timestamps,''),overrides);
   GET DIAGNOSTICS affected=ROW_COUNT; RETURN affected;
 END $$;
 COMMIT;
 SELECT 'seed_articles',count(*) FROM gem131_seed.articles;
 SELECT 'seed_inputs',count(*) FROM gem131_seed.story_article_inputs;
 SELECT 'seed_embeddings',count(*) FROM gem131_seed.story_embedding_artifacts;
 SELECT 'seed_current_members',count(*) FROM gem131_seed.story_memberships;
 SELECT 'seed_frozen_inputs',count(*) FROM gem131_seed.frozen_inputs;
 SELECT 'seed_bytes_excluded_from_application',sum(pg_total_relation_size(relid))
 FROM pg_stat_user_tables WHERE schemaname='gem131_seed';""")
    return "\n".join(statements) + "\n" + seed_indexes()


def append(cohort):
    if not 1 <= cohort <= 60:
        raise ValueError("cohort must be 1..60")
    # First appended source-day is Dec05, then advance one source-day per cohort.
    delta_days = cohort + 2
    offset = 1_000_000_000_000 + cohort * 1_000_000_000
    day = f"(TIMESTAMPTZ '2026-12-02' + INTERVAL '{delta_days} days')"
    tail = f"({day} + INTERVAL '1 day' - INTERVAL '1 millisecond')"
    ts_slot = f"({day} + slot.n * INTERVAL '5 minutes' - INTERVAL '1 millisecond')"
    sid = f"({offset}+slot.n*1000000+seed.id)"
    last_run = f"({offset}+288000000+(SELECT id FROM gem131_seed.story_processing_runs))"
    last_snapshot = f"({offset}+288000000+(SELECT id FROM gem131_seed.story_snapshots))"
    evidence_origin = """CROSS JOIN (
 SELECT snapshot_id,count(DISTINCT input_id) member_count FROM (
   SELECT snapshot_id,left_article_input_id input_id FROM gem131_seed.story_pair_decisions
   UNION ALL SELECT snapshot_id,right_article_input_id FROM gem131_seed.story_pair_decisions
 ) endpoints GROUP BY snapshot_id) origin"""
    evidence_id = f"({offset}+500000000+origin.snapshot_id)"
    pair_parent_id = f"({offset}+500000000+seed.snapshot_id)"
    h = lambda value: f"gem131_seed.hash({value},{cohort})"
    u = lambda value: f"gem131_seed.uuid({value},{cohort})"
    statements = [guard(), "BEGIN; SET LOCAL TIME ZONE 'UTC';", "DO $$ BEGIN IF to_regclass('gem131_seed.articles') IS NULL THEN RAISE EXCEPTION 'Seed first'; END IF; IF to_regclass('gem131_seed.idx_seed_memberships_story') IS NULL THEN RAISE EXCEPTION 'Run index-seed before append'; END IF; IF EXISTS (SELECT 1 FROM gem131_seed.story_pair_decisions WHERE snapshot_id<1 OR snapshot_id>=99000000) THEN RAISE EXCEPTION 'Seed snapshot IDs exceed the disjoint evidence range'; END IF; END $$;"]
    def copy(table, pairs, extra=""):
        expression = "jsonb_build_object(" + ",".join(f"'{key}',{value}" for key,value in pairs.items()) + ")"
        # Dollar quoting is SQL text only; no shell interpolation is used.
        statements.append(f"SELECT '{table}',gem131_seed.copy_rows('{table}',$expr${expression}$expr$,INTERVAL '{delta_days} days',$from${extra}$from$);")
    copy("articles", {"id":f"seed.id+{offset}","url_hash":h("seed.url_hash"),"canonical_url":f"seed.canonical_url||'#gem131-{cohort}'"})
    copy("gdelt_import_files", {"id":f"seed.id+{offset}","source_file":f"'gem131-{cohort}-'||seed.source_file"})
    for table in ("gdelt_event_payloads","gdelt_mention_payloads","gdelt_gkg_payloads","gdelt_events","gdelt_mentions","gdelt_gkg","gdelt_processing_errors","article_extraction_errors"):
        overrides={"id":f"seed.id+{offset}"}
        if table != "article_extraction_errors":
            overrides.update(import_file_id=f"seed.import_file_id+{offset}",source_file=f"'gem131-{cohort}-'||seed.source_file")
        if table in ("gdelt_events","gdelt_mentions","gdelt_gkg"):
            overrides["article_id"]=f"CASE WHEN seed.article_id IN (SELECT id FROM gem131_seed.articles) THEN seed.article_id+{offset} ELSE NULL END"
        if table in ("gdelt_events","gdelt_mentions"):
            overrides["global_event_id"]=f"seed.global_event_id+{offset}"
        if table == "gdelt_gkg": overrides["gkg_record_id"]=f"'gem131-{cohort}-'||seed.gkg_record_id"
        if table == "gdelt_processing_errors": overrides["source_row_id"]=f"seed.source_row_id+{offset}"
        if table == "article_extraction_errors": overrides["source_id"]=f"seed.source_id+{offset}"
        copy(table,overrides)
    copy("story_embedding_artifacts", {"id":f"seed.id+{offset}","title_input_hash":h("seed.title_input_hash")})
    copy("story_embedding_attempts", {"id":f"seed.id+{offset}","embedding_artifact_id":f"seed.embedding_artifact_id+{offset}"})
    copy("story_article_inputs", {"id":f"seed.id+{offset}","article_id":f"seed.article_id+{offset}","article_ref":h("seed.article_ref"),"article_input_fingerprint":h("seed.article_input_fingerprint"),"title_input_hash":h("seed.title_input_hash"),"embedding_artifact_id":f"seed.embedding_artifact_id+{offset}"})
    # Freeze all available public inputs once into a reusable workset; individual
    # watermarks still apply their own exact first-seen/effective-time bounds.
    statements.append(f"""CREATE TEMP TABLE replay_required_inputs ON COMMIT DROP AS
 SELECT article_input_id+{offset} id FROM gem131_seed.story_assignment_decisions
 UNION SELECT left_article_input_id+{offset} FROM gem131_seed.story_pair_decisions
 UNION SELECT right_article_input_id+{offset} FROM gem131_seed.story_pair_decisions;
 CREATE UNIQUE INDEX ON replay_required_inputs(id);
 CREATE TEMP TABLE replay_corpus ON COMMIT DROP AS
 WITH preferred AS MATERIALIZED (
   SELECT id+{offset} id,{h('article_ref')} article_ref FROM gem131_seed.frozen_inputs
 )
 SELECT input.id,input.clustering_version_id,input.article_ref,input.article_input_fingerprint,
   input.normalized_title,input.effective_at,input.article_id,article.first_seen_at,
   CASE WHEN input.embedding_status='READY' AND artifact.status='READY' THEN artifact.id END embedding_artifact_id,
   CASE WHEN input.embedding_status='READY' AND artifact.status='READY' THEN artifact.vector_hash END vector_hash,
   (EXISTS (SELECT 1 FROM public.story_memberships membership
      WHERE membership.clustering_version_id=input.clustering_version_id
        AND membership.article_ref=input.article_ref AND membership.current_marker=1)
    OR EXISTS (SELECT 1 FROM replay_required_inputs required WHERE required.id=input.id)) published_provenance
 FROM public.story_article_inputs input JOIN public.articles article ON article.id=input.article_id
 LEFT JOIN public.story_embedding_artifacts artifact ON artifact.id=input.embedding_artifact_id
 WHERE input.clustering_version_id=4 AND input.input_disposition='INCLUDE'
   AND ((input.current_marker=1 AND NOT EXISTS (SELECT 1 FROM preferred WHERE preferred.article_ref=input.article_ref))
        OR input.id IN (SELECT id FROM preferred))
   AND article.first_seen_at>={day}-INTERVAL '7 days' AND article.first_seen_at<={tail};
 CREATE UNIQUE INDEX ON replay_corpus(article_ref);
 CREATE INDEX ON replay_corpus(first_seen_at,article_id);
 ANALYZE replay_corpus;
 CREATE TEMP TABLE replay_slot_counts ON COMMIT DROP AS
 SELECT slot.n slot_no,{ts_slot} watermark,(SELECT count(*) FROM replay_corpus corpus
   WHERE corpus.first_seen_at>={ts_slot}-INTERVAL '7 days' AND corpus.first_seen_at<={ts_slot}
     AND (corpus.effective_at<={ts_slot} OR corpus.published_provenance)) read_count
 FROM generate_series(1,288) slot(n);
 -- One finite, logged replay workset survives the append transaction for Java
 -- archive preparation. Replacing it and its cohort marker is atomic.
 CREATE TABLE IF NOT EXISTS gem131_seed.replay_corpus (
   article_id bigint PRIMARY KEY,first_seen_epoch_us bigint NOT NULL,
   effective_epoch_us bigint NOT NULL,published_provenance boolean NOT NULL);
 CREATE TABLE IF NOT EXISTS gem131_seed.replay_corpus_marker (
   singleton smallint PRIMARY KEY CHECK(singleton=1),cohort integer NOT NULL);
 TRUNCATE gem131_seed.replay_corpus,gem131_seed.replay_corpus_marker;
 INSERT INTO gem131_seed.replay_corpus
 SELECT article_id,(extract(epoch FROM first_seen_at)*1000000)::bigint,
   (extract(epoch FROM effective_at)*1000000)::bigint,published_provenance
 FROM pg_temp.replay_corpus;
 INSERT INTO gem131_seed.replay_corpus_marker VALUES(1,{cohort});""")
    copy("story_snapshots", {"id":sid,"snapshot_key":h("seed.snapshot_key||':'||slot.n"),"snapshot_input_hash":h("seed.snapshot_input_hash||':'||slot.n"),"created_at":ts_slot,"snapshot_watermark":ts_slot},"CROSS JOIN generate_series(1,288) slot(n)")
    # Preserve every source pair's snapshot grouping without adding fake public
    # publications or deduplicating repeated evidence. Use a disjoint ID range.
    copy("story_snapshots", {"id":evidence_id,"snapshot_key":h("seed.snapshot_key||':evidence:'||origin.snapshot_id"),"snapshot_input_hash":h("seed.snapshot_input_hash||':evidence:'||origin.snapshot_id"),"created_at":tail,"snapshot_watermark":tail},evidence_origin)
    statements.append(f"""INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
 SELECT {offset}+500000000+endpoint.snapshot_id,input.clustering_version_id,input.id+{offset},
   {h('input.article_ref')},{h('input.article_input_fingerprint')},endpoint.artifact_id+{offset},
   endpoint.vector_hash,input.normalized_title
 FROM (
   SELECT snapshot_id,left_article_input_id input_id,left_embedding_artifact_id artifact_id,left_vector_hash vector_hash
   FROM gem131_seed.story_pair_decisions
   UNION
   SELECT snapshot_id,right_article_input_id,right_embedding_artifact_id,right_vector_hash
   FROM gem131_seed.story_pair_decisions
 ) endpoint JOIN gem131_seed.story_article_inputs input ON input.id=endpoint.input_id;""")
    statements.append(f"""INSERT INTO story_snapshot_members(snapshot_id,clustering_version_id,article_input_id,article_ref,article_input_fingerprint,embedding_artifact_id,vector_hash,normalized_title)
 SELECT {last_snapshot},corpus.clustering_version_id,corpus.id,corpus.article_ref,corpus.article_input_fingerprint,
   CASE WHEN corpus.effective_at<={tail} THEN corpus.embedding_artifact_id END,
   CASE WHEN corpus.effective_at<={tail} THEN corpus.vector_hash END,corpus.normalized_title
 FROM replay_corpus corpus
 WHERE corpus.first_seen_at>={tail}-INTERVAL '7 days' AND corpus.first_seen_at<={tail}
   AND (corpus.effective_at<={tail} OR corpus.published_provenance);""")
    copy("story_processing_runs", {"id":sid,"snapshot_id":f"{offset}+slot.n*1000000+(SELECT id FROM gem131_seed.story_snapshots)","run_key":h("seed.run_key||':'||slot.n"),"fencing_token":f"{offset}+slot.n","retry_of_run_id":"NULL","status":"'SUCCEEDED'","run_mode":"'INCREMENTAL'","started_at":ts_slot,"completed_at":ts_slot,"read_article_count":"(SELECT counted.read_count FROM replay_slot_counts counted WHERE counted.slot_no=slot.n)","changed_article_count":"(SELECT count(*) FROM gem131_seed.story_memberships)","failed_article_count":"0"},"CROSS JOIN generate_series(1,288) slot(n)")
    # These are parent rows for immutable evidence only. Keep their fences below
    # the day's 288 synthetic publication fences so the next normal claim remains valid.
    copy("story_processing_runs", {"id":evidence_id,"snapshot_id":evidence_id,"run_key":h("seed.run_key||':evidence:'||origin.snapshot_id"),"fencing_token":f"{offset}-100000000+origin.snapshot_id","retry_of_run_id":"NULL","status":"'SUCCEEDED'","run_mode":"'INCREMENTAL'","started_at":tail,"completed_at":tail,"read_article_count":"origin.member_count","changed_article_count":"0","skipped_article_count":"0","failed_article_count":"0","candidate_count":"0"},evidence_origin)
    copy("stories", {"id":u("seed.id"),"public_id":u("seed.public_id"),"identity_anchor_article_ref":h("chosen.ref"),"representative_article_ref":h("chosen.ref"),"created_by_run_id":last_run,"last_changed_by_run_id":last_run,"created_at":tail,"updated_at":tail,"representative_article_id":f"chosen.article_id+{offset}","representative_canonical_url":f"chosen.canonical_url||'#gem131-{cohort}'","representative_domain":"chosen.domain","representative_title":"(SELECT page_title FROM gem131_seed.gdelt_gkg g WHERE g.article_id=chosen.article_id AND page_title IS NOT NULL AND trim(page_title)<>'' ORDER BY source_timestamp,id LIMIT 1)","representative_published_at":f"(SELECT page_precise_pub_timestamp+INTERVAL '{delta_days} days' FROM gem131_seed.gdelt_gkg g WHERE g.article_id=chosen.article_id AND page_precise_pub_timestamp IS NOT NULL ORDER BY source_timestamp,id LIMIT 1)","representative_main_image_url":"(SELECT main_image_url FROM gem131_seed.gdelt_gkg g WHERE g.article_id=chosen.article_id AND main_image_url IS NOT NULL ORDER BY source_timestamp,id LIMIT 1)","representative_first_seen_at":f"chosen.first_seen_at+INTERVAL '{delta_days} days'","member_count":"chosen.n","source_count":"chosen.sources","independent_report_count":"chosen.reports"},"""CROSS JOIN LATERAL (
 SELECT min(member.article_ref) ref,(array_agg(article.id ORDER BY member.article_ref))[1] article_id,
 (array_agg(article.canonical_url ORDER BY member.article_ref))[1] canonical_url,
 (array_agg(article.domain ORDER BY member.article_ref))[1] domain,
 (array_agg(article.first_seen_at ORDER BY member.article_ref))[1] first_seen_at,
 count(*)::integer n,count(DISTINCT article.domain)::integer sources,count(DISTINCT input.title_input_hash)::integer reports
 FROM gem131_seed.story_memberships member JOIN gem131_seed.articles article ON article.id=member.article_id
 JOIN gem131_seed.frozen_inputs input ON input.article_ref=member.article_ref
 WHERE member.story_id=seed.id) chosen""")
    copy("story_assignment_decisions", {"id":f"seed.id+{offset}","decision_hash":h("seed.decision_hash"),"run_id":last_run,"snapshot_id":last_snapshot,"article_input_id":f"seed.article_input_id+{offset}","article_ref":h("seed.article_ref"),"article_input_fingerprint":h("seed.article_input_fingerprint"),"previous_story_id":"NULL","resulting_story_id":u("seed.resulting_story_id"),"best_comparison_article_ref":h("seed.best_comparison_article_ref")})
    copy("story_memberships", {"id":f"seed.id+{offset}","story_id":u("seed.story_id"),"article_id":f"seed.article_id+{offset}","article_ref":h("seed.article_ref"),"article_input_fingerprint":h("seed.article_input_fingerprint"),"valid_from_run_id":last_run,"valid_to_run_id":"NULL","ended_at":"NULL","decision_id":f"seed.decision_id+{offset}"})
    pair={"id":f"seed.id+{offset}","decision_hash":h("seed.decision_hash"),"run_id":pair_parent_id,"snapshot_id":pair_parent_id}
    # SHA remapping changes lexical order. Swap the complete endpoints together,
    # including vector identity/hash and temporal provenance, never only the refs.
    left_first=f"{h('seed.left_article_ref')} < {h('seed.right_article_ref')}"
    for side,other in (("left","right"),("right","left")):
        for field in ("article_input_id","embedding_artifact_id","article_ref",
                      "article_input_fingerprint","title_input_hash","vector_hash",
                      "effective_at","effective_at_source"):
            value=f"(CASE WHEN {left_first} THEN seed.{side}_{field} ELSE seed.{other}_{field} END)"
            if field in ("article_input_id","embedding_artifact_id"): value+=f"+{offset}"
            elif field in ("article_ref","article_input_fingerprint","title_input_hash"): value=h(value)
            elif field=="effective_at": value+=f"+INTERVAL '{delta_days} days'"
            pair[f"{side}_{field}"]=value
    # Preserve every original evaluation; its original snapshot group has a
    # separate evidence parent, so per-snapshot pair uniqueness remains valid.
    copy("story_pair_decisions",pair)
    copy("story_state_changes",{"id":f"seed.id+{offset}","story_id":u("seed.story_id"),"run_id":last_run})
    copy("story_lineage",{"id":f"seed.id+{offset}","predecessor_story_id":u("seed.predecessor_story_id"),"successor_story_id":u("seed.successor_story_id"),"run_id":last_run})
    copy("story_publish_commits", {"id":sid,"snapshot_id":f"{offset}+slot.n*1000000+(SELECT id FROM gem131_seed.story_snapshots)","run_id":f"{offset}+slot.n*1000000+(SELECT id FROM gem131_seed.story_processing_runs)","fencing_token":f"{offset}+slot.n","publish_key":h("seed.publish_key||':'||slot.n"),"published_at":ts_slot},"CROSS JOIN generate_series(1,288) slot(n)")
    statements.append(f"""-- Exact delta archives are prepared by cohort-ready from the finite logged
 -- workset; SQL read_article_count remains the independent cardinality oracle.
 -- Explicit fixture IDs must not make subsequent real application writes sort before them.
 DO $advance$ DECLARE item record; sequence_name text; largest bigint; current_value bigint;
 BEGIN
   FOR item IN SELECT c.relname,a.attname FROM pg_class c
     JOIN pg_namespace n ON n.oid=c.relnamespace
     JOIN pg_attribute a ON a.attrelid=c.oid
     WHERE n.nspname='public' AND c.relkind='r' AND a.attname='id' AND NOT a.attisdropped
   LOOP
     sequence_name:=pg_get_serial_sequence(format('public.%I',item.relname),item.attname);
     IF sequence_name IS NOT NULL THEN
       EXECUTE format('SELECT max(%I) FROM public.%I',item.attname,item.relname) INTO largest;
       IF largest IS NOT NULL THEN
         EXECUTE format('SELECT last_value FROM %s',sequence_name) INTO current_value;
         PERFORM setval(sequence_name::regclass,greatest(largest,current_value),true);
       END IF;
     END IF;
   END LOOP;
 END $advance$;
 -- Fencing has no separate version counter: claimRun derives MAX(fencing_token)+1
 -- under the version advisory lock. The 288 inserted run fences already advance it.
 COMMIT;
 SELECT 'cohort',{cohort},count(*),pg_total_relation_size('articles') FROM articles WHERE id>{offset} AND id<{offset+1_000_000_000};
 -- cohort-ready writes exact delta archives, then calls the unchanged SnapshotArticleSets.prepareBatch.
""")
    return "\n".join(statements)


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=("seed","index-seed","append"))
    parser.add_argument("cohort",type=int,nargs="?")
    args=parser.parse_args()
    if args.action=="append" and args.cohort is None: parser.error("append requires a cohort number")
    print(seed() if args.action=="seed" else seed_indexes() if args.action=="index-seed" else append(args.cohort))
