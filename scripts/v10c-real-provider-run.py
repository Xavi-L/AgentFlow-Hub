#!/usr/bin/env python3
"""V1.0-C real-provider hybrid acceptance runner.

One task, zero automatic retries. The script uses only the Python standard library:
every loopback HTTP call bypasses proxies, and PostgreSQL audit rows are read through
psql. Secret values stay in memory and are recursively scrubbed before the evidence
file is written. Evidence is written from a ``finally`` block so both successful and
aborted runs leave a redacted artifact behind.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

PAYMENT_TOOL = "mcp__demo_pay__payment_channel_status_query"
MERCHANT_TOOL = "mcp__demo_pay__merchant_risk_policy_query"
REPORT_TOOL = "report_generate"
REQUIRED_TOOLS = {"order_query", "payment_log_query", PAYMENT_TOOL}
TERMINAL_STATUSES = {"COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT"}
USERNAME_PATTERN = re.compile(r"v10c_[a-f0-9]+")
SECRET_KEYS = {
    "password",
    "passwd",
    "token",
    "mcptoken",
    "accesstoken",
    "refreshtoken",
    "secret",
    "jwt",
    "authorization",
    "apikey",
    "clientsecret",
}


class RunError(Exception):
    """Safe, secret-free failure marker."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


class Api:
    """Loopback-only JSON client. ProxyHandler({}) keeps every call direct."""

    def __init__(self, base: str):
        self.base = base.rstrip("/")
        self.token = ""
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def _request(self, method, path, data=None, headers=None, timeout=30):
        merged = {"Accept": "application/json"}
        if self.token:
            merged["Authorization"] = "Bearer " + self.token
        if headers:
            merged.update(headers)
        request = urllib.request.Request(
            self.base + path, method=method, headers=merged, data=data
        )
        try:
            with self.opener.open(request, timeout=timeout) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.read()

    def call(self, method, path, body=None, expected=200, timeout=30,
             extra_headers=None):
        headers = {}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if extra_headers:
            headers.update(extra_headers)
        status, raw = self._request(method, path, data, headers, timeout)
        text = raw.decode("utf-8", "replace")
        if status != expected:
            raise RunError(f"PUBLIC_API_HTTP_{status}")
        try:
            payload = json.loads(text)
        except ValueError:
            raise RunError("PUBLIC_API_INVALID_JSON") from None
        if payload.get("code") != "OK":
            raise RunError("PUBLIC_API_NON_OK")
        return payload.get("data"), text

    def upload(self, path, file_path, timeout=30):
        boundary = "v10c" + uuid.uuid4().hex
        header = (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; '
            f'filename="{file_path.name}"\r\nContent-Type: text/markdown\r\n\r\n'
        ).encode("utf-8")
        data = (
            header + file_path.read_bytes()
            + f"\r\n--{boundary}--\r\n".encode("utf-8")
        )
        status, raw = self._request(
            "POST", path, data,
            {"Content-Type": "multipart/form-data; boundary=" + boundary}, timeout
        )
        text = raw.decode("utf-8", "replace")
        if status != 201:
            raise RunError(f"PUBLIC_API_HTTP_{status}")
        try:
            payload = json.loads(text)
        except ValueError:
            raise RunError("PUBLIC_API_INVALID_JSON") from None
        if payload.get("code") != "OK":
            raise RunError("PUBLIC_API_NON_OK")
        return payload["data"]


def psql(sql, variables=()):
    command = [
        str(Path(os.environ["PG_BIN"]) / "psql"), "-X", "-A", "-t",
        "-h", "127.0.0.1", "-p", os.environ["V10C_REAL_PG_PORT"],
        "-U", os.environ["V10C_REAL_PG_USER"], "-d", os.environ["V10C_REAL_PG_DB"],
        "-v", "ON_ERROR_STOP=1",
    ]
    for name, value in variables:
        command += ["-v", f"{name}={value}"]
    command += ["-f", "-"]
    result = subprocess.run(command, input=sql + "\n", capture_output=True, text=True, timeout=30)
    if result.returncode != 0:
        raise RunError("POSTGRES_EVIDENCE_FAILED")
    return result.stdout


