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

## Extended API SQL matrix (opt in)

Prepare or run this only in an isolated local measurement window; it does not
query production. The legacy command still defaults to baseline `4ab0206`,
three samples, and the original list/map output labels. Current map SQL now
uses the service's actual `MAP_FROM` projection rather than the list-selection
projection.

```powershell
python scripts/gem139-latency/run.py --extended-matrix --baseline 310b871 --repeats 20 --statement-timeout-seconds 30 --java-home 'C:/Program Files/Java/jdk-22' --output target/gem139-extended-api-sql.json
```

With `--extended-matrix`, baseline defaults to `310b871` and repeats to **20**.
`--repeats` can be reduced for a separately identified harness pilot. Each of
the three existing stages (`before`, `indexed`, `churned`) measures these five
scenarios for both versions, on the same fixed 60,000-story fixture:

| Scenario | Actual query path | Time/filter/sort |
|---|---|---|
| `list` | Selection-before-hydration and that version's page projection | 24 h, priority descending, time descending, public ID ascending, limit 100 |
| `map` | Current `MAP_FROM` (`details=false`), not `SELECTION_FROM`; historical 310b871 still uses its actual blank-query selection helper | 24 h, valid coordinates, public ID ascending |
| `countries` | Current constructor's `countriesSql(storyFrom)`; historical static `STORY_COUNTRIES` selection projection | No 24-hour filter; retained data, nonblank country, distinct sorted codes |
| `country-gm` | Same page path as the ordinary list | Country `GM`, standard 24 h, same sort and limit |
| `search-berlin` | Direct hydrate-all `FROM`; no selected-page path for nonblank `q` | Standard 24 h, the service's five LOWER/LIKE predicates, same sort and limit |

The runner extracts the actual Java fragments and search predicate from the
baseline and working service sources. It resolves used service paths rather
than relying on similarly named unused constants. An unfamiliar service form
or unbound parameter fails before Docker startup. SQL definitions, source and
query hashes, path selection, resource settings and limits are saved with the
result. Existing common response columns are compared; this is not a hash of
new additive API fields or follow-up location hydration.

Within each stage, scenarios rotate and every matched baseline/current pair
alternates order by repetition. The 20 samples per variant are
`EXPLAIN (ANALYZE, BUFFERS)` server execution times; client command wall time is
recorded separately. Output includes all samples/plans, n, p50, empirical
nearest-rank p95 (19th sorted value at n=20), maximum, failures and timeouts.
The configurable per-statement limit defaults to 30 seconds; values between
1 and 90 seconds are accepted. It is not a performance improvement or an
automatic allowance for production queries to run that long.

Every scenario also records a row count and hash of its ordered common result
after sampling. Baseline/current hashes and counts must match, and all five
fixtures must be nonempty (`GM` and `Berlin` are present). An unavailable hash,
empty scenario, failure or timeout makes the extended result incomplete;
differing results fail it. The process exits nonzero unless every requested
sample succeeded and all results matched. Successful-only summaries are
explicitly separate: if any sample fails/times out, full-distribution
p50/p95/maximum remain unresolved rather than silently dropping it.

This matrix is **isolated synthetic SQL**, not HTTP latency, browser p95,
whole-pipeline throughput or a live before/after causal claim. It has no
parallel ingestion/snapshot/retention workload and no expired fallback cohort.
The unchanged fixed fixture, CPU cap (0.75), memory (1 GiB), JIT-off setting and
index/churn stages retain their previous limitations.
