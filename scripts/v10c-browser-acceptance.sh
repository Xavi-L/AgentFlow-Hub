#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.0-C controlled browser acceptance: fresh disposable PostgreSQL 18 + real loopback
# demo-mcp-server (random bearer token, fault controls enabled) + production backend
# HTTP/JWT/MCP sync/ToolRuntime/SSE/Trace + Vite + Playwright. Only the LLM and vector
# edges are controlled, by the test-source-only V10CMcpBrowserFixture.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

if [[ -n "${V10C_CONTROL_DIR:-}" ]]; then
  if [[ -e "$V10C_CONTROL_DIR" ]]; then
    echo "V10C_CONTROL_DIR must be a new directory; fixture databases are never reused." >&2
    exit 2
  fi
  mkdir -p "$V10C_CONTROL_DIR"
else
  V10C_CONTROL_DIR=$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v10c-browser.XXXXXX")
fi
export V10C_CONTROL_DIR=$(cd "$V10C_CONTROL_DIR" && pwd)
export V10C_PG_PORT=${V10C_PG_PORT:-55468}
export V10C_BACKEND_PORT=${V10C_BACKEND_PORT:-18068}
export V10C_FRONTEND_PORT=${V10C_FRONTEND_PORT:-5188}
export V10C_MCP_PORT=${V10C_MCP_PORT:-18168}
export V10C_FRONTEND_URL="http://127.0.0.1:$V10C_FRONTEND_PORT"
export V10C_MCP_URL="http://127.0.0.1:$V10C_MCP_PORT/mcp"
export V10C_MCP_FAULT_URL="http://127.0.0.1:$V10C_MCP_PORT"
export V10C_BROWSER_ARTIFACTS="$V10C_CONTROL_DIR/browser-artifacts"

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

backend_pid=
vite_pid=
mcp_pid=
pg_started=false
stage=preflight
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  if [[ -n "$vite_pid" ]]; then
    kill "$vite_pid" 2>/dev/null || true
    wait "$vite_pid" 2>/dev/null || true
  fi
  if [[ -n "$backend_pid" ]]; then
    kill "$backend_pid" 2>/dev/null || true
    wait "$backend_pid" 2>/dev/null || true
  fi
  if [[ -n "$mcp_pid" ]]; then
    kill "$mcp_pid" 2>/dev/null || true
    wait "$mcp_pid" 2>/dev/null || true
  fi
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V10C_CONTROL_DIR/pgdata" -m fast -w stop \
      >"$V10C_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  # Never hand the bearer token to the evidence writer; only sanitized metadata is persisted.
  unset V10C_MCP_TOKEN mcp_token jwt_secret 2>/dev/null || true
  if command -v python3 >/dev/null 2>&1; then
    V10C_EXIT_CODE=$result V10C_STAGE=$stage V10C_CONTROL_DIR="$V10C_CONTROL_DIR" \
      V10C_PG_PORT="$V10C_PG_PORT" V10C_BACKEND_PORT="$V10C_BACKEND_PORT" \
      V10C_FRONTEND_PORT="$V10C_FRONTEND_PORT" V10C_MCP_PORT="$V10C_MCP_PORT" \
      V10C_BROWSER_ARTIFACTS="$V10C_BROWSER_ARTIFACTS" python3 - <<'PY' || true
import datetime, json, os
from pathlib import Path

run = Path(os.environ['V10C_CONTROL_DIR'])
code, stage = int(os.environ['V10C_EXIT_CODE']), os.environ['V10C_STAGE']
status = 'PASSED' if code == 0 and stage == 'complete' else (
    'BLOCKED' if stage in ('preflight', 'mcp-server', 'build', 'postgres') else 'FAILED')
