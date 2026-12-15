"""GEM-148: compare standard 24h reads on an isolated PostgreSQL 17 with recorded VPS limits."""
import argparse
import hashlib
import json
import re
import statistics
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

from run import HERE, QUERY, ROOT, baseline, command, fragments, queries

BASE = "cb30ddb"
BATCH = 5
ROUNDS = 4


def fixture():
    test = baseline(BASE, "engine/src/test/java/com/example/globalnewsenginev1/stories/query/StoryQueryServicePostgresIT.java")
    tables = re.findall(r'jdbc.execute\("""\s*(CREATE TABLE.*?)"""\);', test, re.S)
    migration = ROOT / "engine/src/main/resources/db/migration"
    data = (HERE / "fixture.sql").read_text()
    for old, new in [(60000, 103377), (60001, 103378), (133000, 229000), (160000, 276000)]:
        data = re.sub(rf"\b{old}\b", str(new), data)
    return "\n".join([
        "CREATE SCHEMA perf; SET search_path=perf;",
        "CREATE TABLE story_clustering_versions(id BIGINT PRIMARY KEY, version_key VARCHAR(128), status VARCHAR(16));",
        *(table.strip().rstrip(";") + ";" for table in tables), data,
        "CREATE TABLE story_projection_dirty_sources(source_key TEXT PRIMARY KEY, article_id BIGINT);",
        (migration / "V48_2__certify_current_story_reads.sql").read_text(encoding="utf-8"),
        (migration / "V48_1__cover_story_api_reads.sql").read_text(encoding="utf-8"), "ANALYZE;"
    ])


