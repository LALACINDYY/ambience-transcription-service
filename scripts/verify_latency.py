#!/usr/bin/env python3
"""Open-loop HTTP load at modeled 1k-DAU peak; leaves auditable test jobs in the DB.

This is a finite local acceptance test, not a statistically reliable production P99
estimate. All arrivals, including warmup, are included; 24-chunk samples are sparse.
"""
import argparse, concurrent.futures, datetime, json, math, time, urllib.request, uuid


def request(path, data=None):
    """Send one API request and decode its JSON response."""
    req = urllib.request.Request('http://127.0.0.1:8080'+path,
        data=None if data is None else json.dumps(data).encode(),
        headers={'Content-Type': 'application/json'})
    with urllib.request.urlopen(req, timeout=15) as response:
        return json.load(response)


def percentile(values, p):
    """Return a nearest-rank percentile, or None for an empty sample."""
    return sorted(values)[max(0, math.ceil(len(values)*p)-1)] if values else None


def instant(value):
    """Convert an ISO API timestamp to epoch seconds."""
    return datetime.datetime.fromisoformat(value.replace('Z', '+00:00')).timestamp()


def visit(index, scenario, user):
    """Submit a six/24-chunk visit and poll through its terminal response."""
    size = 24 if index % 10 == 9 else 6
    paths = [f's3://load/{scenario}/{user}/visit-{index}/chunk-{i}.wav' for i in range(size)]
    started = time.monotonic()
    result = request('/transcribe', {'userId': user, 'audioChunkPaths': paths})
    job = result['jobId']
    while time.monotonic()-started < 150:
        result = request('/transcript/'+job)
        if result['jobStatus'] in ('completed', 'failed'):
            elapsed = time.monotonic()-started
            assert result['chunkStatuses'] == {c['audioPath']: c['status'] for c in result['chunks']}
            assert result['transcriptText'] == '\n'.join('Transcript: '+c['audioPath']
                for c in result['chunks'] if c['status']=='completed')
            created = instant(result['createdAt'])
            queues = [instant(c['firstProcessingStartedAt'])-created for c in result['chunks']]
            return dict(job=job, chunks=size, status=result['jobStatus'], seconds=elapsed,
                queue_seconds=max(queues), attempts=sum(c['attemptCount'] for c in result['chunks']))
        time.sleep(.5)
    raise AssertionError('Job did not reach terminal state: '+job)


def main():
    """Offer independent arrivals and report latency by visit length for both fault policies."""
    parser = argparse.ArgumentParser()
    parser.add_argument('--jobs', type=int, default=160)
    parser.add_argument('--output', default='latency-results.json')
    args = parser.parse_args()
    assert args.jobs >= 10 and args.jobs % 10 == 0
    report = {'date': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'arrival_jobs_per_second': 1000/39/60*3, 'global_quota': 100,
        'poll_seconds': .5, 'jobs_per_scenario': args.jobs, 'scenarios': {}}
    for scenario in ['load-happy', 'load-transient']:
        user = 'latency-'+uuid.uuid4().hex[:8]
        started = time.monotonic()
        futures = []
        with concurrent.futures.ThreadPoolExecutor(max_workers=100) as pool:
            for i in range(args.jobs):
                delay = started+i/report['arrival_jobs_per_second']-time.monotonic()
                if delay > 0: time.sleep(delay)
                futures.append(pool.submit(visit, i, scenario, user))
            rows = [future.result() for future in futures]
        groups = {}
        for size in (6, 24):
            selected = [r for r in rows if r['chunks']==size]
            latencies = [r['seconds'] for r in selected]
            groups[str(size)] = dict(jobs=len(selected), p50=percentile(latencies,.5),
                p95=percentile(latencies,.95), p99=percentile(latencies,.99),
                over_20_seconds=sum(x>=20 for x in latencies),
                max_queue_seconds=max(r['queue_seconds'] for r in selected),
                failed=sum(r['status']=='failed' for r in selected))
        report['scenarios'][scenario] = {'user': user, 'groups': groups,
            'total_attempts': sum(r['attempts'] for r in rows), 'rows': rows}
        print(json.dumps({'scenario': scenario, 'groups': groups}), flush=True)
    with urllib.request.urlopen('http://127.0.0.1:8090/stats') as response:
        stats = json.load(response)
    report['provider_peak_concurrency'] = stats['peak']
    assert stats['peak'] <= 100
    happy = report['scenarios']['load-happy']['groups']
    report['happy_path_all_under_20s'] = all(g['over_20_seconds']==0 and g['failed']==0 for g in happy.values())
    with open(args.output, 'w') as output: json.dump(report, output, indent=2)
    assert report['happy_path_all_under_20s'], 'See report: happy-path latency target missed'


if __name__ == '__main__':
    main()