(run / 'run-result.json').write_text(json.dumps({
    'status': status,
    'stage': stage,
    'exitCode': code,
    'entrypoint': 'scripts/v10c-browser-acceptance.sh',
    'ports': {
        'postgres': int(os.environ['V10C_PG_PORT']),
        'backend': int(os.environ['V10C_BACKEND_PORT']),
        'frontend': int(os.environ['V10C_FRONTEND_PORT']),
        'mcp': int(os.environ['V10C_MCP_PORT']),
    },
    'frontendUrl': 'http://127.0.0.1:' + os.environ['V10C_FRONTEND_PORT'],
    'browserArtifacts': os.environ['V10C_BROWSER_ARTIFACTS'],
    'boundary': ('Real disposable PostgreSQL 18, real loopback demo-mcp-server with fault '
                 'controls, real backend HTTP/JWT/MCP sync/audit/Agent binding/ToolRuntime/'
                 'SSE/Trace; controlled LLM and vector edges'),
    'secrets': 'redacted',
    'finishedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
}, indent=2) + '\n')
PY
  fi
  echo "V10C browser evidence retained: $V10C_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for required in "$JAVA_HOME/bin/java" "$PG_BIN/initdb" "$PG_BIN/pg_ctl" "$PG_BIN/createdb"; do
  [[ -x "$required" ]] || { echo "Missing runtime: $required" >&2; exit 2; }
done
for tool in mvn python3 node curl; do
  command -v "$tool" >/dev/null || { echo "Missing runtime tool: $tool" >&2; exit 2; }
done

"$JAVA_HOME/bin/java" -version >"$V10C_CONTROL_DIR/java-version.txt" 2>&1
"$PG_BIN/initdb" --version >"$V10C_CONTROL_DIR/postgres-version.txt"
python3 - <<'PY'
import os, re, socket
from pathlib import Path

run = Path(os.environ['V10C_CONTROL_DIR'])
if not re.search(r'version "21\.', (run / 'java-version.txt').read_text()):
    raise SystemExit('Java 21 is required')
if 'PostgreSQL) 18.' not in (run / 'postgres-version.txt').read_text():
    raise SystemExit('PostgreSQL 18 is required')
for name, key in (
    ('postgres', 'V10C_PG_PORT'),
    ('backend', 'V10C_BACKEND_PORT'),
    ('frontend', 'V10C_FRONTEND_PORT'),
    ('mcp', 'V10C_MCP_PORT'),
):
    port = int(os.environ[key])
    if not 1024 <= port <= 65535:
        raise SystemExit('Use an unprivileged {} port'.format(name))
    with socket.socket() as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(('127.0.0.1', port))
        except OSError:
            raise SystemExit('{} port {} is already in use'.format(name, port))
PY

git -C "$repo_dir" rev-parse HEAD >"$V10C_CONTROL_DIR/code-revision.txt" 2>/dev/null || true
git -C "$repo_dir" status --porcelain >"$V10C_CONTROL_DIR/worktree-status.txt" 2>/dev/null || true

# Random credentials live only in memory/process arguments; neither is printed or persisted.
mcp_token=$(python3 -c 'import secrets; print(secrets.token_hex(32))')
jwt_secret=$(python3 -c 'import base64, secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')

stage=mcp-server
python3 "$repo_dir/demo-mcp-server/server.py" --host 127.0.0.1 --port "$V10C_MCP_PORT" \
  --bearer-token "$mcp_token" --enable-fault-controls \
  >"$V10C_CONTROL_DIR/mcp-server.log" 2>&1 &
