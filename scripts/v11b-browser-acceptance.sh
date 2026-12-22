#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.1-B controlled browser acceptance: fresh disposable PostgreSQL 18 (V1-V26) +
# production backend HTTP/JWT/Conversation/Task/ToolRuntime/SSE/Trace + Vite + Playwright.
# Only the LLM and vector edges are controlled by the test-source-only V11BConversationBrowserFixture.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

if [[ -n "${V11B_CONTROL_DIR:-}" ]]; then
  if [[ -e "$V11B_CONTROL_DIR" ]]; then
    echo "V11B_CONTROL_DIR must be a new directory; fixture databases are never reused." >&2
    exit 2
  fi
  mkdir -p "$V11B_CONTROL_DIR"
else
  V11B_CONTROL_DIR=$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v11b-browser.XXXXXX")
fi
export V11B_CONTROL_DIR=$(cd "$V11B_CONTROL_DIR" && pwd)
export V11B_PG_PORT=${V11B_PG_PORT:-55469}
export V11B_BACKEND_PORT=${V11B_BACKEND_PORT:-18069}
export V11B_FRONTEND_PORT=${V11B_FRONTEND_PORT:-5189}
export V11B_FRONTEND_URL="http://127.0.0.1:$V11B_FRONTEND_PORT"
export V11B_BROWSER_ARTIFACTS="$V11B_CONTROL_DIR/browser-artifacts"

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
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V11B_CONTROL_DIR/pgdata" -m fast -w stop \
      >"$V11B_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  unset jwt_secret 2>/dev/null || true
  if command -v python3 >/dev/null 2>&1; then
    V11B_EXIT_CODE=$result V11B_STAGE=$stage V11B_CONTROL_DIR="$V11B_CONTROL_DIR" \
      V11B_PG_PORT="$V11B_PG_PORT" V11B_BACKEND_PORT="$V11B_BACKEND_PORT" \
      V11B_FRONTEND_PORT="$V11B_FRONTEND_PORT" V11B_BROWSER_ARTIFACTS="$V11B_BROWSER_ARTIFACTS" \
      python3 - <<'PY' || true
import datetime, json, os
from pathlib import Path

run = Path(os.environ['V11B_CONTROL_DIR'])
code, stage = int(os.environ['V11B_EXIT_CODE']), os.environ['V11B_STAGE']
status = 'PASSED' if code == 0 and stage == 'complete' else (
    'BLOCKED' if stage in ('preflight', 'build', 'postgres') else 'FAILED')
(run / 'run-result.json').write_text(json.dumps({
    'status': status,
    'stage': stage,
    'exitCode': code,
    'entrypoint': 'scripts/v11b-browser-acceptance.sh',
    'ports': {
        'postgres': int(os.environ['V11B_PG_PORT']),
        'backend': int(os.environ['V11B_BACKEND_PORT']),
        'frontend': int(os.environ['V11B_FRONTEND_PORT']),
    },
    'frontendUrl': 'http://127.0.0.1:' + os.environ['V11B_FRONTEND_PORT'],
    'browserArtifacts': os.environ['V11B_BROWSER_ARTIFACTS'],
    'boundary': ('Real disposable PostgreSQL 18 (V1-V26), real backend HTTP/JWT/Conversation/'
                 'Task/ToolRuntime/SSE/Trace, Vite + Chromium; controlled LLM and vector edges'),
    'secrets': 'redacted',
    'finishedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
}, indent=2) + '\n')
PY
  fi
  echo "V11B browser evidence retained: $V11B_CONTROL_DIR (exit $result, stage $stage)"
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

jwt_secret=$(python3 -c 'import base64, secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')

stage=postgres
"$PG_BIN/initdb" -D "$V11B_CONTROL_DIR/pgdata" -U v11b_fixture --auth=trust \
  --encoding=UTF8 --no-locale >"$V11B_CONTROL_DIR/initdb.log" 2>&1
"$PG_BIN/pg_ctl" -D "$V11B_CONTROL_DIR/pgdata" -l "$V11B_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V11B_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V11B_PG_PORT" -U v11b_fixture agentflow_v11b_browser

stage=build
mvn -q -f "$repo_dir/backend/pom.xml" -DskipTests test-compile dependency:build-classpath \
  -Dmdep.includeScope=test "-Dmdep.outputFile=$V11B_CONTROL_DIR/classpath.txt" \
  >"$V11B_CONTROL_DIR/build.log" 2>&1

stage=backend
classpath=$(cat "$V11B_CONTROL_DIR/classpath.txt")
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V11B_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V11B_PG_PORT/agentflow_v11b_browser" \
  -Dspring.datasource.username=v11b_fixture -Dspring.datasource.password= \
  -Dspring.datasource.hikari.maximum-pool-size=12 \
  "-Dagentflow.security.jwt.secret-base64=$jwt_secret" \
  -Dagentflow.task.execution.mode=engine \
  -Dagentflow.task.sse.poll-interval-ms=50 -Dagentflow.task.sse.heartbeat-interval-ms=300 \
  -Dagentflow.task.sse.connection-timeout-ms=60000 \
  "-Dv11b.control-dir=$V11B_CONTROL_DIR" \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V11B_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V11B_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/test-classes:$repo_dir/backend/target/classes:$classpath" \
  com.agentflow.acceptance.V11BConversationBrowserFixture >"$V11B_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!
backend_ready=false
for ((attempt = 0; attempt < 180; attempt++)); do
  if [[ -f "$V11B_CONTROL_DIR/backend-ready" ]]; then
    backend_ready=true
    break
  fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    cat "$V11B_CONTROL_DIR/backend.log" >&2
    exit 1
  fi
  sleep 1
done
if [[ "$backend_ready" != true ]]; then
  echo "Backend did not become ready; inspect $V11B_CONTROL_DIR/backend.log" >&2
  tail -80 "$V11B_CONTROL_DIR/backend.log" >&2 || true
  exit 1
fi

stage=frontend
cd "$repo_dir/frontend"
AGENTFLOW_API_TARGET="http://127.0.0.1:$V11B_BACKEND_PORT" \
  node node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$V11B_FRONTEND_PORT" --strictPort \
  >"$V11B_CONTROL_DIR/vite.log" 2>&1 &
vite_pid=$!
frontend_ready=false
for ((attempt = 0; attempt < 60; attempt++)); do
  if curl --noproxy '*' --connect-timeout 2 --max-time 3 --silent --fail \
      "$V11B_FRONTEND_URL" >/dev/null; then
    frontend_ready=true
    break
  fi
  if ! kill -0 "$vite_pid" 2>/dev/null; then
    cat "$V11B_CONTROL_DIR/vite.log" >&2
    exit 1
  fi
  sleep 1
done
if [[ "$frontend_ready" != true ]]; then
  echo "Vite did not become ready; inspect $V11B_CONTROL_DIR/vite.log" >&2
  exit 1
fi

stage=playwright
mkdir -p "$V11B_BROWSER_ARTIFACTS"
export V11B_BROWSER=1
export V11B_CONTROL_DIR
export V11B_FRONTEND_URL
export V11B_BROWSER_ARTIFACTS
export NO_PROXY="127.0.0.1,localhost"
echo "V11B browser evidence: $V11B_CONTROL_DIR"
node node_modules/@playwright/test/cli.js test --config e2e/conversation-workflow.config.ts
stage=complete
