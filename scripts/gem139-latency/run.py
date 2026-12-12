"""Isolated synthetic comparison of deployed GEM-139 SQL and the working tree."""

import argparse
import hashlib
import json
import os
import re
import statistics
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
QUERY = "engine/src/main/java/com/example/globalnewsenginev1/stories/query/"


def command(args, **kwargs):
    result = subprocess.run(args, text=True, capture_output=True, timeout=120, **kwargs)
    if result.returncode:
        raise RuntimeError(result.stderr or result.stdout)
    return result.stdout.strip()


def baseline(ref, path):
    return command(["git", "-C", str(ROOT), "show", f"{ref}:{path}"])


def fragments(source, fields, directory, java_home):
    directory.mkdir()
    (directory / "RetainedStorySql.java").write_text(source, encoding="utf-8")
    helper = """package com.example.globalnewsenginev1.stories.query;
        public class QueryFragments {
            public static void main(String[] args) throws Exception {
                var field = RetainedStorySql.class.getDeclaredField(args[0]);
                field.setAccessible(true);
                System.out.print(field.get(null));
            }
        }"""
    (directory / "QueryFragments.java").write_text(helper, encoding="utf-8")
    java = lambda name: str(Path(java_home) / "bin" / name) if java_home else name
    command([java("javac"), "-d", str(directory), str(directory / "RetainedStorySql.java"),
             str(directory / "QueryFragments.java")])
    return {field: command([java("java"), "-cp", str(directory),
                           "com.example.globalnewsenginev1.stories.query.QueryFragments", field])
            for field in fields}


