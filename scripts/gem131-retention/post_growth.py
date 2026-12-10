"""Manually run after day 14: guarded real API checks, then native compaction.

No watcher, builds, resource changes or FULL vacuum. Optional --vacuum-space
runs ordinary VACUUM and reads an already installed FSM extension on the copy.
Use --api-only --output-subdir NAME to repeat API checks without another native probe.
"""
import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

from reference_inventory import DATABASE, query
from run_copy import DOCKER, POSTGRES, ROOT, docker

HERE = Path(__file__).resolve().parent
TARGET = ROOT / 'engine/target/gem131-retention'
API = 'gem131-api-probe'
AT = '2026-12-19T00:00:00Z'
EXPECTED = {'articles': 807940, 'articleChecksum': -11831270154310755476071,
            'memberships': 339500, 'membershipChecksum': -312811983210717263151}


def require(condition, label):
    if not condition:
        raise RuntimeError(label)


def inspect_optional(name):
    ids = docker('container', 'ls', '-aq', '--filter', f'name=^/{name}$').splitlines()
    require(len(ids) <= 1, 'Ambiguous container name')
    return json.loads(docker('inspect', ids[0]))[0] if ids else None


def require_idle():
    require(inspect_optional('gem131-copy-runner') is None, 'Copy runner still exists; replay must finish first')


def require_database():
    info = inspect_optional(POSTGRES)
    require(info is not None and info['State']['Running'], 'Owned PostgreSQL must already be running')
    require(info['Config'].get('Labels', {}).get('codex.task') == 'gem131-retention'
            and info['HostConfig']['NetworkMode'] == 'gem131-retention-test'
            and info['HostConfig']['Memory'] == 1152 * 1024**2
            and info['HostConfig']['MemorySwap'] == 1152 * 1024**2
            and info['HostConfig']['NanoCpus'] == 750000000,
            'Expected isolated PostgreSQL with normal resource limits')
    require(json.loads(docker('network', 'inspect', 'gem131-retention-test'))[0]['Internal'],
            'Expected internal test network')
    return info


def require_api(info, postgres, fixed=False):
    require(info['Config'].get('Labels', {}).get('codex.task') == 'gem131-retention'
            and info['HostConfig']['NetworkMode'] in
            ('container:' + postgres['Id'], 'container:' + POSTGRES), 'Unexpected API ownership/network')
    if fixed:
        command = info['Config'].get('Cmd') or []
        require('RetentionApiProbeApplication' in command and AT in command
                and info['HostConfig']['Memory'] == 2048 * 1024**2
                and info['HostConfig']['MemorySwap'] == 2048 * 1024**2
                and info['HostConfig']['NanoCpus'] == 1250000000, 'Unexpected API clock/resources')


def require_counts(value):
    require(value['articles']['total'] == EXPECTED['articles']
            and value['articles']['retained'] == EXPECTED['articles']
            and value['articles']['expired'] == 0
            and int(value['articles']['retained_identity_checksum']) == EXPECTED['articleChecksum']
            and value['currentMemberships']['retained'] == EXPECTED['memberships']
            and int(value['currentMemberships']['checksum']) == EXPECTED['membershipChecksum']
            and value['invalidStories'] == 0, 'Day-14 count/checksum/story oracle differs')


