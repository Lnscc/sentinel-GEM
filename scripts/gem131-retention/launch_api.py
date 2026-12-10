"""Start the real application against only the owned isolated GEM-131 copy."""
import argparse
import json
import subprocess

from run_copy import DOCKER, POSTGRES, ROOT, docker


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--at', help='Use the replay clock through the test-only application entry point')
    args = parser.parse_args()
    info = json.loads(docker('inspect', POSTGRES))[0]
    if (info['Config'].get('Labels', {}).get('codex.task') != 'gem131-retention'
            or info['HostConfig']['NetworkMode'] != 'gem131-retention-test'
            or info['HostConfig']['Memory'] != 1152 * 1024**2
            or info['HostConfig']['MemorySwap'] != 1152 * 1024**2
            or info['HostConfig']['NanoCpus'] != 750000000
            or not json.loads(docker('network', 'inspect', 'gem131-retention-test'))[0]['Internal']):
        raise RuntimeError('Expected owned isolated PostgreSQL with normal resource limits')
    command = [*DOCKER, 'run', '-d', '--name', 'gem131-api-probe',
               '--label', 'codex.task=gem131-retention', '--network', f'container:{POSTGRES}',
               '--cpus', '1.25', '--memory', '2048m', '--memory-swap', '2048m']
    for folder, mount in [('gem131-retention-classes', '/runner'), ('classes', '/appclasses'),
                          ('gem131-runtime-libs', '/libs')]:
        command.extend(['--mount', f'type=bind,source={ROOT / "engine/target" / folder},target={mount},readonly'])
    command.extend(['--entrypoint', 'java', 'eclipse-temurin:21-jre-alpine', '-Xmx1152m',
                    '-Dspring.devtools.restart.enabled=false', '-cp', '/appclasses:/runner:/libs/*'])
    command.extend(['RetentionApiProbeApplication', args.at] if args.at else
                   ['com.example.globalnewsenginev1.GlobalNewsEngineV1Application'])
    command.extend([
                    '--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/gem131_test_20261206',
                    '--spring.datasource.username=gne', '--spring.datasource.password=gem130-disposable-local',
                    '--spring.datasource.driver-class-name=org.postgresql.Driver',
                    '--spring.jpa.hibernate.ddl-auto=none', '--spring.flyway.enabled=false',
                    '--spring.docker.compose.enabled=false',
                    '--stories.visible-version=story-mvp-title-embedding-24h-v1.1.0',
                    '--data.retention.enabled=true', '--data.retention.initial-delay=PT2S',
                    '--data.retention.member-batch-size=5000'])
    for flag in ('gdelt.ingestion', 'gdelt.staging', 'gdelt.retention', 'articles',
                 'stories.embeddings.incremental', 'stories.embeddings.repair',
                 'stories.snapshots.incremental', 'stories.snapshots.backfill',
                 'stories.snapshots.retention', 'stories.snapshots.article-sets.backfill'):
        command.append(f'--{flag}.enabled=false')
    subprocess.run(command, check=True)


if __name__ == '__main__':
    main()
