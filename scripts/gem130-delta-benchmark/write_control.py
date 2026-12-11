"""Finite paired full/delta write controls on the already validated isolated corpus."""
import argparse
import json
from pathlib import Path
import run as bench


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--results', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        raise SystemExit('Refusing to overwrite control results')
    source_result = json.loads(args.results.read_text(encoding='utf-8'))
    if source_result['status'] != 'passed':
        raise SystemExit('Exact main-corpus test must pass first')
    result = {'resources': bench.preflight(), 'cases': [],
              'limitations': ['Finite paired representation writes, not an integrated publisher.',
                              'Source is warmed once per pair; execution order alternates.',
                              'Cluster WAL counters include background work.']}
    candidates, previous = [], {}
    for snapshot in source_result['snapshots']:
        version = snapshot['versionId']
        if version in previous and not snapshot['load']['checkpoint']:
            candidates.append((snapshot['load']['writtenMembers'] + snapshot['load']['tombstones'],
                               previous[version], snapshot['snapshotId']))
        previous[version] = snapshot['snapshotId']
    candidates.sort()
    if not candidates:
        raise SystemExit('No adjacent delta pairs')
    pairs = list(dict.fromkeys(candidates[i] for i in (0, len(candidates)//2, len(candidates)-1)))
    prototype = Path(__file__).with_name('prototype.sql').read_text(encoding='utf-8')
    for index, (changes, predecessor, target) in enumerate(pairs):
        schema = f'gem130_control_{index}'
        bench.sql(prototype.replace('gem130_delta', schema))
        bench.sql(f'CREATE TABLE {schema}.full_members (LIKE public.story_snapshot_members INCLUDING ALL)')
        bench.sql(f'SELECT {schema}.load_snapshot({predecessor},12)')
        bench.sql(f"""CREATE FUNCTION {schema}.measure(p_full boolean) RETURNS jsonb
            LANGUAGE plpgsql AS $$ DECLARE began timestamptz; lsn pg_lsn; count_rows bigint; answer jsonb;
            BEGIN
              lsn:=pg_current_wal_insert_lsn(); began:=clock_timestamp();
              IF p_full THEN
                INSERT INTO {schema}.full_members SELECT * FROM public.benchmark_source_members
                  WHERE snapshot_id={target};
                GET DIAGNOSTICS count_rows=ROW_COUNT;
                answer:=jsonb_build_object('writtenMembers',count_rows);
              ELSE answer:={schema}.load_snapshot({target},12); END IF;
              RETURN answer || jsonb_build_object('sqlMs',extract(epoch FROM clock_timestamp()-began)*1000,
                  'clusterWalBytes',pg_wal_lsn_diff(pg_current_wal_insert_lsn(),lsn));
            END $$""")
        # Force reading every payload field, not just an index-only count.
        bench.sql(f"SELECT sum(hashtextextended(ROW({bench.FIELDS})::text,0)::numeric) "
                  f'FROM public.benchmark_source_members WHERE snapshot_id={target}')
        case = {'predecessor': predecessor, 'target': target, 'observedChanges': changes,
                'order': ['full', 'delta'] if index % 2 == 0 else ['delta', 'full']}
        for mode in case['order']:
            case[mode] = bench.value(f'SELECT {schema}.measure({str(mode == "full").lower()})')
        differences = int(bench.sql(f"""SELECT count(*) FROM (
            (SELECT {bench.FIELDS} FROM public.benchmark_source_members WHERE snapshot_id={target}
             EXCEPT ALL SELECT * FROM {schema}.reconstruct({target}))
            UNION ALL
            (SELECT * FROM {schema}.reconstruct({target})
             EXCEPT ALL SELECT {bench.FIELDS} FROM public.benchmark_source_members WHERE snapshot_id={target})
            ) difference"""))
        if differences:
            raise RuntimeError('Paired target differs')
        case['differenceRows'] = differences
        result['cases'].append(case)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, indent=2)+'\n', encoding='utf-8')
        print(json.dumps(case), flush=True)
    result['status'] = 'passed'
    args.output.write_text(json.dumps(result, indent=2)+'\n', encoding='utf-8')


if __name__ == '__main__':
    main()
