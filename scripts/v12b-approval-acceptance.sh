#!/usr/bin/env bash
set -euo pipefail
umask 077

# V1.2-B real disposable PostgreSQL 18 acceptance:
# 1) Unit + PG18 integration tests (V28 migration, suspend/resume, idempotent write tool,
#    rejection & stubborn retry guard, 4-way concurrency race, expiry sweeper, mid-approval tool disable).
# 2) Real JVM kill -9 + restart preservation with CONTROLLED_SINGLE_HOST recovery:
#    proves WAITING_APPROVAL survives real JVM restart untouched, then approves idempotently and completes with 1 ticket.
repo_dir=$(cd "$(dirname "$0")/.." && pwd)
V12B_RUN_DIR=${V12B_RUN_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agentflow-v12b-approval.XXXXXX")}
mkdir -p "$V12B_RUN_DIR"
export V12B_RUN_DIR=$(cd "$V12B_RUN_DIR" && pwd)
export V12B_PG_PORT=${V12B_PG_PORT:-55474}
export V12B_BACKEND_PORT=${V12B_BACKEND_PORT:-18074}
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
jvm_pid=
cleanup() {
  local result=$?
  trap - EXIT INT TERM
  if [[ -n "$jvm_pid" ]]; then
    kill "$jvm_pid" 2>/dev/null || true
    wait "$jvm_pid" 2>/dev/null || true
  fi
  if [[ "$pg_started" == true ]]; then
    "$PG_BIN/pg_ctl" -D "$V12B_RUN_DIR/pgdata" -m fast -w stop >"$V12B_RUN_DIR/postgres-stop.log" 2>&1 || true
  fi
  echo "V12B approval evidence retained: $V12B_RUN_DIR (exit $result)"
  exit "$result"
}
trap cleanup EXIT

"$PG_BIN/initdb" -D "$V12B_RUN_DIR/pgdata" -U v12b_test --auth=trust --encoding=UTF8 --no-locale >"$V12B_RUN_DIR/initdb.log"
"$PG_BIN/pg_ctl" -D "$V12B_RUN_DIR/pgdata" -l "$V12B_RUN_DIR/postgres.log" \
  -o "-h 127.0.0.1 -p $V12B_PG_PORT -c unix_socket_directories=''" -w start >/dev/null
pg_started=true
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V12B_PG_PORT" -U v12b_test agentflow_v12b
"$PG_BIN/createdb" -h 127.0.0.1 -p "$V12B_PG_PORT" -U v12b_test agentflow_v12b_restart

mockito_agent=$(find "${HOME}/.m2/repository/org/mockito/mockito-core" -name 'mockito-core-*.jar' | grep -E '/mockito-core-[0-9.]+\.jar$' | head -n 1)
echo "=== [1/2] Running V1.2-B unit + PG18 integration tests ==="
mvn -f "$repo_dir/backend/pom.xml" \
  "-DargLine=-javaagent:${mockito_agent}" \
  -Dagentflow.postgres.integration=true \
  "-Dagentflow.postgres.url=jdbc:postgresql://127.0.0.1:${V12B_PG_PORT}/agentflow_v12b" \
  -Dagentflow.postgres.user=v12b_test \
  -Dagentflow.postgres.password= \
  -Dagentflow.task.recovery.mode=DISABLED \
  "-Dagentflow.task.recovery.lock-path=${V12B_RUN_DIR}/task-execution-it.lock" \
  -DreuseForks=false \
  -Dtest=ApprovalControllerTest,PaymentIssueTicketCreateToolHandlerTest,V12BApprovalPostgresIntegrationTest,V12AToolPolicyPostgresIntegrationTest,ToolPolicyEvaluatorTest \
  test | tee "$V12B_RUN_DIR/maven.log"

echo "=== [2/2] Running V1.2-B real JVM kill -9 + restart approval preservation check ==="
mvn -q -f "$repo_dir/backend/pom.xml" -DskipTests test-compile dependency:build-classpath \
  -Dmdep.includeScope=test "-Dmdep.outputFile=$V12B_RUN_DIR/classpath.txt"
classpath=$(cat "$V12B_RUN_DIR/classpath.txt")
jwt_secret=$(python3 -c 'import base64, secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())')
lock_path="$V12B_RUN_DIR/restart-domain.lock"

start_jvm() {
  local log_file=$1
  "$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
    "-Dagentflow.task.recovery.mode=CONTROLLED_SINGLE_HOST" \
    "-Dagentflow.task.recovery.lock-path=$lock_path" \
    -Dspring.profiles.active=dev \
    "-Dserver.port=$V12B_BACKEND_PORT" \
    "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$V12B_PG_PORT/agentflow_v12b_restart" \
    -Dspring.datasource.username=v12b_test \
    -Dspring.datasource.password= \
    "-Dagentflow.security.jwt.secret-base64=$jwt_secret" \
    -Dagentflow.task.approval.default-ttl-seconds=600 \
    -cp "$repo_dir/backend/target/test-classes:$repo_dir/backend/target/classes:$classpath" \
    com.agentflow.acceptance.V12ApprovalAcceptanceFixture \
    >"$log_file" 2>&1 &
  jvm_pid=$!
  for ((i=0; i<60; i++)); do
    if curl --noproxy '*' -sS --fail "http://127.0.0.1:$V12B_BACKEND_PORT/api/v1/health" >/dev/null 2>&1; then
      return 0
    fi
    sleep 0.5
  done
  echo "Backend JVM failed to start; log follows:" >&2
  tail -n 60 "$log_file" >&2
  return 1
}

start_jvm "$V12B_RUN_DIR/jvm1.log"
echo "JVM #1 started (pid=$jvm_pid)"

# Phase 1: Register, seed KB+Agent, submit task, wait for WAITING_APPROVAL on JVM #1
V12B_BASE_URL="http://127.0.0.1:$V12B_BACKEND_PORT" \
V12B_PG_PORT="$V12B_PG_PORT" \
V12B_PG_BIN="$PG_BIN" \
V12B_STATE_FILE="$V12B_RUN_DIR/restart-state.json" \
python3 - <<'PY'
import json, os, subprocess, time, urllib.request

base = os.environ['V12B_BASE_URL']
pg_bin = os.environ['V12B_PG_BIN']
pg_port = os.environ['V12B_PG_PORT']

def api(method, path, token=None, body=None, idem=None):
    headers = {}
    if token: headers['Authorization'] = 'Bearer ' + token
    if idem: headers['Idempotency-Key'] = idem
    data = None
    if body is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode()
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=15) as resp:
        return resp.status, json.loads(resp.read().decode())

