#!/usr/bin/env python3
"""Create nine 30-minute visits and one 120-minute visit using five-minute audio chunks."""
import json
import time
import urllib.request
import uuid
from local_config import load


def main():
    """Submit synthetic S3 URIs, await real Worker completion and verify each chunk index."""
    config = load()
    base = 'http://127.0.0.1:' + config['api.port']
    run = uuid.uuid4().hex[:6]
    jobs = []
    for visit in range(1, 11):
        user = ('alex', 'sam', 'emma')[(visit - 1) % 3]
        count = 24 if visit == 10 else 6
        paths = [f's3://ambience-demo-audio/{user}/visit-{run}-{visit:02d}/chunk-{i+1:03d}.wav' for i in range(count)]
        request = urllib.request.Request(base + '/transcribe', data=json.dumps({'userId': user, 'audioChunkPaths': paths}).encode(), headers={'Content-Type': 'application/json'})
        with urllib.request.urlopen(request, timeout=10) as response:
            jobs.append((json.load(response)['jobId'], count))
    deadline = time.monotonic() + 90
    for job, count in jobs:
        while time.monotonic() < deadline:
            with urllib.request.urlopen(base + '/transcript/' + job, timeout=10) as response:
                result = json.load(response)
            if result['jobStatus'] in ('completed', 'failed'):
                break
            time.sleep(.2)
        else:
            raise AssertionError('Demo job timed out: ' + job)
        assert result['jobStatus'] == 'completed', result
        assert [c['chunkIndex'] for c in result['chunks']] == list(range(count)), result
    print('PASS: 10 visits, nine with 6 chunks and one with 24 chunks; all completed.')


if __name__ == '__main__':
    main()
