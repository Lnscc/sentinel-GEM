"""Read-only, deterministic shared-worker estimate; never connects to PostgreSQL.

Example: python shared_schedule.py --native engine/target/gem131-retention/native-compaction-probe.jsonl
  --cleanup engine/target/gem131-retention/day-{day:02d}-clean.jsonl --first-day 12
  --output engine/target/gem131-retention/shared-schedule.json
"""
import argparse
import heapq
import json
import math
from pathlib import Path

DAY = 86400


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    require(path.is_file(), f'Missing input: {path}')
    with path.open(encoding='utf-8-sig') as source:
        return [json.loads(line) for line in source if line.strip()]


def quantile(values, q):
    values = sorted(values)
    require(bool(values), 'No timing samples')
    position = (len(values) - 1) * q
    low, high = math.floor(position), math.ceil(position)
    return values[low] + (values[high] - values[low]) * (position - low)


def duration(row):
    value = row['seconds']
    require(isinstance(value, (int, float)) and math.isfinite(value) and value > 0,
            'Timing must be a positive finite number')
    return value


def load_native(path):
    rows = read(path)
    results = [r for r in rows if r.get('phase') == 'native-probe-result']
    require(len(results) == 1, 'Exactly one completed native probe is required')
    result = results[0]
    require(result.get('nativeYields') == 0 and not any('yield' in r.get('phase', '') for r in rows),
            'Yielded/retried probe needs an explicit retry model; refusing optimistic timing')
    for key in ('sixYoungFullStatesPreserved', 'eligibleFullStatesCleared',
                'archivedArticleCardinalityPreserved', 'archivedArticleIdsPreserved'):
        require(result.get(key) is True, f'Native probe did not verify {key}')
    members = result['membersPerState']
    require(members >= 500000, 'A real peak-size native fixture is required')
    preparations, native = [], []
    for state in result['states']:
        sid = state['snapshotId']
        pages = [r for r in rows if r.get('phase') == 'native-probe-prepare-page' and r['snapshotId'] == sid]
        require(state['prepared'] and pages and pages[-1]['complete'] is True,
                f'Incomplete article-set trace for {sid}')
        require(len(pages) == state['preparationCalls'], 'Preparation trace/counter mismatch')
        require(len(pages) >= math.ceil(members / 5000), 'Too few real preparation pages')
        preparations.append([duration(r) for r in pages])
        if state['eligible']:
            calls = [r for r in rows if r.get('phase') == 'native-probe-compact-batch' and r['snapshotId'] == sid]
            require(state['complete'] and calls and calls[-1]['complete'] is True,
                    f'Incomplete native compaction trace for {sid}')
            require(len(calls) == state['nativeCalls'], 'Native trace/counter mismatch')
            require(sum(r['removedMembers'] for r in calls) == members, 'Native member accounting mismatch')
            require(len(calls) >= math.ceil(members / 5000) + 2, 'Too few real native calls')
            native.append([duration(r) for r in calls])
    require(len(preparations) == 8 and len(native) == 2, 'Expected eight prepared and two compacted states')
    require(len({len(x) for x in preparations}) == 1 and len({len(x) for x in native}) == 1,
            'Per-position timing requires equally sized complete traces')
    return members, preparations, native


