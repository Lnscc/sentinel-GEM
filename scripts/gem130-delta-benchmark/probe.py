"""Finite aggregate API/cgroup sampler for the isolated GEM-130 containers."""
import argparse
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import re
import subprocess
import time

ENDPOINT = 'npipe:////./pipe/dockerDesktopLinuxEngine'
ENGINE, POSTGRES = 'gem130-delta-engine', 'gem130-delta-postgres'
MIB = 1024 * 1024
API_PATHS = (
    ('articles', '/articles?limit=1'),
    ('stories', '/stories?from=2026-12-03T03:00:00Z&to=2026-12-04T03:00:00Z&limit=1'),
    ('statistics', '/statistics?from=2026-12-03T03:00:00Z&to=2026-12-04T03:00:00Z'),
)
STATE_FORMAT = ('{"id":{{json .Id}},"running":{{json .State.Running}},'
                '"status":{{json .State.Status}},"oomKilled":{{json .State.OOMKilled}},'
                '"restartCount":{{json .RestartCount}}}')


def docker(*args, timeout=15, check=True):
    # Pin every command; changing the user's selected context cannot redirect it.
    environment = os.environ.copy()
    environment.pop('DOCKER_HOST', None)
    environment.pop('DOCKER_CONTEXT', None)
    result = subprocess.run(['docker', '--host', ENDPOINT, *args], capture_output=True,
                            text=True, encoding='utf-8', timeout=timeout, env=environment)
    if check and result.returncode:
        raise RuntimeError(f'Docker {args[0]} failed (exit {result.returncode})')
    return result


def preflight():
    override = os.environ.get('DOCKER_HOST')
    if override and not override.startswith('npipe://'):
        raise RuntimeError('Remote DOCKER_HOST is forbidden')
    context = json.loads(docker('context', 'inspect', 'desktop-linux').stdout)[0]
    if context['Endpoints']['docker']['Host'] != ENDPOINT:
        raise RuntimeError('Expected the verified local Docker Desktop named pipe')
    metadata = {}
    for name, cpu, memory in ((POSTGRES, 750000000, 1152 * MIB), (ENGINE, 1250000000, 2048 * MIB)):
        info = json.loads(docker('inspect', name).stdout)[0]
        host = info['HostConfig']
        if info['Config'].get('Labels', {}).get('codex.task') != 'gem130-delta':
            raise RuntimeError('Container ownership label mismatch')
        if host['NanoCpus'] != cpu or host['Memory'] != memory or host['MemorySwap'] != memory:
            raise RuntimeError('Unexpected CPU/RAM/swap limits')
        metadata[name] = {'id': info['Id'], 'imageId': info['Image'],
                          'nanoCpus': cpu, 'memoryLimitBytes': memory, 'network': host['NetworkMode']}
    if metadata[POSTGRES]['network'] != 'none' or metadata[ENGINE]['network'] not in (
            'container:' + metadata[POSTGRES]['id'], 'container:' + POSTGRES):
        raise RuntimeError('Expected an engine sharing the network-none PostgreSQL namespace')
    return metadata


def sample(name):
    result = json.loads(docker('inspect', name, '--format', STATE_FORMAT).stdout)
    if result['running']:
        response = docker('exec', name, 'sh', '-c',
            'cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak /sys/fs/cgroup/memory.events', check=False)
        if response.returncode:
            result['cgroupReadExitCode'] = response.returncode
        else:
            lines = response.stdout.splitlines()
            result['memoryCurrentBytes'], result['memoryPeakBytes'] = int(lines[0]), int(lines[1])
            result['memoryEvents'] = {key: int(count) for key, count in (line.split() for line in lines[2:])}
        if name == POSTGRES:
            temporary = docker('exec', name, 'psql', '-X', '-qAt', '-U', 'gne', '-d', 'gne',
                               '-c', 'SELECT coalesce(sum(size),0) FROM pg_ls_tmpdir()', check=False)
            if temporary.returncode == 0:
                result['observedPostgresTempBytes'] = int(temporary.stdout.strip())
    return result


