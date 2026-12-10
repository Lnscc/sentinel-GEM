"""Probe only the owned isolated API; persist aggregates, never article contents."""
import argparse
from datetime import datetime, timezone
from http.client import HTTPResponse
from io import BytesIO
import json
from pathlib import Path
import subprocess
import time
from uuid import UUID

DOCKER = ['docker', '--host', 'npipe:////./pipe/dockerDesktopLinuxEngine']
CONTAINER = 'gem131-api-probe'
OUTPUT = Path(__file__).resolve().parents[2] / 'engine/target/gem131-retention/api-probe.json'
REPORT = {'startedAtUtc': datetime.now(timezone.utc).isoformat(), 'status': 'running', 'requests': []}


def save():
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(json.dumps(REPORT, indent=2), encoding='utf-8')


def require(condition, label):
    if not condition:
        raise RuntimeError(label)


def instant(value):
    return datetime.fromisoformat(value.replace('Z', '+00:00'))


def request(round_no, label, path, expected=200):
    started = time.monotonic()
    # BusyBox wget hides response headers on HTTP 400. Read the full response
    # through the existing container's nc and use the standard HTTP parser.
    result = subprocess.run([*DOCKER, 'exec', '-i', CONTAINER, 'nc', '-w', '60', '127.0.0.1', '8080'],
                            input=('GET ' + path + ' HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n').encode(),
                            capture_output=True, timeout=75)
    class ResponseSocket:
        def makefile(self, mode):
            return BytesIO(result.stdout)
    response = HTTPResponse(ResponseSocket())
    response.begin()
    status = response.status
    headers = {name.lower(): value for name, value in response.getheaders() if name.lower().startswith('x-data-')}
    record = {'round': round_no, 'operation': label, 'status': status,
              'expectedStatus': expected, 'latencyMs': round((time.monotonic() - started) * 1000, 3),
              'retentionHeaders': headers, 'checks': {}}
    REPORT['requests'].append(record)
    checks = record['checks']
    checks['expectedStatus'] = status == expected
    checks['headersPresent'] = all(name in headers for name in (
        'x-data-available-from', 'x-data-available-to', 'x-data-retention-hours'))
    require(checks['expectedStatus'], label + ': unexpected HTTP status')
    require(checks['headersPresent'], label + ': missing availability headers')
    checks['sevenDayWindow'] = (headers['x-data-retention-hours'] == '168' and
        (instant(headers['x-data-available-to']) - instant(headers['x-data-available-from'])).total_seconds() == 604800)
    require(checks['sevenDayWindow'], label + ': invalid availability window')
    if expected != 200:
        save()
        return None, record
    checks['transportCompleted'] = result.returncode == 0
    require(checks['transportCompleted'], label + ': incomplete HTTP response')
    try:
        body = json.loads(response.read())
    except (ValueError, TypeError):
        raise RuntimeError(label + ': invalid JSON') from None
    checks['jsonObject'] = isinstance(body, dict)
    require(checks['jsonObject'], label + ': JSON object expected')
    return body, record


def retained(article, record):
    return isinstance(article, dict) and isinstance(article.get('firstSeenAt'), str) and (
        instant(article['firstSeenAt']) >= instant(record['retentionHeaders']['x-data-available-from']))


