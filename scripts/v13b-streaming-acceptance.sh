#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.3-B acceptance suite:
# [1/2] Real disposable PostgreSQL 18 + HTTP SSE wire tests + StreamChunkAggregator unit tests.
# [2/2] Real Chromium browser E2E (progressive streaming, disconnect/reconnect zero-loss/zero-dup,
#       reload recovery, citation failure draft discard, mid-stream cancellation draft discard).
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

if [[ -n "${V13B_CONTROL_DIR:-}" ]]; then
  if [[ -e "$V13B_CONTROL_DIR" ]]; then
    echo "V13B_CONTROL_DIR must be a new directory" >&2; exit 2
  fi
  mkdir -p "$V13B_CONTROL_DIR"
else
  V13B_CONTROL_DIR=$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v13b-streaming.XXXXXX")
fi
export V13B_CONTROL_DIR=$(cd "$V13B_CONTROL_DIR" && pwd)
export V13B_PG_PORT=${V13B_PG_PORT:-55484}
export V13B_BACKEND_PORT=${V13B_BACKEND_PORT:-18084}
export V13B_FRONTEND_PORT=${V13B_FRONTEND_PORT:-5194}
export V13B_PG_USER=v13b_fixture
export V13B_PG_DB=agentflow_v13b_browser
export V13B_BROWSER=1
export V13B_FRONTEND_URL="http://127.0.0.1:$V13B_FRONTEND_PORT"
export V13B_BROWSER_ARTIFACTS="$V13B_CONTROL_DIR/browser-artifacts"
export V13B_USERNAME="v13b_browser"
export V13B_PASSWORD="V13B-browser-test!"
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"

if [[ -z "${JAVA_HOME:-}" ]]; then
  fallback_java=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
  if [[ -x "$fallback_java/bin/java" ]]; then JAVA_HOME=$fallback_java; else JAVA_HOME=$(/usr/libexec/java_home -v 21); fi
fi
export JAVA_HOME
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export V13B_PG_BIN="$PG_BIN"

backend_pid=
vite_pid=
pg_started=false
stage=init
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  [[ -z "$vite_pid" ]] || kill "$vite_pid" 2>/dev/null || true
  [[ -z "$vite_pid" ]] || wait "$vite_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || kill "$backend_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || wait "$backend_pid" 2>/dev/null || true
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V13B_CONTROL_DIR/pgdata" -m fast -w stop >"$V13B_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  echo "V13B streaming evidence retained: $V13B_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

jwt_secret=$(python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')

stage=postgres
"$PG_BIN/initdb" -D "$V13B_CONTROL_DIR/pgdata" -U "$V13B_PG_USER" --auth=trust \
  --encoding=UTF8 --no-locale >"$V13B_CONTROL_DIR/initdb.log" 2>&1
"$PG_BIN/pg_ctl" -D "$V13B_CONTROL_DIR/pgdata" -l "$V13B_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V13B_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V13B_PG_PORT" -U "$V13B_PG_USER" agentflow_v13b_pg
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V13B_PG_PORT" -U "$V13B_PG_USER" "$V13B_PG_DB"

stage=pg-integration
mockito_agent=$(find "${HOME}/.m2/repository/org/mockito/mockito-core" -name 'mockito-core-*.jar' | grep -E '/mockito-core-[0-9.]+\.jar$' | head -n 1)
mvn -f "$repo_dir/backend/pom.xml" \
  "-DargLine=-javaagent:${mockito_agent}" \
  -Dagentflow.postgres.integration=true \
  "-Dagentflow.postgres.url=jdbc:postgresql://127.0.0.1:${V13B_PG_PORT}/agentflow_v13b_pg" \
  "-Dagentflow.postgres.user=${V13B_PG_USER}" \
  -Dagentflow.postgres.password= \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dagentflow.task.recovery.lock-path=${V13B_CONTROL_DIR}/pg-it.lock" \
  -Dtest=StreamChunkAggregatorTest,SpringAiOpenAiCompatibleLlmGatewayHttpTest,V13BStreamingPostgresIntegrationTest,AgentAppMapperTest,AgentConfigurationTest \
  test | tee "$V13B_CONTROL_DIR/maven.log"

stage=build-classpath
mvn -q -f "$repo_dir/backend/pom.xml" -DskipTests test-compile dependency:build-classpath \
  -Dmdep.includeScope=test "-Dmdep.outputFile=$V13B_CONTROL_DIR/classpath.txt" \
  >"$V13B_CONTROL_DIR/build.log" 2>&1
classpath=$(cat "$V13B_CONTROL_DIR/classpath.txt")

stage=backend
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V13B_CONTROL_DIR/browser.lock" \
  -Dagentflow.task.recovery.mode=DISABLED \
  -Dspring.profiles.active=dev \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V13B_PG_PORT/$V13B_PG_DB" \
  "-Dspring.datasource.username=$V13B_PG_USER" -Dspring.datasource.password= \
  -Dspring.datasource.hikari.maximum-pool-size=12 \
  "-Dagentflow.security.jwt.secret-base64=$jwt_secret" \
  -Dagentflow.task.execution.mode=engine \
  -Dagentflow.task.sse.poll-interval-ms=50 -Dagentflow.task.sse.heartbeat-interval-ms=300 \
  -Dagentflow.task.sse.connection-timeout-ms=60000 \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V13B_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V13B_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/test-classes:$repo_dir/backend/target/classes:$classpath" \
  com.agentflow.acceptance.V13BStreamingAcceptanceFixture >"$V13B_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!

for ((attempt=0; attempt<90; attempt++)); do
  if curl --noproxy '*' --silent --fail "http://127.0.0.1:$V13B_BACKEND_PORT/api/v1/health" >/dev/null 2>&1; then break; fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then tail -n 60 "$V13B_CONTROL_DIR/backend.log" >&2; exit 1; fi
  sleep 0.5
done

stage=frontend
( cd "$repo_dir/frontend" && AGENTFLOW_API_TARGET="http://127.0.0.1:$V13B_BACKEND_PORT" \
  npx vite --host 127.0.0.1 --port "$V13B_FRONTEND_PORT" --strictPort ) \
  >"$V13B_CONTROL_DIR/vite.log" 2>&1 &
vite_pid=$!
for ((attempt=0; attempt<60; attempt++)); do
  if curl --noproxy '*' --silent --fail "$V13B_FRONTEND_URL/login" >/dev/null 2>&1; then break; fi
  sleep 0.5
done

stage=browser-e2e
( cd "$repo_dir/frontend" && npx playwright test --config=e2e/streaming-workflow.config.ts ) \
  | tee "$V13B_CONTROL_DIR/playwright.log"
stage=complete
