"""Read aggregate history from the existing isolated GEM-130 copy only."""
import json
from pathlib import Path
import subprocess

ENDPOINT = 'npipe:////./pipe/dockerDesktopLinuxEngine'
CONTAINER = 'gem130-delta-postgres'


def docker(*args, stdin=None):
    result = subprocess.run(['docker', '--host', ENDPOINT, *args], input=stdin,
                            capture_output=True, text=True, encoding='utf-8', timeout=180)
    if result.returncode:
        raise RuntimeError(result.stderr[:1000])
    return result.stdout.strip()


def query(sql):
    return json.loads(docker('exec', '-i', CONTAINER, 'psql', '-X', '-qAt',
                            '-U', 'gne', '-d', 'gne', '-v', 'ON_ERROR_STOP=1', stdin=(
        "SET default_transaction_read_only=on; SET statement_timeout='150s'; " + sql)))


def main():
    info = json.loads(docker('inspect', CONTAINER))[0]
    if info['Config']['Labels'].get('codex.task') != 'gem130-delta' or info['HostConfig']['NetworkMode'] != 'none':
        raise RuntimeError('Expected owned, network-isolated copy')
    tables = {
        'articles': 'created_at', 'story_article_inputs': 'created_at',
        'story_embedding_artifacts': 'created_at', 'story_embedding_attempts': 'started_at',
        'gdelt_gkg': 'ingested_at', 'gdelt_mentions': 'ingested_at', 'gdelt_events': 'ingested_at',
        'gdelt_gkg_payloads': 'ingested_at', 'gdelt_mention_payloads': 'ingested_at',
        'gdelt_event_payloads': 'ingested_at', 'story_pair_decisions': 'created_at',
        'story_assignment_decisions': 'created_at', 'story_memberships': 'created_at',
        'stories': 'created_at',
    }
    result = {'source': 'isolated consistent active-gne copy captured 2026-12-05T13:20Z', 'tables': {}}
    for table, timestamp in tables.items():
        result['tables'][table] = query(f"""SELECT jsonb_build_object(
          'physicalBytes',pg_total_relation_size('public.{table}'),
          'daily',(SELECT jsonb_agg(x ORDER BY d) FROM (
            SELECT ({timestamp} AT TIME ZONE 'UTC')::date AS d, count(*) AS rows,
              sum(pg_column_size(t)) AS logicalBytes,min({timestamp}) AS first_at,max({timestamp}) AS last_at
            FROM public.{table} t GROUP BY 1)x))""")
    result['snapshots'] = query("""SELECT jsonb_agg(x ORDER BY id) FROM (
        SELECT s.id,s.created_at,s.snapshot_watermark,b.order_no
        FROM benchmark_source_snapshots b JOIN story_snapshots s ON s.id=b.snapshot_id)x""")
    result['runs'] = query("""SELECT jsonb_agg(x ORDER BY d,status) FROM (
        SELECT (started_at AT TIME ZONE 'UTC')::date AS d,status,count(*) AS runs,
        sum(changed_article_count) AS changed,min(started_at) AS first_at,max(completed_at) AS last_at
        FROM story_processing_runs GROUP BY 1,2)x""")
    result['imports'] = query("""SELECT jsonb_agg(x ORDER BY d,dataset_type) FROM (
        SELECT (started_at AT TIME ZONE 'UTC')::date AS d,dataset_type,status,count(*) AS files,
          sum(row_count) AS rows,min(source_timestamp) AS first_source,max(source_timestamp) AS last_source,
          min(started_at) AS first_at,max(completed_at) AS last_at
        FROM gdelt_import_files GROUP BY 1,2,3)x""")
    target = Path('engine/target/gem130-delta-benchmark/growth-history.json')
    target.write_text(json.dumps(result, indent=2), encoding='utf-8')
    print(json.dumps({'artifact': str(target), 'tables': len(tables), 'snapshots': len(result['snapshots'])}))


if __name__ == '__main__':
    main()
