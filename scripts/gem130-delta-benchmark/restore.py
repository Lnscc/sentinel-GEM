"""Restore the captured dump into the new, network-isolated GEM-130 container."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import time

CONTAINER = 'gem130-delta-postgres'
DOCKER = ['docker', '--host', 'npipe:////./pipe/dockerDesktopLinuxEngine']


def main():
    dump = Path(sys.argv[1]).resolve(strict=True)
    info = json.loads(subprocess.check_output([*DOCKER, 'inspect', CONTAINER], text=True))[0]
    if info['Config']['Labels'].get('codex.task') != 'gem130-delta' or info['HostConfig']['NetworkMode'] != 'none':
        raise SystemExit('Not the isolated task container')
    tables = subprocess.check_output([*DOCKER, 'exec', CONTAINER, 'psql', '-X', '-qAt', '-U', 'gne', '-d', 'gne',
                                     '-c', "SELECT count(*) FROM pg_tables WHERE schemaname='public'"], text=True).strip()
    if tables != '0':
        raise SystemExit('Refusing to restore over an existing public database')
    # Stage sequentially inside Linux: random custom-archive seeks over a
    # Windows file mount are slow, as is Docker's named-pipe archive API.
    image = info['Image']
    volume = next(mount['Name'] for mount in info['Mounts']
                  if mount['Destination'] == '/var/lib/postgresql/data')
    if volume != 'gem130-delta-data-20261205':
        raise SystemExit('Unexpected test data volume')
    subprocess.run([*DOCKER, 'run', '--rm', '--name', 'gem130-delta-stage',
                    '--label', 'codex.task=gem130-delta', '--network', 'none',
                    '--cpus', '1', '--memory', '512m', '--memory-swap', '512m',
                    '--mount', f'type=bind,source={dump},target=/backup.dump,readonly',
                    '--mount', f'type=volume,source={volume},target=/data',
                    '--entrypoint', 'cp', image, '--no-clobber', '/backup.dump',
                    '/data/gem130-source.dump'], check=True)
    size = int(subprocess.check_output([*DOCKER, 'exec', CONTAINER, 'stat', '-c', '%s',
                                       '/var/lib/postgresql/data/gem130-source.dump'], text=True).strip())
    if size != dump.stat().st_size:
        raise SystemExit('Staged archive size differs; refusing restore')
    with dump.open('rb') as source:
        source_digest = hashlib.file_digest(source, 'sha256').hexdigest()
    staged_digest = subprocess.check_output([*DOCKER, 'exec', CONTAINER, 'sha256sum',
                                           '/var/lib/postgresql/data/gem130-source.dump'], text=True).split()[0]
    if staged_digest != source_digest:
        raise SystemExit('Staged archive SHA-256 differs; refusing restore')
    log_path = dump.with_name(dump.stem + f'.restore-{int(time.time())}.log')
    started = time.monotonic()
    with log_path.open('x', encoding='utf-8') as log:
        process = subprocess.Popen([*DOCKER, 'run', '--rm', '--name', 'gem130-delta-restore',
                                    '--label', 'codex.task=gem130-delta',
                                    '--network', f'container:{CONTAINER}', '--cpus', '1',
                                    '--memory', '512m', '--memory-swap', '512m',
                                    '--mount', f'type=volume,source={volume},target=/data,readonly',
                                    '-e', 'PGPASSWORD=gem130-disposable-local',
                                    '--entrypoint', 'pg_restore', image,
                                    '-h', '127.0.0.1', '-U', 'gne', '-d', 'gne',
                                    '--no-owner', '--no-acl', '--jobs=2', '--exit-on-error', '--verbose',
                                    '/data/gem130-source.dump'], stdout=log, stderr=subprocess.STDOUT)
        try:
            while process.poll() is None:
                time.sleep(10)
                print(json.dumps({'restoreElapsedSeconds': round(time.monotonic()-started),
                                  'logBytes': log_path.stat().st_size}), flush=True)
            if process.returncode:
                raise RuntimeError(f'Restore failed; see {log_path}')
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=20)
    print(json.dumps({'restoreComplete': True, 'seconds': round(time.monotonic()-started, 3)}), flush=True)


if __name__ == '__main__':
    main()
