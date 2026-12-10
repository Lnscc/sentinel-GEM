"""Run only the explicitly owned local GEM-131 copy with fixed resource limits."""
import argparse
import json
from pathlib import Path
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
DOCKER = ['docker', '--host', 'npipe:////./pipe/dockerDesktopLinuxEngine']
POSTGRES = 'gem131-retention-postgres'


def docker(*args):
    result = subprocess.run([*DOCKER, *args], capture_output=True, text=True, encoding='utf-8', timeout=30)
    if result.returncode:
        raise RuntimeError(result.stderr[:500])
    return result.stdout.strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['inventory', 'migrate', 'clean', 'cohort-ready', 'native-probe', 'native-finish-existing', 'gc-plan', 'refresh-plan'])
    parser.add_argument('--cohort', type=int, choices=range(1, 61))
    parser.add_argument('--template-snapshot', type=int)
    parser.add_argument('--probe-base', '--native-base', type=int, default=2_000_000_000_000)
    parser.add_argument('--at', default='2026-12-06T21:45:00Z')
    parser.add_argument('--batch', type=int, default=100)
    parser.add_argument('--limit', type=int, default=1)
    parser.add_argument('--members', type=int, default=5000)
    parser.add_argument('--dependencies', type=int, default=1000, help='Reference/source rows per chunk; normal application default is 1000')
    parser.add_argument('--vacuum-after-core', action='store_true', help='Benchmark-only ordinary public-table VACUUM after article cleanup commits')
    parser.add_argument('--output', required=True)
    parser.add_argument('--maintenance', action='store_true', help='Same total 2 CPUs/3200 MiB, prioritizing offline PostgreSQL cleanup')
    args = parser.parse_args()
    if args.vacuum_after_core and args.mode != 'clean':
        parser.error('--vacuum-after-core requires clean mode')
    native = args.mode in ('native-probe', 'native-finish-existing')
    if native and (args.maintenance or args.template_snapshot is None):
        parser.error('Native modes require --template-snapshot and normal resource allocation; --at is first publication')
    if args.mode == 'native-finish-existing' and (args.probe_base != 2_000_000_000_000 or args.at != '2026-12-19T00:00:00Z'):
        parser.error('native-finish-existing is restricted to the original day-14 fixture')
    database_memory, database_cpu = (2304, 1750000000) if args.maintenance else (1152, 750000000)
    runner_memory, runner_cpu, heap = (896, '0.25', 512) if args.maintenance else (2048, '1.25', 1536)
    info = json.loads(docker('inspect', POSTGRES))[0]
    if (info['Config'].get('Labels', {}).get('codex.task') != 'gem131-retention'
            or info['HostConfig']['NetworkMode'] != 'gem131-retention-test'
            or info['HostConfig']['Memory'] != database_memory * 1024**2
            or info['HostConfig']['MemorySwap'] != database_memory * 1024**2
            or info['HostConfig']['NanoCpus'] != database_cpu):
        raise RuntimeError('Unexpected database runner ownership, isolation or limits')
    network = json.loads(docker('network', 'inspect', 'gem131-retention-test'))[0]
    if not network['Internal']:
        raise RuntimeError('External networking is forbidden')
    target = ROOT / 'engine/target/gem131-retention' / args.output
    if target.parent.resolve() != (ROOT / 'engine/target/gem131-retention').resolve():
        raise RuntimeError('Output must remain in the owned benchmark directory')
    target.parent.mkdir(exist_ok=True, parents=True)
    if native:
        if target.exists():
            raise RuntimeError('Native evidence already exists; choose a new output file')
        if docker('container', 'ls', '-aq', '--filter', 'name=^/gem131-copy-runner$'):
            raise RuntimeError('An existing copy runner must finish before native measurement')
        if docker('container', 'ls', '-q', '--filter', 'name=^/gem131-api-probe$'):
            raise RuntimeError('Stop the owned API before measuring native compaction')
    if args.mode == 'clean' or native:
        # Capture the overlap after a new day has arrived and before old rows go.
        # End-of-day inventories alone can miss temporary filesystem pressure.
        point = json.loads(docker('exec', '-e',
            'PGOPTIONS=-c default_transaction_read_only=on -c statement_timeout=5000', POSTGRES,
            'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', 'gne', '-d', 'gem131_test_20261206',
            '-c', """SELECT json_build_object('recordedAtUtc',clock_timestamp(),
              'applicationRelationBytes',(SELECT sum(pg_total_relation_size(relid)) FROM pg_stat_user_tables WHERE schemaname='public'),
              'walAllocatedBytes',(SELECT sum(size) FROM pg_ls_waldir()),
              'maxWalSize',current_setting('max_wal_size'))"""))
        point.update(phase='before-' + args.mode, sample=args.output, atUtc=args.at)
        with (target.parent / 'storage-points.jsonl').open('a', encoding='utf-8') as output:
            output.write(json.dumps(point) + '\n')
        print(json.dumps(point), flush=True)
    command = [*DOCKER, 'run', '--rm', '--name', 'gem131-copy-runner', '--label', 'codex.task=gem131-retention',
               '--network', f'container:{POSTGRES}', '--cpus', runner_cpu,
               '--memory', f'{runner_memory}m', '--memory-swap', f'{runner_memory}m']
    for folder, mount in [('gem131-retention-classes', '/runner'), ('classes', '/appclasses'),
                          ('gem131-runtime-libs', '/libs')]:
        command.extend(['--mount', f'type=bind,source={ROOT / "engine/target" / folder},target={mount},readonly'])
    command.extend(['--entrypoint', 'java', 'eclipse-temurin:21-jre-alpine', f'-Xmx{heap}m',
                    '-cp', '/appclasses:/runner:/libs/*'])
    if native:
        command.extend(['com.example.globalnewsenginev1.stories.snapshot.NativeCompactionProbe',
                        str(args.template_snapshot), str(args.probe_base), args.at])
        if args.mode == 'native-finish-existing':
            command.extend(['256', 'finish-existing'])
    elif args.mode == 'gc-plan':
        command.append('ArtifactGcPlanProbe')
    elif args.mode == 'refresh-plan':
        command.append('StoryRefreshPlanProbe')
    else:
        command.extend(['RetentionCopyRunner', args.mode, args.at])
    if args.mode == 'clean':
        command.extend([str(args.batch), str(args.limit), str(args.members), str(args.dependencies)])
        if args.vacuum_after_core:
            command.append('--vacuum-after-core')
    elif args.mode == 'cohort-ready':
        if args.cohort is None:
            parser.error('--cohort is required for cohort-ready')
        command.append(str(args.cohort))
    started = time.monotonic()
    with target.open('w', encoding='utf-8') as output:
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   text=True, encoding='utf-8')
        for line in process.stdout:
            output.write(line)
            output.flush()
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            phase = row.get('phase')
            noisy_native = phase in ('native-probe-prepare-page', 'native-probe-compact-batch') and not row.get('complete')
            if not noisy_native and (phase != 'clean' or row.get('batch', 0) % 20 == 0):
                print(json.dumps({k: row[k] for k in ('phase', 'batch', 'seconds', 'articlesSelected',
                                                     'removedRows', 'databaseBytes', 'articles') if k in row}), flush=True)
        result = process.wait()
    print(json.dumps({'exitCode': result, 'seconds': round(time.monotonic() - started, 3), 'log': str(target)}), flush=True)
    raise SystemExit(result)


if __name__ == '__main__':
    main()