def request(name, path, seconds_left):
    began = time.perf_counter()
    timeout = max(0.1, min(50, seconds_left))
    try:
        response = docker('exec', ENGINE, 'wget', '-S', '-O', '-', '-T',
                          str(max(1, math.ceil(min(45, timeout)))), 'http://127.0.0.1:8080' + path,
                          timeout=timeout, check=False)
        stdout, stderr, exit_code, timed_out = response.stdout, response.stderr, response.returncode, False
    except subprocess.TimeoutExpired as error:
        stdout, stderr, exit_code, timed_out = '', error.stderr or '', None, True
        if isinstance(stderr, bytes):
            stderr = stderr.decode('utf-8', errors='replace')
    statuses = [int(code) for code in re.findall(r'^\s*HTTP/\S+\s+(\d{3})\b', stderr, re.MULTILINE)]
    result = {'endpoint': name, 'elapsedMs': (time.perf_counter() - began) * 1000,
              'exitCode': exit_code, 'timedOut': timed_out,
              'httpStatuses': statuses, 'httpStatus': statuses[-1] if statuses else None,
              'validJson': False, 'contractValid': False}
    try:
        payload = json.loads(stdout)
        result['validJson'] = True
        result['jsonType'] = type(payload).__name__
        if isinstance(payload, dict):
            if name in ('articles', 'stories'):
                items = payload.get(name)
                result['contractValid'] = isinstance(items, list)
                result['itemCount'] = len(items) if isinstance(items, list) else None
                if type(payload.get('total')) in (int, float):
                    result['total'] = payload['total']
            else:
                metrics = payload.get('metrics')
                result['contractValid'] = isinstance(metrics, list)
                result['metrics'] = {metric['id']: metric['value'] for metric in metrics or []
                    if isinstance(metric, dict) and metric.get('id') in ('processedArticles', 'assignedArticles')
                    and type(metric.get('value')) in (int, float)}
    except (ValueError, TypeError):
        pass
    result['passed'] = (exit_code == 0 and not timed_out and result['httpStatus'] == 200
                        and result['validJson'] and result['contractValid'])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--seconds', type=float, default=600)
    parser.add_argument('--interval', type=float, default=10)
    args = parser.parse_args()
    if not math.isfinite(args.seconds) or not math.isfinite(args.interval) or args.seconds <= 0 or args.interval <= 0:
        parser.error('duration and interval must be finite and positive')
    output = args.output.resolve()
    if output.exists():
        parser.error('output already exists; preserve the previous probe')
    result = {'status': 'running', 'dockerEndpoint': ENDPOINT, 'containers': preflight(),
              'startedAtUtc': datetime.now(timezone.utc).isoformat(),
              'requestedSeconds': args.seconds, 'intervalSeconds': args.interval, 'samples': [],
              'limitations': ['Local resource-limited copy; not production or a normal-pipeline capacity proof.',
                  'API reads copied application data during external delta conversion/reconstruction.',
                  'cgroup memory.peak is cumulative and may include pre-probe restore/warmup at earlier limits.',
                  'The Windows sampler and Docker host overhead are outside the container limits.']}
    output.parent.mkdir(parents=True, exist_ok=True)

    def save():
        temporary = output.with_name(output.name + '.tmp')
        temporary.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        temporary.replace(output)

    def resources():
        return {name: sample(name) for name in (POSTGRES, ENGINE)}

    try:
        result['baseline'] = resources()
        began = time.monotonic()
        deadline = began + args.seconds
        save()
        while time.monotonic() < deadline:
            iteration = time.monotonic()
            before = resources()
            remaining = deadline - time.monotonic()
            # Do not shorten a valid 45-second request merely because the sampler
            # is near its deadline. The actual observation duration is recorded.
            if remaining < 50:
                break
            name, path = API_PATHS[len(result['samples']) % len(API_PATHS)]
            measurement = {'atUtc': datetime.now(timezone.utc).isoformat(),
                'elapsedSeconds': iteration - began, 'before': before,
                'request': request(name, path, remaining), 'after': resources()}
            result['samples'].append(measurement)
            save()
            print(json.dumps({'sample': len(result['samples']), 'endpoint': name,
                'passed': measurement['request']['passed'],
                'httpStatus': measurement['request']['httpStatus'],
                'elapsedMs': measurement['request']['elapsedMs']}), flush=True)
            time.sleep(max(0, min(args.interval - (time.monotonic() - iteration), deadline - time.monotonic())))
        result['final'] = resources()
        summary = {}
        safe = True
        for name in (POSTGRES, ENGINE):
            observations = [result['baseline'][name], result['final'][name]] + [
                entry[phase][name] for entry in result['samples'] for phase in ('before', 'after')]
            baseline, final = result['baseline'][name], result['final'][name]
            events = {key: final.get('memoryEvents', {}).get(key, 0) - baseline.get('memoryEvents', {}).get(key, 0)
                      for key in ('oom', 'oom_kill', 'oom_group_kill')}
            resource_ok = (all(item['running'] and not item['oomKilled'] and 'memoryEvents' in item
                               and item['id'] == result['containers'][name]['id'] for item in observations)
                and all(item['restartCount'] == baseline['restartCount'] for item in observations)
                and all(count == 0 for count in events.values()))
            safe = safe and resource_ok
            summary[name] = {'passed': resource_ok, 'oomEventDeltas': events,
                'restartDelta': final['restartCount'] - baseline['restartCount'],
                'maxObservedMemoryBytes': max(item.get('memoryCurrentBytes', 0) for item in observations),
                'baselineLifetimePeakBytes': baseline.get('memoryPeakBytes'),
                'finalLifetimePeakBytes': final.get('memoryPeakBytes')}
            if name == POSTGRES:
                summary[name]['maxObservedPostgresTempBytes'] = max(
                    item.get('observedPostgresTempBytes', 0) for item in observations)
        result['resourceSummary'] = summary
        result['failedRequests'] = sum(not entry['request']['passed'] for entry in result['samples'])
        result['coveredEndpoints'] = sorted({entry['request']['endpoint'] for entry in result['samples']})
        result['actualSeconds'] = time.monotonic() - began
        result['status'] = 'passed' if safe and result['failedRequests'] == 0 and len(result['coveredEndpoints']) == 3 else 'failed'
        save()
        print(json.dumps({'status': result['status'], 'samples': len(result['samples']),
                          'failedRequests': result['failedRequests'], 'output': str(output)}), flush=True)
        if result['status'] != 'passed':
            raise SystemExit(1)
    except Exception as error:
        result['status'], result['errorType'] = 'failed', type(error).__name__
        save()
        raise RuntimeError('Isolated probe failed; inspect aggregate output') from None


if __name__ == '__main__':
    main()
