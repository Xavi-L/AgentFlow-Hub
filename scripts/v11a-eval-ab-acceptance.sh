#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.1-A V0.3 Evaluation CLI A/B acceptance:
# Same fresh PG18 + Qdrant + compiled production classpath + fixed 12-case eval/payment-diagnosis-v1.
# Run A = STRICT_JSON, Run B = NATIVE_TOOL_CALL; runs official evaluation.py run/report/compare.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)
if [[ -z "${JAVA_HOME:-}" ]]; then
  fallback_java=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home
  if [[ -x "$fallback_java/bin/java" ]]; then JAVA_HOME=$fallback_java; else JAVA_HOME=$(/usr/libexec/java_home -v 21); fi
fi
export JAVA_HOME
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export V11A_AB_CONTROL_DIR=${V11A_AB_CONTROL_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v11a-eval-ab.XXXXXX")}
mkdir -p "$V11A_AB_CONTROL_DIR"
export V11A_AB_CONTROL_DIR=$(cd "$V11A_AB_CONTROL_DIR" && pwd)
if [[ -e "$V11A_AB_CONTROL_DIR/run-started" || -e "$V11A_AB_CONTROL_DIR/pgdata" ]]; then
  echo 'Use a fresh V11A_AB_CONTROL_DIR' >&2; exit 2
fi
touch "$V11A_AB_CONTROL_DIR/run-started"

export V47_CONTROL_DIR="$V11A_AB_CONTROL_DIR"
export V47_BACKEND_PORT=${V11A_AB_BACKEND_PORT:-18073}
export V47_FRONTEND_PORT=${V11A_AB_FRONTEND_PORT:-5193}
export V47_PG_PORT=${V11A_AB_PG_PORT:-55473}
export V47_DEMO_FILE="$repo_dir/eval/payment-diagnosis-v1/corpus/timeout.txt"
export V47_TASK_TIMEOUT_SECONDS=${V11A_AB_TASK_TIMEOUT_SECONDS:-300}
export DASHSCOPE_BASE_URL=${DASHSCOPE_BASE_URL:-https://dashscope.aliyuncs.com/compatible-mode/v1}
export DASHSCOPE_EMBEDDING_MODEL=${DASHSCOPE_EMBEDDING_MODEL:-text-embedding-v4}
export DASHSCOPE_EMBEDDING_DIMENSIONS=${DASHSCOPE_EMBEDDING_DIMENSIONS:-1024}
export QDRANT_BASE_URL=${QDRANT_BASE_URL:-http://127.0.0.1:6333}
export QDRANT_VECTOR_SIZE=1024
export QDRANT_COLLECTION="v47_v11a_ab_$(python3 -c 'import uuid;print(uuid.uuid4().hex)')"
export EVAL_BASE_URL="http://127.0.0.1:$V47_BACKEND_PORT"
export NO_PROXY="${NO_PROXY:+$NO_PROXY,}127.0.0.1,localhost"
export no_proxy="${no_proxy:+$no_proxy,}127.0.0.1,localhost"
export JWT_SECRET_BASE64=$(python3 -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')
export V03B_APPLICATION_REVISION=$(git -C "$repo_dir" rev-parse HEAD)
export V03B_CONTROL_DIR="$V11A_AB_CONTROL_DIR"

backend_pid=
pg_started=false
stage=preflight
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  [[ -z "$backend_pid" ]] || kill "$backend_pid" 2>/dev/null || true
  [[ -z "$backend_pid" ]] || wait "$backend_pid" 2>/dev/null || true
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V11A_AB_CONTROL_DIR/pgdata" -m fast -w stop >/dev/null 2>&1 || true
  fi
  echo "V11A Eval A/B evidence retained: $V11A_AB_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

python3 "$repo_dir/scripts/v03b-real-provider-run.py" --validate-materials
python3 "$repo_dir/scripts/v47-preflight.py"
if [[ "${1:-}" == '--preflight-only' ]]; then exit 0; fi

stage=build
( cd "$repo_dir/backend" && mvn -q -Dmaven.test.skip=true compile dependency:build-classpath \
  -Dmdep.includeScope=runtime "-Dmdep.outputFile=$V11A_AB_CONTROL_DIR/classpath.txt" ) \
  >"$V11A_AB_CONTROL_DIR/build.log" 2>&1
python3 "$repo_dir/scripts/v03b-real-provider-run.py" --attest-build

stage=postgres
"$PG_BIN/initdb" -D "$V11A_AB_CONTROL_DIR/pgdata" -U v03b_acceptance --auth=trust --encoding=UTF8 --no-locale \
  >"$V11A_AB_CONTROL_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V11A_AB_CONTROL_DIR/pgdata" -l "$V11A_AB_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V47_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V47_PG_PORT" -U v03b_acceptance agentflow_v03b_real

stage=backend
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  "-Dagentflow.task.recovery.lock-path=$V11A_AB_CONTROL_DIR/task-execution.lock" \
  -Dagentflow.task.recovery.mode=DISABLED -Dspring.profiles.active=dev \
  "-Dagentflow.runtime.application-revision=$V03B_APPLICATION_REVISION" \
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V47_PG_PORT/agentflow_v03b_real" \
  -Dspring.datasource.username=v03b_acceptance -Dspring.datasource.password= \
  -Dagentflow.knowledge.vectorization.mode=remote -Dagentflow.task.execution.mode=engine \
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V47_BACKEND_PORT" -Dserver.address=127.0.0.1 \
  "-Dagentflow.document.storage.root=$V11A_AB_CONTROL_DIR/documents" \
  -cp "$repo_dir/backend/target/classes:$(cat "$V11A_AB_CONTROL_DIR/classpath.txt")" \
  com.agentflow.AgentFlowApplication >"$V11A_AB_CONTROL_DIR/backend.log" 2>&1 &
backend_pid=$!

for ((attempt=0; attempt<90; attempt++)); do
  if curl --noproxy '*' --silent --fail "$EVAL_BASE_URL/api/v1/health" >/dev/null; then break; fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then exit 1; fi
  sleep 1
done

stage=initialization
"$PG_BIN/psql" -X -h 127.0.0.1 -p "$V47_PG_PORT" -U v03b_acceptance -d agentflow_v03b_real \
  -v ON_ERROR_STOP=1 -f "$repo_dir/eval/payment-diagnosis-v1/initialize.sql" >"$V11A_AB_CONTROL_DIR/initialize.log"

stage=eval-ab
python3 "$repo_dir/scripts/v11a-eval-ab-run.py"
stage=complete