def queries(old_source, old, current):
    article = re.search(r'String STORY_ARTICLE_COLUMNS = """(.*?)""";', old_source, re.S)[1]
    parts = re.search(r'String STORY_SELECT = """(.*?)""" \+ STORY_ARTICLE_COLUMNS \+ """(.*?)""" \+ VISIBLE_STORY;', old_source, re.S)
    if parts is None:
        parts = re.search(r'String STORY_COLUMNS = """(.*?)""" \+ STORY_ARTICLE_COLUMNS \+ """(.*?)""";', old_source, re.S)
    columns = parts[1] + article + parts[2].replace(", COUNT(*) OVER() AS filtered_total", "")

    def bind(sql):
        return sql.replace("?", "TIMESTAMPTZ '2026-12-05 13:15Z'", 1).replace(
            "?", "'story-mvp-title-embedding-24h-v1.1.0'", 1)

    old_from = bind(old["FROM"])
    old_map = bind(old.get("SELECTION_FROM", old["MAP_FROM"]))
    detail, selection = bind(current["FROM"]), bind(current["SELECTION_FROM"])
    filters = " AND story.effective_to>=TIMESTAMPTZ '2026-12-11 13:15Z' AND story.effective_from<TIMESTAMPTZ '2026-12-12 13:15Z'"
    order = " ORDER BY story.independent_report_count DESC,story.effective_to DESC,story.public_id ASC"
    def paged(detail_from, selection_from):
        return "WITH selected_page AS (SELECT story.public_id,COUNT(*) OVER() AS filtered_total " + selection_from + filters + order + " LIMIT 100 OFFSET 0) " + columns + ", (SELECT selected_page.filtered_total FROM selected_page WHERE selected_page.public_id=story.public_id) AS filtered_total " + detail_from + " AND story.public_id IN (SELECT public_id FROM selected_page) " + order
    original = (paged(old_from, bind(old["SELECTION_FROM"])) if "SELECTION_FROM" in old else
                columns + ",COUNT(*) OVER() AS filtered_total " + old_from + filters + order + " LIMIT 100 OFFSET 0")
    prepared = paged(bind(current.get("PAGE_FROM", current["FROM"])), selection)
    prefix = "SELECT story.public_id,primary_location.latitude,primary_location.longitude "
    map_filter = filters + " AND primary_location.latitude BETWEEN -90 AND 90 AND primary_location.longitude BETWEEN -180 AND 180 ORDER BY story.public_id"
    return {"list-original": original, "list-prepared": prepared,
            "map-original": prefix + old_map + map_filter,
            "map-prepared": prefix + selection + map_filter}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", default="4ab0206")
    parser.add_argument("--output", type=Path, default=ROOT / "target/gem139-isolated-benchmark.json")
    parser.add_argument("--java-home", default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--cpus", default="0.75")
    parser.add_argument("--memory", default="1g")
    args = parser.parse_args()
    if args.repeats < 1:
        parser.error("--repeats must be positive")
    migration_path = ROOT / "engine/src/main/resources/db/migration/V48_1__cover_story_api_reads.sql"
    migration = migration_path.read_text(encoding="utf-8")
    certificates_path = ROOT / "engine/src/main/resources/db/migration/V48_2__certify_current_story_reads.sql"
    certificates = certificates_path.read_text(encoding="utf-8")
    name = "gem139-latency-" + uuid.uuid4().hex[:8]
    results = {"baseline": args.baseline, "fixture": {"stories": 60000, "articles": 160000,
               "memberships": 133000, "timestamp": "2026-12-12T13:15:00Z"},
               "resources": {"cpus": args.cpus, "memory": args.memory,
                             "shared_buffers": "128MB", "work_mem": "4MB", "parallel_workers": 0},
               "migration": migration_path.name, "stages": {}}
    results["query_source_sha256"] = hashlib.sha256((ROOT / QUERY / "RetainedStorySql.java").read_bytes()).hexdigest()
    results["certificate_migration_sha256"] = hashlib.sha256(certificates_path.read_bytes()).hexdigest()

    def save():
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(results, indent=2), encoding="utf-8")

    def sql(query, read=True):
        prefix = "SET search_path=perf; "
        if read:
            prefix += "BEGIN READ ONLY; SET LOCAL jit=off; SET LOCAL track_io_timing=on; SET LOCAL max_parallel_workers_per_gather=0; SET LOCAL statement_timeout='30s'; "
        return command(["docker", "exec", "-i", name, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "gne", "-d", "gne"], input=prefix + query + ("; ROLLBACK;" if read else ""))

    with tempfile.TemporaryDirectory(prefix="gem139-java-") as temporary:
        temporary = Path(temporary)
        old_sql = baseline(args.baseline, QUERY + "RetainedStorySql.java")
        old_fields = ["FROM", "MAP_FROM"] + (["SELECTION_FROM"] if "SELECTION_FROM" in old_sql else [])
        old = fragments(old_sql, old_fields, temporary / "baseline", args.java_home)
        current_source = (ROOT / QUERY / "RetainedStorySql.java").read_text()
        current_fields = ["FROM", "MAP_FROM", "SELECTION_FROM"] + (["PAGE_FROM"] if "PAGE_FROM" in current_source else [])
        current = fragments(current_source, current_fields, temporary / "current", args.java_home)
        comparisons = queries(baseline(args.baseline, QUERY + "StoryQueryService.java"), old, current)
        fixture_source = baseline(args.baseline, "engine/src/test/java/com/example/globalnewsenginev1/stories/query/StoryQueryServicePostgresIT.java")
        tables = re.findall(r'jdbc.execute\("""\s*(CREATE TABLE.*?)"""\);', fixture_source, re.S)
        ddl = "CREATE SCHEMA perf; SET search_path=perf; CREATE TABLE story_clustering_versions(id BIGINT PRIMARY KEY,version_key VARCHAR(128),status VARCHAR(16));\n" + ";\n".join(table.strip().rstrip(";") for table in tables) + ";\n"
        try:
            command(["docker", "run", "--rm", "-d", "--name", name, "--memory", args.memory,
                     "--cpus", args.cpus, "-e", "POSTGRES_USER=gne", "-e", "POSTGRES_PASSWORD=gne",
                     "-e", "POSTGRES_DB=gne", "pgvector/pgvector:pg17", "-c", "shared_buffers=128MB",
                     "-c", "work_mem=4MB", "-c", "max_parallel_workers_per_gather=0"])
            for attempt in range(60):
                ready = subprocess.run(["docker", "exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "gne", "-d", "gne"], capture_output=True)
                if ready.returncode == 0:
                    break
                if attempt == 59:
                    raise RuntimeError("Isolated PostgreSQL did not become ready")
                time.sleep(0.5)
            sql(ddl + (HERE / "fixture.sql").read_text(), read=False)
            started = time.perf_counter()
            sql("CREATE TABLE story_projection_dirty_sources(source_key TEXT PRIMARY KEY,article_id BIGINT);"
                + certificates + "; ANALYZE;", read=False)
            results["certificate_migration"] = certificates_path.name
            results["certificate_build_seconds"] = time.perf_counter() - started
            for stage in ["before", "indexed", "churned"]:
                if stage == "indexed":
                    started = time.perf_counter()
                    sql(migration, read=False)
                    results["index_build_seconds"] = time.perf_counter() - started
                    names = re.findall(r'CREATE\s+INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)', migration, re.I)
                    literals = ",".join("'" + index + "'" for index in names)
                    results["index_sizes"] = json.loads(sql("SELECT json_agg(x) FROM (SELECT indexrelname, pg_relation_size(indexrelid) bytes FROM pg_stat_user_indexes WHERE schemaname='perf' AND indexrelname IN (" + literals + "))x"))
                if stage == "churned":
                    sql("UPDATE articles SET domain=domain WHERE id%160=0; UPDATE story_memberships SET assignment_reason=assignment_reason WHERE article_id%133=0;", read=False)
                rows = []
                for label, query in comparisons.items():
                    plans = [json.loads(sql("EXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) " + query))[0]
                             for _ in range(args.repeats)]
                    digest = sql("SELECT md5(COALESCE(jsonb_agg(to_jsonb(x)),'[]'::jsonb)::text) FROM (" + query + ")x")
                    row = {"query": label, "digest": digest, "execution_ms": statistics.median(
                        plan["Execution Time"] for plan in plans), "plans": plans}
                    rows.append(row)
                    print(json.dumps({"stage": stage, **{key: value for key, value in row.items() if key != "plans"}}), flush=True)
                assert rows[0]["digest"] == rows[1]["digest"], "List results changed"
                assert rows[2]["digest"] == rows[3]["digest"], "Map results changed"
                results["stages"][stage] = rows
                save()
            results["result"] = "passed"
            save()
        finally:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True)
    print(f"Full plans and equality evidence: {args.output}")


if __name__ == "__main__":
    main()
