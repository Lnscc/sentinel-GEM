"""Run the selected regression suite against owned schemas in the isolated copy."""
import json
from pathlib import Path
import subprocess
import argparse

ROOT = Path(__file__).resolve().parents[2]
DOCKER = ['docker', '--host', 'npipe:////./pipe/dockerDesktopLinuxEngine']
TESTS = ('*Tests,DataRetentionPostgresIT,StorySnapshotServicePostgresIT,'
         'StoryEmbeddingServicePostgresIT,GdeltRawImporterPostgresIT,'
         'GdeltPipelinePostgresIT,GdeltProcessingErrorPostgresIT')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--selected', default=TESTS)
    parser.add_argument('--output', default='combined-tests.log')
    args = parser.parse_args()
    info = json.loads(subprocess.check_output([*DOCKER, 'inspect', 'gem131-retention-postgres'], text=True))[0]
    if (info['Config'].get('Labels', {}).get('codex.task') != 'gem131-retention'
            or info['HostConfig']['NetworkMode'] != 'gem131-retention-test'):
        raise RuntimeError('Expected owned isolated PostgreSQL')
    jdbc = 'jdbc:postgresql://127.0.0.1:5432/gem131_test_20261206'
    command = [*DOCKER, 'run', '--rm', '--name', 'gem131-combined-tests', '--label', 'codex.task=gem131-retention',
               '--network', 'container:gem131-retention-postgres', '--cpus', '1.25',
               '--memory', '2048m', '--memory-swap', '2048m',
               '--mount', f'type=bind,source={ROOT / "engine"},target=/app',
               '--mount', f'type=bind,source={ROOT / "docs"},target=/docs,readonly',
               '--mount', f'type=bind,source={Path.home() / ".m2"},target=/root/.m2',
               '-w', '/app', '-e', 'MAVEN_OPTS=-Xmx384m', 'maven:3.9.11-eclipse-temurin-21',
               'mvn', '-o', '-q', '-DargLine=-Xmx1152m -Djdk.attach.allowAttachSelf=true -XX:+EnableDynamicAgentLoading',
               f'-Dtest={args.selected}', f'-Dit.postgres.jdbc-url={jdbc}', '-Dit.postgres.username=gne',
               '-Dit.postgres.password=gem130-disposable-local',
               f'-Dspring.datasource.url={jdbc}?currentSchema=gem131_boot_context',
               '-Dspring.datasource.username=gne', '-Dspring.datasource.password=gem130-disposable-local',
               '-Dspring.datasource.driver-class-name=org.postgresql.Driver',
               '-Dspring.flyway.default-schema=gem131_boot_context', '-Dspring.flyway.schemas=gem131_boot_context',
               '-Dspring.jpa.hibernate.ddl-auto=none', 'test']
    target = ROOT / 'engine/target/gem131-retention' / args.output
    if target.parent.resolve() != (ROOT / 'engine/target/gem131-retention').resolve():
        raise RuntimeError('Test logs must remain in owned directory')
    with target.open('w', encoding='utf-8') as output:
        process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT)
        result = process.wait()
    print(json.dumps({'exitCode': result, 'log': str(target)}))
    raise SystemExit(result)


if __name__ == '__main__':
    main()