def promote_to_admin(username):
    if not USERNAME_PATTERN.fullmatch(username):
        raise RunError("GENERATED_USERNAME_INVALID")
    updated = psql(
        "UPDATE app_user SET role = 'ADMIN' "
        "WHERE username = :'uname' RETURNING id;",
        (("uname", username),),
    ).strip()
    if not updated:
        raise RunError("ADMIN_ROLE_UPDATE_FAILED")


def table_text(table, task_id):
    if not str(task_id).isdigit():
        raise RunError("TASK_ID_INVALID")
    return psql(
        "SELECT coalesce(jsonb_agg(to_jsonb(row_data)), '[]'::jsonb)::text "
        f"FROM (SELECT * FROM {table} WHERE task_id = :tid) AS row_data;",
        (("tid", str(task_id)),),
    )


def fault_control_status(mcp_base):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    request = urllib.request.Request(
        mcp_base.rstrip("/") + "/_test/faults", method="POST",
        data=b"{}", headers={"Content-Type": "application/json"},
    )
    try:
        with opener.open(request, timeout=10) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code
    except (urllib.error.URLError, OSError):
        raise RunError("MCP_FAULT_PROBE_FAILED") from None


def flatten_steps(container):
    """Collect calls from a Trace/Episode aggregate, accepting both nested and flat forms."""
    if not isinstance(container, dict):
        container = {}
    steps = container.get("steps") or []
    tool_calls = list(container.get("toolCalls") or [])
    llm_calls = list(container.get("llmCalls") or [])
    rag_retrievals = list(container.get("ragRetrievals") or [])
    for step in steps:
        if not isinstance(step, dict):
            continue
        tool_calls.extend(step.get("toolCalls") or [])
        llm_calls.extend(step.get("llmCalls") or [])
        rag_retrievals.extend(step.get("ragRetrievals") or [])
        if step.get("toolCode"):
            tool_calls.append(step)
        if step.get("callType"):
            llm_calls.append(step)
        if step.get("validHitCount") is not None:
            rag_retrievals.append(step)
    return steps, tool_calls, llm_calls, rag_retrievals


def tool_succeeded(tool_calls, tool_code, tool_type, server_code=None):
    for call in tool_calls:
        if call.get("toolCode") != tool_code:
            continue
        if call.get("toolType") != tool_type:
            continue
        if call.get("status") != "SUCCESS":
            continue
        if int(call.get("retryCount") or 0) != 0:
            continue
        if server_code is not None and call.get("mcpServerCode") != server_code:
            continue
        return True
    return False


def normalized_key(key):
    return re.sub(r"[^a-z0-9]", "", str(key).lower())


def sanitize(value, secret_values):
    if isinstance(value, dict):
        return {
            key: (
                "[REDACTED]"
                if normalized_key(key) in SECRET_KEYS
                else sanitize(item, secret_values)
            )
            for key, item in value.items()
        }
    if isinstance(value, list):
        return [sanitize(item, secret_values) for item in value]
    if isinstance(value, str):
        for secret in secret_values:
            if secret and secret in value:
                value = value.replace(secret, "[REDACTED]")
        return value
    return value


