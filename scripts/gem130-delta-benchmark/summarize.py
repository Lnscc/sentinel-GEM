"""Summarize aggregate GEM-130 artifacts without Docker, databases or private rows."""
import argparse
import hashlib
import json
import math
from pathlib import Path

FILES = ('results-k12.json', 'api-probe.json', 'api-quiet.json', 'write-control.json', 'api-late.json',
         'before-engine.json', 'after-engine-start.json')


def timings(values):
    ordered = sorted(value for value in values if type(value) in (int, float) and math.isfinite(value))
    return {'method': 'nearest-rank', 'count': len(ordered),
            'p50Ms': ordered[math.ceil(.50 * len(ordered)) - 1] if ordered else None,
            'p95Ms': ordered[math.ceil(.95 * len(ordered)) - 1] if ordered else None,
            'maxMs': ordered[-1] if ordered else None}


def ratio(numerator, denominator):
    return numerator / denominator if type(numerator) in (int, float) and denominator else None


def gb(value):
    return value / 1_000_000_000 if type(value) in (int, float) else None


def percent(numerator, denominator):
    value = ratio(numerator, denominator)
    return value * 100 if value is not None else None


def api_summary(artifact):
    if artifact is None:
        return None
    requests = [sample.get('request', {}) for sample in artifact.get('samples', [])]
    endpoints = {}
    for endpoint in ('articles', 'stories', 'statistics'):
        selected = [request for request in requests if request.get('endpoint') == endpoint]
        endpoints[endpoint] = {'count': len(selected),
            'failed': sum(not (request.get('passed') is True and request.get('httpStatus') == 200
                              and request.get('validJson') is True and request.get('contractValid') is True)
                          for request in selected),
            'http200': sum(request.get('httpStatus') == 200 for request in selected),
            'latency': timings(request.get('elapsedMs') for request in selected)}
    allowed = ('passed', 'oomEventDeltas', 'restartDelta', 'maxObservedMemoryBytes',
               'baselineLifetimePeakBytes', 'finalLifetimePeakBytes', 'maxObservedPostgresTempBytes')
    return {'status': artifact.get('status'), 'durationSeconds': artifact.get('actualSeconds'),
            'sampleCount': len(requests), 'endpoints': endpoints,
            'resourceSummary': {name: {key: values[key] for key in allowed if key in values}
                for name, values in artifact.get('resourceSummary', {}).items()
                if name in ('gem130-delta-engine', 'gem130-delta-postgres')}}


def main_summary(artifact):
    if artifact is None:
        return None
    snapshots = artifact.get('snapshots', [])
    projection = artifact.get('steadyStateProjection', {})
    footprint_keys = ('productionMembersBytes', 'restoredMembersBytes',
        'deltaIncludingWorkingAndMetadataBytes', 'retainedLegacyAndEvidenceBytes',
        'freshRestoreReductionBytes', 'deltaRepresentationReductionBytes',
        'combinedPotentialReductionBytes', 'projectedFreeBytes')
    footprint = {key: {'bytes': projection[key], 'decimalGB': gb(projection[key])}
                 for key in footprint_keys if key in projection}
    if 'deltaIncludingWorkingAndMetadataBytes' in projection and 'retainedLegacyAndEvidenceBytes' in projection:
        total = projection['deltaIncludingWorkingAndMetadataBytes'] + projection['retainedLegacyAndEvidenceBytes']
        footprint['projectedMembersIncludingAllRetainedState'] = {'bytes': total, 'decimalGB': gb(total)}
    reads = []
    for read in artifact.get('reads', []):
        source = read.get('source', {})
        transformed = {'snapshotId': read.get('snapshotId'), 'sourceRows': source.get('rows'),
                       'sourceSqlMs': source.get('sqlMs')}
        for mode in ('delta', 'working'):
            if mode in read:
                transformed[mode] = {'sqlMs': read[mode].get('sqlMs'),
                    'timeRatioToSource': ratio(read[mode].get('sqlMs'), source.get('sqlMs')),
                    'allFieldsAggregatesAgree': all(read[mode].get(key) == source.get(key)
                                                   for key in ('rows', 'allFieldsHashSum'))}
        reads.append(transformed)
    before, after = artifact.get('beforeStats', {}), artifact.get('afterStats', {})
    temp_delta = after.get('tempBytes', 0) - before.get('tempBytes', 0) if after and before else None
    return {'status': artifact.get('status'), 'checkpointEvery': artifact.get('checkpointEvery'),
        'snapshotRecords': len(snapshots),
        'exactVerifiedSnapshots': sum(snapshot.get('equality', {}).get('differenceRows') == 0 for snapshot in snapshots),
        'differingSnapshots': sum(snapshot.get('equality', {}).get('differenceRows', 0) != 0 for snapshot in snapshots),
        'counts': artifact.get('counts'),
        'loadLatency': timings(snapshot.get('load', {}).get('sqlMs') for snapshot in snapshots),
        'equalityLatency': timings(snapshot.get('equality', {}).get('sqlMs') for snapshot in snapshots),
        'footprint': footprint, 'representativeReads': reads,
        'storageReductionPercent': {
            'restoreVsProduction': percent(projection.get('freshRestoreReductionBytes'), projection.get('productionMembersBytes')),
            'deltaVsRestored': percent(projection.get('deltaRepresentationReductionBytes'), projection.get('restoredMembersBytes')),
            'combinedVsProduction': percent(projection.get('combinedPotentialReductionBytes'), projection.get('productionMembersBytes'))},
        'clusterWalDifferenceBytes': artifact.get('clusterWalDifferenceBytes'),
        'cumulativeDatabaseTempWrittenBytes': temp_delta,
        'tempCounterResetDetected': temp_delta is not None and temp_delta < 0}


