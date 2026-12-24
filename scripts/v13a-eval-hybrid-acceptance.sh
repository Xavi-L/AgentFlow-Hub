#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.3-A V0.3 Evaluation CLI 3-arm comparison:
# Same fresh PostgreSQL 18 (V1-V29) + V13HybridEvalAcceptanceFixture + real local HTTP Rerank server.
# Runs official scripts/evaluation.py run|report|compare across:
#   Arm 1: VECTOR_ONLY
#   Arm 2: HYBRID_RRF
#   Arm 3: HYBRID_RRF_RERANK
repo_dir=$(cd "$(dirname "$0")/.." && pwd)
if [[ -z "${JAVA_HOME:-}" ]]; then
  fallback_java=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
  if [[ -x "$fallback_java/bin/java" ]]; then JAVA_HOME=$fallback_java; else JAVA_HOME=$(/usr/libexec/java_home -v 21); fi
fi
export JAVA_HOME
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export V13A_EVAL_CONTROL_DIR=${V13A_EVAL_CONTROL_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v13a-eval.XXXXXX")}
mkdir -p "$V13A_EVAL_CONTROL_DIR"
export V13A_EVAL_CONTROL_DIR=$(cd "$V13A_EVAL_CONTROL_DIR" && pwd)

export V13A_PG_PORT=${V13A_PG_PORT:-55482}
export V13A_BACKEND_PORT=${V13A_BACKEND_PORT:-18082}
export V13A_RERANK_PORT=${V13A_RERANK_PORT:-18083}
export EVAL_BASE_URL="http://127.0.0.1:$V13A_BACKEND_PORT"
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"
export JWT_SECRET_BASE64=$(python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')
export V13A_APPLICATION_REVISION=$(git -C "$repo_dir" rev-parse HEAD)

backend_pid=
rerank_pid=
pg_started=false
stage=preflight
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  [[ -z "$backend_pid" ]] || kill "$backend_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || wait "$backend_pid" 2>/dev/null || true
  [[ -z "$rerank_pid" ]] || kill "$rerank_pid" 2>/dev/null || true
  [[ -z "$rerank_pid" ]] || wait "$rerank_pid" 2>/dev/null || true
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V13A_EVAL_CONTROL_DIR/pgdata" -m fast -w stop >/dev/null 2>&1 || true
  fi
  echo "V13A Eval CLI evidence retained: $V13A_EVAL_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

stage=build
( cd "$repo_dir/backend" && mvn -q -DskipTests test-compile dependency:build-classpath \
  -Dmdep.includeScope=test "-Dmdep.outputFile=$V13A_EVAL_CONTROL_DIR/classpath.txt" ) \
  >"$V13A_EVAL_CONTROL_DIR/build.log" 2>&1

stage=rerank-server
python3 "$repo_dir/scripts/v13a-eval-hybrid-run.py" --serve-rerank "$V13A_RERANK_PORT" \
  >"$V13A_EVAL_CONTROL_DIR/rerank.log" 2>&1 &
rerank_pid=$!
for ((attempt=0; attempt<30; attempt++)); do
  if curl --noproxy '*' --silent --fail "http://127.0.0.1:$V13A_RERANK_PORT/health" >/dev/null 2>&1; then break; fi
  sleep 0.2
done

stage=postgres
"$PG_BIN/initdb" -D "$V13A_EVAL_CONTROL_DIR/pgdata" -U v13a_eval --auth=trust --encoding=UTF8 --no-locale \
  >"$V13A_EVAL_CONTROL_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V13A_EVAL_CONTROL_DIR/pgdata" -l "$V13A_EVAL_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V13A_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V13A_PG_PORT" -U v13a_eval agentflow_v13a_eval

stage=backend
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V13A_EVAL_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED -Dspring.profiles.active=dev \
  "-Dagentflow.runtime.application-revision=$V13A_APPLICATION_REVISION" \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V13A_PG_PORT/agentflow_v13a_eval" \
  -Dspring.datasource.username=v13a_eval -Dspring.datasource.password= \
  -Dagentflow.task.execution.mode=engine \
  -Dagentflow.rag.rerank.enabled=true \
  "-Dagentflow.rag.rerank.base-url=http://127.0.0.1:$V13A_RERANK_PORT" \
  -Dagentflow.rag.rerank.model=local-exact-reranker-v1 \
  -Dagentflow.rag.rerank.timeout=PT5S \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V13A_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V13A_EVAL_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/test-classes:$repo_dir/backend/target/classes:$(cat "$V13A_EVAL_CONTROL_DIR/classpath.txt")" \
  com.agentflow.acceptance.V13HybridEvalAcceptanceFixture >"$V13A_EVAL_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!

for ((attempt=0; attempt<90; attempt++)); do
  if curl --noproxy '*' --silent --fail "$EVAL_BASE_URL/api/v1/health" >/dev/null; then break; fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then tail -n 60 "$V13A_EVAL_CONTROL_DIR/backend.log" >&2; exit 1; fi
  sleep 0.5
done

stage=eval-compare
python3 "$repo_dir/scripts/v13a-eval-hybrid-run.py"
stage=complete
