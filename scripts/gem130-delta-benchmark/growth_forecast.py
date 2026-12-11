"""Estimate disk runway from aggregate history; assumptions remain explicit."""
from datetime import date, datetime, timedelta
import json
from pathlib import Path
from statistics import mean

ROOT = Path(__file__).resolve().parents[2]
raw = json.loads((ROOT / 'engine/target/gem130-delta-benchmark/growth-history.json').read_text())
benchmark = json.loads((ROOT / 'docs/performance/delta-snapshot-storage-2026-12-05.json').read_text())
main = benchmark['measurements']['main']
days = [(date(2026, 11, 26) + timedelta(days=n)).isoformat() for n in range(7)]
daily = {d: {} for d in days}
for name, table in raw['tables'].items():
    # Allocate measured relation size (including indexes/TOAST) to cohorts by
    # their actual tuple-byte share. This is an estimate, not historical df.
    scale = table['physicalBytes'] / sum(d['logicalbytes'] for d in table['daily'])
    for d in table['daily']:
        if d['d'] in daily and 'payloads' not in name:
            daily[d['d']][name] = d['logicalbytes'] * scale
permanent = mean(sum(t.values()) for t in daily.values())
counts = {name: mean(next(d['rows'] for d in raw['tables'][name]['daily'] if d['d'] == day)
                           for day in days)
          for name in ('articles', 'story_article_inputs', 'story_embedding_artifacts')}
runs = mean(sum(r['runs'] for r in raw['runs'] if r['d'] == d) for d in days)
processed = mean(sum(r['changed'] for r in raw['runs'] if r['d'] == d) for d in days)
sizes = {(r['schema'], r['table']): r['totalBytes'] for r in main['afterSizes']}
member_bytes = sizes['gem130_delta', 'member_delta'] / main['counts']['storedRows']
cache_bytes = sizes['gem130_delta', 'working_state'] / main['counts']['workingRows']
evidence_bytes = sizes['gem130_legacy', 'members'] / benchmark['measurements']['beforeEngine']['legacyRows']
times = {r['id']: datetime.fromisoformat(r['created_at']) for r in raw['snapshots']}
checkpoints = [s for s in main['snapshots'] if s['load']['checkpoint']]
first, last = checkpoints[0], checkpoints[-1]
member_growth = (last['load']['writtenMembers'] - first['load']['writtenMembers']) / (
    (times[last['snapshotId']] - times[first['snapshotId']]).total_seconds() / 86400)
# Conservatively retain both delta changes and separate referenced evidence,
# and allow the mutable full-state cache to grow. Safe delta GC is hypothetical.
small_growth = processed * (member_bytes + evidence_bytes) + member_growth * cache_bytes
free_bytes = main['steadyStateProjection']['projectedFreeBytes']
budget = free_bytes - 10e9


def runway(extra_payload=0, overhead=1.2, keep_checkpoints=False, member_rate=member_growth):
    linear = permanent + small_growth + extra_payload
    quadratic = 0
    if keep_checkpoints:
        linear += runs / 12 * main['counts']['workingRows'] * member_bytes
        quadratic = 0.5 * runs / 12 * member_rate * member_bytes
    # Solve overhead * (linear*t + quadratic*t^2) = growth budget.
    import math
    capacity = budget / overhead
    return (2 * capacity / (linear + math.sqrt(linear**2 + 4 * quadratic * capacity)))


# Raw rows are already a rolling window: estimate fresh arrival from matched
# domain-row counts, rather than treating previously expired cohorts as zero.
raw_daily = {}
for payload, domain in (('gdelt_gkg_payloads', 'gdelt_gkg'),
                        ('gdelt_mention_payloads', 'gdelt_mentions'),
                        ('gdelt_event_payloads', 'gdelt_events')):
    table = raw['tables'][payload]
    bytes_per_row = table['physicalBytes'] / sum(d['rows'] for d in table['daily'])
    raw_daily[payload] = bytes_per_row * mean(
        next(d['rows'] for d in raw['tables'][domain]['daily'] if d['d'] == day) for day in days)

result = {
    'source': raw['source'], 'windowUtc': days, 'decimalGB': True,
    'method': 'Allocate current fresh physical relation bytes by historical logical tuple-byte cohorts; not measured filesystem deltas.',
    'meanNewRowsPerDay': counts, 'meanRunsPerDay': runs, 'meanProcessedChangesPerDay': processed,
    'permanentBytesPerDay': permanent, 'permanentDailyBytes': {d: sum(t.values()) for d, t in daily.items()},
    'permanentTableBytesPerDay': {t: mean(v.get(t, 0) for v in daily.values()) for t in raw['tables'] if 'payloads' not in t},
    'observedMemberGrowthPerDay': member_growth,
    'observedMemberGrowthEndpoints': [
        {'snapshotId': s['snapshotId'], 'createdAt': times[s['snapshotId']].isoformat(), 'members': s['load']['writtenMembers']}
        for s in (first, last)],
    'deltaPhysicalBytesPerRow': member_bytes, 'additionalDeltaCacheEvidenceBytesPerDay': small_growth,
    'estimatedRawPayloadArrivalBytesPerDay': raw_daily,
    'projectedPostMigrationFreeBytes': free_bytes, 'assumedOperatingReserveBytes': 10e9,
    'growthBudgetBytes': budget, 'assumedOverheadFactor': 1.2,
    'forecastDays': {
        'boundedCheckpointRetentionNoOverhead': runway(overhead=1),
        'boundedCheckpointRetentionPlanning': runway(),
        'boundedCheckpointRetentionRawExpiryBroken': runway(extra_payload=sum(raw_daily.values())),
        'asTestedNoCheckpointExpiry': runway(keep_checkpoints=True),
        'noCheckpointExpiryAllInputGrowth': runway(keep_checkpoints=True, member_rate=counts['story_article_inputs']),
    },
    'limitations': [
        'Checkpoint expiry/rebasing is not implemented or tested; bounded-retention case is a condition, not current functionality.',
        'Historical processing includes failures and reduced story throughput; healthy catch-up can cost more.',
        'Retention of diagnostic pairs means current cohorts may understate all newly generated evidence.',
        'Physical tuple allocation assumes future row mix/index/TOAST overhead resembles this fresh copy.',
        '20 percent overhead and 10 GB operating reserve are planning choices, not measured error bounds.',
        'Other small relations, bloat, WAL peaks, backlog catch-up and changes in traffic require reserve; forecast is disk-only.',
        'Projection uses 2026-12-05 inventory, not a new VPS measurement; no production migration performed.',
    ],
    'history': raw,
}
target = ROOT / 'docs/performance/delta-snapshot-runway-2026-12-06.json'
target.write_text(json.dumps(result, indent=2), encoding='utf-8')
print(json.dumps({k: v for k, v in result.items() if k not in ('history', 'permanentTableBytesPerDay')}, indent=2))