def control_summary(artifact):
    if artifact is None:
        return None
    cases = []
    for case in artifact.get('cases', []):
        full, delta = case.get('full', {}), case.get('delta', {})
        time_ratio = ratio(delta.get('sqlMs'), full.get('sqlMs'))
        wal_ratio = ratio(delta.get('clusterWalBytes'), full.get('clusterWalBytes'))
        cases.append({'predecessor': case.get('predecessor'), 'target': case.get('target'),
            'observedChanges': case.get('observedChanges'), 'order': case.get('order'),
            'differenceRows': case.get('differenceRows'),
            'full': {key: full.get(key) for key in ('writtenMembers', 'sqlMs', 'clusterWalBytes')},
            'delta': {key: delta.get(key) for key in ('writtenMembers', 'tombstones', 'checkpoint', 'sqlMs', 'clusterWalBytes')},
            'deltaToFullTimeRatio': time_ratio, 'deltaToFullWalRatio': wal_ratio,
            'timeReductionPercent': (1 - time_ratio) * 100 if time_ratio is not None else None,
            'walReductionPercent': (1 - wal_ratio) * 100 if wal_ratio is not None else None})
    return {'status': artifact.get('status'), 'cases': cases}


def startup_summary(before, after):
    if before is None or after is None:
        return {'available': False}
    def changes(table):
        old = next((row for row in before.get('sourceWrites', []) if row.get('table') == table), {})
        new = next((row for row in after.get('sourceWrites', []) if row.get('table') == table), {})
        return {key: new[key] - old[key] for key in ('inserted', 'updated', 'deleted') if key in old and key in new}
    members, locations = changes('story_snapshot_members'), changes('story_locations')
    return {'available': True, 'beforeAtUtc': before.get('atUtc'), 'afterAtUtc': after.get('atUtc'),
        'expectedSourceSnapshots': before.get('sourceSnapshots'),
        'restoredMemberRows': before.get('snapshotRestoredRows'), 'retainedLegacyRows': before.get('legacyRows'),
        'restoredDatabaseDecimalGB': gb(before.get('databaseBytes')),
        'snapshotMemberWriteCounterDelta': members, 'locationWriteCounterDelta': locations,
        'snapshotMemberFootprintUnchanged': before.get('snapshotMembersBytes') == after.get('snapshotMembersBytes'),
        'locationRowCountBefore': before.get('locationsRows'), 'locationRowCountAfter': after.get('locationsRows'),
        'limitation': 'Location counts alone do not prove value identity; startup backfill may rewrite location rows.'}