def require_day14(require_template=True):
    oracle = json.loads((TARGET / 'expected-retained.json').read_text(encoding='utf-8'))
    final = next(row for row in oracle['expectations'] if row['day'] == 14)
    require(final['atUtc'] == AT and final['articles'] ==
            {'count': EXPECTED['articles'], 'checksum': EXPECTED['articleChecksum']}
            and final['memberships'] ==
            {'count': EXPECTED['memberships'], 'checksum': EXPECTED['membershipChecksum']}
            and final['invalidStories'] == 0, 'Independent day-14 reference differs')
    rows = [json.loads(line) for line in (TARGET / 'day-14-inventory.jsonl').read_text(encoding='utf-8').splitlines()
            if line.startswith('{')]
    inventories = [row for row in rows if row.get('phase') == 'inventory']
    require(len(inventories) == 1 and inventories[0]['atUtc'] == AT, 'Completed day-14 inventory required')
    require_counts(inventories[0])
    # Live check independently confirms the file is current. No source/pilot DB is queried.
    value = query(DATABASE, f"""
SELECT json_build_object('database',current_database(),
 'articles',(SELECT json_build_object('total',count(*),'retained',count(*) FILTER(WHERE first_seen_at >= '2026-12-12T00:00:00Z'::timestamptz),
   'expired',count(*) FILTER(WHERE first_seen_at < '2026-12-12T00:00:00Z'::timestamptz),
   'retained_identity_checksum',sum(hashtextextended(id::text||':'||url_hash,0)::numeric)::text) FROM public.articles),
 'currentMemberships',(SELECT json_build_object('retained',count(*),
   'checksum',sum(hashtextextended(member.article_id::text||':'||member.story_id::text,0)::numeric)::text)
   FROM public.story_memberships member JOIN public.articles article ON article.id=member.article_id
   WHERE member.current_marker=1 AND article.first_seen_at >= '2026-12-12T00:00:00Z'::timestamptz),
 'invalidStories',(SELECT count(*) FROM public.stories story WHERE story.state<>'SUPERSEDED'
   AND EXISTS(SELECT 1 FROM public.story_memberships member JOIN public.articles article ON article.id=member.article_id
     WHERE member.story_id=story.id AND member.current_marker=1 AND article.first_seen_at >= '2026-12-12T00:00:00Z'::timestamptz)
   AND NOT EXISTS(SELECT 1 FROM public.story_memberships member JOIN public.articles article ON article.id=member.article_id
     WHERE member.story_id=story.id AND member.current_marker=1 AND article.url_hash=story.representative_article_ref
       AND article.first_seen_at >= '2026-12-12T00:00:00Z'::timestamptz)),
 'template',CASE WHEN {'TRUE' if require_template else 'FALSE'} THEN (SELECT json_build_object('id',snapshot.id,'members',
   (SELECT count(*) FROM public.story_snapshot_members member WHERE member.snapshot_id=snapshot.id),
   'readCount',run.read_article_count,'archiveCount',cardinality(archive.article_id_deltas))
   FROM public.story_snapshots snapshot JOIN public.story_publish_commits publication ON publication.snapshot_id=snapshot.id
   JOIN public.story_processing_runs run ON run.id=publication.run_id
   JOIN public.story_snapshot_retention archive ON archive.snapshot_id=snapshot.id
   WHERE snapshot.id=1014288000000+(SELECT id FROM gem131_seed.story_snapshots)
     AND snapshot.clustering_version_id=4 AND run.status='SUCCEEDED'
     AND snapshot.snapshot_watermark='2026-12-18T23:59:59.999Z'::timestamptz
     AND archive.completed_at IS NOT NULL) END);
""")
    require_counts(value)
    if not require_template:
        return None
    template = value['template']
    require(template is not None and template['members'] >= 500000
            and template['members'] == template['readCount'] == template['archiveCount'],
            'Final full day-14 snapshot is missing or incomplete')
    return template


