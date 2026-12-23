#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.2-C controlled browser acceptance matrix:
# Fresh disposable PostgreSQL 18 (V1-V28) + V12ApprovalAcceptanceFixture (with CONTROLLED_SINGLE_HOST)
# + Vite + Playwright Chromium covering all 5 HITL scenarios:
#   1) Approve + reload recovery + /approvals + nav badge + Trace Policy/Approval + COMPLETE Episode
#   2) Reject + stubborn retry convergence (0 tickets)
#   3) Cancel while WAITING_APPROVAL (0 tickets)
#   4) Expire via sweeper -> live SSE TIMED_OUT / APPROVAL_EXPIRED (0 tickets)
#   5) Real JVM kill -9 + CONTROLLED_SINGLE_HOST restart -> browser reload preserves card -> Approve -> 1 ticket
repo_dir=$(cd "$(dirname "$0")/.." && pwd)

if [[ -n "${V12C_CONTROL_DIR:-}" ]]; then
  if [[ -e "$V12C_CONTROL_DIR" ]]; then
    echo "V12C_CONTROL_DIR must be a new directory; fixture databases are never reused." >&2
    exit 2
  fi
  mkdir -p "$V12C_CONTROL_DIR"
else
  V12C_CONTROL_DIR=$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v12c-browser.XXXXXX")
fi
export V12C_CONTROL_DIR=$(cd "$V12C_CONTROL_DIR" && pwd)
export V12C_PG_PORT=${V12C_PG_PORT:-55476}
export V12C_BACKEND_PORT=${V12C_BACKEND_PORT:-18076}
export V12C_FRONTEND_PORT=${V12C_FRONTEND_PORT:-5192}
export V12C_PG_USER=v12c_fixture
export V12C_PG_DB=agentflow_v12c_browser
export V12C_FRONTEND_URL="http://127.0.0.1:$V12C_FRONTEND_PORT"
export V12C_BROWSER_ARTIFACTS="$V12C_CONTROL_DIR/browser-artifacts"
export V12C_USERNAME="v12c_browser"
export V12C_PASSWORD="V12C-browser-test!"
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
export PG_BIN=${PG_BIN:-/Library/PostgreSQL/18/bin}
export V12C_PG_BIN="$PG_BIN"

vite_pid=
pg_started=false
stage=preflight
pid_file="$V12C_CONTROL_DIR/backend.pid"

