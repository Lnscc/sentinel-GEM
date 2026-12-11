"""Measure the prepared disposable GEM-130 copy; never accepts a remote target."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time

CONTAINER = 'gem130-delta-postgres'
LOCAL_ENDPOINT = 'npipe:////./pipe/dockerDesktopLinuxEngine'
MIB = 1024 * 1024
FIELDS = ('clustering_version_id, article_input_id, article_ref, '
          'article_input_fingerprint, embedding_artifact_id, vector_hash, normalized_title')


def command(*args, stdin=None, timeout=900):
    if args[0] == 'docker' and args[1] != 'context':
        args = ('docker', '--host', LOCAL_ENDPOINT, *args[1:])
    result = subprocess.run(args, input=stdin, text=True, capture_output=True,
                            encoding='utf-8', timeout=timeout)
    if result.returncode:
        # PostgreSQL error details can contain private source values.
        raise RuntimeError(f'{args[0]} {args[1]} failed (exit {result.returncode})')
    return result.stdout.strip()


def sql(statement):
    return command('docker', 'exec', '-i', CONTAINER, 'psql', '-X', '-qAt',
                   '-v', 'ON_ERROR_STOP=1', '-U', 'gne', '-d', 'gne', stdin=statement)


def value(statement):
    return json.loads(sql(statement))


def preflight():
    if os.environ.get('DOCKER_HOST') and not os.environ['DOCKER_HOST'].startswith('npipe://'):
        raise RuntimeError('A remote DOCKER_HOST override is forbidden')
    context = json.loads(command('docker', 'context', 'inspect'))[0]
    endpoint = context['Endpoints']['docker']['Host']
    if endpoint != LOCAL_ENDPOINT:
        raise RuntimeError('Only the verified local Docker Desktop Linux endpoint is permitted')
    info = json.loads(command('docker', 'inspect', CONTAINER))[0]
    host = info['HostConfig']
    if info['Config'].get('Labels', {}).get('codex.task') != 'gem130-delta':
        raise RuntimeError('Container ownership label mismatch')
    if (host['NanoCpus'] != 750000000 or host['Memory'] != 1152 * MIB
            or host['MemorySwap'] != host['Memory'] or host['NetworkMode'] != 'none'):
        raise RuntimeError('Expected network=none, 0.75 CPU, 1152 MiB and no extra swap')
    if not info['State']['Running']:
        raise RuntimeError('Isolated container is not running')
    return {'container': CONTAINER, 'imageId': info['Image'], 'dockerEndpoint': endpoint,
            'cpuLimit': 0.75, 'memoryBytes': host['Memory'], 'network': 'none'}


def sizes():
    return value("""SELECT coalesce(jsonb_agg(jsonb_build_object(
        'schema', n.nspname, 'table', c.relname,
        'heapBytes', pg_relation_size(c.oid), 'indexBytes', pg_indexes_size(c.oid),
        'totalBytes', pg_total_relation_size(c.oid),
        'toastAndAuxBytes', pg_total_relation_size(c.oid)-pg_relation_size(c.oid)-pg_indexes_size(c.oid),
        'estimatedRows', c.reltuples::bigint) ORDER BY n.nspname,c.relname),'[]'::jsonb)
        FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE c.relkind='r'
        AND (n.nspname IN ('gem130_delta','gem130_legacy')
             OR (n.nspname='public' AND c.relname='story_snapshot_members'))""")


def stats():
    return value("""SELECT jsonb_build_object('walLsn',pg_current_wal_insert_lsn()::text,
        'tempBytes',temp_bytes,'tempFiles',temp_files,'statsReset',stats_reset)
        FROM pg_stat_database WHERE datname=current_database()""")


def install_measurements():
    sql(f"""
    CREATE FUNCTION gem130_delta.measure_load(p_id bigint,p_every integer) RETURNS jsonb
    LANGUAGE plpgsql AS $$ DECLARE began timestamptz; lsn pg_lsn; result jsonb;
    BEGIN
      lsn:=pg_current_wal_insert_lsn(); began:=clock_timestamp();
      result:=gem130_delta.load_snapshot(p_id,p_every);
      RETURN result || jsonb_build_object('sqlMs',extract(epoch FROM clock_timestamp()-began)*1000,
          'clusterWalBytes',pg_wal_lsn_diff(pg_current_wal_insert_lsn(),lsn));
    END $$;
    CREATE FUNCTION gem130_delta.measure_equality(p_id bigint) RETURNS jsonb
    LANGUAGE plpgsql AS $$ DECLARE began timestamptz:=clock_timestamp(); differences bigint;
    BEGIN
      SELECT count(*) INTO differences FROM (
        (SELECT {FIELDS} FROM public.benchmark_source_members WHERE snapshot_id=p_id
         EXCEPT ALL SELECT * FROM gem130_delta.reconstruct(p_id))
        UNION ALL
        (SELECT * FROM gem130_delta.reconstruct(p_id)
         EXCEPT ALL SELECT {FIELDS} FROM public.benchmark_source_members WHERE snapshot_id=p_id)
      ) difference;
      RETURN jsonb_build_object('sqlMs',extract(epoch FROM clock_timestamp()-began)*1000,
          'differenceRows',differences);
    END $$;
    CREATE FUNCTION gem130_delta.measure_read(p_id bigint,p_mode text) RETURNS jsonb
    LANGUAGE plpgsql AS $$ DECLARE began timestamptz; source_sql text; result jsonb;
    BEGIN
      CASE p_mode
        WHEN 'source' THEN source_sql:=format('SELECT {FIELDS} FROM public.benchmark_source_members WHERE snapshot_id=%s',p_id);
        WHEN 'delta' THEN source_sql:=format('SELECT * FROM gem130_delta.reconstruct(%s)',p_id);
        WHEN 'working' THEN source_sql:=format('SELECT {FIELDS} FROM gem130_delta.working_state WHERE clustering_version_id=(SELECT version_id FROM gem130_delta.snapshots WHERE snapshot_id=%s)',p_id);
        ELSE RAISE EXCEPTION 'Unknown read mode';
      END CASE;
      began:=clock_timestamp();
      EXECUTE 'SELECT jsonb_build_object(''rows'',count(*),''allFieldsHashSum'',coalesce(sum(hashtextextended(ROW({FIELDS})::text,0)::numeric),0)) FROM ('||source_sql||') member' INTO result;
      RETURN result || jsonb_build_object('sqlMs',extract(epoch FROM clock_timestamp()-began)*1000);
    END $$;
    """)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--checkpoint-every', type=int, default=12)
    args = parser.parse_args()
    if args.checkpoint_every < 1:
        parser.error('checkpoint interval must be positive')
    output = args.output.resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    if output.exists():
        parser.error('output already exists; preserve the previous measurements')
    result = {'status': 'preflight', 'resources': preflight(),
              'checkpointEvery': args.checkpoint_every, 'snapshots': [], 'reads': [],
              'limitations': ['Representation prototype, not an integrated production publisher.',
                  'Local Docker CPU/RAM limits do not reproduce the VPS disk or host.',
                  'WAL and temp-byte differences are cluster/database counters, including background work.',
                  'Legacy/evidence members and the mutable working-state cache must remain in capacity totals.']}

    def save():
        temporary = output.with_name(output.name + '.tmp')
        temporary.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        temporary.replace(output)

    save()
    try:
        checks = value("""SELECT jsonb_build_object('database',current_database(),
            'prototypeInstalled',to_regprocedure('gem130_delta.load_snapshot(bigint,integer)') IS NOT NULL,
            'sourceMembers',to_regclass('public.benchmark_source_members') IS NOT NULL,
            'sourceSnapshots',to_regclass('public.benchmark_source_snapshots') IS NOT NULL,
            'legacyMembers',to_regclass('gem130_legacy.members') IS NOT NULL)""")
        if checks['database'] != 'gne' or not all(v for k, v in checks.items() if k != 'database'):
            raise RuntimeError('Prepared copy, source views or installed prototype are missing')
        if sql('SELECT EXISTS(SELECT 1 FROM gem130_delta.snapshots) OR '
               'EXISTS(SELECT 1 FROM gem130_delta.member_delta) OR '
               'EXISTS(SELECT 1 FROM gem130_delta.working_state)') != 'f':
            raise RuntimeError('Prototype is not empty; refusing to overwrite or resume another run')
        snapshots = value("""SELECT coalesce(jsonb_agg(jsonb_build_object(
            'snapshotId',snapshot_id,'versionId',version_id,'orderNo',order_no)
            ORDER BY version_id,order_no),'[]'::jsonb) FROM public.benchmark_source_snapshots""")
        if not snapshots:
            raise RuntimeError('Prepared complete-state corpus is empty')
        result['postgresSettings'] = value("""SELECT jsonb_object_agg(name,setting)
            FROM pg_settings WHERE name IN ('server_version','shared_buffers','work_mem',
            'max_parallel_workers_per_gather','synchronous_commit','autovacuum')""")
        result['beforeSizes'] = sizes()
        install_measurements()
        result['beforeStats'] = stats()
        result['status'] = 'running'
        save()
        for position, snapshot in enumerate(snapshots, 1):
            snapshot_id = int(snapshot['snapshotId'])
            began = time.perf_counter()
            loaded = value(f'SELECT gem130_delta.measure_load({snapshot_id},{args.checkpoint_every})')
            loaded['controlAndSqlMs'] = (time.perf_counter() - began) * 1000
            snapshot['load'] = loaded
            result['snapshots'].append(snapshot)
            save()
            equality = value(f'SELECT gem130_delta.measure_equality({snapshot_id})')
            snapshot['equality'] = equality
            save()
            if equality['differenceRows']:
                raise RuntimeError(f'Exact reconstruction failed for snapshot {snapshot_id}')
            print(json.dumps({'completed': position, 'total': len(snapshots),
                'snapshotId': snapshot_id, 'loadMs': loaded['sqlMs'],
                'equalityMs': equality['sqlMs'], 'differenceRows': 0}), flush=True)

        sql('ANALYZE gem130_delta.snapshots; ANALYZE gem130_delta.member_delta; ANALYZE gem130_delta.working_state;')
        representatives = value("""SELECT jsonb_agg(snapshot_id ORDER BY snapshot_id) FROM (
            SELECT snapshot_id FROM gem130_delta.snapshots ORDER BY version_id,seq_no LIMIT 1
          ) first_snapshot""")
        last_by_version = value("""SELECT jsonb_agg(snapshot_id) FROM (SELECT DISTINCT ON (version_id)
            snapshot_id FROM gem130_delta.snapshots ORDER BY version_id,seq_no DESC) last_snapshot""")
        deepest = int(sql("""SELECT s.snapshot_id FROM gem130_delta.snapshots s
            JOIN gem130_delta.snapshots base ON base.snapshot_id=s.checkpoint_id
            ORDER BY s.seq_no-base.seq_no DESC,s.snapshot_id DESC LIMIT 1"""))
        for snapshot_id in sorted(set(representatives + last_by_version + [deepest])):
            reads = {'snapshotId': snapshot_id}
            for mode in ('source', 'delta'):
                reads[mode] = value(f"SELECT gem130_delta.measure_read({int(snapshot_id)},'{mode}')")
            if snapshot_id in last_by_version:
                reads['working'] = value(f"SELECT gem130_delta.measure_read({int(snapshot_id)},'working')")
            for mode in ('delta', 'working'):
                if mode in reads and any(reads['source'][key] != reads[mode][key]
                                         for key in ('rows', 'allFieldsHashSum')):
                    raise RuntimeError('Representative full-payload read differs')
            result['reads'].append(reads)
            save()
        result['afterSizes'] = sizes()
        restored = next(table['totalBytes'] for table in result['beforeSizes']
                        if table['schema'] == 'public' and table['table'] == 'story_snapshot_members')
        delta = sum(table['totalBytes'] for table in result['afterSizes'] if table['schema'] == 'gem130_delta')
        legacy = sum(table['totalBytes'] for table in result['afterSizes'] if table['schema'] == 'gem130_legacy')
        production_bytes, previous_free = 42552156160, 629305344
        result['steadyStateProjection'] = {
            'inventoryAtUtc': '2026-12-05T12:50:57Z',
            'productionMembersBytes': production_bytes, 'restoredMembersBytes': restored,
            'deltaIncludingWorkingAndMetadataBytes': delta, 'retainedLegacyAndEvidenceBytes': legacy,
            'freshRestoreReductionBytes': production_bytes - restored,
            'deltaRepresentationReductionBytes': restored - delta - legacy,
            'combinedPotentialReductionBytes': production_bytes - delta - legacy,
            'projectedFreeBytes': previous_free + production_bytes - delta - legacy,
            'limitation': 'Assumes replacement after a verified migration; excludes transition peaks and future growth.'}
        result['counts'] = value("""SELECT jsonb_build_object('snapshots',(SELECT count(*) FROM gem130_delta.snapshots),
            'checkpoints',(SELECT count(*) FROM gem130_delta.snapshots WHERE snapshot_id=checkpoint_id),
            'storedRows',(SELECT count(*) FROM gem130_delta.member_delta),
            'tombstones',(SELECT count(*) FROM gem130_delta.member_delta WHERE deleted),
            'workingRows',(SELECT count(*) FROM gem130_delta.working_state))""")
        result['afterStats'] = stats()
        start_lsn = result['beforeStats']['walLsn']
        result['clusterWalDifferenceBytes'] = int(sql(f"SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'{start_lsn}'::pg_lsn)"))
        result['status'] = 'passed'
        save()
        print(json.dumps({'status': 'passed', 'output': str(output), 'counts': result['counts']}), flush=True)
    except Exception as error:
        result['status'] = 'failed'
        result['error'] = str(error)
        save()
        raise


if __name__ == '__main__':
    main()