def probe_round(number):
    body, record = request(number, 'articles', '/articles?limit=2')
    articles = body.get('articles')
    record['checks']['pageContract'] = isinstance(articles, list) and 0 < len(articles) <= 2 and isinstance(body.get('total'), int)
    require(record['checks']['pageContract'], 'articles: nonempty page required for detail probe')
    record['counts'] = {'returned': len(articles), 'total': body['total']}
    record['checks']['retainedArticles'] = all(retained(article, record) for article in articles)
    require(record['checks']['retainedArticles'], 'articles: expired article exposed')
    article_id = articles[0].get('id')
    require(type(article_id) is int and article_id > 0, 'articles: invalid detail identifier')
    detail, record = request(number, 'articleDetail', '/articles/' + str(article_id))
    record['checks']['detailContract'] = detail.get('id') == article_id and retained(detail, record) and isinstance(detail.get('signals'), list)
    require(record['checks']['detailContract'], 'articleDetail: contract mismatch')
    record['counts'] = {'signals': len(detail['signals'])}

    body, record = request(number, 'stories', '/stories?limit=2&hours=168')
    stories = body.get('stories')
    record['checks']['pageContract'] = isinstance(stories, list) and 0 < len(stories) <= 2 and isinstance(body.get('total'), int)
    require(record['checks']['pageContract'], 'stories: nonempty page required for detail probe')
    record['counts'] = {'returned': len(stories), 'total': body['total']}
    record['checks']['retainedRepresentatives'] = all(retained(story.get('representativeArticle'), record) for story in stories)
    require(record['checks']['retainedRepresentatives'], 'stories: expired representative exposed')
    story_id = str(UUID(stories[0]['id']))
    detail, record = request(number, 'storyDetail', '/stories/' + story_id)
    members = detail.get('members')
    record['checks']['detailContract'] = (detail.get('id') == story_id and isinstance(members, list)
        and len(members) > 0 and retained(detail.get('representativeArticle'), record)
        and all(retained(member.get('article'), record) for member in members))
    require(record['checks']['detailContract'], 'storyDetail: contract mismatch or expired member')
    record['counts'] = {'members': len(members)}

    for hours in (168, 24):
        body, record = request(number, 'statistics' + str(hours), '/statistics?hours=' + str(hours))
        period = body.get('period', {})
        metrics = body.get('metrics')
        record['checks']['reportContract'] = (isinstance(metrics, list) and isinstance(body.get('recentRuns'), list)
            and (instant(period['to']) - instant(period['from'])).total_seconds() == hours * 3600)
        require(record['checks']['reportContract'], 'statistics: report contract mismatch')
        record['counts'] = {'metrics': len(metrics)}
        for metric in metrics:
            if metric.get('id') in ('articles', 'stories', 'processedArticles'):
                record['counts'][metric['id']] = metric.get('value')

    body, record = request(number, 'exploreArticles', '/explore/articles?period=7d')
    items = body.get('items')
    record['checks']['pageContract'] = (isinstance(items, list) and isinstance(body.get('total'), int)
        and body.get('pageSize') == 50 and all(retained(item, record) for item in items))
    require(record['checks']['pageContract'], 'exploreArticles: contract mismatch')
    record['counts'] = {'returned': len(items), 'total': body['total']}
    for label, path in (
        ('expiredStatisticsRange', '/statistics?from=2000-01-01T00:00:00Z&to=2000-01-02T00:00:00Z'),
        ('expiredStoryRange', '/stories?from=2000-01-01T00:00:00Z&to=2000-01-02T00:00:00Z'),
        ('statistics169', '/statistics?hours=169'), ('stories169', '/stories?hours=169')):
        request(number, label, path, 400)
    save()


def main():
    global OUTPUT
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, help='New proof file within engine/target/gem131-retention')
    args = parser.parse_args()
    if args.output is not None:
        root = Path(__file__).resolve().parents[2] / 'engine/target/gem131-retention'
        if not args.output.resolve().is_relative_to(root.resolve()) or args.output.exists():
            parser.error('--output must be a new file within the owned evidence directory')
        OUTPUT = args.output
    try:
        inspected = subprocess.run([*DOCKER, 'inspect', CONTAINER], capture_output=True,
                                   text=True, encoding='utf-8', timeout=15)
        require(inspected.returncode == 0, 'owned API container unavailable')
        info = json.loads(inspected.stdout)[0]
        require(info['Config'].get('Labels', {}).get('codex.task') == 'gem131-retention'
                and info['HostConfig']['NetworkMode'].startswith('container:')
                and info['State']['Running'], 'expected owned API in shared isolated network namespace')
        for number in range(1, 4):
            probe_round(number)
        REPORT['status'] = 'passed'
    except Exception as error:
        REPORT['status'] = 'failed'
        # Only our fixed check labels are safe; transport/JSON exceptions could contain payloads.
        REPORT['failure'] = str(error) if type(error) is RuntimeError else type(error).__name__
    REPORT['completedAtUtc'] = datetime.now(timezone.utc).isoformat()
    save()
    print(json.dumps({'status': REPORT['status'], 'requests': len(REPORT['requests']), 'output': str(OUTPUT)}))
    if REPORT['status'] != 'passed':
        raise SystemExit(1)


if __name__ == '__main__':
    main()
