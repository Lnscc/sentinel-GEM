"""Isolated synthetic comparison of deployed GEM-139 SQL and the working tree."""

import argparse
import hashlib
import json
import math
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


def service_paths(source, available):
    """Resolve the actual blank-query paths, not similarly named unused constants."""
    if "selectionFrom(criteria, RetainedStorySql.MAP_FROM)" in source:
        map_field = "SELECTION_FROM"
    elif "this.mapFrom = postgres ? RetainedStorySql.MAP_FROM" in source or "+ RetainedStorySql.MAP_FROM" in source:
        map_field = "MAP_FROM"
    else:
        raise ValueError("Unrecognized mapPositions SQL path; inspect the current service before benchmarking")
    if "this.countriesSql = countriesSql(storyFrom)" in source:
        countries_field = "FROM"
    elif re.search(r'STORY_COUNTRIES\s*=.*?RetainedStorySql\.SELECTION_FROM', source, re.S):
        countries_field = "SELECTION_FROM"
    elif "STORY_COUNTRIES" in source and "SELECTION_FROM" not in available:
        countries_field = "FROM"
    else:
        raise ValueError("Unrecognized countries SQL path; inspect the current service before benchmarking")
    selection_field = "SELECTION_FROM" if "selectionFrom(criteria, VISIBLE_STORY)" in source else "FROM"
    return {"map": map_field, "countries": countries_field, "selection": selection_field,
            "page": "PAGE_FROM" if "PAGE_FROM" in available else "FROM", "search": "FROM"}


def search_filter(source):
    match = re.search(r'filters\.append\("""\s*(AND \(LOWER\(COALESCE\(story\.representative_title.*?)"""\.formatted\(patternParameter\)\);', source, re.S)
    if not match:
        raise ValueError("Unrecognized nonblank text-search predicate")
    predicate = match[1].replace("\\\\", "\\").replace("%1$s", "'%berlin%'")
    if predicate.count("'%berlin%'") != 5:
        raise ValueError("Expected the service's five searchable fields")
    return predicate


def queries(old_source, old, current, current_source=None, extended=False):
    article = re.search(r'String STORY_ARTICLE_COLUMNS = """(.*?)""";', old_source, re.S)[1]
    parts = re.search(r'String STORY_SELECT = """(.*?)""" \+ STORY_ARTICLE_COLUMNS \+ """(.*?)""" \+ VISIBLE_STORY;', old_source, re.S)
    if parts is None:
        parts = re.search(r'String STORY_COLUMNS = """(.*?)""" \+ STORY_ARTICLE_COLUMNS \+ """(.*?)""";', old_source, re.S)
    columns = parts[1] + article + parts[2].replace(", COUNT(*) OVER() AS filtered_total", "")

    def bind(sql):
        return sql.replace("?", "TIMESTAMPTZ '2026-12-05 13:15Z'", 1).replace(
            "?", "'story-mvp-title-embedding-24h-v1.1.0'", 1)

    old_from = bind(old["FROM"])
    old_paths = service_paths(old_source, old) if extended else None
    current_paths = service_paths(current_source, current) if extended else None
    old_map = bind(old[old_paths["map"]] if extended else old.get("SELECTION_FROM", old["MAP_FROM"]))
    detail, selection = bind(current["FROM"]), bind(current["SELECTION_FROM"])
    filters = " AND story.effective_to>=TIMESTAMPTZ '2026-12-11 13:15Z' AND story.effective_from<TIMESTAMPTZ '2026-12-12 13:15Z'"
    order = " ORDER BY story.independent_report_count DESC,story.effective_to DESC,story.public_id ASC"
    def paged(detail_from, selection_from, where=filters):
        return "WITH selected_page AS (SELECT story.public_id,COUNT(*) OVER() AS filtered_total " + selection_from + where + order + " LIMIT 100 OFFSET 0) " + columns + ", (SELECT selected_page.filtered_total FROM selected_page WHERE selected_page.public_id=story.public_id) AS filtered_total " + detail_from + " AND story.public_id IN (SELECT public_id FROM selected_page) " + order
    original = (paged(old_from, bind(old["SELECTION_FROM"])) if "SELECTION_FROM" in old else
                columns + ",COUNT(*) OVER() AS filtered_total " + old_from + filters + order + " LIMIT 100 OFFSET 0")
    prepared = paged(bind(current.get("PAGE_FROM", current["FROM"])), selection)
    prefix = "SELECT story.public_id,primary_location.latitude,primary_location.longitude "
    map_filter = filters + " AND primary_location.latitude BETWEEN -90 AND 90 AND primary_location.longitude BETWEEN -180 AND 180 ORDER BY story.public_id"
    comparisons = {"list-original": original, "list-prepared": prepared,
                   "map-original": prefix + old_map + map_filter,
                   "map-prepared": prefix + bind(current["MAP_FROM"]) + map_filter}
    if extended:
        comparisons["list-original"] = paged(bind(old[old_paths["page"]]), bind(old[old_paths["selection"]])) if "SELECTION_FROM" in old else original
        comparisons["list-prepared"] = paged(bind(current[current_paths["page"]]), bind(current[current_paths["selection"]]))
        country_filter = filters + " AND primary_location.country_code = 'GM'"
        comparisons["country-gm-original"] = (paged(bind(old[old_paths["page"]]), bind(old[old_paths["selection"]]), country_filter)
            if "SELECTION_FROM" in old else columns + ",COUNT(*) OVER() AS filtered_total " + old_from + country_filter + order + " LIMIT 100 OFFSET 0")
        comparisons["country-gm-prepared"] = paged(bind(current[current_paths["page"]]), bind(current[current_paths["selection"]]), country_filter)
        for variant, fragments_by_name, paths, service in [("original", old, old_paths, old_source), ("prepared", current, current_paths, current_source)]:
            comparisons["countries-" + variant] = ("SELECT DISTINCT primary_location.country_code " + bind(fragments_by_name[paths["countries"]])
                + " AND primary_location.country_code IS NOT NULL AND TRIM(primary_location.country_code) <> '' ORDER BY primary_location.country_code")
            comparisons["search-berlin-" + variant] = (columns + ",COUNT(*) OVER() AS filtered_total "
                + bind(fragments_by_name["FROM"]) + filters + " " + search_filter(service) + order + " LIMIT 100 OFFSET 0")
        if any("?" in query for query in comparisons.values()):
            raise ValueError("Unbound SQL parameter remains in the extended matrix")
    return comparisons


