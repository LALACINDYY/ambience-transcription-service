#!/usr/bin/env python3
"""Check the unmodified official ASR through the running API/Worker."""
import json, time, urllib.request, uuid


def call(path, data=None):
    """Send one API request, decoding JSON."""
    request = urllib.request.Request('http://127.0.0.1:8080'+path,
        data=None if data is None else json.dumps(data).encode(),
        headers={'Content-Type':'application/json'})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.load(response)


def terminal(job):
    """Poll for at most 90 seconds to allow the official fixture's random retries."""
    deadline = time.monotonic()+90
    while time.monotonic()<deadline:
        result = call('/transcript/'+job)
        if result['jobStatus'] in ('completed','failed'): return result
        time.sleep(.25)
    raise AssertionError('Official ASR job did not finish')


def main():
    """Validate known paths, plain transcript aggregation and a genuine missing-file response."""
    user = 'official-'+uuid.uuid4().hex[:8]
    paths = ['audio-file-1.wav','audio-file-2.wav']
    started = time.monotonic()
    job = call('/transcribe',dict(userId=user,audioChunkPaths=paths))['jobId']
    result = terminal(job)
    assert result['jobStatus']=='completed',result
    assert result['chunkStatuses']==dict.fromkeys(paths,'completed'),result
    assert 'Chapter 1: The Quest' in result['transcriptText'],result
    assert result['transcriptText'].index('Chapter 1:') < result['transcriptText'].index('The dragon king, moved')
    assert not result['transcriptText'].lstrip().startswith('{'),result
    normal_seconds = time.monotonic()-started
    missing_job = call('/transcribe',dict(userId=user,audioChunkPaths=['missing-official.wav']))['jobId']
    permanent_job = call('/transcribe',dict(userId=user,audioChunkPaths=['audio-file-8.wav']))['jobId']
    missing = terminal(missing_job)
    assert missing['jobStatus']=='failed' and missing['chunks'][0]['attemptCount']==1,missing
    assert missing['chunkStatuses']=={'missing-official.wav':'failed'}
    permanent = terminal(permanent_job)
    assert permanent['jobStatus']=='failed' and permanent['chunks'][0]['attemptCount']==3,permanent
    print(json.dumps(dict(result='PASS',official_commit='33528876365e6cdd0119f6de5381dfc699191d57',
        happy_seconds=normal_seconds,attempts=[c['attemptCount'] for c in result['chunks']],
        ordered_plain_transcript=True,missing_404=True,permanent_500_exhausted=True),indent=2))


if __name__=='__main__': main()
