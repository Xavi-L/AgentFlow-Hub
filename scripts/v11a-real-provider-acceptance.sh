#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.1-A real-model NATIVE_TOOL_CALL hybrid orchestration acceptance:
# fresh disposable PostgreSQL 18 + real DashScope text-embedding-v4 + local Qdrant +
# real loopback demo-mcp-server (fault controls disabled) + production-only classpath +
# real OpenAI-compatible model (glm-5.2) in NATIVE_TOOL_CALL mode.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

export V11A_REAL_CONTROL_DIR=${V11A_REAL_CONTROL_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v11a-real.XXXXXX")}
mkdir -p "$V11A_REAL_CONTROL_DIR"
export V11A_REAL_CONTROL_DIR=$(cd "$V11A_REAL_CONTROL_DIR" && pwd)
if [[ -e "$V11A_REAL_CONTROL_DIR/run-started" || -e "$V11A_REAL_CONTROL_DIR/pgdata" ]]; then
  echo 'Use a fresh V11A_REAL_CONTROL_DIR; existing runs/databases are never reused.' >&2
  exit 2
fi
touch "$V11A_REAL_CONTROL_DIR/run-started"

export V11A_REAL_BACKEND_PORT=${V11A_REAL_BACKEND_PORT:-18071}
export V11A_REAL_PG_PORT=${V11A_REAL_PG_PORT:-55472}
export V11A_REAL_FRONTEND_PORT=${V11A_REAL_FRONTEND_PORT:-5191}
export V11A_REAL_MCP_PORT=${V11A_REAL_MCP_PORT:-18171}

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

export V47_CONTROL_DIR="$V11A_REAL_CONTROL_DIR"
export V47_BACKEND_PORT="$V11A_REAL_BACKEND_PORT"
export V47_FRONTEND_PORT="$V11A_REAL_FRONTEND_PORT"
export V47_PG_PORT="$V11A_REAL_PG_PORT"
export V47_DEMO_FILE=${V11A_REAL_DEMO_FILE:-$repo_dir/scripts/fixtures/v10c-hybrid-payment-diagnosis.md}
export V47_TASK_TIMEOUT_SECONDS=${V11A_REAL_TASK_TIMEOUT_SECONDS:-300}
export DASHSCOPE_BASE_URL=${DASHSCOPE_BASE_URL:-https://dashscope.aliyuncs.com/compatible-mode/v1}
export DASHSCOPE_EMBEDDING_MODEL=${DASHSCOPE_EMBEDDING_MODEL:-text-embedding-v4}
export DASHSCOPE_EMBEDDING_DIMENSIONS=${DASHSCOPE_EMBEDDING_DIMENSIONS:-1024}
export QDRANT_BASE_URL=${QDRANT_BASE_URL:-http://127.0.0.1:6333}
export QDRANT_VECTOR_SIZE=1024
export QDRANT_COLLECTION="v47_v11a_$(python3 -c 'import uuid;print(uuid.uuid4().hex)')"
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
    "$PG_BIN/pg_ctl" -D "$V11A_REAL_CONTROL_DIR/pgdata" -m fast -w stop \
      >"$V11A_REAL_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  unset mcp_token v11a_pass V11A_REAL_MCP_TOKEN V11A_REAL_PASSWORD \
    JWT_SECRET_BASE64 OPENAI_API_KEY DASHSCOPE_API_KEY V11A_REAL_USERNAME 2>/dev/null || true
  echo "V11A real-provider evidence retained: $V11A_REAL_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

python3 "$repo_dir/scripts/v47-preflight.py"
if [[ "${1:-}" == '--preflight-only' ]]; then exit 0; fi

stage=build
( cd "$repo_dir/backend" && mvn -q -Dmaven.test.skip=true compile dependency:build-classpath \
  -Dmdep.includeScope=runtime "-Dmdep.outputFile=$V11A_REAL_CONTROL_DIR/classpath.txt" ) \
  >"$V11A_REAL_CONTROL_DIR/build.log" 2>&1

stage=mcp-server
mcp_token=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
python3 "$repo_dir/demo-mcp-server/server.py" \
  --host 127.0.0.1 --port "$V11A_REAL_MCP_PORT" --bearer-token "$mcp_token" \
  >"$V11A_REAL_CONTROL_DIR/mcp-server.log" 2>&1 &
mcp_pid=$!
for ((attempt=0; attempt<60; attempt++)); do
  if curl --noproxy '*' --silent --fail "http://127.0.0.1:$V11A_REAL_MCP_PORT/health" >/dev/null; then break; fi
  sleep 0.5
done

stage=postgres
export V11A_REAL_PG_USER=v11a_real
export V11A_REAL_PG_DB=agentflow_v11a_real
"$PG_BIN/initdb" -D "$V11A_REAL_CONTROL_DIR/pgdata" -U "$V11A_REAL_PG_USER" \
  --auth=trust --encoding=UTF8 --no-locale >"$V11A_REAL_CONTROL_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V11A_REAL_CONTROL_DIR/pgdata" -l "$V11A_REAL_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V11A_REAL_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V11A_REAL_PG_PORT" -U "$V11A_REAL_PG_USER" "$V11A_REAL_PG_DB"

stage=backend
export JWT_SECRET_BASE64=$(python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')
export AGENTFLOW_MCP_SECRET_V11A_REAL="$mcp_token"
app_rev=$(git -C "$repo_dir" rev-parse HEAD)
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V11A_REAL_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED \
  -Dspring.profiles.active=dev \
  "-Dagentflow.runtime.application-revision=$app_rev" \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V11A_REAL_PG_PORT/$V11A_REAL_PG_DB" \
  "-Dspring.datasource.username=$V11A_REAL_PG_USER" \
  -Dspring.datasource.password= \
  -Dagentflow.knowledge.vectorization.mode=remote \
  -Dagentflow.task.execution.mode=engine \
  -Dagentflow.mcp.require-https=true \
  -Dagentflow.mcp.allow-loopback-for-local=true \
  "-Dagentflow.mcp.allowed-hosts=127.0.0.1:$V11A_REAL_MCP_PORT" \
  "-Dagentflow.mcp.secrets.v11a-real=$mcp_token" \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN \
  "-Dserver.port=$V11A_REAL_BACKEND_PORT" \
  -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V11A_REAL_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/classes:$(cat "$V11A_REAL_CONTROL_DIR/classpath.txt")" \
  com.agentflow.AgentFlowApplication >"$V11A_REAL_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!

for ((attempt=0; attempt<90; attempt++)); do
  if curl --noproxy '*' --silent --fail "http://127.0.0.1:$V11A_REAL_BACKEND_PORT/api/v1/health" >/dev/null; then break; fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then exit 1; fi
  sleep 1
done

stage=real-hybrid-native-tool-call
export V11A_REAL_BASE_URL="http://127.0.0.1:$V11A_REAL_BACKEND_PORT"
export V11A_REAL_MCP_URL="http://127.0.0.1:$V11A_REAL_MCP_PORT/mcp"
export V11A_REAL_MCP_BASE="http://127.0.0.1:$V11A_REAL_MCP_PORT"
export V11A_REAL_MCP_TOKEN="$mcp_token"
export V11A_REAL_MCP_SECRET_REF="agentflow.mcp.secrets.v11a-real"
export V11A_REAL_USERNAME="v11a_$(python3 -c 'import secrets;print(secrets.token_hex(6))')"
export V11A_REAL_PASSWORD="V11A-$(python3 -c 'import secrets;print(secrets.token_hex(12))')!"

python3 "$repo_dir/scripts/v11a-real-provider-run.py"
stage=complete