_, reg = api('POST', '/api/v1/auth/register', body={'username': 'restart_owner', 'password': 'Change-this-123!', 'displayName': 'Restart Owner'})
user_id = int(reg['data']['id'])
_, login = api('POST', '/api/v1/auth/login', body={'username': 'restart_owner', 'password': 'Change-this-123!'})
token = login['data']['accessToken']

# Create KB + ready chunk directly via SQL + API
_, kb = api('POST', '/api/v1/knowledge-bases', token=token, body={'name': 'Restart KB', 'description': 'V12B restart'})
kb_id = int(kb['data']['id'])
doc_id = kb_id + 1000
chunk_id = kb_id + 2000
content = '订单 order_1024 支付失败原因为 E_PAY_TIMEOUT，需人工审批后创建支付异常工单。'
import hashlib
content_hash = hashlib.sha256(content.encode()).hexdigest()
sql = f"""
INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type, mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
VALUES ({doc_id}, {kb_id}, {user_id}, 'pay.md', 'MD', 'text/markdown', 128, 'local-fs', 'v12b-restart/pay.md', 'COMPLETED', 0);
INSERT INTO knowledge_chunk (id, document_id, knowledge_base_id, user_id, chunk_index, content, token_count, char_count, content_hash, vector_id, vector_generation, vectorization_status, chunk_strategy_version)
VALUES ({chunk_id}, {doc_id}, {kb_id}, {user_id}, 0, '{content}', 24, {len(content)}, '{content_hash}', '45454545-4545-4454-8454-454545454545', 0, 'COMPLETED', 'structured-token-v1');
"""
subprocess.run([f"{pg_bin}/psql", '-h', '127.0.0.1', '-p', pg_port, '-U', 'v12b_test', '-d', 'agentflow_v12b_restart', '-v', 'ON_ERROR_STOP=1', '-c', sql], check=True)

_, agent = api('POST', '/api/v1/agents', token=token, body={
    'name': 'Restart Agent', 'description': 'HITL restart test',
    'systemPrompt': 'Diagnose order issues and create tickets after approval.',
    'modelProvider': 'openai-compatible', 'modelName': 'controlled-v12-model',
    'temperature': 0.2, 'topP': 0.8, 'maxSteps': 6, 'maxToolCalls': 4,
    'maxTokens': 24000, 'timeoutSeconds': 120
})
agent_id = agent['data']['id']
api('PUT', f'/api/v1/agents/{agent_id}/knowledge-bases', token=token, body={'knowledgeBaseIds': [str(kb_id)]})
api('PUT', f'/api/v1/agents/{agent_id}/tools', token=token, body={'toolIds': ['270000000000000001', '300000000000000001']})
api('POST', f'/api/v1/agents/{agent_id}/enable', token=token)