def load_cleanup(pattern, first_day=5):
    days = []
    for day in range(first_day, 15):
        path = Path(pattern.format(day=day))
        rows = read(path)
        require(not any(r.get('phase') == 'failed-batch' for r in rows), f'Failed/partial day: {path}')
        batches = [r for r in rows if r.get('phase') == 'clean']
        require(batches and all(not r.get('busy', False) and 0 <= r['articlesSelected'] <= 100 for r in batches),
                f'Need complete standard-parent100 cleanup trace: {path}')
        last = batches[-1]
        require(last['removedRows'] == 0 and last.get('moreWork') is False,
                f'No final convergence marker: {path}')
        require(not any(r['removedRows'] == 0 and r.get('moreWork') is False for r in batches[:-1]),
                f'Multiple cleanup runs/convergence markers in one day: {path}')
        require(any(r.get('removed', {}).get('articles', 0) > 0 for r in batches),
                f'No actual article expiry workload: {path}')
        if day >= 8:
            require(sum(r.get('removed', {}).get('articles', 0) for r in batches) == 115420,
                    f'Incomplete steady-state day: expected115420 committed article removals: {path}')
        # A completed sweep starts again on a later poll. Reuse its observed zero-delete
        # cursor pages, plus one terminal wrap/return batch; do not make that work disappear.
        recurring = [duration(r) for r in batches[:-1]
                     if r['articlesSelected'] == 0 and r['removedRows'] == 0 and r.get('moreWork') is True]
        recurring.append(duration(last))
        days.append(dict(day=day, path=str(path), times=[duration(r) for r in batches], recurring=recurring))
    return days


