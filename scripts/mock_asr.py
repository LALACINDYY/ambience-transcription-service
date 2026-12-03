#!/usr/bin/env python3
"""Contract fixture, NOT a speech recognition model. All requests finish within 12s."""
from http.server import ThreadingHTTPServer,BaseHTTPRequestHandler
from urllib.parse import urlparse,parse_qs
import time,json,threading,select,socket,hashlib
lock=threading.Lock();active=0;peak=0;attempts={}
class Handler(BaseHTTPRequestHandler):
 def do_GET(self):
  global active,peak
  parsed=urlparse(self.path)
  if parsed.path=='/stats':
   with lock: data=dict(active=active,peak=peak,attempts=dict(attempts))
   return self.reply(200,json.dumps(data))
  if parsed.path!='/get-asr-output':return self.reply(404,'not found')
  path=parse_qs(parsed.query).get('path',[''])[0]
  parts=set(urlparse(path).path.split('/'))
  def scenario(name):
   return name+':' in path or name in parts
  with lock:
   active+=1;peak=max(peak,active);attempts[path]=attempts.get(path,0)+1;n=attempts[path]
  try:
   # Model a cancellation-aware provider: stop simulated work when the client closes.
   # Socket closure detection is polled; this fixture does not prove instant remote cancellation.
   duration=0.1 if (path.startswith('fast:') or 'fast' in parts) else 5+(sum(path.encode())%6)
   if 'load-happy' in parts or 'load-transient' in parts:
    digest=int.from_bytes(hashlib.sha256((path+':'+str(n)).encode()).digest()[:8],'big')
    duration=5+(digest%5001)/1000
   deadline=time.monotonic()+duration
   while time.monotonic()<deadline:
    readable,_,_=select.select([self.connection],[],[],min(0.02,max(0,deadline-time.monotonic())))
    if readable:
     try:
      if not self.connection.recv(1,socket.MSG_PEEK):return
     except (ConnectionResetError,OSError):return
   if scenario('disconnect'):
    self.connection.close();return
   if 'load-transient' in parts and (digest//5001)%20==0:return self.reply(500,json.dumps({'error':'injected transient'}))
   if scenario('missing'):return self.reply(404,'missing')
   if scenario('fail') or (scenario('retry') and n<3):return self.reply(500,'temporary failure')
   if scenario('throttle') and n==1:return self.reply(429,'rate limited')
   return self.reply(200,json.dumps({'path':path,'transcript':'Transcript: '+path}))
  finally:
   with lock:active-=1
 def reply(self,code,text):
  b=text.encode();self.send_response(code);self.send_header('Content-Type','application/json; charset=utf-8');self.send_header('Content-Length',str(len(b)));self.end_headers()
  try:self.wfile.write(b)
  except (BrokenPipeError,ConnectionResetError):pass
 def log_message(self,*args):pass
class Server(ThreadingHTTPServer):
 request_queue_size=256
from local_config import load
Server(('127.0.0.1', int(load()['local.mock-port'])),Handler).serve_forever()
