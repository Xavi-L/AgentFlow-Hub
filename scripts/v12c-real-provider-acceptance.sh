#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.2-C REAL-MODEL + REAL-BROWSER HITL acceptance:
# Production classpath ONLY (zero test classes, zero mocks), fresh disposable PG18 (V1-V28),
# real DashScope text-embedding-v4 (1024d) + real local Qdrant + real Zhipu glm-5.2 +
# real Vite frontend + real Chromium Playwright executing the full human approval E2E loop.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

if [[ -z "${JAVA_HOME:-}" ]]; then
  fallback_java=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
  if [[ -x "$fallback_java/bin/java" ]]; then
    JAVA_HOME=$fallback_java
  else
    JAVA_HOME=$(/usr/libexec/java_home -v 21)
  fi
fi
export JAVA_HOME
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export V12C_REAL_PG_BIN="$PG_BIN"

export V12C_REAL_CONTROL_DIR=${V12C_REAL_CONTROL_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v12c-real.XXXXXX")}
mkdir -p "$V12C_REAL_CONTROL_DIR"
export V12C_REAL_CONTROL_DIR=$(cd "$V12C_REAL_CONTROL_DIR" && pwd)
if [[ -e "$V12C_REAL_CONTROL_DIR/run-started" || -e "$V12C_REAL_CONTROL_DIR/pgdata" ]]; then
  echo 'Use a fresh V12C_REAL_CONTROL_DIR; existing runs/databases are never reused.' >&2
  exit 2
fi
touch "$V12C_REAL_CONTROL_DIR/run-started"

export V47_CONTROL_DIR="$V12C_REAL_CONTROL_DIR"
export V12C_REAL_BACKEND_PORT=${V12C_REAL_BACKEND_PORT:-18077}
export V12C_REAL_FRONTEND_PORT=${V12C_REAL_FRONTEND_PORT:-5193}
export V12C_REAL_PG_PORT=${V12C_REAL_PG_PORT:-55477}
export V47_BACKEND_PORT="$V12C_REAL_BACKEND_PORT"
export V47_FRONTEND_PORT="$V12C_REAL_FRONTEND_PORT"
export V47_PG_PORT="$V12C_REAL_PG_PORT"
export V12C_REAL_PG_USER=v12c_real
export V12C_REAL_PG_DB=agentflow_v12c_real
export V12C_REAL_FRONTEND_URL="http://127.0.0.1:$V12C_REAL_FRONTEND_PORT"
export V12C_REAL_BROWSER_ARTIFACTS="$V12C_REAL_CONTROL_DIR/browser-artifacts"
export AGENTFLOW_API_TARGET="http://127.0.0.1:$V12C_REAL_BACKEND_PORT"
export V47_DEMO_FILE=${V12C_REAL_DEMO_FILE:-$repo_dir/scripts/fixtures/v12c-hitl-payment-ticket.md}
export V47_TASK_TIMEOUT_SECONDS=${V12C_REAL_TASK_TIMEOUT_SECONDS:-300}
export DASHSCOPE_BASE_URL=${DASHSCOPE_BASE_URL:-https://dashscope.aliyuncs.com/compatible-mode/v1}
export DASHSCOPE_EMBEDDING_MODEL=${DASHSCOPE_EMBEDDING_MODEL:-text-embedding-v4}
export DASHSCOPE_EMBEDDING_DIMENSIONS=${DASHSCOPE_EMBEDDING_DIMENSIONS:-1024}
export QDRANT_BASE_URL=${QDRANT_BASE_URL:-http://127.0.0.1:6333}
export QDRANT_VECTOR_SIZE=1024
export QDRANT_COLLECTION="v47_v12c_$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
export V12C_REAL_USERNAME="v12c_$(python3 -c 'import secrets; print(secrets.token_hex(6))')"
export V12C_REAL_PASSWORD="V12C-$(python3 -c 'import secrets; print(secrets.token_hex(12))')!"
export JWT_SECRET_BASE64=$(python3 -c 'import base64, secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')
export V12C_REAL_BROWSER=1
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"

backend_pid=
vite_pid=
pg_started=false
stage=preflight
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  [[ -z "$vite_pid" ]] || kill "$vite_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || kill "$backend_pid" 2>/dev/null || true
  [[ -z "$vite_pid" ]] || wait "$vite_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || wait "$backend_pid" 2>/dev/null || true
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V12C_REAL_CONTROL_DIR/pgdata" -m fast -w stop \
      >"$V12C_REAL_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  unset JWT_SECRET_BASE64 OPENAI_API_KEY DASHSCOPE_API_KEY V12C_REAL_PASSWORD 2>/dev/null || true
  V12C_EXIT=$result V12C_STAGE=$stage python3 - <<'PY' || true
import datetime, json, os
from pathlib import Path
e = os.environ
code = int(e['V12C_EXIT'])
stage = e['V12C_STAGE']
status = 'PASSED' if code == 0 and stage == 'complete' else ('PREFLIGHT_READY' if code == 0 else ('BLOCKED' if stage == 'preflight' else 'FAILED'))
Path(e['V12C_REAL_CONTROL_DIR'], 'run-result.json').write_text(json.dumps({
    'status': status,
    'stage': stage,
    'exitCode': code,
    'collection': e['QDRANT_COLLECTION'],
    'chatModel': e.get('OPENAI_CHAT_MODEL'),
    'embeddingModel': e.get('DASHSCOPE_EMBEDDING_MODEL'),
    'browserArtifacts': e['V12C_REAL_BROWSER_ARTIFACTS'],
    'finishedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
}, indent=2) + '\n')
PY
  echo "V12C real-provider evidence retained: $V12C_REAL_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

python3 "$repo_dir/scripts/v47-preflight.py"
if [[ "${1:-}" == '--preflight-only' ]]; then exit 0; fi

stage=build
( cd "$repo_dir/backend" && mvn -q -Dmaven.test.skip=true compile dependency:build-classpath \
  -Dmdep.includeScope=runtime "-Dmdep.outputFile=$V12C_REAL_CONTROL_DIR/classpath.txt" ) \
  >"$V12C_REAL_CONTROL_DIR/build.log" 2>&1

stage=postgres
"$PG_BIN/initdb" -D "$V12C_REAL_CONTROL_DIR/pgdata" -U "$V12C_REAL_PG_USER" \
  --auth=trust --encoding=UTF8 --no-locale >"$V12C_REAL_CONTROL_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V12C_REAL_CONTROL_DIR/pgdata" -l "$V12C_REAL_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V12C_REAL_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V12C_REAL_PG_PORT" -U "$V12C_REAL_PG_USER" "$V12C_REAL_PG_DB"

stage=backend
app_rev=$(git -C "$repo_dir" rev-parse HEAD)
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V12C_REAL_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED \
  -Dspring.profiles.active=dev \
  "-Dagentflow.runtime.application-revision=$app_rev" \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V12C_REAL_PG_PORT/$V12C_REAL_PG_DB" \
  "-Dspring.datasource.username=$V12C_REAL_PG_USER" -Dspring.datasource.password= \
  -Dagentflow.knowledge.vectorization.mode=remote \
  -Dagentflow.task.execution.mode=engine \
  -Dagentflow.task.approval.default-ttl-seconds=600 \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN \
  "-Dserver.port=$V12C_REAL_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V12C_REAL_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/classes:$(cat "$V12C_REAL_CONTROL_DIR/classpath.txt")" \
  com.agentflow.AgentFlowApplication >"$V12C_REAL_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!

for ((attempt=0; attempt<90; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail "$AGENTFLOW_API_TARGET/api/v1/health" >/dev/null; then break; fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    tail -n 60 "$V12C_REAL_CONTROL_DIR/backend.log" >&2 || true
    exit 1
  fi
  sleep 1
done

stage=frontend
cd "$repo_dir/frontend"
node node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$V12C_REAL_FRONTEND_PORT" --strictPort \
  >"$V12C_REAL_CONTROL_DIR/vite.log" 2>&1 &
vite_pid=$!
for ((attempt=0; attempt<40; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail "$V12C_REAL_FRONTEND_URL" >/dev/null; then break; fi
  sleep 0.5
done

stage=browser
mkdir -p "$V12C_REAL_BROWSER_ARTIFACTS"
node node_modules/@playwright/test/cli.js test --config e2e/v12c-real-approval.config.ts
stage=complete
