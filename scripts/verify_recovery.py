#!/usr/bin/env python3
"""Destructive only to this demo's Worker processes; never use with an external ASR."""
import os,signal,time,json,urllib.request,subprocess,uuid,shutil
from pathlib import Path
root=Path(__file__).resolve().parent.parent
assert not os.environ.get('ASR_URL'), 'Recovery test requires the bundled mock'
def get(port,path):
 with urllib.request.urlopen(f'http://127.0.0.1:{port}'+path,timeout=5) as r:return json.load(r)
def start(port,quota,name):
 env=dict(os.environ,PORT=str(port),ASR_LOCAL_QUOTA=str(quota))
 log=open(root/'.run'/f'{name}.log','a')
 jar=root/'.run/bin'/f'{name}-{uuid.uuid4()}.jar'
 shutil.copy2(root/'worker/target/worker-1.0.0.jar',jar)
 proc=subprocess.Popen([os.environ['JAVA_HOME']+'/bin/java','-jar',str(jar)],env=env,cwd=root,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
 for _ in range(60):
  try:get(port,'/actuator/health');return proc
  except Exception:time.sleep(.25)
 raise AssertionError('worker startup failed')
def sql(query):return subprocess.check_output([str(root/'scripts/db.sh'),query],text=True)
old=get(8081,'/internal/capacity')['workerIdentity']
user='test-'+uuid.uuid4().hex[:8]
# Five separate 120-minute visits, rather than one unrealistic 120-chunk visit.
jobs=[]
for visit in range(5):
 payload=json.dumps({'userId':user,'audioChunkPaths':[f's3://ambience-demo-audio/{user}/visit-{visit+1:03d}/chunk-{i+1:03d}.wav' for i in range(24)]}).encode()
 with urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:8080/transcribe',data=payload,headers={'Content-Type':'application/json'})) as r:jobs.append(json.load(r)['jobId'])
for _ in range(100):
 cap=get(8081,'/internal/capacity')
 if cap['active']>=100:break
 time.sleep(.05)
assert cap['active']>=100
pid=int((root/'.run/worker.pid').read_text());os.kill(pid,signal.SIGKILL);crashed=time.monotonic()
one=start(8081,50,'worker');(root/'.run/worker.pid').write_text(str(one.pid))
two=start(8082,50,'worker-extra')
try:
 retained=sql("SELECT count(*) FROM asr_slots WHERE split_part(owner,':',1)='"+old+"'")
 assert 'count=0 ' not in retained,retained
 # Both processes are alive and the old owner remains fenced by occupied slots.
 a=get(8081,'/internal/capacity');b=get(8082,'/internal/capacity')
 assert a['localQuota']==b['localQuota']==50
 assert get(8090,'/stats')['peak']<=100
 # Recovery must reclaim slots automatically; this test never clears reservations.
 released='automatic slot-expiry sweep'
 deadline=time.monotonic()+100
 while time.monotonic()<deadline:
  results=[get(8080,'/transcript/'+job) for job in jobs]
  if all(r['jobStatus'] in ('completed','failed') for r in results):break
  time.sleep(.3)
 assert all(r['jobStatus']=='completed' for r in results),results
 chunks=[c for r in results for c in r['chunks']]
 assert len(chunks)==120 and all(len(r['chunks'])==24 for r in results)
 assert any(c['attemptCount']>=2 for c in chunks),results
 stats=get(8090,'/stats');assert stats['peak']<=100
 report={'result':'PASS','workers':2,'quota_per_worker':50,'crash':'SIGKILL during active requests','retained_old_slots':retained.strip(),'safe_mock_reclamation':released.strip(),'chunks':120,'recovered_chunks':sum(c['attemptCount']>=2 for c in chunks),'provider_peak_concurrency':stats['peak'],'elapsed_seconds':round(time.monotonic()-crashed,2)}
 print(json.dumps(report,indent=2))
finally:
 two.terminate();two.wait(timeout=30)
