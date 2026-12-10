"""Run finite daily storage cohorts against the explicitly owned offline copy.

Each compressed simulation day includes ordinary VACUUM/ANALYZE, allowing reuse
of deleted space as a healthy database would during a real day. Never VACUUM FULL.
"""
import argparse
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import subprocess
import sys
import time

import cohort
from run_copy import DOCKER, POSTGRES, ROOT, docker


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--first', type=int, default=1)
    parser.add_argument('--last', type=int, default=14)
    parser.add_argument('--normal', action='store_true', help='Use normal PostgreSQL/API memory allocation')
    parser.add_argument('--resume-first', action='store_true', help='Resume an already committed first cohort without inserting it again')
    parser.add_argument('--vacuum-after-core', action='store_true', help='Benchmark-only ordinary VACUUM once article cleanup commits')
    args = parser.parse_args()
    if not 1 <= args.first <= args.last <= 60:
        parser.error('Require 1 <= first <= last <= 60')
    info = json.loads(docker('inspect', POSTGRES))[0]
    if (info['Config'].get('Labels', {}).get('codex.task') != 'gem131-retention'
            or info['HostConfig']['NetworkMode'] != 'gem131-retention-test'):
        raise RuntimeError('Expected owned isolated PostgreSQL')
    target = ROOT / 'engine/target/gem131-retention'
    for day in range(args.first, args.last + 1):
        started = time.monotonic()
        resuming = args.resume_first and day == args.first
        if resuming:
            marker = docker('exec', POSTGRES, 'psql', '-X', '-qAt', '-U', 'gne', '-d', cohort.DATABASE,
                            '-c', 'SELECT cohort FROM gem131_seed.replay_corpus_marker WHERE singleton=1')
            if marker != str(day):
                raise RuntimeError('Resume requires the exact committed cohort marker')
        else:
            sql = cohort.append(day)
            with (target / f'day-{day:02}-append.log').open('w', encoding='utf-8') as output:
                result = subprocess.run([*DOCKER, 'exec', '-i', POSTGRES, 'psql', '-X', '-At',
                                         '-U', 'gne', '-d', cohort.DATABASE],
                                        input=sql, text=True, encoding='utf-8', stdout=output, stderr=subprocess.STDOUT)
            if result.returncode:
                raise RuntimeError(f'Day {day} append failed; inspect owned log')
        at = max(datetime(2026, 12, 6, 21, 45, tzinfo=timezone.utc),
                 datetime(2026, 12, 5, tzinfo=timezone.utc) + timedelta(days=day))
        timestamp = at.isoformat().replace('+00:00', 'Z')
        for mode, extra, suffix in [('cohort-ready', ['--cohort', str(day)], 'ready'),
                                    ('clean', ['--batch', '100', '--members', '5000', '--limit', '20000'], 'clean'),
                                    ('inventory', [], 'inventory')]:
            if mode == 'clean' and args.vacuum_after_core:
                extra.append('--vacuum-after-core')
            if mode == 'inventory':
                vacuum = cohort.guard() + r"""
SELECT format('VACUUM (ANALYZE) public.%I;', c.relname)
FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
WHERE n.nspname='public' AND c.relkind='r' ORDER BY c.relname
\gexec
"""
                with (target / f'day-{day:02}-vacuum.log').open('w', encoding='utf-8') as output:
                    subprocess.run([*DOCKER, 'exec', '-i', POSTGRES, 'psql', '-X', '-At',
                                    '-U', 'gne', '-d', cohort.DATABASE], input=vacuum, text=True,
                                   encoding='utf-8', stdout=output, stderr=subprocess.STDOUT, check=True)
            subprocess.run([sys.executable, str(Path(__file__).with_name('run_copy.py')), mode,
                            *([] if args.normal else ['--maintenance']), '--at', timestamp, '--output', f'day-{day:02}-{suffix}{"-resumed" if resuming and mode != "inventory" else ""}.jsonl',
                            *extra], check=True)
        print(json.dumps({'phase': 'day-complete', 'day': day, 'atUtc': timestamp,
                          'seconds': round(time.monotonic() - started, 3)}), flush=True)


if __name__ == '__main__':
    main()
