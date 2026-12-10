"""Read-only aggregate oracle for the owned GEM-131 replay; never reads inserted cohorts."""
from datetime import date, datetime, timedelta, timezone
import json
from pathlib import Path
import subprocess

from run_copy import DOCKER, POSTGRES, ROOT, docker

TARGET = ROOT / 'engine/target/gem131-retention'
DATABASE = 'gem131_test_20261206'


def query(database, sql):
    options = ('-c default_transaction_read_only=on -c statement_timeout=90s '
               '-c lock_timeout=2s -c timezone=UTC -c max_parallel_workers_per_gather=0 '
               '-c work_mem=8MB')
    result = subprocess.run([*DOCKER, 'exec', '-i', '-e', f'PGOPTIONS={options}', POSTGRES,
                             'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', 'gne', '-d', database],
                            input='BEGIN READ ONLY;\n' + sql + '\nCOMMIT;\n',
                            capture_output=True, text=True, encoding='utf-8', timeout=110)
    if result.returncode:
        raise RuntimeError(f'Read-only aggregate query failed in {database}: {result.stderr[:500]}')
    value = json.loads(result.stdout)
    if value['database'] != database:
        raise RuntimeError('Unexpected database')
    return value


def main():
    info = json.loads(docker('inspect', POSTGRES))[0]
    if (info['Config'].get('Labels', {}).get('codex.task') != 'gem131-retention'
            or info['HostConfig']['NetworkMode'] != 'gem131-retention-test'
            or not info['State']['Running']):
        raise RuntimeError('Expected running owned isolated PostgreSQL')
    if not json.loads(docker('network', 'inspect', 'gem131-retention-test'))[0]['Internal']:
        raise RuntimeError('Expected internal network')
    original = query('gne', """
WITH article_days AS (
 SELECT (first_seen_at AT TIME ZONE 'UTC')::date AS "day",count(*) AS count,
        sum(hashtextextended(id::text||':'||url_hash,0)::numeric)::text checksum
 FROM public.articles GROUP BY 1
), membership_days AS (
 SELECT (article.first_seen_at AT TIME ZONE 'UTC')::date AS "day",count(*) AS count,
        sum(hashtextextended(member.article_id::text||':'||member.story_id::text,0)::numeric)::text checksum
 FROM public.story_memberships member JOIN public.articles article ON article.id=member.article_id
 WHERE member.current_marker=1 GROUP BY 1
)
SELECT json_build_object('database',current_database(),
 'articles',(SELECT json_agg(article_days ORDER BY "day") FROM article_days),
 'memberships',(SELECT json_agg(membership_days ORDER BY "day") FROM membership_days));
""")
    cohorts = query(DATABASE, """
WITH articles AS (
 SELECT cohort,count(*) count,
   sum(hashtextextended((seed.id+1000000000000+cohort::bigint*1000000000)::text||':'||
       gem131_seed.hash(seed.url_hash,cohort),0)::numeric)::text checksum
 FROM gem131_seed.articles seed CROSS JOIN generate_series(1,14) cohort GROUP BY cohort
), memberships AS (
 SELECT cohort,count(*) count,
   sum(hashtextextended((seed.article_id+1000000000000+cohort::bigint*1000000000)::text||':'||
       gem131_seed.uuid(seed.story_id,cohort)::text,0)::numeric)::text checksum
 FROM gem131_seed.story_memberships seed CROSS JOIN generate_series(1,14) cohort
 WHERE seed.current_marker=1 GROUP BY cohort
)
SELECT json_build_object('database',current_database(),
 'articles',(SELECT json_agg(articles ORDER BY cohort) FROM articles),
 'memberships',(SELECT json_agg(memberships ORDER BY cohort) FROM memberships));
""")
    for family in ('articles', 'memberships'):
        for row in original[family] + cohorts[family]:
            row['checksum'] = int(row['checksum'] or 0)
        if any(date.fromisoformat(row['day']) >= date(2026, 12, 6) for row in original[family]):
            raise RuntimeError('Original source exceeds the documented UTC time range')
    if any(row['count'] != 115420 for row in cohorts['articles']):
        raise RuntimeError('Expected complete 115420-article seed')
    if any(row['count'] != 48500 for row in cohorts['memberships']):
        raise RuntimeError('Expected complete 48500-membership seed')
    expectations = []
    differences = []
    checked = []
    for number in range(2, 15):
        at = max(datetime(2026, 12, 6, 21, 45, tzinfo=timezone.utc),
                 datetime(2026, 12, 5, tzinfo=timezone.utc) + timedelta(days=number))
        cutoff = (at - timedelta(days=7)).date()
        expected = {'day': number, 'atUtc': at.isoformat().replace('+00:00', 'Z'),
                    'cutoffUtc': cutoff.isoformat() + 'T00:00:00Z', 'invalidStories': 0}
        for family in ('articles', 'memberships'):
            retained = [row for row in original[family] if date.fromisoformat(row['day']) >= cutoff]
            retained += [row for row in cohorts[family] if row['cohort'] <= number
                         and date(2026, 12, 5) + timedelta(days=row['cohort']-1) >= cutoff]
            expected[family] = {'count': sum(row['count'] for row in retained),
                                'checksum': sum(row['checksum'] for row in retained)}
        expectations.append(expected)
        inventory = TARGET / f'day-{number:02}-inventory.jsonl'
        if not inventory.exists():
            continue
        rows = []
        for line in inventory.read_text(encoding='utf-8').splitlines():
            try:
                value = json.loads(line)
            except json.JSONDecodeError:
                continue
            if value.get('phase') == 'inventory':
                rows.append(value)
        if len(rows) != 1:
            differences.append({'day': number, 'error': 'Expected exactly one completed inventory row'})
            continue
        actual = rows[0]
        comparisons = {
            'atUtc': (expected['atUtc'], actual['atUtc']),
            'articles.count': (expected['articles']['count'], actual['articles']['retained']),
            'articles.total': (expected['articles']['count'], actual['articles']['total']),
            'articles.expired': (0, actual['articles']['expired']),
            'articles.checksum': (expected['articles']['checksum'], actual['articles']['retained_identity_checksum']),
            'memberships.count': (expected['memberships']['count'], actual['currentMemberships']['retained']),
            'memberships.checksum': (expected['memberships']['checksum'], actual['currentMemberships']['checksum']),
            'invalidStories': (0, actual['invalidStories'])}
        checked.append(number)
        for field, (wanted, observed) in comparisons.items():
            if wanted != observed:
                differences.append({'day': number, 'field': field, 'expected': wanted, 'actual': observed})
    final = expectations[-1]
    if final['articles']['count'] != 807940 or final['memberships']['count'] != 339500:
        raise RuntimeError('Unexpected final seven-cohort reference counts')
    document = {'method': 'Read-only gne UTC-day aggregates plus independently mapped finite seed cohorts; no inserted cohort tables read.',
                'day1Excluded': 'Prior API test removed 1600 Nov29 articles; initial purge separately verified.',
                'original': original, 'cohorts': cohorts, 'expectations': expectations,
                'checkedDays': checked, 'differences': differences}
    output = TARGET / 'expected-retained.json'
    output.write_text(json.dumps(document, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({'checkedDays': checked, 'day14': final, 'differences': differences,
                      'output': str(output)}))
    if differences:
        raise SystemExit(2)


if __name__ == '__main__':
    main()
