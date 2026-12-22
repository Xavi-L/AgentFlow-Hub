#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.2-A real disposable PostgreSQL 18 acceptance:
# V27 migration (side_effect_class + policy_check_log), hard-validation-before-policy ordering,
# ToolPolicyEvaluator (ALLOW / ALLOW_WITH_WARNING / BLOCK / REQUIRE_APPROVAL), and Trace/Episode projection.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)
V12A_RUN_DIR=${V12A_RUN_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v12a-policy.XXXXXX")}
mkdir -p "$V12A_RUN_DIR"
export V12A_RUN_DIR=$(cd "$V12A_RUN_DIR" && pwd)
export V12A_PG_PORT=${V12A_PG_PORT:-55473}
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
    "$PG_BIN/pg_ctl" -D "$V12A_RUN_DIR/pgdata" -m fast -w stop >"$V12A_RUN_DIR/postgres-stop.log" 2>&1 || true
  fi
  echo "V12A tool policy evidence retained: $V12A_RUN_DIR (exit $result)"
  exit "$result"
}
trap cleanup EXIT

"$PG_BIN/initdb" -D "$V12A_RUN_DIR/pgdata" -U v12a_test --auth=trust --encoding=UTF8 --no-locale >"$V12A_RUN_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V12A_RUN_DIR/pgdata" -l "$V12A_RUN_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V12A_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V12A_PG_PORT" -U v12a_test agentflow_v12a

mockito_agent=$(find "${HOME}/.m2/repository/org/mockito/mockito-core" -name 'mockito-core-*.jar' | grep -E '/mockito-core-[0-9.]+\.jar$' | head -n 1)
mvn -f "$repo_dir/backend/pom.xml" \
  "-DargLine=-javaagent:${mockito_agent}" \
  -Dagentflow.postgres.integration=true \
  "-Dagentflow.postgres.url=jdbc:postgresql://127.0.0.1:${V12A_PG_PORT}/agentflow_v12a" \
  -Dagentflow.postgres.user=v12a_test \
  -Dagentflow.postgres.password= \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dagentflow.task.recovery.lock-path=${V12A_RUN_DIR}/task-execution.lock" \
  -Dtest=ToolPolicyEvaluatorTest,V12AToolPolicyPostgresIntegrationTest,TaskScopedToolRuntimeTest,ToolControllerTest,PublicTaskTraceProjectorTest,AgentTaskSnapshotResolverTest \
  test | tee "$V12A_RUN_DIR/maven.log"
