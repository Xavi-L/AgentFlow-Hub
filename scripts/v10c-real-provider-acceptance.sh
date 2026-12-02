#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.0-C real-model hybrid orchestration acceptance: a fresh disposable PostgreSQL 18,
# real DashScope text-embedding-v4 + local Qdrant, a real loopback demo-mcp-server with
# fault controls disabled, a production-only backend classpath, and a real
# OpenAI-compatible model. Only this acceptance script and its runner are involved.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

export V10C_REAL_CONTROL_DIR=${V10C_REAL_CONTROL_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v10c-real.XXXXXX")}
mkdir -p "$V10C_REAL_CONTROL_DIR"
export V10C_REAL_CONTROL_DIR=$(cd "$V10C_REAL_CONTROL_DIR" && pwd)
if [[ -e "$V10C_REAL_CONTROL_DIR/run-started" || -e "$V10C_REAL_CONTROL_DIR/pgdata" ]]; then
  echo 'Use a fresh V10C_REAL_CONTROL_DIR; existing runs/databases are never reused.' >&2
  exit 2
fi
touch "$V10C_REAL_CONTROL_DIR/run-started"

export V10C_REAL_BACKEND_PORT=${V10C_REAL_BACKEND_PORT:-18069}
export V10C_REAL_PG_PORT=${V10C_REAL_PG_PORT:-55469}
export V10C_REAL_FRONTEND_PORT=${V10C_REAL_FRONTEND_PORT:-5189}
export V10C_REAL_MCP_PORT=${V10C_REAL_MCP_PORT:-18169}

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

export V47_CONTROL_DIR="$V10C_REAL_CONTROL_DIR"
export V47_BACKEND_PORT="$V10C_REAL_BACKEND_PORT"
export V47_FRONTEND_PORT="$V10C_REAL_FRONTEND_PORT"
export V47_PG_PORT="$V10C_REAL_PG_PORT"
export V47_DEMO_FILE=${V10C_REAL_DEMO_FILE:-$repo_dir/scripts/fixtures/v10c-hybrid-payment-diagnosis.md}
export V47_TASK_TIMEOUT_SECONDS=${V10C_REAL_TASK_TIMEOUT_SECONDS:-300}
export DASHSCOPE_BASE_URL=${DASHSCOPE_BASE_URL:-https://dashscope.aliyuncs.com/compatible-mode/v1}
export DASHSCOPE_EMBEDDING_MODEL=${DASHSCOPE_EMBEDDING_MODEL:-text-embedding-v4}
export DASHSCOPE_EMBEDDING_DIMENSIONS=${DASHSCOPE_EMBEDDING_DIMENSIONS:-1024}
export QDRANT_BASE_URL=${QDRANT_BASE_URL:-http://127.0.0.1:6333}
export QDRANT_VECTOR_SIZE=1024
export QDRANT_COLLECTION="v47_v10c_$(python3 -c 'import uuid;print(uuid.uuid4().hex)')"
# Only bypass proxies for the launcher-owned loopback services. Remote provider routing stays.
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"

backend_pid=
mcp_pid=
pg_started=false
stage=preflight
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  if [[ -n "$backend_pid" ]]; then
    kill "$backend_pid" 2>/dev/null || true
    wait "$backend_pid" 2>/dev/null || true
  fi
  if [[ -n "$mcp_pid" ]]; then
    kill "$mcp_pid" 2>/dev/null || true
    wait "$mcp_pid" 2>/dev/null || true
  fi
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V10C_REAL_CONTROL_DIR/pgdata" -m fast -w stop \
      >"$V10C_REAL_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  # Never let a secret survive into the evidence writer or the environment.
  unset mcp_token v10c_pass V10C_REAL_MCP_TOKEN V10C_REAL_PASSWORD \
    JWT_SECRET_BASE64 OPENAI_API_KEY DASHSCOPE_API_KEY V10C_REAL_USERNAME 2>/dev/null || true
  V10C_REAL_EXIT_CODE=$result V10C_REAL_STAGE=$stage python3 - <<'PY' || true
import datetime, json, os
from pathlib import Path

run = Path(os.environ['V10C_REAL_CONTROL_DIR'])
code, stage = int(os.environ['V10C_REAL_EXIT_CODE']), os.environ['V10C_REAL_STAGE']
status = 'PASSED' if code == 0 and stage == 'complete' else (
    'PREFLIGHT_READY' if code == 0 and stage == 'preflight' else (
        'BLOCKED' if stage in ('preflight', 'build', 'mcp-server', 'postgres', 'backend')
        else 'FAILED'))
checks = None
evidence = run / 'hybrid-evidence.json'
if evidence.exists():
    try:
        checks = json.loads(evidence.read_text()).get('checks')
    except (OSError, ValueError):
        checks = None
(run / 'run-result.json').write_text(json.dumps({
    'status': status,
    'stage': stage,
    'exitCode': code,
    'entrypoint': 'scripts/v10c-real-provider-acceptance.sh',
    'ports': {
        'postgres': int(os.environ['V10C_REAL_PG_PORT']),
        'backend': int(os.environ['V10C_REAL_BACKEND_PORT']),
        'frontend': int(os.environ['V10C_REAL_FRONTEND_PORT']),
        'mcp': int(os.environ['V10C_REAL_MCP_PORT']),
    },
    'checks': checks,
    'boundary': ('Real disposable PostgreSQL 18, real DashScope text-embedding-v4 + local '
                 'Qdrant, real loopback demo-mcp-server without fault controls, '
                 'production-only backend classpath, and a real OpenAI-compatible model'),
    'secrets': 'redacted',
    'finishedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
}, indent=2) + '\n')
PY
  echo "V10C real-provider evidence retained: $V10C_REAL_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for required in "$JAVA_HOME/bin/java" "$PG_BIN/initdb" "$PG_BIN/pg_ctl" \
    "$PG_BIN/createdb" "$PG_BIN/psql"; do
  [[ -x "$required" ]] || { echo "Missing runtime: $required" >&2; exit 2; }
done
for tool in mvn python3 curl; do
  command -v "$tool" >/dev/null || { echo "Missing runtime tool: $tool" >&2; exit 2; }
done

preflight_only=false
for arg in "$@"; do
  case "$arg" in
    --preflight-only) preflight_only=true ;;
    *) echo 'Only --preflight-only is supported.' >&2; exit 2 ;;
  esac
done

stage=preflight
python3 "$repo_dir/scripts/v47-preflight.py"
python3 - "$V10C_REAL_MCP_PORT" <<'PY'
import socket, sys
port = int(sys.argv[1])
if not 1024 <= port <= 65535:
    raise SystemExit('Use an unprivileged MCP port')
with socket.socket() as sock:
    try:
        sock.bind(('127.0.0.1', port))
    except OSError:
        raise SystemExit(f'MCP port {port} is already in use')
PY
if [[ "$preflight_only" == true ]]; then exit 0; fi

# Random credentials live only in memory/process arguments; never printed or persisted.
mcp_token=$(python3 -c 'import secrets; print(secrets.token_hex(32))')
export JWT_SECRET_BASE64=$(python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')
v10c_user="v10c_$(python3 -c 'import secrets; print(secrets.token_hex(6))')"
v10c_pass="V10c-$(python3 -c 'import secrets; print(secrets.token_hex(16))')!"

stage=build
# Production code only: no test-classes, no fixture, no test classpath.
cd "$repo_dir/backend"
mvn -q -Dmaven.test.skip=true compile dependency:build-classpath \
  -Dmdep.includeScope=runtime "-Dmdep.outputFile=$V10C_REAL_CONTROL_DIR/classpath.txt" \
  >"$V10C_REAL_CONTROL_DIR/build.log" 2>&1

stage=mcp-server
# Real loopback MCP server, fault controls intentionally disabled.
python3 "$repo_dir/demo-mcp-server/server.py" --host 127.0.0.1 --port "$V10C_REAL_MCP_PORT" \
  --bearer-token "$mcp_token" >"$V10C_REAL_CONTROL_DIR/mcp-server.log" 2>&1 &
mcp_pid=$!
mcp_ready=false
for ((attempt = 0; attempt < 60; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail \
      "http://127.0.0.1:$V10C_REAL_MCP_PORT/health" >/dev/null; then
    mcp_ready=true
    break
  fi
  if ! kill -0 "$mcp_pid" 2>/dev/null; then
    cat "$V10C_REAL_CONTROL_DIR/mcp-server.log" >&2
    exit 1
  fi
  sleep 0.5
done
if [[ "$mcp_ready" != true ]]; then
  echo "Demo MCP server did not become ready; inspect $V10C_REAL_CONTROL_DIR/mcp-server.log" >&2
  exit 1
fi

stage=postgres
"$PG_BIN/initdb" -D "$V10C_REAL_CONTROL_DIR/pgdata" -U v10c_real_acceptance --auth=trust \
  --encoding=UTF8 --no-locale >"$V10C_REAL_CONTROL_DIR/initdb.log" 2>&1
"$PG_BIN/pg_ctl" -D "$V10C_REAL_CONTROL_DIR/pgdata" -l "$V10C_REAL_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V10C_REAL_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V10C_REAL_PG_PORT" -U v10c_real_acceptance agentflow_v10c_real

stage=backend
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false -Dspring.profiles.active=dev \
  -Dagentflow.knowledge.vectorization.mode=remote -Dagentflow.task.execution.mode=engine \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dagentflow.task.recovery.lock-path=$V10C_REAL_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.mcp.require-https=false -Dagentflow.mcp.allow-loopback-for-local=true \
  -Dagentflow.mcp.allowed-hosts=127.0.0.1 \
  "-Dagentflow.mcp.secrets.demo_real_token=$mcp_token" \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V10C_REAL_PG_PORT/agentflow_v10c_real" \
  -Dspring.datasource.username=v10c_real_acceptance -Dspring.datasource.password= \
  "-Dagentflow.document.storage.root=$V10C_REAL_CONTROL_DIR/documents" \
  "-Dagentflow.runtime.application-revision=$(git -C "$repo_dir" rev-parse HEAD)" \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN \
  "-Dserver.port=$V10C_REAL_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  -cp "target/classes:$(cat "$V10C_REAL_CONTROL_DIR/classpath.txt")" \
  com.agentflow.AgentFlowApplication >"$V10C_REAL_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!
backend_ready=false
for ((attempt = 0; attempt < 120; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail \
      "http://127.0.0.1:$V10C_REAL_BACKEND_PORT/api/v1/health" >/dev/null; then
    backend_ready=true
    break
  fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    cat "$V10C_REAL_CONTROL_DIR/backend.log" >&2
    exit 1
  fi
  sleep 1
done
if [[ "$backend_ready" != true ]]; then
  echo "Backend did not become ready; inspect $V10C_REAL_CONTROL_DIR/backend.log" >&2
  tail -80 "$V10C_REAL_CONTROL_DIR/backend.log" >&2 || true
  exit 1
fi
curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail \
  "http://127.0.0.1:$V10C_REAL_BACKEND_PORT/api/v1/health" >"$V10C_REAL_CONTROL_DIR/health.json"

stage=real-provider-hybrid
export V10C_REAL_BASE_URL="http://127.0.0.1:$V10C_REAL_BACKEND_PORT"
export V10C_REAL_CONTROL_DIR
export V10C_REAL_MCP_URL="http://127.0.0.1:$V10C_REAL_MCP_PORT/mcp"
export V10C_REAL_MCP_BASE="http://127.0.0.1:$V10C_REAL_MCP_PORT"
export V10C_REAL_MCP_SECRET_REF="agentflow.mcp.secrets.demo_real_token"
export V10C_REAL_MCP_TOKEN="$mcp_token"
export V10C_REAL_USERNAME="$v10c_user"
export V10C_REAL_PASSWORD="$v10c_pass"
export V10C_REAL_PG_PORT
export V10C_REAL_PG_DB="agentflow_v10c_real"
export V10C_REAL_PG_USER="v10c_real_acceptance"
python3 "$repo_dir/scripts/v10c-real-provider-run.py"

stage=complete
