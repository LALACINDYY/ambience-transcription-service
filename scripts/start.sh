#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"
# Validate local deployment settings before starting any processes.
launcher_settings=$(python3 - <<'PYTHON'
import sys
sys.path.insert(0, 'scripts')
from local_config import load
values = load()
count = int(values['worker.instances'])
port = int(values['worker.base-port'])
api = int(values['api.port'])
mock = int(values['local.mock-port'])
postgres = int(values['local.postgres-port'])
if not 1 <= count <= 32:
 raise SystemExit('worker.instances must be between 1 and 32')
ports = list(range(port, port + count)) + [api, mock, postgres]
if any(p < 1024 or p > 65535 for p in ports) or len(set(ports)) != len(ports):
 raise SystemExit('Service ports must be distinct and between 1024 and 65535')
print(count, port, api)
PYTHON
)
read -r worker_instances worker_base_port api_port <<< "$launcher_settings"
"$ROOT/scripts/db-start.sh"
start_process(){ local name="$1";shift;if [[ -f .run/$name.pid ]] && kill -0 "$(cat .run/$name.pid)" 2>/dev/null;then return;fi;python3 - "$name" "$@" <<'PYTHON'
import subprocess,sys,pathlib,shutil,uuid
name=sys.argv[1]
args=sys.argv[2:]
if '-jar' in args:
 i=args.index('-jar')+1
 target=pathlib.Path('.run/bin')/(name+'-'+str(uuid.uuid4())+'.jar')
 target.parent.mkdir(exist_ok=True)
 shutil.copy2(args[i],target)
 args[i]=str(target)
with open('.run/'+name+'.log','ab') as log:
 proc=subprocess.Popen(args,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
pathlib.Path('.run/'+name+'.pid').write_text(str(proc.pid))
PYTHON
 }
start_process mock python3 scripts/mock_asr.py
start_process backend java -jar backend/target/backend-1.0.0.jar --server.port="$api_port"
for ((index=0; index<worker_instances; index++)); do
  name=worker
  if ((index>0)); then name="worker-$((index+1))"; fi
  start_process "$name" java -jar worker/target/worker-1.0.0.jar --server.port="$((worker_base_port+index))"
done
for i in {1..60}; do
  ready=true
  curl -fsS "http://127.0.0.1:$api_port/actuator/health" >/dev/null 2>&1 || ready=false
  for ((index=0; index<worker_instances; index++)); do
    curl -fsS "http://127.0.0.1:$((worker_base_port+index))/actuator/health" >/dev/null 2>&1 || ready=false
  done
  if [[ "$ready" == true ]]; then
    echo "Ready: http://127.0.0.1:$api_port; workers=$worker_instances; ports=$worker_base_port..$((worker_base_port+worker_instances-1))"
    exit 0
  fi
  sleep 1
done
echo 'Startup failed. Inspect .run/*.log';exit 1