def simulate(preparation, native, cleanup, recurring=None):
    """One warm-start day; six prepared carry-ins, 288 arrivals and a cleanup burst at t=0."""
    now, next_arrival, cleanup_at = 0.0, 0, 0
    recurring = recurring if recurring is not None else cleanup[-1:]
    recurring_at = repeated_batches = repeated_sweeps = 0
    states = [dict(at=at, page=len(preparation), call=0, prepared_at=at, completed_at=None)
              for at in range(-1800, 0, 300)]
    completions = []
    work = dict(backfill=0.0, native=0.0, cleanup=0.0)
    polls = dict(backfill=0, native=0, cleanup=0)
    maximum_fulls = len(states)
    # Same-time tasks put cleanup ahead of native, a conservative registration order.
    # These workers are already running: their one-time application startup delays do not recur.
    ready = [(0.0, 2, 'backfill'), (0.0, 0, 'cleanup'), (0.0, 1, 'native')]
    heapq.heapify(ready)

    def arrive():
        nonlocal next_arrival, maximum_fulls
        while next_arrival <= now and next_arrival < DAY:
            states.append(dict(at=next_arrival, page=0, call=0, prepared_at=None, completed_at=None))
            next_arrival += 300
        maximum_fulls = max(maximum_fulls, sum(s['completed_at'] is None for s in states))

    def spend(seconds, task):
        nonlocal now
        # A statement cannot finish or expose its result after the observation horizon.
        if now + seconds > DAY:
            work[task] += DAY - now
            now = float(DAY)
            arrive()
            return False
        now += seconds
        work[task] += seconds
        arrive()
        return True

    def prepare(state, task):
        if not spend(preparation[state['page']], task):
            return False
        state['page'] += 1
        if state['page'] == len(preparation):
            state['prepared_at'] = now
        return True

    while ready and now < DAY:
        due, order, task = heapq.heappop(ready)
        now = min(float(DAY), max(now, due))
        arrive()
        if now == DAY:
            break
        polls[task] += 1
        began = now
        if task == 'cleanup':
            initial = cleanup_at < len(cleanup)
            for _ in range(8):
                seconds = cleanup[cleanup_at] if initial else recurring[recurring_at]
                if not spend(seconds, task):
                    break
                if initial:
                    cleanup_at += 1
                    if cleanup_at == len(cleanup):
                        break  # Terminal convergence returns; the next poll starts a new sweep.
                else:
                    recurring_at += 1
                    repeated_batches += 1
                    if recurring_at == len(recurring):
                        recurring_at = 0
                        repeated_sweeps += 1
                        break  # One wrap shortens this poll instead of starting another sweep immediately.
        elif task == 'backfill':
            for _ in range(16):
                if now - began >= 1:
                    break
                state = next((s for s in reversed(states) if s['prepared_at'] is None), None)
                if state is None or not prepare(state, task):
                    break
        else:
            for _ in range(32):
                state = next((s for s in states if s['at'] + 1800 < now and s['completed_at'] is None), None)
                if state is None:
                    break
                if state['prepared_at'] is None:
                    # The real native worker can itself prepare one missing article-set page.
                    if not prepare(state, task):
                        break
                else:
                    if not spend(native[state['call']], task):
                        break
                    state['call'] += 1
                    if state['call'] == len(native):
                        state['completed_at'] = now
                        completions.append(now)
        heapq.heappush(ready, (now + (1 if task == 'backfill' else 60), order, task))
    eligible = [s for s in states if s['at'] + 1800 < DAY]
    late = [s for s in eligible if s['prepared_at'] is None or s['prepared_at'] >= s['at'] + 1800]
    finished = [s for s in eligible if s['completed_at'] is not None]
    last_half = sum(t > DAY / 2 for t in completions)
    backlog_midday = sum(s['at'] + 1800 < DAY / 2 and
                         (s['completed_at'] is None or s['completed_at'] > DAY / 2) for s in states)
    backlog_end = len(eligible) - len(finished)
    backlog_at_18h = sum(s['at'] + 1800 < 64800 and
                         (s['completed_at'] is None or s['completed_at'] > 64800) for s in states)
    drained = cleanup_at >= len(cleanup)
    stable = drained and backlog_end <= backlog_at_18h
    converges = stable and backlog_end <= 1
    overdue = sum(s['at'] + 2100 < DAY and s['completed_at'] is None for s in states)
    completion_delays = [s['completed_at'] - s['at'] - 1800 for s in finished]
    maximum_delay = max(completion_delays, default=None)
    return dict(arrivals=len(states) - 6, initialCarryInStates=6, eligibleAt24h=len(eligible), completed=len(finished),
                eligibleBacklogAt24h=backlog_end, overdueBeyondFiveMinuteServiceWindow=overdue,
                fullStatesAt24h=sum(s['completed_at'] is None for s in states), peakFullStates=maximum_fulls,
                completedPerHour=len(finished) / 24,
                netCatchUpStatesPerHourLast12h=last_half / 12 - 12,
                eligibleBacklogGrowthStatesLast12h=backlog_end - backlog_midday,
                eligibleBacklogGrowthStatesLast6h=backlog_end - backlog_at_18h,
                stableAtEnd=stable, capacityBacklogConverges=converges,
                maxCompletionAfterGraceSeconds=maximum_delay,
                preparationMissedThirtyMinuteGrace=len(late),
                maxPreparationSeconds=max((s['prepared_at'] - s['at'] for s in states if s['prepared_at'] is not None), default=None),
                cleanupBatchesPending=max(0, len(cleanup) - cleanup_at), workerBusySeconds=work, polls=polls,
                repeatedZeroDeleteSweepBatches=repeated_batches, repeatedZeroDeleteSweeps=repeated_sweeps,
                strictFiveMinuteDeadlineSatisfied=not overdue and maximum_delay is not None and maximum_delay <= 300,
                modelKeepsUp=not overdue and maximum_delay is not None and maximum_delay <= 300
                    and not late and cleanup_at >= len(cleanup) and backlog_end <= backlog_midday)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--native', type=Path, required=True)
    parser.add_argument('--cleanup', required=True, help='Complete selected-day..14 log path pattern containing {day:02d}')
    parser.add_argument('--first-day', type=int, choices=range(5, 15), default=5,
                        help='First day with the measured final configuration, through day14 (default5)')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    require('{day' in args.cleanup, 'Cleanup pattern must explicitly address every selected day')
    require(args.output.suffix == '.json', 'Output must be a new JSON result')
    inputs = [args.native.resolve(), *(Path(args.cleanup.format(day=d)).resolve() for d in range(args.first_day, 15))]
    require(args.output.resolve() not in inputs, 'Output must not overwrite an input')
    require(not args.output.exists(), 'Refusing to overwrite an existing result')
    members, preparation, native = load_native(args.native)
    days = load_cleanup(args.cleanup, args.first_day)
    scenarios = []
    for name, q in [('median', .5), ('p95', .95), ('observed-max', 1.0)]:
        pages = [quantile(list(samples), q) for samples in zip(*preparation)]
        calls = [quantile(list(samples), q) for samples in zip(*native)]
        runs = [dict(day=d['day'], **simulate(pages, calls, d['times'], d['recurring'])) for d in days]
        scenarios.append(dict(name=name, preparationWorkSeconds=sum(pages), nativeWorkSeconds=sum(calls),
                              days=runs, allMeasuredDaysKeepUp=all(r['modelKeepsUp'] for r in runs),
                              allMeasuredDaysCapacityBacklogConverges=all(r['capacityBacklogConverges'] for r in runs),
                              allMeasuredDaysStableAtEnd=all(r['stableAtEnd'] for r in runs)))
    largest_cleanup = max(sum(trace[i:i + 8]) for d in days for trace in (d['times'], d['recurring'])
                          for i in range(len(trace)))
    longest_backfill = max(max(p) for p in preparation)
    minimum_native_polls = math.ceil(len(native[0]) / 32)
    result = dict(firstDay=args.first_day, lastDay=14, membersPerState=members,
                  measuredPreparationStates=len(preparation), measuredNativeStates=len(native),
                  cleanupDays=[dict(day=d['day'], batches=len(d['times']), seconds=sum(d['times']),
                                    repeatedSweepBatches=len(d['recurring']), repeatedSweepSeconds=sum(d['recurring'])) for d in days],
                  scenarios=scenarios,
                  conservativeObservedWaitEnvelope=dict(maxCleanupEightBatchSeconds=largest_cleanup,
                    backfillPollWorkEnvelopeSeconds=1 + longest_backfill,
                    minimumNativePollsPerState=minimum_native_polls,
                    extraWaitingAcrossMinimumNativeGapsSeconds=(minimum_native_polls - 1) * (largest_cleanup + 1 + longest_backfill),
                    isolatedStateCompletionEnvelopeSeconds=sum(max(samples) for samples in zip(*native))
                        + (minimum_native_polls - 1) * (60 + largest_cleanup + 1 + longest_backfill),
                    scope='Observed workload envelope, not a hard runtime or storage bound'),
                  limitations=[
                    'Timing model only: no new PostgreSQL, scheduler or production benchmark.',
                    'Median/p95/max are per-position quantiles of only eight preparation and two compaction traces, not statistical guarantees.',
                    f'Each selected observed cleanup day({args.first_day}..14) is replayed separately, as a conservative start-of-day backlog burst; actual measured cleanup order is preserved.',
                    'Warm start has six fully article-set-prepared carry-in snapshots published at−1800..−300s, no partial native compaction, and already-running workers due at0; startup initial delays do not recur.288 new snapshots arrive during24h, while288 including carry-ins become eligible.',
                    'After the daily trace drains, its zero-delete cursor pages recur forever with8-batch polls and one terminal wrap/return batch per sweep; this conservative workload is not idle-zero maintenance.',
                    'stableAtEnd means the daily cleanup drained and eligible backlog did not grow over the last6h; capacityBacklogConverges additionally requires at most one eligible in-service state at24h. Neither is the strict300s completion deadline or a multi-day proof.',
                    'Native FIFO, five-minute arrivals, 30-minute grace, one active version and no release anchors; extra versions/evidence/provider load are excluded.',
                    'Prepared native fixture has no assignments/pairs; their maintenance and production foreground interference remain unmeasured.',
                    'Idle-poll discovery/logging overhead is unavailable and modeled as zero; cost variation, cache feedback and database contention are not reproduced.',
                    'If article-set preparation misses its grace, modeled native fallback reuses page timings without unmeasured wrapper overhead and the scenario fails the grace criterion.',
                    'A positive median or model result is not proof of sustainable production capacity or a six-full-snapshot storage bound.',
                    'Net catch-up is measured against arrivals in the last12h; zero means stable modeled backlog, not proven spare capacity.'
                  ])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('x', encoding='utf-8') as target:
        json.dump(result, target, indent=2)
        target.write('\n')
    print(json.dumps(dict(output=str(args.output), scenarios=[dict(name=s['name'], allMeasuredDaysKeepUp=s['allMeasuredDaysKeepUp']) for s in scenarios])))


if __name__ == '__main__':
    main()
