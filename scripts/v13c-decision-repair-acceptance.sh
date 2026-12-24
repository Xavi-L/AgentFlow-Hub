#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.3-C acceptance suite on a disposable PostgreSQL 18 instance:
# Verifies V31 migration (expected_step_type + composite FK fk_llm_call_log_step_task_type),
# single-attempt LLM_DECISION_REPAIR, budget guard, exact token accounting, COMPLETE Episode,
# default-disabled backward compatibility, and Python evaluation_metrics compatibility.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

if [[ -n "${V13C_CONTROL_DIR:-}" ]]; then
  if [[ -e "$V13C_CONTROL_DIR" ]]; then
    echo "V13C_CONTROL_DIR must be a new directory" >&2; exit 2
  fi
  mkdir -p "$V13C_CONTROL_DIR"
else
  V13C_CONTROL_DIR=$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v13c-repair.XXXXXX")
fi
export V13C_CONTROL_DIR=$(cd "$V13C_CONTROL_DIR" && pwd)
export V13C_PG_PORT=${V13C_PG_PORT:-55485}
export V13C_PG_USER=v13c_fixture
export V13C_PG_DB=agentflow_v13c_pg

if [[ -z "${JAVA_HOME:-}" ]]; then
  fallback_java=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
  if [[ -x "$fallback_java/bin/java" ]]; then JAVA_HOME=$fallback_java; else JAVA_HOME=$(/usr/libexec/java_home -v 21); fi
fi
export JAVA_HOME
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}

pg_started=false
stage=init
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V13C_CONTROL_DIR/pgdata" -m fast -w stop >"$V13C_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  echo "V13C decision-repair evidence retained: $V13C_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

stage=postgres
"$PG_BIN/initdb" -D "$V13C_CONTROL_DIR/pgdata" -U "$V13C_PG_USER" --auth=trust \
  --encoding=UTF8 --no-locale >"$V13C_CONTROL_DIR/initdb.log" 2>&1
"$PG_BIN/pg_ctl" -D "$V13C_CONTROL_DIR/pgdata" -l "$V13C_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V13C_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V13C_PG_PORT" -U "$V13C_PG_USER" "$V13C_PG_DB"

stage=pg-integration
mockito_agent=$(find "${HOME}/.m2/repository/org/mockito/mockito-core" -name 'mockito-core-*.jar' | grep -E '/mockito-core-[0-9.]+\.jar$' | head -n 1)
mvn -f "$repo_dir/backend/pom.xml" \
  "-DargLine=-javaagent:${mockito_agent}" \
  -Dagentflow.postgres.integration=true \
  "-Dagentflow.postgres.url=jdbc:postgresql://127.0.0.1:${V13C_PG_PORT}/${V13C_PG_DB}" \
  "-Dagentflow.postgres.user=${V13C_PG_USER}" \
  -Dagentflow.postgres.password= \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dagentflow.task.recovery.lock-path=${V13C_CONTROL_DIR}/pg-it.lock" \
  -Dtest=V13CDecisionRepairPostgresIntegrationTest,AgentExecutionSettingsPolicyTest,AgentConfigurationTest,AgentAppMapperTest,AgentDecisionParserTest \
  test | tee "$V13C_CONTROL_DIR/maven.log"

stage=python-eval
python3 -m unittest discover -s "$repo_dir/scripts" -p 'test_evaluation_b.py' -v \
  | tee "$V13C_CONTROL_DIR/python.log"

stage=complete