cleanup() {
  local result=$?
  trap - EXIT INT TERM
  if [[ -n "$vite_pid" ]]; then
    kill "$vite_pid" 2>/dev/null || true
    wait "$vite_pid" 2>/dev/null || true
  fi
  if [[ -f "$pid_file" ]]; then
    local bpid
    bpid=$(cat "$pid_file" 2>/dev/null || true)
    if [[ -n "$bpid" ]]; then
      kill "$bpid" 2>/dev/null || true
      wait "$bpid" 2>/dev/null || true
    fi
  fi
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V12C_CONTROL_DIR/pgdata" -m fast -w stop \
      >"$V12C_CONTROL_DIR/postgres-stop.log" 2>&1 || true
  fi
  echo "V12C controlled browser evidence retained: $V12C_CONTROL_DIR (exit $result, stage $stage)"
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

jwt_secret=$(python3 -c 'import base64, secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')

stage=postgres
"$PG_BIN/initdb" -D "$V12C_CONTROL_DIR/pgdata" -U "$V12C_PG_USER" --auth=trust \
  --encoding=UTF8 --no-locale >"$V12C_CONTROL_DIR/initdb.log" 2>&1
"$PG_BIN/pg_ctl" -D "$V12C_CONTROL_DIR/pgdata" -l "$V12C_CONTROL_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V12C_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V12C_PG_PORT" -U "$V12C_PG_USER" "$V12C_PG_DB"

stage=build
mvn -q -f "$repo_dir/backend/pom.xml" -DskipTests test-compile dependency:build-classpath \
  -Dmdep.includeScope=test "-Dmdep.outputFile=$V12C_CONTROL_DIR/classpath.txt" \
  >"$V12C_CONTROL_DIR/build.log" 2>&1
classpath=$(cat "$V12C_CONTROL_DIR/classpath.txt")

# Write reusable backend launcher + SIGKILL restart helper for Playwright Scenario 5
cat >"$V12C_CONTROL_DIR/start-backend.sh" <<EOF
#!/usr/bin/env bash
set -euo pipefail
log_file="\$1"
"$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \\
  "-Dagentflow.task.recovery.lock-path=$V12C_CONTROL_DIR/task-execution.lock" \\
  -Dagentflow.task.recovery.mode=CONTROLLED_SINGLE_HOST \\
  -Dspring.profiles.active=dev \\
  "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V12C_PG_PORT/$V12C_PG_DB" \\
  "-Dspring.datasource.username=$V12C_PG_USER" -Dspring.datasource.password= \\
  -Dspring.datasource.hikari.maximum-pool-size=12 \\
  "-Dagentflow.security.jwt.secret-base64=$jwt_secret" \\
  -Dagentflow.task.execution.mode=engine \\
  -Dagentflow.task.sse.poll-interval-ms=50 -Dagentflow.task.sse.heartbeat-interval-ms=300 \\
  -Dagentflow.task.sse.connection-timeout-ms=60000 \\
  -Dagentflow.task.approval.default-ttl-seconds=600 \\
  -Dagentflow.task.approval.expiration-sweep-interval-ms=500 \\
  -Dmybatis-plus.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl \\
  -Dlogging.level.com.agentflow=WARN "-Dserver.port=$V12C_BACKEND_PORT" -Dserver.address=127.0.0.1 \\
  "-Dagentflow.document.storage.root=$V12C_CONTROL_DIR/documents" \\
  -cp "$repo_dir/backend/target/test-classes:$repo_dir/backend/target/classes:$classpath" \\
  com.agentflow.acceptance.V12ApprovalAcceptanceFixture >"\$log_file" 2>&1 &
echo \$! >"$pid_file"
for ((attempt = 0; attempt < 90; attempt++)); do
  if curl --noproxy '*' --connect-timeout 1 --max-time 2 --silent --fail \\
      "http://127.0.0.1:$V12C_BACKEND_PORT/api/v1/health" >/dev/null 2>&1; then
    exit 0
  fi
  sleep 0.5
done
tail -n 60 "\$log_file" >&2 || true
exit 1
EOF
chmod +x "$V12C_CONTROL_DIR/start-backend.sh"

export V12C_RESTART_SCRIPT="$V12C_CONTROL_DIR/restart-backend.sh"
cat >"$V12C_RESTART_SCRIPT" <<EOF
#!/usr/bin/env bash
set -euo pipefail
if [[ -f "$pid_file" ]]; then
  old_pid=\$(cat "$pid_file")
  if [[ -n "\$old_pid" ]]; then
    kill -9 "\$old_pid" 2>/dev/null || true
    for ((i = 0; i < 30; i++)); do
      kill -0 "\$old_pid" 2>/dev/null || break
      sleep 0.1
    done
  fi
fi
bash "$V12C_CONTROL_DIR/start-backend.sh" "$V12C_CONTROL_DIR/backend-restarted.log"
EOF
chmod +x "$V12C_RESTART_SCRIPT"

stage=backend
bash "$V12C_CONTROL_DIR/start-backend.sh" "$V12C_CONTROL_DIR/backend.log"

stage=seed
V12C_AGENT_ID=$(V12C_BACKEND_URL="http://127.0.0.1:$V12C_BACKEND_PORT" python3 - <<'PY'
import hashlib, json, os, subprocess, urllib.request

base = os.environ['V12C_BACKEND_URL']
pg_bin = os.environ['V12C_PG_BIN']
pg_port = os.environ['V12C_PG_PORT']
pg_user = os.environ['V12C_PG_USER']
pg_db = os.environ['V12C_PG_DB']

def api(method, path, token=None, body=None):
    headers = {}
    if token: headers['Authorization'] = 'Bearer ' + token
    data = None
    if body is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode()
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode())

reg = api('POST', '/api/v1/auth/register', body={
    'username': os.environ['V12C_USERNAME'],
    'password': os.environ['V12C_PASSWORD'],
    'displayName': 'V12C Browser Owner',
})
user_id = int(reg['data']['id'])
login = api('POST', '/api/v1/auth/login', body={
    'username': os.environ['V12C_USERNAME'],
    'password': os.environ['V12C_PASSWORD'],
})
token = login['data']['accessToken']

kb = api('POST', '/api/v1/knowledge-bases', token=token, body={'name': 'V12C HITL KB', 'description': 'Payment SOP'})
kb_id = int(kb['data']['id'])
doc_id = kb_id + 1000
chunk_id = kb_id + 2000
content = '订单 order_1024 支付失败原因为 E_PAY_TIMEOUT（支付网关超时）。核实后经人工审批可创建支付异常工单。'
content_hash = hashlib.sha256(content.encode()).hexdigest()
sql = f"""
INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type, mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
VALUES ({doc_id}, {kb_id}, {user_id}, 'payment-sop.md', 'MD', 'text/markdown', 128, 'local-fs', 'v12c/payment-sop.md', 'COMPLETED', 0);
INSERT INTO knowledge_chunk (id, document_id, knowledge_base_id, user_id, chunk_index, content, token_count, char_count, content_hash, vector_id, vector_generation, vectorization_status, chunk_strategy_version)
VALUES ({chunk_id}, {doc_id}, {kb_id}, {user_id}, 0, '{content}', 28, {len(content)}, '{content_hash}', '56565656-5656-4565-8565-565656565656', 0, 'COMPLETED', 'structured-token-v1');
"""
subprocess.run([f"{pg_bin}/psql", '-h', '127.0.0.1', '-p', pg_port, '-U', pg_user, '-d', pg_db, '-v', 'ON_ERROR_STOP=1', '-c', sql], check=True, stdout=subprocess.DEVNULL)

agent = api('POST', '/api/v1/agents', token=token, body={
    'name': 'V12C HITL Agent',
    'description': 'Controlled browser HITL acceptance agent',
    'systemPrompt': 'Diagnose payment failures using read-only tools and request human approval before creating tickets.',
    'modelProvider': 'openai-compatible',
    'modelName': 'controlled-v12-model',
    'temperature': 0.2,
    'topP': 0.8,
    'maxSteps': 6,
    'maxToolCalls': 4,
    'maxTokens': 24000,
    'timeoutSeconds': 120,
})
agent_id = agent['data']['id']
api('PUT', f'/api/v1/agents/{agent_id}/knowledge-bases', token=token, body={'knowledgeBaseIds': [str(kb_id)]})
api('PUT', f'/api/v1/agents/{agent_id}/tools', token=token, body={'toolIds': ['270000000000000001', '300000000000000001']})
api('POST', f'/api/v1/agents/{agent_id}/enable', token=token)
print(agent_id)
PY
)
export V12C_AGENT_ID

stage=frontend
cd "$repo_dir/frontend"
AGENTFLOW_API_TARGET="http://127.0.0.1:$V12C_BACKEND_PORT" \
  node node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$V12C_FRONTEND_PORT" --strictPort \
  >"$V12C_CONTROL_DIR/vite.log" 2>&1 &
vite_pid=$!
for ((attempt = 0; attempt < 60; attempt++)); do
  if curl --noproxy '*' --connect-timeout 2 --max-time 3 --silent --fail "$V12C_FRONTEND_URL" >/dev/null; then
    break
  fi
  sleep 0.5
done

stage=playwright
mkdir -p "$V12C_BROWSER_ARTIFACTS"
export V12C_BROWSER=1
echo "V12C controlled browser evidence: $V12C_CONTROL_DIR"
node node_modules/@playwright/test/cli.js test --config e2e/approval-workflow.config.ts
stage=complete