def summarize(directory):
    artifacts, provenance = {}, {}
    for filename in FILES:
        path = directory / filename
        if not path.exists():
            artifacts[filename], provenance[filename] = None, {'available': False}
            continue
        content = path.read_bytes()
        provenance[filename] = {'available': True, 'bytes': len(content), 'sha256': hashlib.sha256(content).hexdigest()}
        try:
            artifact = json.loads(content)
            if not isinstance(artifact, dict):
                raise ValueError('Expected object')
            artifacts[filename] = artifact
            if 'status' in artifact:
                provenance[filename]['status'] = artifact['status'] if artifact['status'] in ('passed', 'failed', 'running', 'preflight') else 'unknown'
        except (ValueError, UnicodeDecodeError):
            artifacts[filename], provenance[filename]['readable'] = None, False
    result = {'status': 'incomplete', 'artifacts': provenance,
        'main': main_summary(artifacts['results-k12.json']),
        'apiUnderConversion': api_summary(artifacts['api-probe.json']),
        'apiQuiet': api_summary(artifacts['api-quiet.json']),
        'apiLate': api_summary(artifacts['api-late.json']),
        'writeControls': control_summary(artifacts['write-control.json']),
        'startup': startup_summary(artifacts['before-engine.json'], artifacts['after-engine-start.json']),
        'limitations': ['Nearest-rank percentiles; timings in milliseconds and GB decimal (10^9 bytes).',
            'HTTP 200 and JSON checks do not prove UX latency-budget compliance.',
            'This is a finite representation/reconstruction prototype, not an integrated delta publisher.',
            'Local CPU/RAM limits do not reproduce the VPS disk, host overhead or sustained normal processing.',
            'Restore-related bloat reduction and delta-related storage reduction are separate effects.',
            'Measurements compare retained/backlogged full snapshots with deltas, not healthy full-retention steady-state storage.',
            'Checkpoint/delta expiry and garbage collection are not implemented; future steady-state growth is unproven.',
            'Projected free disk excludes migration peaks and future non-snapshot growth.',
            'Cumulative temp bytes written are not peak simultaneous temporary-file occupancy.',
            'Cgroup lifetime peaks may include the earlier restore; use baseline and sampled-window values.'],
        'issues': []}
    failed, incomplete = False, False
    for filename in FILES[:4]:
        artifact = artifacts[filename]
        if artifact is None or artifact.get('status') != 'passed':
            result['issues'].append(f'{filename} is missing, unreadable or not passed')
            failed |= artifact is not None and artifact.get('status') == 'failed'
            incomplete = True
    late = artifacts['api-late.json']
    if provenance['api-late.json']['available'] and (late is None or late.get('status') != 'passed'):
        result['issues'].append('api-late.json is unreadable or not passed')
        failed |= late is not None and late.get('status') == 'failed'
        incomplete = True
    main = result['main']
    if main:
        expected = result['startup'].get('expectedSourceSnapshots', main.get('counts', {}).get('snapshots') if main.get('counts') else None)
        if main['differingSnapshots']:
            failed = True
            result['issues'].append('Main exact-state comparison found differences')
        if not main['snapshotRecords'] or main['exactVerifiedSnapshots'] != main['snapshotRecords'] or (expected is not None and main['exactVerifiedSnapshots'] != expected):
            incomplete = True
            result['issues'].append('Exact-state verification is incomplete')
        if main['counts'] and main['counts'].get('snapshots') != main['exactVerifiedSnapshots']:
            incomplete = True
            result['issues'].append('SQL snapshot count differs from the verified records')
        if any(not mode['allFieldsAggregatesAgree'] for read in main['representativeReads'] for key, mode in read.items() if key in ('delta', 'working')):
            failed = True
            result['issues'].append('A representative full-payload read differs')
        if len(main['footprint']) != 9 or not main['counts']:
            incomplete = True
            result['issues'].append('Final footprint/count measurements are missing')
    startup = result['startup']
    if startup.get('available') and (startup.get('snapshotMemberFootprintUnchanged') is not True
            or any(startup.get('snapshotMemberWriteCounterDelta', {}).values())):
        failed = True
        result['issues'].append('Snapshot member storage changed during engine startup')
    for key in ('apiUnderConversion', 'apiQuiet', 'apiLate'):
        api = result[key]
        if api:
            if any(endpoint['failed'] for endpoint in api['endpoints'].values()) or any(not resource.get('passed') for resource in api['resourceSummary'].values()):
                failed = True
                result['issues'].append(f'{key} contains failed requests or resource checks')
            if any(not endpoint['count'] for endpoint in api['endpoints'].values()) or len(api['resourceSummary']) != 2:
                incomplete = True
                result['issues'].append(f'{key} lacks endpoint or resource coverage')
    control = result['writeControls']
    if control and (not control['cases'] or any(case.get('differenceRows') != 0 for case in control['cases'])):
        failed |= any(case.get('differenceRows', 0) != 0 for case in control['cases'])
        incomplete = True
        result['issues'].append('Paired write controls are empty or not exactly verified')
    result['status'] = 'failed' if failed else 'incomplete' if incomplete else 'passed'
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--directory', type=Path, default=Path('engine/target/gem130-delta-benchmark'))
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    directory, output = args.directory.resolve(), args.output.resolve()
    if output in {directory / filename for filename in FILES}:
        parser.error('Output must not overwrite an input artifact')
    result = summarize(directory)
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_name(output.name + '.tmp')
    temporary.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    temporary.replace(output)
    print(json.dumps({'status': result['status'], 'issues': result['issues'], 'output': str(output)}))
    if result['status'] != 'passed':
        raise SystemExit(1)


if __name__ == '__main__':
    main()
