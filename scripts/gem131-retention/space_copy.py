"""Measure or compact only the explicitly owned disposable PostgreSQL copy."""
import argparse
import json
from pathlib import Path
import subprocess
import time

import cohort
from run_copy import DOCKER, POSTGRES, ROOT, docker


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('vacuum', 'compact', 'space'))
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    info = json.loads(docker('inspect', POSTGRES))[0]
    if (info['Config'].get('Labels', {}).get('codex.task') != 'gem131-retention'
            or info['HostConfig']['NetworkMode'] != 'gem131-retention-test'
            or not json.loads(docker('network', 'inspect', 'gem131-retention-test'))[0]['Internal']):
        raise RuntimeError('Expected owned isolated PostgreSQL')
    target = ROOT / 'engine/target/gem131-retention' / args.output
    if target.parent.resolve() != (ROOT / 'engine/target/gem131-retention').resolve():
        raise RuntimeError('Output must remain in owned benchmark directory')
    if args.mode == 'space':
        sql = Path(__file__).with_name('measure_space.sql').read_text(encoding='utf-8')
    else:
        options = 'FULL, ANALYZE, VERBOSE' if args.mode == 'compact' else 'ANALYZE, VERBOSE'
        sql = cohort.guard() + rf"""
SELECT format('VACUUM ({options}) public.%I;',c.relname)
FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
WHERE n.nspname='public' AND c.relkind='r' ORDER BY c.relname
\gexec
"""
    started = time.monotonic()
    with target.open('w', encoding='utf-8') as output:
        result = subprocess.run([*DOCKER, 'exec', '-i', POSTGRES, 'psql', '-X', '-q', '-At',
                                 '-U', 'gne', '-d', cohort.DATABASE], input=sql, text=True,
                                encoding='utf-8', stdout=output, stderr=subprocess.STDOUT)
    print(json.dumps({'phase': args.mode, 'exitCode': result.returncode,
                      'seconds': round(time.monotonic() - started, 3), 'log': str(target)}))
    raise SystemExit(result.returncode)


if __name__ == '__main__':
    main()
