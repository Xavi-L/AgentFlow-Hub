#!/usr/bin/env bash
set -euo pipefail
umask 077
repo_dir=$(cd "$(dirname "$0")/.." && pwd)
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then export JAVA_HOME=$(/usr/libexec/java_home -v 21); fi
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export V03B_CONTROL_DIR=${V03B_CONTROL_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v03b-real.XXXXXX")}
mkdir -p "$V03B_CONTROL_DIR"
export V03B_CONTROL_DIR=$(cd "$V03B_CONTROL_DIR" && pwd)
if [[ -e "$V03B_CONTROL_DIR/run-started" || -e "$V03B_CONTROL_DIR/pgdata" ]]; then
  echo 'Use a fresh V03B_CONTROL_DIR; existing runs/databases are never reused.' >&2; exit 2
fi
touch "$V03B_CONTROL_DIR/run-started"
export V47_CONTROL_DIR="$V03B_CONTROL_DIR"
export V47_BACKEND_PORT=${V03B_BACKEND_PORT:-18053}
export V47_FRONTEND_PORT=${V03B_FRONTEND_PORT:-5179}
export V47_PG_PORT=${V03B_PG_PORT:-55453}
export V47_DEMO_FILE="$repo_dir/eval/payment-diagnosis-v1/corpus/timeout.txt"
export V47_TASK_TIMEOUT_SECONDS=${V03B_TASK_TIMEOUT_SECONDS:-300}
export DASHSCOPE_BASE_URL=${DASHSCOPE_BASE_URL:-https://dashscope.aliyuncs.com/compatible-mode/v1}
export DASHSCOPE_EMBEDDING_MODEL=${DASHSCOPE_EMBEDDING_MODEL:-text-embedding-v4}
export DASHSCOPE_EMBEDDING_DIMENSIONS=${DASHSCOPE_EMBEDDING_DIMENSIONS:-1024}
export QDRANT_BASE_URL=${QDRANT_BASE_URL:-http://127.0.0.1:6333}
export QDRANT_VECTOR_SIZE=1024
export QDRANT_COLLECTION="v47_v03b_$(python3 -c 'import uuid;print(uuid.uuid4().hex)')"
export EVAL_BASE_URL="http://127.0.0.1:$V47_BACKEND_PORT"
# Only bypass proxies for the launcher-owned loopback backend. Keep remote provider routing.
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"
export JWT_SECRET_BASE64=$(python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')
export V03B_APPLICATION_REVISION=$(git -C "$repo_dir" rev-parse HEAD)
backend_pid=
pg_started=false
stage=preflight
cleanup() {
  result=$?
  trap - EXIT INT TERM
  [[ -z "$backend_pid" ]] || kill "$backend_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || wait "$backend_pid" 2>/dev/null || true
  if [[ "$pg_started" == true ]]; then "$PG_BIN/pg_ctl" -D "$V03B_CONTROL_DIR/pgdata" -m immediate -w stop >/dev/null 2>&1 || true; fi
  V03B_EXIT_CODE=$result V03B_STAGE=$stage python3 - <<'PY'
import json,os
from pathlib import Path
e=os.environ; stage=e['V03B_STAGE']; code=int(e['V03B_EXIT_CODE'])
status='EXECUTION_COMPLETE_HUMAN_REVIEW_PENDING' if code==0 and stage=='complete' else ('PREFLIGHT_READY' if code==0 else ('BLOCKED' if stage=='preflight' else 'FAILED_OR_INCOMPLETE'))
Path(e['V03B_CONTROL_DIR'],'run-result.json').write_text(json.dumps({'status':status,'stage':stage,'exitCode':code,'suiteMode':'REAL_PROVIDER','plannedCases':12,'automaticTaskReruns':0,'humanQualityJudgments':'NOT_EVALUATED'},indent=2)+'\n')
PY
  echo "V0.3-B evidence retained: $V03B_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
python3 "$repo_dir/scripts/v03b-real-provider-run.py" --validate-materials
python3 "$repo_dir/scripts/v47-preflight.py"
python3 - <<'PY'
import json,os
from pathlib import Path
p=Path(os.environ['V03B_CONTROL_DIR'])/'preflight.json'; r=json.loads(p.read_text())
r['suiteMode']='REAL_PROVIDER'; r['budget'].update(tasks=12,maxTokensPerTask=24000,maxTokens=288000,maxDocumentBytes=2048,maxChunks=4,sourceDocuments=4)
r['boundary']='Read-only environment preflight inherited from V47, fixed V0.3-B 12-case plan; no paid generation or embedding probe.'
p.write_text(json.dumps(r,ensure_ascii=False,indent=2)+'\n')
PY
if [[ "${1:-}" == '--preflight-only' ]]; then exit 0; fi
if [[ $# -ne 0 ]]; then echo 'Only --preflight-only is supported.' >&2; exit 2; fi
stage=build
cd "$repo_dir/backend"
mvn -q -Dmaven.test.skip=true compile dependency:build-classpath -Dmdep.includeScope=runtime \
  "-Dmdep.outputFile=$V03B_CONTROL_DIR/classpath.txt" >"$V03B_CONTROL_DIR/build.log" 2>&1
python3 "$repo_dir/scripts/v03b-real-provider-run.py" --attest-build
stage=postgres
"$PG_BIN/initdb" -D "$V03B_CONTROL_DIR/pgdata" -U v03b_acceptance --auth=trust --encoding=UTF8 --no-locale >"$V03B_CONTROL_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V03B_CONTROL_DIR/pgdata" -l "$V03B_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V47_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V47_PG_PORT" -U v03b_acceptance agentflow_v03b_real
stage=backend
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V03B_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED -Dspring.profiles.active=dev \
  "-Dagentflow.runtime.application-revision=$V03B_APPLICATION_REVISION" \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V47_PG_PORT/agentflow_v03b_real" \
  -Dspring.datasource.username=v03b_acceptance -Dspring.datasource.password= \
  -Dagentflow.knowledge.vectorization.mode=remote -Dagentflow.task.execution.mode=engine \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V47_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V03B_CONTROL_DIR/documents" \
  -cp "target/classes:$(cat "$V03B_CONTROL_DIR/classpath.txt")" \
  com.agentflow.AgentFlowApplication >"$V03B_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!
for ((attempt=0; attempt<90; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 1 --silent --fail "$EVAL_BASE_URL/api/v1/health" >/dev/null; then break; fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then exit 1; fi
  sleep 1
done
curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail "$EVAL_BASE_URL/api/v1/health" >"$V03B_CONTROL_DIR/health.json"
stage=initialization
"$PG_BIN/psql" -X -h 127.0.0.1 -p "$V47_PG_PORT" -U v03b_acceptance -d agentflow_v03b_real \
  -v ON_ERROR_STOP=1 -f "$repo_dir/eval/payment-diagnosis-v1/initialize.sql" >"$V03B_CONTROL_DIR/initialize.log"
stage=real-provider-baseline
python3 "$repo_dir/scripts/v03b-real-provider-run.py"
stage=complete