def sample_summary(samples):
    values = sorted(sample["execution_ms"] for sample in samples if sample["status"] == "succeeded")
    successful = {"p50_ms": statistics.median(values), "p95_ms": values[math.ceil(.95 * len(values)) - 1], "max_ms": max(values)} if values else None
    complete = len(values) == len(samples)
    return {"requested": len(samples), "succeeded": len(values),
            "failures": sum(sample["status"] == "failed" for sample in samples),
            "timeouts": sum(sample["status"] == "timeout" for sample in samples),
            "p50_ms": successful["p50_ms"] if complete and successful else None,
            "p95_ms": successful["p95_ms"] if complete and successful else None,
            "max_ms": successful["max_ms"] if complete and successful else None,
            "success_only": successful,
            "limits": "Empirical nearest-rank p95, not population p95. Full-distribution quantiles unresolved if any request failed/timed out; success_only never drops failures from the denominator."}


def extended_stage(comparisons, repeats, sql, statement_timeout_seconds):
    cases = ["list", "map", "countries", "country-gm", "search-berlin"]
    rows = {label: {"query": label, "samples": [], "plans": []} for label in comparisons}
    sequence = []
    for repetition in range(repeats):
        # Rotate scenarios as well as alternating each matched baseline/current pair.
        order = cases[repetition % len(cases):] + cases[:repetition % len(cases)]
        variants = ["original", "prepared"] if repetition % 2 == 0 else ["prepared", "original"]
        for case in order:
            for variant in variants:
                label = case + "-" + variant
                sequence.append(label)
                sample = {"repetition": repetition + 1, "sequence": len(sequence), "status": "succeeded"}
                started = time.perf_counter()
                try:
                    plan = json.loads(sql("EXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) " + comparisons[label]))[0]
                    sample["execution_ms"] = plan["Execution Time"]
                    rows[label]["plans"].append(plan)
                except (RuntimeError, subprocess.TimeoutExpired) as error:
                    timeout = isinstance(error, subprocess.TimeoutExpired) or "statement timeout" in str(error).lower()
                    sample.update(status="timeout" if timeout else "failed", error=str(error)[:600])
                    if timeout:
                        sample["statement_timeout_seconds"] = statement_timeout_seconds
                sample["client_wall_ms"] = round((time.perf_counter() - started) * 1000, 3)
                rows[label]["samples"].append(sample)
    for label, row in rows.items():
        row["statistics"] = sample_summary(row["samples"])
        row["execution_ms"] = row["statistics"]["success_only"]["p50_ms"] if row["statistics"]["success_only"] else None
        try:
            digest = json.loads(sql("SELECT json_build_object('count',COUNT(*),'ordered_md5',"
                "md5(COALESCE(jsonb_agg(to_jsonb(x)),'[]'::jsonb)::text)) FROM (" + comparisons[label] + ")x"))
            row.update(digest=digest["ordered_md5"], result_rows=digest["count"])
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            row.update(digest=None, digest_error=str(error)[:600])
    equivalence = {}
    for case in cases:
        left, right = rows[case + "-original"], rows[case + "-prepared"]
        status = "unavailable" if left["digest"] is None or right["digest"] is None else (
            "equal" if left["digest"] == right["digest"] and left["result_rows"] == right["result_rows"] else "different")
        if status == "equal" and left["result_rows"] == 0:
            status = "empty-unrepresentative"
        equivalence[case] = {"status": status, "original_digest": left["digest"], "prepared_digest": right["digest"],
                             "original_rows": left.get("result_rows"), "prepared_rows": right.get("result_rows")}
    return list(rows.values()), equivalence, sequence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline")
    parser.add_argument("--output", type=Path, default=ROOT / "target/gem139-isolated-benchmark.json")
    parser.add_argument("--java-home", default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--repeats", type=int)
    parser.add_argument("--extended-matrix", action="store_true", help="Opt in to five actual API SQL paths; defaults to 20 paired samples and baseline 310b871")
    parser.add_argument("--statement-timeout-seconds", type=int, default=30)
    parser.add_argument("--cpus", default="0.75")
    parser.add_argument("--memory", default="1g")
    args = parser.parse_args()
    args.baseline = args.baseline or ("310b871" if args.extended_matrix else "4ab0206")
    args.repeats = args.repeats if args.repeats is not None else (20 if args.extended_matrix else 3)
    if args.repeats < 1:
        parser.error("--repeats must be positive")
    if args.statement_timeout_seconds < 1 or args.statement_timeout_seconds > 90:
        parser.error("--statement-timeout-seconds must be between 1 and 90")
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
    results["measurement"] = {"extended_matrix": args.extended_matrix, "requested_samples_per_variant_stage": args.repeats,
        "statement_timeout_seconds": args.statement_timeout_seconds,
        "limits": "Isolated fixed SQL fixture, not HTTP/browser timings, not a complete concurrent production pipeline. Empirical quantiles, not population p95."}
    results["query_source_sha256"] = hashlib.sha256((ROOT / QUERY / "RetainedStorySql.java").read_bytes()).hexdigest()
    results["certificate_migration_sha256"] = hashlib.sha256(certificates_path.read_bytes()).hexdigest()

    def save():
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(results, indent=2), encoding="utf-8")

    def sql(query, read=True):
        prefix = "SET search_path=perf; "
        if read:
            prefix += "BEGIN READ ONLY; SET LOCAL jit=off; SET LOCAL track_io_timing=on; SET LOCAL max_parallel_workers_per_gather=0; "
            prefix += "SET LOCAL statement_timeout='" + str(args.statement_timeout_seconds) + "s'; "
        return command(["docker", "exec", "-i", name, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "gne", "-d", "gne"], input=prefix + query + ("; ROLLBACK;" if read else ""))

    with tempfile.TemporaryDirectory(prefix="gem139-java-") as temporary:
        temporary = Path(temporary)
        old_sql = baseline(args.baseline, QUERY + "RetainedStorySql.java")
        old_fields = ["FROM", "MAP_FROM"] + (["SELECTION_FROM"] if "SELECTION_FROM" in old_sql else [])
        old = fragments(old_sql, old_fields, temporary / "baseline", args.java_home)
        current_source = (ROOT / QUERY / "RetainedStorySql.java").read_text()
        current_fields = ["FROM", "MAP_FROM", "SELECTION_FROM"] + (["PAGE_FROM"] if "PAGE_FROM" in current_source else [])
        current = fragments(current_source, current_fields, temporary / "current", args.java_home)
        old_service_source = baseline(args.baseline, QUERY + "StoryQueryService.java")
        current_service_source = (ROOT / QUERY / "StoryQueryService.java").read_text(encoding="utf-8")
        comparisons = queries(old_service_source, old, current, current_service_source, args.extended_matrix)
        results["source_sha256"] = {"baseline_retained_sql": hashlib.sha256(old_sql.encode()).hexdigest(),
            "baseline_service": hashlib.sha256(old_service_source.encode()).hexdigest(),
            "current_service": hashlib.sha256(current_service_source.encode()).hexdigest()}
        results["query_definitions"] = {label: {"sha256": hashlib.sha256(query.encode()).hexdigest(), "sql": query}
                                       for label, query in comparisons.items()}
        if args.extended_matrix:
            results["service_paths"] = {"baseline": service_paths(old_service_source, old),
                "current": service_paths(current_service_source, current)}
            results["sample_order"] = {}
            results["equivalence"] = {}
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
                if args.extended_matrix:
                    rows, equality, order = extended_stage(comparisons, args.repeats, sql, args.statement_timeout_seconds)
                    results["equivalence"][stage] = equality
                    results["sample_order"][stage] = order
                    for row in rows:
                        print(json.dumps({"stage": stage, "query": row["query"], "statistics": row["statistics"],
                                          "digest": row["digest"], "result_rows": row.get("result_rows")}), flush=True)
                else:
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
            if args.extended_matrix:
                equality = [value["status"] for stage in results["equivalence"].values() for value in stage.values()]
                complete = all(row["statistics"]["succeeded"] == args.repeats for rows in results["stages"].values() for row in rows)
                if not complete or any(status != "equal" for status in equality):
                    results["result"] = "failed" if "different" in equality else "incomplete"
            save()
        finally:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True)
    print(f"Full plans and equality evidence: {args.output}")
    if results["result"] != "passed":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