def write_evidence(control, evidence, secret_values):
    control.mkdir(parents=True, exist_ok=True)
    path = control / "hybrid-evidence.json"
    path.write_text(
        json.dumps(sanitize(evidence, secret_values), ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return path


def execute(evidence, secret_values):
    env = os.environ
    api = Api(env["V10C_REAL_BASE_URL"] + "/api/v1")
    mcp_url = env["V10C_REAL_MCP_URL"]
    mcp_base = env["V10C_REAL_MCP_BASE"]
    mcp_netloc = urllib.parse.urlsplit(mcp_url).netloc
    mcp_token = env["V10C_REAL_MCP_TOKEN"]
    secret_ref = env["V10C_REAL_MCP_SECRET_REF"]
    username = env["V10C_REAL_USERNAME"]
    password = env["V10C_REAL_PASSWORD"]
    model = env["OPENAI_CHAT_MODEL"]
    timeout_seconds = int(env["V47_TASK_TIMEOUT_SECONDS"])
    demo_file = Path(env["V47_DEMO_FILE"])
    secret_values.extend(part for part in (mcp_token, password) if part)

    # 1. The real loopback MCP server must have fault controls disabled.
    fault_status = fault_control_status(mcp_base)

    # 2. Register, promote through PostgreSQL, log in, and confirm the ADMIN role.
    api.call("POST", "/auth/register", {
        "username": username,
        "password": password,
        "displayName": "V10C Real Admin",
    }, expected=201)
    if not USERNAME_PATTERN.fullmatch(username):
        raise RunError("GENERATED_USERNAME_INVALID")
    promote_to_admin(username)
    login, _ = api.call("POST", "/auth/login", {
        "username": username,
        "password": password,
    })
    api.token = login["accessToken"]
    secret_values.append(api.token)
    if (login.get("user") or {}).get("role") != "ADMIN":
        raise RunError("ADMIN_ROLE_NOT_EFFECTIVE")

    # 3. Register the real loopback MCP server; the bearer token must never echo.
    server, server_text = api.call("POST", "/mcp-servers", {
        "serverCode": "demo_pay",
        "name": "Demo Payment MCP",
        "description": "V1.0-C real-provider demo MCP server",
        "transportType": "STREAMABLE_HTTP",
        "endpointUrl": mcp_url,
        "authType": "BEARER_TOKEN",
        "authHeaderName": None,
        "secretRef": secret_ref,
        "timeoutMs": 5000,
        "maxTools": 32,
    }, expected=201)
    if mcp_token and mcp_token in server_text:
        raise RunError("MCP_TOKEN_ECHOED_BY_REGISTER")
    server_id = server["id"]
    evidence["serverId"] = server_id

    # 4. Sync discovers exactly two read-only tools; both must start DISABLED.
    sync, _ = api.call("POST", f"/mcp-servers/{server_id}/sync", timeout=60)
    sync = sync if isinstance(sync, dict) else {}
    initial_tools, _ = api.call("GET", f"/mcp-servers/{server_id}/tools")
    if not isinstance(initial_tools, list):
        raise RunError("MCP_TOOLS_RESPONSE_INVALID")
    initial_codes = {tool.get("toolCode") for tool in initial_tools}
    initial_all_disabled = (
        len(initial_tools) == 2
        and initial_codes == {PAYMENT_TOOL, MERCHANT_TOOL}
        and all(tool.get("status") == "DISABLED" for tool in initial_tools)
    )
    evidence["mcpSync"] = {
        "syncStatus": sync.get("syncStatus"),
        "discoveredCount": sync.get("discoveredCount"),
        "createdCount": sync.get("createdCount"),
        "initialStatuses": {
            tool.get("toolCode"): tool.get("status") for tool in initial_tools
        },
    }

    # 5. Audit-enable only the payment channel tool; the merchant tool stays DISABLED.
    payment = next(
        (tool for tool in initial_tools if tool.get("toolCode") == PAYMENT_TOOL),
        None,
    )
    if payment is None:
        raise RunError("PAYMENT_MCP_TOOL_MISSING")
    api.call("POST", f"/tools/{payment['id']}/enable")
    refreshed_tools, _ = api.call("GET", f"/mcp-servers/{server_id}/tools")
    if not isinstance(refreshed_tools, list):
        raise RunError("MCP_TOOLS_RESPONSE_INVALID")
    after_enable = {tool.get("toolCode"): tool.get("status") for tool in refreshed_tools}
    payment_enabled = after_enable.get(PAYMENT_TOOL) == "ACTIVE"
    merchant_disabled = after_enable.get(MERCHANT_TOOL) == "DISABLED"
    evidence["mcpToolReview"] = after_enable

    # 6. Ingest the fixed handbook through the real DashScope + Qdrant edge.
    knowledge_base, _ = api.call("POST", "/knowledge-bases", {
        "name": "V10C Hybrid Payment KB",
        "description": "Real DashScope + Qdrant hybrid MCP acceptance",
    }, expected=201)
    kb_id = knowledge_base["id"]
    document = api.upload(f"/knowledge-bases/{kb_id}/documents", demo_file)
    doc_id = document["id"]
    api.call("POST", f"/knowledge-bases/{kb_id}/documents/process-pending",
             timeout=60)
    api.call("POST", f"/knowledge-bases/{kb_id}/chunks/vectorize-pending",
             timeout=180)
    deadline = time.monotonic() + 90
    detail = {}
    while True:
        detail, _ = api.call("GET", f"/documents/{doc_id}")
        readiness = detail.get("retrievalReadiness")
        if readiness == "READY":
            break
        if readiness in ("FAILED", "DEGRADED"):
            raise RunError("KNOWLEDGE_" + readiness)
        if time.monotonic() > deadline:
            raise RunError("KNOWLEDGE_READY_TIMEOUT")
        time.sleep(1)
    doc_generation = detail.get("vectorGeneration")
    knowledge_ready = readiness == "READY"
    evidence["knowledgeBaseId"] = kb_id
    evidence["documentId"] = doc_id
    evidence["knowledge"] = {
        "retrievalReadiness": readiness,
        "vectorGeneration": doc_generation,
    }

    # 7. Create the Agent with a single, explicitly budgeted execution profile.
    history_instructions = (Path(__file__).resolve().parent / "fixtures" /
                            "v47-decision-history-instructions.txt").read_text(encoding="utf-8").strip()
    system_prompt = (
        '你是支付诊断助手。针对 order_1024 支付失败问题，你必须依次调用三个只读工具各一次：'
        '1) order_query，参数 {"orderNo":"order_1024"}；'
        '2) payment_log_query，参数 {"orderNo":"order_1024"}；'
        '3) mcp__demo_pay__payment_channel_status_query，参数 '
        '{"channelCode":"ALIPAY","windowMinutes":30}。'
        '每轮决策严格只返回一个顶层 JSON 对象、每次只调用一个工具，不要在单次响应中输出多个 JSON 对象、'
        '数组或多余字段；CALL_TOOL 的 reason 字段保持简短（不超过 60 字）。'
        '你必须逐步检查 observations：'
        '若 observations 中还没有 order_query，本轮只调用 order_query，参数 {"orderNo":"order_1024"}；'
        '若已有 order_query 但还没有 payment_log_query，本轮只调用 payment_log_query，参数 {"orderNo":"order_1024"}；'
        '若已有 order_query 和 payment_log_query 但还没有 mcp__demo_pay__payment_channel_status_query，'
        '本轮只调用 mcp__demo_pay__payment_channel_status_query，参数 '
        '{"channelCode":"ALIPAY","windowMinutes":30}；'
        '集齐上述三份工具结果后，本轮只返回 FINISH（{"type":"FINISH","answerPlan":"..."}），'
        '随后在独立中文最终回答中写出订单号 order_1024、工具返回的错误码、'
        'ALIPAY 支付渠道实时健康状态（如 DEGRADED 与故障摘要）以及处理建议，'
        '并在文中引用检索手册的原始 [S1] 标记，严格区分工具事实、文档建议与无法确认的信息。'
    ) + "\n" + history_instructions
    agent, _ = api.call("POST", "/agents", {
        "name": "V10C Hybrid Payment Agent",
        "description": "Real model + DashScope + Qdrant + BUILTIN + MCP hybrid acceptance",
        "modelProvider": "openai-compatible",
        "modelName": model,
        "temperature": 0.1,
        "topP": 0.8,
        "maxSteps": 6,
        "maxToolCalls": 4,
        "maxTokens": 24000,
        "timeoutSeconds": timeout_seconds,
        "systemPrompt": system_prompt,
    }, expected=201)
    agent_id = agent["id"]
    evidence["agentId"] = agent_id
    evidence["requestedModel"] = model

    # 8. Bind the knowledge base and exactly the three discoverable read-only tools.
    api.call("PUT", f"/agents/{agent_id}/knowledge-bases", {
        "knowledgeBaseIds": [kb_id],
    })
    tools, _ = api.call("GET", "/tools")
    if not isinstance(tools, list):
        raise RunError("TOOLS_RESPONSE_INVALID")
    catalog = {
        tool.get("toolCode"): tool for tool in tools if tool.get("toolCode")
    }
    missing_tools = sorted(REQUIRED_TOOLS - set(catalog))
    # GET /tools exposes every ACTIVE BUILTIN tool (including report_generate);
    # the product whitelist is enforced at binding time, so mirror it here.
    bindable_codes = {
        tool.get("toolCode")
        for tool in tools
        if tool.get("toolCode")
        and (
            (
                tool.get("type") == "BUILTIN"
                and tool.get("toolCode") in {"order_query", "payment_log_query"}
            )
            or (
                tool.get("type") == "MCP"
                and tool.get("status") == "ACTIVE"
                and tool.get("readonly") is True
                and bool(tool.get("mcpServerCode"))
            )
        )
    }
    report_in_catalog = REPORT_TOOL in catalog
    report_binding_rejected = False
    if report_in_catalog:
        binding_body = json.dumps(
            {"toolIds": [catalog[REPORT_TOOL]["id"]]}, ensure_ascii=False
        ).encode("utf-8")
        status, raw = api._request(
            "PUT", f"/agents/{agent_id}/tools", binding_body,
            {"Content-Type": "application/json"},
        )
        try:
            rejected_payload = json.loads(raw.decode("utf-8", "replace"))
        except ValueError:
            rejected_payload = {}
        report_binding_rejected = (
            status == 409
            and rejected_payload.get("code") == "AGENT_BINDING_INVALID"
        )
    bound_tools = [catalog[code] for code in sorted(REQUIRED_TOOLS) if code in catalog]
    tool_ids = [tool["id"] for tool in bound_tools]
    api.call("PUT", f"/agents/{agent_id}/tools", {"toolIds": tool_ids})
    tools_discovery_boundary = (
        not missing_tools
        and MERCHANT_TOOL not in catalog
        and bindable_codes == REQUIRED_TOOLS
        and REPORT_TOOL not in bindable_codes
        and report_binding_rejected
        and len(set(tool_ids)) == len(REQUIRED_TOOLS)
    )
    evidence["toolDiscovery"] = {
        "catalogCodes": sorted(catalog),
        "missingRequiredCodes": missing_tools,
        "bindableCodes": sorted(bindable_codes),
        "boundToolCodes": sorted(tool.get("toolCode") for tool in bound_tools),
        "reportGenerateDiscoverable": report_in_catalog,
        "reportGenerateBindingRejected": report_binding_rejected,
        "reportGenerateRejectionStatus": status if report_in_catalog else None,
        "reportGenerateRejectionCode": (
            rejected_payload.get("code") if report_in_catalog else None
        ),
        "excludedCodesAbsent": [
            code for code in (MERCHANT_TOOL, REPORT_TOOL) if code not in catalog
        ],
    }

    # 9. Submit exactly one task with an idempotency key and no automatic retry.
    idempotency_key = str(uuid.uuid4())
    task, task_text = api.call("POST", f"/agents/{agent_id}/tasks", {
        "userInput": (
            "帮我分析 order_1024 支付失败的原因，并核实 ALIPAY 支付渠道当前实时状态，"
            "给出处理建议。"
        ),
    }, expected=201, timeout=60, extra_headers={"Idempotency-Key": idempotency_key})
    if not isinstance(task, dict):
        raise RunError("TASK_RESPONSE_INVALID")
    task_id = str(task["taskId"])
    if not task_id.isdigit():
        raise RunError("TASK_ID_MISSING")
    evidence["taskId"] = task_id
    evidence["idempotencyKey"] = idempotency_key

    # 10. Poll to a terminal state within the frozen task deadline plus 30 seconds.
    wall_deadline = time.monotonic() + timeout_seconds + 30
    while task.get("status") not in TERMINAL_STATUSES:
        if time.monotonic() > wall_deadline:
            break
        time.sleep(2)
        task, task_text = api.call("GET", f"/tasks/{task_id}")
    if not isinstance(task, dict):
        task = {}

    # 11. Collect Trace/Episode and direct PostgreSQL audit text.
    trace, trace_text = {}, ""
    episode, episode_text = {}, ""
    try:
        trace, trace_text = api.call("GET", f"/tasks/{task_id}/trace", timeout=60)
    except RunError:
        pass
    try:
        episode, episode_text = api.call("GET", f"/tasks/{task_id}/episode", timeout=60)
    except RunError:
        pass
    trace = trace if isinstance(trace, dict) else {}
    episode = episode if isinstance(episode, dict) else {}
    tool_log_text = table_text("tool_call_log", task_id)
    llm_log_text = table_text("llm_call_log", task_id)
    event_log_text = table_text("agent_task_event", task_id)

    # 12. Strict verification dictionary (exactly ten boolean checks).
    steps, tool_calls, llm_calls, rag_retrievals = flatten_steps(trace)
    episode_steps, episode_tool_calls, _, _ = flatten_steps(
        episode.get("source") or {}
    )

    mcp_sync_default_disabled = (
        isinstance(sync, dict)
        and sync.get("syncStatus") == "SUCCESS"
        and int(sync.get("discoveredCount") or -1) == 2
        and int(sync.get("createdCount") or -1) == 2
        and initial_all_disabled
        and merchant_disabled
        and payment_enabled
    )

    knowledge_ready = detail.get("retrievalReadiness") == "READY"
    task_completed_answered = (
        task.get("status") == "COMPLETED"
        and task.get("terminationReason") == "ANSWERED"
    )

    citations = task.get("citations") or []
    if not isinstance(citations, list):
        citations = []
    rag_has_valid_hit = any(
        int(retrieval.get("validHitCount") or 0) >= 1
        for retrieval in rag_retrievals
    )
    generation_present = (
        doc_generation is not None and str(doc_generation).strip() != ""
    )
    citations_match_document = bool(citations) and generation_present and all(
        str(citation.get("documentId")) == str(doc_id)
        and str(citation.get("vectorGeneration")) == str(doc_generation)
        for citation in citations
    )
    answer_cites_manual = "[S1]" in (task.get("finalAnswer") or "")
    rag_valid_hit_and_citation = (
        rag_has_valid_hit and citations_match_document and answer_cites_manual
    )

    hybrid_three_tools_succeeded = (
        tool_succeeded(tool_calls, "order_query", "BUILTIN")
        and tool_succeeded(tool_calls, "payment_log_query", "BUILTIN")
        and tool_succeeded(tool_calls, PAYMENT_TOOL, "MCP", "demo_pay")
    )

    resolved_models = sorted({
        str(call.get("resolvedModel")).strip()
        for call in llm_calls
        if str(call.get("resolvedModel") or "").strip()
    })
    independent_final_generation = any(
        call.get("callType") == "FINAL_GENERATION"
        and call.get("status") == "SUCCESS"
        and str(call.get("resolvedModel") or "").strip()
        for call in llm_calls
    )

    episode_completeness = episode.get("completeness") or {}
    episode_complete = episode_completeness.get("status") == "COMPLETE" and any(
        call.get("toolCode") == PAYMENT_TOOL
        and call.get("toolType") == "MCP"
        and call.get("mcpServerCode") == "demo_pay"
        for call in episode_tool_calls
    )

    leakage_texts = [
        task_text, trace_text, episode_text,
        tool_log_text, llm_log_text, event_log_text,
    ]
    forbidden = [mcp_token, mcp_url, mcp_netloc]
    zero_secret_and_endpoint_leakage = not any(
        fragment and fragment in text
        for fragment in forbidden
        for text in leakage_texts
    )

    checks = {
        "faultControlsDisabled": fault_status == 404,
        "mcpSyncDefaultDisabled": bool(mcp_sync_default_disabled),
        "toolsDiscoveryBoundary": bool(tools_discovery_boundary),
        "knowledgeReady": bool(knowledge_ready),
        "taskCompletedAnswered": bool(task_completed_answered),
        "ragValidHitAndCitation": bool(rag_valid_hit_and_citation),
        "hybridThreeToolsSucceeded": bool(hybrid_three_tools_succeeded),
        "independentFinalGeneration": bool(independent_final_generation),
        "episodeComplete": bool(episode_complete),
        "zeroSecretAndEndpointLeakage": bool(zero_secret_and_endpoint_leakage),
    }
    status = "PASSED" if all(checks.values()) else "FAILED"

    # 13. Redacted structured evidence.
    evidence.update({
        "status": status,
        "taskStatus": task.get("status"),
        "terminationReason": task.get("terminationReason"),
        "errorCode": task.get("errorCode"),
        "errorMessage": task.get("errorMessage"),
        "resolvedModels": resolved_models,
        "usage": {
            "inputTokens": task.get("inputTokens"),
            "outputTokens": task.get("outputTokens"),
            "totalTokens": task.get("totalTokens"),
            "tokenUsageQuality": task.get("tokenUsageQuality"),
            "decisionTurnsUsed": task.get("decisionTurnsUsed"),
            "toolCallsUsed": task.get("toolCallsUsed"),
        },
        "citations": citations,
        "finalAnswer": task.get("finalAnswer"),
        "toolCalls": [
            {
                "toolCode": call.get("toolCode"),
                "toolName": call.get("toolName"),
                "toolType": call.get("toolType"),
                "mcpServerCode": call.get("mcpServerCode"),
                "status": call.get("status"),
                "retryCount": call.get("retryCount"),
                "latencyMs": call.get("latencyMs"),
                "errorCode": call.get("errorCode"),
            }
            for call in tool_calls
        ],
        "llmCalls": [
            {
                "callType": call.get("callType"),
                "status": call.get("status"),
                "errorCode": call.get("errorCode"),
                "resolvedModel": call.get("resolvedModel"),
                "finishReason": call.get("finishReason"),
                "inputTokens": call.get("inputTokens"),
                "outputTokens": call.get("outputTokens"),
                "totalTokens": call.get("totalTokens"),
                "latencyMs": call.get("latencyMs"),
            }
            for call in llm_calls
        ],
        "ragRetrievals": [
            {
                "id": retrieval.get("id"),
                "validHitCount": retrieval.get("validHitCount"),
                "staleHitCount": retrieval.get("staleHitCount"),
                "status": retrieval.get("status"),
                "hits": [
                    {
                        "citationId": hit.get("citationId"),
                        "documentId": hit.get("documentIdSnapshot"),
                        "vectorGeneration": hit.get("vectorGeneration"),
                        "score": hit.get("score"),
                    }
                    for hit in (retrieval.get("hits") or [])
                ],
            }
            for retrieval in rag_retrievals
        ],
        "episodeCompleteness": episode_completeness,
        "checks": checks,
        "qdrantCollection": env.get("QDRANT_COLLECTION"),
        "boundary": (
            "Production-only backend classpath; real OpenAI-compatible model, DashScope "
            "text-embedding-v4 (1024d), local Qdrant, disposable PostgreSQL, and a "
            "loopback demo-mcp-server without fault controls. Only the audited read-only "
            "payment-channel MCP tool is enabled and bound; the merchant-risk tool is "
            "outside discovery, while report_generate remains a discoverable ACTIVE "
            "BUILTIN tool and is excluded by the binding whitelist (a lone binding "
            "request is rejected with HTTP 409 (AGENT_BINDING_INVALID))."
        ),
    })
    return 0 if status == "PASSED" else 1


def main():
    control_dir = os.environ.get("V10C_REAL_CONTROL_DIR")
    evidence = {
        "schemaVersion": "v10c-real-provider-evidence-v1",
        "status": "FAILED",
        "checks": {},
    }
    secret_values = []
    exit_code = 1
    try:
        exit_code = execute(evidence, secret_values)
    except RunError as error:
        evidence["error"] = error.code
        exit_code = 1
    except Exception:
        evidence["error"] = "LOCAL_SETUP_OR_EVIDENCE_INVALID"
        exit_code = 1
    finally:
        path = None
        if control_dir:
            try:
                path = write_evidence(Path(control_dir), evidence, secret_values)
            except Exception:
                exit_code = 1
                evidence["error"] = evidence.get("error") or "EVIDENCE_WRITE_FAILED"
        summary = {
            "status": evidence.get("status"),
            "taskId": evidence.get("taskId"),
            "checks": evidence.get("checks", {}),
        }
        if evidence.get("error"):
            summary["error"] = evidence["error"]
        if path is not None:
            summary["evidence"] = str(path)
        print(json.dumps(summary, ensure_ascii=False))
        if exit_code != 0:
            print(
                "V10C real-provider run stopped: "
                + str(evidence.get("error") or "CHECKS_FAILED")
            )
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