_, created = api('POST', f'/api/v1/agents/{agent_id}/tasks', token=token, body={'userInput': '帮我诊断 order_1024 并建工单'}, idem='v12b-restart-task-1')
task_id = created['data']['taskId']

approval_id = None
for _ in range(80):
    _, t = api('GET', f'/api/v1/tasks/{task_id}', token=token)
    if t['data']['status'] == 'WAITING_APPROVAL':
        approval_id = t['data']['pendingApproval']['approvalId']
        break
    time.sleep(0.25)
assert approval_id, f'Task did not reach WAITING_APPROVAL: {t}'

with open(os.environ['V12B_STATE_FILE'], 'w') as f:
    json.dump({'token': token, 'taskId': task_id, 'approvalId': approval_id}, f)
print(f"Task {task_id} suspended in WAITING_APPROVAL with approval {approval_id} on JVM #1")
PY

echo "Sending SIGKILL (kill -9) to JVM #1 (pid=$jvm_pid)..."
kill -9 "$jvm_pid"
wait "$jvm_pid" 2>/dev/null || true
jvm_pid=

start_jvm "$V12B_RUN_DIR/jvm2.log"
echo "JVM #2 started (pid=$jvm_pid) with CONTROLLED_SINGLE_HOST recovery"

# Phase 2: Verify WAITING_APPROVAL survived kill -9 + recovery, approve idempotently, verify 1 ticket + COMPLETE episode
V12B_BASE_URL="http://127.0.0.1:$V12B_BACKEND_PORT" \
V12B_PG_PORT="$V12B_PG_PORT" \
V12B_PG_BIN="$PG_BIN" \
V12B_STATE_FILE="$V12B_RUN_DIR/restart-state.json" \
python3 - <<'PY'
import json, os, subprocess, time, urllib.request

base = os.environ['V12B_BASE_URL']
pg_bin = os.environ['V12B_PG_BIN']
pg_port = os.environ['V12B_PG_PORT']
state = json.load(open(os.environ['V12B_STATE_FILE']))
token, task_id, approval_id = state['token'], state['taskId'], state['approvalId']

def api(method, path, body=None):
    headers = {'Authorization': 'Bearer ' + token}
    data = None
    if body is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode()
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=15) as resp:
        return resp.status, json.loads(resp.read().decode())

_, health = api('GET', '/actuator/health')
assert health.get('status') == 'UP', f'JVM #2 health not UP: {health}'

_, before = api('GET', f'/api/v1/tasks/{task_id}')
assert before['data']['status'] == 'WAITING_APPROVAL', f'Expected WAITING_APPROVAL after restart, got: {before}'
assert before['data']['pendingApproval']['approvalId'] == approval_id

_, a1 = api('POST', f'/api/v1/approvals/{approval_id}/approve', body={'comment': 'Approved after JVM restart'})
assert a1['data']['status'] == 'APPROVED'
_, a2 = api('POST', f'/api/v1/approvals/{approval_id}/approve', body={'comment': 'Duplicate click after restart'})
assert a2['data']['status'] == 'APPROVED'

final_task = None
for _ in range(80):
    _, t = api('GET', f'/api/v1/tasks/{task_id}')
    if t['data']['status'] in ('COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT'):
        final_task = t['data']
        break
    time.sleep(0.25)

assert final_task and final_task['status'] == 'COMPLETED', f'Expected COMPLETED after restart approval: {final_task}'
assert 'order_1024' in final_task['finalAnswer']

ticket_count = int(subprocess.check_output([
    f"{pg_bin}/psql", '-h', '127.0.0.1', '-p', pg_port, '-U', 'v12b_test', '-d', 'agentflow_v12b_restart',
    '-tAc', f"SELECT count(*) FROM demo_support_ticket WHERE task_id = {task_id}"
]).decode().strip())
assert ticket_count == 1, f'Expected exactly 1 demo_support_ticket, got {ticket_count}'

_, episode = api('GET', f'/api/v1/tasks/{task_id}/episode')
assert episode['data']['completeness']['status'] == 'COMPLETE', f'Episode not COMPLETE: {episode}'
print(f"SUCCESS: Task {task_id} survived SIGKILL+restart, approved idempotently, created 1 ticket, Episode=COMPLETE!")
PY
