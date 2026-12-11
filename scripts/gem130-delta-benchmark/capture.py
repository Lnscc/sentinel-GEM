"""Stream a read-only copy of active gne to a new local backup; never stage it on the VPS."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import time


def main():
    destination = Path(sys.argv[1]).resolve()
    if destination.exists() or destination.with_suffix('.partial').exists():
        raise SystemExit('Refusing to overwrite an existing backup')
    destination.parent.mkdir(parents=True, exist_ok=True)
    partial = destination.with_suffix('.partial')
    error_path = destination.with_suffix('.stderr.log')
    started = time.time()
    remote = (
        'docker exec -e "PGOPTIONS=-c default_transaction_read_only=on" '
        'sentinel-gem-vps-postgres-1 nice -n 19 '
        'pg_dump -U gne -d gne --format=custom --compress=1 '
        '--no-owner --no-acl --lock-wait-timeout=5s'
    )
    with partial.open('xb') as output, error_path.open('xb') as errors:
        process = subprocess.Popen(
            ['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10',
             '-o', 'StrictHostKeyChecking=yes', 'deploy@23.92.78.253', remote],
            stdout=output, stderr=errors,
        )
        try:
            while process.poll() is None:
                time.sleep(10)
                print(json.dumps({'elapsedSeconds': round(time.time()-started),
                                  'bytes': partial.stat().st_size}), flush=True)
                if time.time()-started > 3600:
                    raise TimeoutError('Copy exceeded one hour')
            if process.returncode:
                raise RuntimeError(f'Copy failed: exit {process.returncode}; see {error_path}')
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=20)
    if partial.stat().st_size == 0:
        raise RuntimeError('Empty backup')
    partial.rename(destination)
    with destination.open('rb') as source:
        digest = hashlib.file_digest(source, 'sha256').hexdigest()
    manifest = {'source': 'active gne, consistent pg_dump snapshot, not the offline archive',
                'startedAtUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(started)),
                'completedAtUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
                'bytes': destination.stat().st_size, 'sha256': digest,
                'elapsedSeconds': round(time.time()-started, 3)}
    destination.with_suffix('.manifest.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')
    print(json.dumps(manifest), flush=True)


if __name__ == '__main__':
    main()