mcp_pid=$!
mcp_ready=false
for ((attempt = 0; attempt < 40; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail \
      "http://127.0.0.1:$V10C_MCP_PORT/health" >/dev/null; then
    mcp_ready=true
    break
  fi
  if ! kill -0 "$mcp_pid" 2>/dev/null; then
    cat "$V10C_CONTROL_DIR/mcp-server.log" >&2
    exit 1
  fi
  sleep 0.5
done
if [[ "$mcp_ready" != true ]]; then
  echo "Demo MCP server did not become ready; inspect $V10C_CONTROL_DIR/mcp-server.log" >&2
  exit 1
fi

stage=postgres
"$PG_BIN/initdb" -D "$V10C_CONTROL_DIR/pgdata" -U v10c_fixture --auth=trust \
  --encoding=UTF8 --no-locale >"$V10C_CONTROL_DIR/initdb.log" 2>&1
"$PG_BIN/pg_ctl" -D "$V10C_CONTROL_DIR/pgdata" -l "$V10C_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V10C_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V10C_PG_PORT" -U v10c_fixture agentflow_v10c_browser

stage=build
mvn -q -f "$repo_dir/backend/pom.xml" -DskipTests test-compile dependency:build-classpath \
  -Dmdep.includeScope=test "-Dmdep.outputFile=$V10C_CONTROL_DIR/classpath.txt" \
  >"$V10C_CONTROL_DIR/build.log" 2>&1

stage=backend
classpath=$(cat "$V10C_CONTROL_DIR/classpath.txt")
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  -Dagentflow.mcp.require-https=false \
  -Dagentflow.mcp.allow-loopback-for-local=true \
  -Dagentflow.mcp.allowed-hosts=127.0.0.1 \
  "-Dagentflow.mcp.secrets.demo_browser_token=$mcp_token" \
  "-Dagentflow.task.recovery.lock-path=$V10C_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V10C_PG_PORT/agentflow_v10c_browser" \
  -Dspring.datasource.username=v10c_fixture -Dspring.datasource.password= \
  -Dspring.datasource.hikari.maximum-pool-size=12 \
  "-Dagentflow.security.jwt.secret-base64=$jwt_secret" \
  -Dagentflow.task.execution.mode=engine \
  -Dagentflow.task.sse.poll-interval-ms=50 -Dagentflow.task.sse.heartbeat-interval-ms=300 \
  -Dagentflow.task.sse.connection-timeout-ms=60000 \
  "-Dv10c.control-dir=$V10C_CONTROL_DIR" \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V10C_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V10C_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/test-classes:$repo_dir/backend/target/classes:$classpath" \
  com.agentflow.acceptance.V10CMcpBrowserFixture >"$V10C_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!
backend_ready=false
for ((attempt = 0; attempt < 180; attempt++)); do
  if [[ -f "$V10C_CONTROL_DIR/backend-ready" ]]; then
    backend_ready=true
    break
  fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    cat "$V10C_CONTROL_DIR/backend.log" >&2
    exit 1
  fi
  sleep 1
done
if [[ "$backend_ready" != true ]]; then
  echo "Backend did not become ready; inspect $V10C_CONTROL_DIR/backend.log" >&2
  tail -80 "$V10C_CONTROL_DIR/backend.log" >&2 || true
  exit 1
fi

stage=frontend
cd "$repo_dir/frontend"
AGENTFLOW_API_TARGET="http://127.0.0.1:$V10C_BACKEND_PORT" \
  node node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$V10C_FRONTEND_PORT" --strictPort \
  >"$V10C_CONTROL_DIR/vite.log" 2>&1 &
vite_pid=$!
frontend_ready=false
for ((attempt = 0; attempt < 60; attempt++)); do
  if curl --noproxy '*' --connect-timeout 2 --max-time 3 --silent --fail \
      "$V10C_FRONTEND_URL" >/dev/null; then
    frontend_ready=true
    break
  fi
  if ! kill -0 "$vite_pid" 2>/dev/null; then
    cat "$V10C_CONTROL_DIR/vite.log" >&2
    exit 1
  fi
  sleep 1
done
if [[ "$frontend_ready" != true ]]; then
  echo "Vite did not become ready; inspect $V10C_CONTROL_DIR/vite.log" >&2
  exit 1
fi

stage=playwright
mkdir -p "$V10C_BROWSER_ARTIFACTS"
export V10C_BROWSER=1
export V10C_CONTROL_DIR
export V10C_FRONTEND_URL
export V10C_BROWSER_ARTIFACTS
export V10C_MCP_URL
export V10C_MCP_FAULT_URL
export V10C_MCP_SECRET_REF="agentflow.mcp.secrets.demo_browser_token"
export V10C_MCP_TOKEN="$mcp_token"
export NO_PROXY="127.0.0.1,localhost"
echo "V10C browser evidence: $V10C_CONTROL_DIR"
node node_modules/@playwright/test/cli.js test --config e2e/mcp-workflow.config.ts
stage=complete
