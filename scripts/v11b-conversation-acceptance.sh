#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.1-B real disposable PostgreSQL 18 acceptance (migration V26, serial active-task index,
# bounded sliding window, owner isolation, archived guard, and two-turn clarification loop).
repo_dir=$(cd "$(dirname "$0")/.." && pwd)
V11B_RUN_DIR=${V11B_RUN_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v11b-conversation.XXXXXX")}
mkdir -p "$V11B_RUN_DIR"
export V11B_RUN_DIR=$(cd "$V11B_RUN_DIR" && pwd)
export V11B_PG_PORT=${V11B_PG_PORT:-55472}
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"

if [[ -z "${JAVA_HOME:-}" ]]; then
  fallback_java=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
  if [[ -x "$fallback_java/bin/java" ]]; then
    JAVA_HOME=$fallback_java
  else
    JAVA_HOME=$(/usr/libexec/java_home -v 21)
  fi
fi
export JAVA_HOME

pg_started=false
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V11B_RUN_DIR/pgdata" -m fast -w stop >"$V11B_RUN_DIR/postgres-stop.log" 2>&1 || true
  fi
  echo "V11B conversation evidence retained: $V11B_RUN_DIR (exit $result)"
  exit "$result"
}
trap cleanup EXIT

"$PG_BIN/initdb" -D "$V11B_RUN_DIR/pgdata" -U v11b_test --auth=trust --encoding=UTF8 --no-locale >"$V11B_RUN_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V11B_RUN_DIR/pgdata" -l "$V11B_RUN_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V11B_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V11B_PG_PORT" -U v11b_test agentflow_v11b

mockito_agent=$(find "${HOME}/.m2/repository/org/mockito/mockito-core" -name 'mockito-core-*.jar' | grep -E '/mockito-core-[0-9.]+\.jar$' | head -n 1)
mvn -f "$repo_dir/backend/pom.xml" \
  "-DargLine=-javaagent:${mockito_agent}" \
  -Dagentflow.postgres.integration=true \
  "-Dagentflow.postgres.url=jdbc:postgresql://127.0.0.1:${V11B_PG_PORT}/agentflow_v11b" \
  -Dagentflow.postgres.user=v11b_test \
  -Dagentflow.postgres.password= \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dagentflow.task.recovery.lock-path=${V11B_RUN_DIR}/task-execution.lock" \
  -Dtest=V11BConversationPostgresIntegrationTest,ConversationContextBuilderTest,AgentConversationControllerTest,TaskRequestFingerprintTest,PublicTaskTraceProjectorTest,AgentTaskControllerTest \
  test | tee "$V11B_RUN_DIR/maven.log"