def preserve_initial_api():
    destination = TARGET / 'initial-api-artifacts'
    if destination.exists():
        manifest = json.loads((destination / 'manifest.json').read_text(encoding='utf-8'))
        require(all(hashlib.sha256((destination / name).read_bytes()).hexdigest() == digest
                    for name, digest in manifest.items()), 'Initial API archive is incomplete or changed')
        return
    destination.mkdir()
    manifest = {}
    for source in sorted(TARGET.glob('api-*')):
        if source.is_file():
            shutil.copy2(source, destination / source.name)
            manifest[source.name] = hashlib.sha256(source.read_bytes()).hexdigest()
    (destination / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')


def resource_sample(name):
    info = json.loads(docker('inspect', name))[0]
    lines = docker('exec', name, 'cat', '/sys/fs/cgroup/memory.current',
                   '/sys/fs/cgroup/memory.peak', '/sys/fs/cgroup/memory.events').splitlines()
    return {'memoryBytes': int(lines[0]), 'memoryPeakBytes': int(lines[1]),
            'events': {key: int(value) for key, value in (line.split() for line in lines[2:])},
            'OOMKilled': info['State']['OOMKilled'], 'restartCount': info['RestartCount'],
            'limitBytes': info['HostConfig']['Memory'], 'nanoCpus': info['HostConfig']['NanoCpus']}


def container_logs(identifier):
    result = subprocess.run([*DOCKER, 'logs', identifier], capture_output=True,
                            text=True, encoding='utf-8', timeout=30, check=True)
    return result.stdout + result.stderr


def api_phase(postgres, output=TARGET):
    old = inspect_optional(API)
    if old is not None:
        require_api(old, postgres)
        require(not old['State']['Running'], 'Existing API must already be stopped')
        docker('rm', old['Id'])
    summary = {'status': 'failed', 'atUtc': AT, 'corpusOracle': EXPECTED, 'cleanupOverlapMeaning':
               'Completed logged batches during the 33 API requests; zero does not prove cleanup-under-load throughput.'}
    api_id = None
    process = None
    before = after = None
    launched = False
    try:
        require_idle()
        launched = True
        subprocess.run([sys.executable, str(HERE / 'launch_api.py'), '--at', AT], check=True, timeout=90)
        info = inspect_optional(API)
        require(info is not None, 'API launch did not create its container')
        require_api(info, postgres, fixed=True)
        api_id = info['Id']
        deadline = time.monotonic() + 180
        while True:
            info = json.loads(docker('inspect', api_id))[0]
            require(info['State']['Running'], 'API exited before readiness')
            logs = container_logs(api_id)
            if 'Tomcat started on port 8080' in logs and re.search(r'Started \w+Application in ', logs):
                break
            require(time.monotonic() < deadline, 'API readiness deadline exceeded')
            time.sleep(2)
        before = {name: resource_sample(name) for name in (API, POSTGRES)}
        with (output / 'post-growth-api-samples.jsonl').open('x', encoding='utf-8') as samples:
            command = [sys.executable, str(HERE / 'probe_api.py')]
            if output != TARGET:
                command.extend(['--output', str(output / 'api-probe.json')])
            process = subprocess.Popen(command)
            deadline = time.monotonic() + 2700
            while process.poll() is None:
                require(time.monotonic() < deadline, 'API probe deadline exceeded')
                sample = {'recordedAtUtc': datetime.now().astimezone().isoformat(),
                          'resources': {name: resource_sample(name) for name in (API, POSTGRES)}}
                samples.write(json.dumps(sample) + '\n')
                samples.flush()
                time.sleep(5)
            require(process.returncode == 0, 'Real API probe failed')
        report = json.loads((output / 'api-probe.json').read_text(encoding='utf-8'))
        require(report['status'] == 'passed' and len(report['requests']) == 33, 'Expected exactly 33 passing API checks')
        require(all(request['retentionHeaders']['x-data-available-to'] == AT for request in report['requests']),
                'API retention clock differs from final simulation time')
        after = {name: resource_sample(name) for name in (API, POSTGRES)}
        for name in before:
            require(not after[name]['OOMKilled'] and after[name]['restartCount'] == before[name]['restartCount']
                    and all(after[name]['events'].get(event, 0) == before[name]['events'].get(event, 0)
                            for event in ('oom', 'oom_kill', 'oom_group_kill')), 'OOM/restart occurred during API test')
        latencies = sorted(row['latencyMs'] for row in report['requests'])
        summary.update(status='passed', requests=33, p95Ms=latencies[31], maxMs=latencies[-1],
                       startedAtUtc=report['startedAtUtc'], completedAtUtc=report['completedAtUtc'])
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        try:
            info = inspect_optional(API) if launched else None
            if info is not None:
                require_api(info, postgres, fixed=True)
                require(api_id is None or api_id == info['Id'], 'API container identity changed')
                # Capture failure-time memory/OOM data too, before stopping.
                if info['State']['Running']:
                    after = {name: resource_sample(name) for name in (API, POSTGRES)}
                logs = container_logs(info['Id'])
                (output / 'post-growth-api.log').write_text(logs + '\n', encoding='utf-8')
                summary['resourcesBefore'] = before
                summary['resourcesAfter'] = after
                if before is not None and after is not None and any(
                        after[name]['OOMKilled'] or after[name]['restartCount'] != before[name]['restartCount']
                        or any(after[name]['events'].get(event, 0) != before[name]['events'].get(event, 0)
                               for event in ('oom', 'oom_kill', 'oom_group_kill')) for name in before):
                    summary['status'] = 'failed'
                summary['retentionBatchesTotal'] = logs.count('Seven-day retention batch:')
                summary['applicationErrorLines'] = sum(bool(re.search(r'\bERROR\b|OutOfMemoryError', line))
                                                       for line in logs.splitlines())
                if 'startedAtUtc' in summary:
                    start = datetime.fromisoformat(summary['startedAtUtc'].replace('Z', '+00:00'))
                    end = datetime.fromisoformat(summary['completedAtUtc'].replace('Z', '+00:00'))
                    summary['retentionBatchesDuringProbe'] = sum(
                        start <= datetime.fromisoformat(line.split()[0].replace('Z', '+00:00')) <= end
                        for line in logs.splitlines() if 'Seven-day retention batch:' in line)
        except Exception:
            summary['status'] = 'failed'
            raise
        finally:
            # Stop even if log/resource collection fails. Never stop PostgreSQL.
            info = inspect_optional(API) if launched else None
            if info is not None:
                require_api(info, postgres, fixed=True)
                require(api_id is None or api_id == info['Id'], 'API container identity changed')
                if info['State']['Running']:
                    docker('stop', '--time', '20', info['Id'])
                state = json.loads(docker('inspect', info['Id']))[0]['State']
                summary['stoppedState'] = {key: state[key] for key in ('Running', 'OOMKilled', 'ExitCode')}
                if state['OOMKilled'] or summary.get('applicationErrorLines', 0):
                    summary['status'] = 'failed'
            (output / 'post-growth-api-summary.json').write_text(json.dumps(summary, indent=2) + '\n', encoding='utf-8')
    require(summary['status'] == 'passed' and summary['applicationErrorLines'] == 0
            and not summary['stoppedState']['OOMKilled'] and not summary['stoppedState']['Running'],
            'Application errors or OOM recorded')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--vacuum-space', action='store_true', help='Ordinary VACUUM, then existing-extension FSM measurements')
    parser.add_argument('--api-only', action='store_true', help='Repeat only the 33 API checks; never run native compaction')
    parser.add_argument('--output-subdir', help='New evidence directory beneath engine/target/gem131-retention (API-only)')
    args = parser.parse_args()
    if args.api_only:
        if not args.output_subdir or args.vacuum_space:
            parser.error('--api-only requires --output-subdir and excludes --vacuum-space')
    elif args.output_subdir:
        parser.error('--output-subdir requires --api-only')
    require_idle()
    postgres = require_database()
    old_api = inspect_optional(API)
    if old_api is not None:
        require_api(old_api, postgres)
        require(not old_api['State']['Running'], 'API is already running')
    if args.api_only:
        output = TARGET / args.output_subdir
        require(output.resolve().parent == TARGET.resolve() and not output.exists(),
                'API-only output must be a new direct subdirectory of the evidence directory')
        require_day14(require_template=False)
        output.mkdir()
        api_phase(postgres, output)
        require_idle()
        require_database()
        require_day14(require_template=False)
        print(json.dumps({'phase': 'post-growth-api-only-complete', 'apiRequests': 33, 'output': str(output)}))
        return
    for name in ('post-growth-api-summary.json', 'native-compaction-probe.jsonl'):
        require(not (TARGET / name).exists(), 'Post-growth evidence already exists; preserve/review before rerunning')
    template = require_day14()
    preserve_initial_api()
    api_phase(postgres)
    require_idle()
    require_database()
    require_day14()
    subprocess.run([sys.executable, str(HERE / 'run_copy.py'), 'native-probe',
                    '--template-snapshot', str(template['id']), '--at', AT,
                    '--output', 'native-compaction-probe.jsonl'], check=True)
    if args.vacuum_space:
        require_idle()
        require_database()
        subprocess.run([sys.executable, str(HERE / 'space_copy.py'), 'vacuum',
                        '--output', 'post-growth-vacuum.log'], check=True)
        # space_copy's generic space mode creates the extension. This final FSM
        # check instead requires it already installed, avoiding schema changes.
        sql = (HERE / 'measure_space.sql').read_text(encoding='utf-8').replace(
            'CREATE EXTENSION IF NOT EXISTS pg_freespacemap WITH SCHEMA public;', '')
        result = subprocess.run([*DOCKER, 'exec', '-i', '-e',
                                 'PGOPTIONS=-c default_transaction_read_only=on -c statement_timeout=120s',
                                 POSTGRES, 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', 'gne', '-d', DATABASE],
                                input=sql, text=True, encoding='utf-8', capture_output=True, timeout=150)
        (TARGET / 'post-growth-space.jsonl').write_text(result.stdout, encoding='utf-8')
        require(result.returncode == 0, 'Final FSM measurement failed (existing pg_freespacemap required)')
    print(json.dumps({'phase': 'post-growth-complete', 'apiRequests': 33, 'templateMembers': template['members'],
                      'nativeProbe': 'native-compaction-probe.jsonl', 'vacuumSpace': args.vacuum_space}))


if __name__ == '__main__':
    main()
