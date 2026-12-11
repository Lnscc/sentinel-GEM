"""Exercise the runner's SQL measurement functions inside the rollback fixture."""
import json
from pathlib import Path
import run as bench


def main():
    info = json.loads(bench.command('docker', 'inspect', bench.CONTAINER))[0]
    assert info['Config']['Labels']['codex.task'] == 'gem130-delta'
    assert info['HostConfig']['NetworkMode'] == 'none'
    statements = []
    original_sql = bench.sql
    try:
        bench.sql = statements.append
        bench.install_measurements()
    finally:
        bench.sql = original_sql
    checks = """
    SELECT gem130_delta.measure_equality(7);
    SELECT gem130_delta.measure_read(7,'source');
    SELECT gem130_delta.measure_read(7,'delta');
    SELECT gem130_delta.measure_read(7,'working');
    """
    fixture = Path(__file__).with_name('test-prototype.sql').read_text(encoding='utf-8')
    fixture = fixture.replace('ROLLBACK;', '\n'.join(statements) + checks + '\nROLLBACK;')
    print(bench.sql(fixture))
    assert bench.sql('SELECT count(*) FROM gem130_delta.snapshots') == '0'


if __name__ == '__main__':
    main()
