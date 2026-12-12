# GEM-139 isolated query comparison

From the repository root, with Docker running and a JDK (21 or newer):

```powershell
python scripts/gem139-latency/run.py --java-home 'C:/Program Files/Java/jdk-22'
```

For the further optimizations, compare with deployed `main` SQL instead of the
original pre-pagination implementation:

```powershell
python scripts/gem139-latency/run.py --baseline 310b871 --repeats 1 --java-home 'C:/Program Files/Java/jdk-22' --output target/gem139-certified-benchmark.json
```

The runner preserves a baseline's selection-before-hydration path when present.
It also applies actual V48.2 certificate/invalidation DDL to the disposable
fixture; baseline queries ignore those auxiliary tables. The `indexed` and
`churned` stages include the V48.1 indexes already deployed on production.
Certificate initialization time is reported separately. Membership writes in the
churn stage invalidate certificates even when the written assignment is unchanged.

Without `--java-home`, the script uses `JAVA_HOME`, then `java`/`javac` on PATH.
On Windows, use an explicit JDK if the Oracle `javapath` launcher hangs.

The script compiles the baseline `4ab0206` and current `RetainedStorySql` in
temporary directories. It extracts the unchanged response columns from the
baseline query source and compares the original list/map queries with the
prepared selection-before-hydration queries. It needs no Maven build or Python
dependencies and does not read ignored SQL artifacts.

Each run creates a randomly named disposable PostgreSQL 17 container with no
published ports, 1 GiB memory, 0.75 CPU, `shared_buffers=128MB`, `work_mem=4MB`
and no parallel query workers. It populates 60,000 stories, 160,000 articles and
133,000 memberships at a fixed clock, then measures three stages: original
indexes; actual `V48_1__cover_story_api_reads.sql`; and distributed updates to
less than 1% of articles/memberships, without a manual VACUUM afterward.

Default: three EXPLAIN ANALYZE/BUFFERS measurements per query/stage, median
execution time, complete JSON plans (including buffer/I/O/heap-fetch counters),
ordered JSON result hashes, index sizes and build duration. Result equality
is required at every stage. Output defaults to
`target/gem139-isolated-benchmark.json`; use `--output`, `--repeats`, `--cpus`
or `--memory` to change those parameters. Only the script's own container is
removed in `finally`, including after a failed comparison.

This is a deterministic scale fixture, not a production replay. It includes
current retained memberships and no expired fallback population; behavioral
integration tests cover retention/fallback/filter edge cases separately.
The fixture does not simulate ingestion, snapshot scans, network transfer or
shared production disk/cache competition. Query samples warm the database,
and natural autovacuum may run; the churn stage is not a guaranteed cold cache
or a permanently non-all-visible state. Report these limits with any timings.
