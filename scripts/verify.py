#!/usr/bin/env python3
"""Black-box integration checks against the running local stack."""
import json,time,urllib.request,urllib.error,uuid,concurrent.futures
BASE='http://127.0.0.1:8080'
def request(path,data=None):
 req=urllib.request.Request(BASE+path,data=None if data is None else json.dumps(data).encode(),headers={'Content-Type':'application/json'})
 with urllib.request.urlopen(req,timeout=10) as r:return r.status,json.load(r)
def submit(paths,user):
 code,data=request('/transcribe',{'userId':user,'audioChunkPaths':paths});assert code==202;return data['jobId']
def done(j,timeout=100):
 start=time.monotonic()
 while time.monotonic()-start<timeout:
  _,r=request('/transcript/'+j)
  if r['jobStatus'] in ('completed','failed'):return r
  time.sleep(.2)
 raise AssertionError('job did not terminate: '+j)
def expect_error(path,data,code):
 try:request(path,data)
 except urllib.error.HTTPError as e:assert e.code==code;return
 raise AssertionError('Expected HTTP '+str(code))
user='test-'+uuid.uuid4().hex[:8];out={}
expect_error('/transcribe',{'userId':'','audioChunkPaths':[]},400)
expect_error('/transcript/9223372036854775807',None,404)
expect_error('/transcript/search?jobStatus=bad',None,400)
out['validation']='passed'
start=time.monotonic();paths=['audio:first +&?#中文-'+user,'audio:second-'+user,'audio:third-'+user];j=submit(paths,user);r=done(j)
assert r['jobStatus']=='completed' and r['transcriptText']=='\n'.join('Transcript: '+x for x in paths),r
assert all(x['attemptCount']==1 for x in r['chunks']);assert r['completedTime'];elapsed=time.monotonic()-start;assert elapsed<20
assert r['chunkStatuses']==dict.fromkeys(paths,'completed'),r
out['ordered_parallel_seconds']=round(elapsed,2)
cases={'retry':(['fast:retry:'+user],'completed',[3]),'terminal404':(['fast:missing:'+user,'fast:ok:'+user],'failed',[1,1]),'exhausted500':(['fast:fail:'+user],'failed',[3]),'throttle429':(['fast:throttle:'+user],'completed',[2]),'disconnect':(['fast:disconnect:'+user],'failed',[3])}
jobs={k:submit(v[0],user) for k,v in cases.items()}
for k,j in jobs.items():
 r=done(j);assert r['jobStatus']==cases[k][1],r;assert [c['attemptCount'] for c in r['chunks']]==cases[k][2],r;out[k]='passed'
_,history=request('/transcript/search?userId='+user+'&limit=100');assert len(history)==6
_,failed=request('/transcript/search?userId='+user+'&jobStatus=failed');assert len(failed)==3
out['history_filters']='passed'
# Check page boundaries against an unchanged user history, not merely page length.
_,page1=request('/transcript/search?userId='+user+'&limit=2&offset=0')
_,page2=request('/transcript/search?userId='+user+'&limit=2&offset=2')
assert [x['jobId'] for x in page1+page2]==[x['jobId'] for x in history[:4]]
assert not ({x['jobId'] for x in page1}&{x['jobId'] for x in page2})
_,empty=request('/transcript/search?userId='+user+'&offset=100')
assert empty==[]
out['pagination_boundaries']='passed'

# Five 120-minute visits produce 120 chunks without exceeding 24 chunks per visit.
with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
 futures=[pool.submit(submit,[f's3://ambience-demo-audio/{user}/visit-{i+1:03d}/chunk-{k+1:03d}.wav' for k in range(24)],user) for i in range(5)]
 ids=[f.result() for f in futures]
for j in ids:assert done(j)['jobStatus']=='completed'
with urllib.request.urlopen('http://127.0.0.1:8090/stats') as response:stats=json.load(response)
assert stats['peak']<=100,stats
for key,(paths,status,counts) in cases.items():
 for path,count in zip(paths,counts):assert stats['attempts'][path]==count,(key,stats['attempts'][path],count)
out['no_hidden_http_retries']='passed'
out['provider_peak_concurrency']=stats['peak'];out['burst_chunks']=120;out['result']='PASS'
print(json.dumps(out,indent=2))