def trial(name, guard, paths):
    client = ["docker", "exec", "-i", name, "psql", "-XqAt", "-U", "gne", "-v", "ON_ERROR_STOP=1"]
    for _ in range(60):
        if not subprocess.run(["docker", "exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "gne"],
                              capture_output=True).returncode:
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("PostgreSQL startup timeout")
    command(client, input=fixture())

    def sql(body):
        return command(client, input="SET search_path=perf; SET jit=off; SET statement_timeout='10s';\n" + body)

    def sample(body):
        # Include psql startup amortized over a batch. CPU covers the whole container, including competing work.
        def cpu():
            return int(command(["docker", "exec", name, "cat", "/sys/fs/cgroup/cpu.stat"]).split()[1])
        before = cpu()
        start = time.perf_counter()
        sql("\\o /dev/null\n" + body * BATCH)
        wall = (time.perf_counter() - start) * 1000 / BATCH
        return [round(wall, 2), round((cpu() - before) / 1000 / BATCH, 2)]

    result = {"baseline": BASE, "rounds": ROUNDS, "batch": BATCH, "units": ["wall_ms", "container_cpu_ms"],
              "limits": command(["docker", "inspect", "--format", "{{.HostConfig.NanoCpus}} {{.HostConfig.Memory}} "
                                 "{{.HostConfig.MemorySwap}}", name]),
              "stories": int(sql("SELECT count(*) FROM stories")), "sql": paths, "guard": guard}
    if result["stories"] != 103377 or result["limits"] != "750000000 1207959552 1207959552":
        raise RuntimeError("Unexpected data size or VPS limits")

    def measure(stage):
        valid = sql(guard) == "t"
        if valid != (stage != "changed"):
            raise RuntimeError("Unexpected certificate status in " + stage)
        result[stage] = {}
        for label, (old, fast, fallback) in paths.items():
            begin = "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
            end = ";\nROLLBACK;\n"
            control = begin + old + end
            candidate = (begin + guard + " AS valid \\gset\n\\if :valid\n" + fast +
                         ";\n\\else\n" + fallback + ";\n\\endif\nROLLBACK;\n")
            rows = sql(control)
            if not rows or rows != sql(candidate) or rows != sql(begin + fallback + end):
                raise RuntimeError("Result mismatch or empty output: " + stage + " " + label)
            series = {"baseline": [], "candidate": []}
            for i in range(ROUNDS):
                pair = [("baseline", control), ("candidate", candidate)]
                for key, body in (pair if i % 2 == 0 else reversed(pair)):
                    series[key].append(sample(body))
            medians = {k: [round(statistics.median(col), 2) for col in zip(*v)] for k, v in series.items()}
            result[stage][label] = {"samples": series, "medians": medians, "rows": len(rows.splitlines()),
                                    "sha256": hashlib.sha256(rows.encode()).hexdigest()}
            print(stage, label, medians, flush=True)

    sql("INSERT INTO story_projection_dirty_sources SELECT i::text, 300000+i, TRUE FROM generate_series(1,4675) i; ANALYZE story_projection_dirty_sources;")
    measure("clean")
    load = subprocess.Popen(client + ["-c", "SET search_path=perf; SET application_name='gem148_load'; "
                             "DO $$ BEGIN LOOP PERFORM sum(member_count) FROM stories; "
                             "PERFORM pg_sleep(0.012); END LOOP; END $$;"], stderr=subprocess.DEVNULL)
    try:
        time.sleep(0.6)
        measure("load")
        if sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='gem148_load'") != "1":
            raise RuntimeError("Background load exited")
    finally:
        sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name='gem148_load'")
        load.wait(10)
    sql("UPDATE articles SET first_seen_at=TIMESTAMPTZ '2026-11-01' WHERE id%160=0 OR id=3;"
        "UPDATE story_memberships SET assignment_reason=assignment_reason WHERE article_id%133=0;")
    measure("changed")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        guard, paths = statements(Path(tmp), args.java_home)
    name = "gem148-" + uuid.uuid4().hex[:12]
    command(["docker", "run", "--rm", "-d", "--name", name, "--memory", "1152m", "--memory-swap", "1152m",
             "--cpus", "0.75", "-e", "POSTGRES_USER=gne", "-e", "POSTGRES_PASSWORD=gne",
             "pgvector/pgvector:pg17", "-c", "shared_buffers=128MB", "-c", "work_mem=4MB",
             "-c", "max_parallel_workers_per_gather=0"])
    try:
        report = trial(name, guard, paths)
        output = ROOT / "target/gem148-vps.json"
        output.parent.mkdir(exist_ok=True)
        output.write_text(json.dumps(report, indent=2), encoding="utf-8")
    finally:
        command(["docker", "rm", "-f", name])


def statements(tmp, java_home):
    service = baseline(BASE, QUERY + "StoryQueryService.java")
    old = fragments(baseline(BASE, QUERY + "RetainedStorySql.java"),
                    ["FROM", "SELECTION_FROM", "PAGE_FROM", "MAP_FROM"], tmp / "old", java_home)
    source = ROOT / QUERY
    current = fragments((source / "RetainedStorySql.java").read_text(encoding="utf-8"),
                        ["STANDARD_FROM", "STANDARD_MAP_FROM", "PAGE_FROM"], tmp / "current", java_home)
    fallback = dict(old, SELECTION_FROM=current["STANDARD_FROM"], PAGE_FROM=current["PAGE_FROM"],
                    MAP_FROM=current["STANDARD_MAP_FROM"])
    control = queries(service, old, old)
    candidate = queries(service, old, fallback)
    # Reuse the standalone fragment compiler and inject placeholders for the service-supplied clauses.
    fast_source = (source / "StandardStorySql.java").read_text(encoding="utf-8")
    helper = fast_source.replace("StandardStorySql", "RetainedStorySql").rsplit("}", 1)[0]
    helper += 'static final String LIST = list("{{columns}}", "{{filters}}", "{{order}}"); }'
    fast = fragments(helper, ["GUARD", "LIST", "MAP_FROM"], tmp / "fast", java_home)
    listing = control["list-prepared"]
    columns = listing[listing.index("SELECT story.public_id, story.state"):listing.index(", (SELECT selected_page.")]
    filters = " AND story.effective_to>=? AND story.effective_from<?"
    order = " ORDER BY story.independent_report_count DESC,story.effective_to DESC,story.public_id ASC"
    version = "'story-mvp-title-embedding-24h-v1.1.0'"
    period = [version, "TIMESTAMPTZ '2026-12-11 13:15Z'", "TIMESTAMPTZ '2026-12-12 13:15Z'"]

    def bind(query, values):
        if query.count("?") != len(values):
            raise ValueError("Unexpected SQL bindings")
        for value in values:
            query = query.replace("?", value, 1)
        return query

    guard = bind(fast["GUARD"], ["TIMESTAMPTZ '2026-12-05 13:15Z'", version])
    page = fast["LIST"].replace("{{columns}}", columns).replace("{{filters}}", filters).replace("{{order}}", order)
    positions = ("SELECT story.public_id,primary_location.latitude,primary_location.longitude " + fast["MAP_FROM"]
                 + filters + " AND primary_location.latitude BETWEEN -90 AND 90"
                 " AND primary_location.longitude BETWEEN -180 AND 180 ORDER BY story.public_id")
    return guard, {"list": (listing, bind(page, period * 2 + ["100", "0"]), candidate["list-prepared"]),
                   "map": (control["map-prepared"], bind(positions, period), candidate["map-prepared"])}


if __name__ == "__main__":
    main()
