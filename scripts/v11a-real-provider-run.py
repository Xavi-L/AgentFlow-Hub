#!/usr/bin/env python3
"""V1.1-A real-provider NATIVE_TOOL_CALL hybrid (BUILTIN + MCP) acceptance runner."""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

PAYMENT_TOOL = "mcp__demo_pay__payment_channel_status_query"
MERCHANT_TOOL = "mcp__demo_pay__merchant_risk_policy_query"
REQUIRED_TOOLS = {"order_query", "payment_log_query", PAYMENT_TOOL}
TERMINAL_STATUSES = {"COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT"}
USERNAME_PATTERN = re.compile(r"v11a_[a-f0-9]+")
SECRET_KEYS = {"password", "token", "accesstoken", "secret", "authorization", "apikey"}


class RunError(Exception):
    pass


class Api:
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
        req = urllib.request.Request(self.base + path, method=method, headers=merged, data=data)
        try:
            with self.opener.open(req, timeout=timeout) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as err:
            return err.code, err.read()

    def call(self, method, path, body=None, expected=200, timeout=30, extra_headers=None):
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
            raise RunError(f"HTTP_{status}:{path}")
        payload = json.loads(text)
        if payload.get("code") != "OK":
            raise RunError(f"NON_OK:{payload.get('code')}")
        return payload.get("data"), text

    def upload(self, path, file_path, timeout=30):
        boundary = "v11a" + uuid.uuid4().hex
        header = (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; '
            f'filename="{file_path.name}"\r\nContent-Type: text/markdown\r\n\r\n'
        ).encode("utf-8")
        data = header + file_path.read_bytes() + f"\r\n--{boundary}--\r\n".encode("utf-8")
        status, raw = self._request(
            "POST", path, data, {"Content-Type": "multipart/form-data; boundary=" + boundary}, timeout
        )
        if status != 201:
            raise RunError(f"UPLOAD_HTTP_{status}")
        payload = json.loads(raw.decode("utf-8", "replace"))
        if payload.get("code") != "OK":
            raise RunError("UPLOAD_NON_OK")
        return payload["data"]


def psql(sql, variables=()):
    cmd = [
        str(Path(os.environ["PG_BIN"]) / "psql"), "-X", "-A", "-t",
        "-h", "127.0.0.1", "-p", os.environ["V11A_REAL_PG_PORT"],
        "-U", os.environ["V11A_REAL_PG_USER"], "-d", os.environ["V11A_REAL_PG_DB"],
        "-v", "ON_ERROR_STOP=1",
    ]
    for name, value in variables:
        cmd += ["-v", f"{name}={value}"]
    cmd += ["-f", "-"]
    res = subprocess.run(cmd, input=sql + "\n", capture_output=True, text=True, timeout=30)
    if res.returncode != 0:
        raise RunError("PSQL_FAILED")
    return res.stdout


def sanitize(value, secrets):
    if isinstance(value, dict):
        return {
            k: "[REDACTED]" if re.sub(r"[^a-z0-9]", "", k.lower()) in SECRET_KEYS else sanitize(v, secrets)
            for k, v in value.items()
        }
    if isinstance(value, list):
        return [sanitize(v, secrets) for v in value]
    if isinstance(value, str):
        for s in secrets:
            if s and s in value:
                value = value.replace(s, "[REDACTED]")
        return value
    return value


def main():
    env = os.environ
    control = Path(env["V11A_REAL_CONTROL_DIR"])
    secrets = [env.get("V11A_REAL_MCP_TOKEN", ""), env.get("V11A_REAL_PASSWORD", "")]
    evidence = {"mode": "NATIVE_TOOL_CALL", "requestedModel": env["OPENAI_CHAT_MODEL"], "checks": {}}
    passed = False
    try:
        api = Api(env["V11A_REAL_BASE_URL"] + "/api/v1")
        # 1. Fault controls disabled
        req = urllib.request.Request(
            env["V11A_REAL_MCP_BASE"].rstrip("/") + "/_test/faults",
            method="POST", data=b"{}", headers={"Content-Type": "application/json"},
        )
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=10) as r:
                fault_status = r.status
        except urllib.error.HTTPError as e:
            fault_status = e.code
        evidence["checks"]["faultControlsDisabled"] = (fault_status == 404)

        # 2. Register, promote to ADMIN, login
        username = env["V11A_REAL_USERNAME"]
        password = env["V11A_REAL_PASSWORD"]
        api.call("POST", "/auth/register", {
            "username": username, "password": password, "displayName": "V11A Real Admin"
        }, expected=201)
        if not USERNAME_PATTERN.fullmatch(username):
            raise RunError("USERNAME_INVALID")
        psql("UPDATE app_user SET role = 'ADMIN' WHERE username = :'uname' RETURNING id;", (("uname", username),))
        login, _ = api.call("POST", "/auth/login", {"username": username, "password": password})
        api.token = login["accessToken"]
        secrets.append(api.token)

        # 3. Verify execution-options advertises nativeToolCalling=true for glm-5.2
        model = env["OPENAI_CHAT_MODEL"]
        opts, _ = api.call("GET", f"/agents/execution-options?modelName={urllib.parse.quote(model)}")
        evidence["executionOptions"] = opts
        evidence["checks"]["nativeCapabilityAdvertised"] = bool(
            (opts.get("capabilities") or {}).get("nativeToolCalling") is True
        )

        # 4. Register, sync, enable payment_channel_status_query
        server, server_text = api.call("POST", "/mcp-servers", {
            "serverCode": "demo_pay",
            "name": "Demo Payment MCP",
            "description": "V1.1-A native tool calling MCP server",
            "transportType": "STREAMABLE_HTTP",
            "endpointUrl": env["V11A_REAL_MCP_URL"],
            "authType": "BEARER_TOKEN",
            "authHeaderName": None,
            "secretRef": env["V11A_REAL_MCP_SECRET_REF"],
            "timeoutMs": 5000,
            "maxTools": 32,
        }, expected=201)
        server_id = server["id"]
        api.call("POST", f"/mcp-servers/{server_id}/sync", timeout=60)
        synced, _ = api.call("GET", f"/mcp-servers/{server_id}/tools")
        evidence["checks"]["mcpSyncDefaultDisabled"] = (
            len(synced) == 2 and all(t.get("status") == "DISABLED" for t in synced)
        )
        pay_tool = next(t for t in synced if t.get("toolCode") == PAYMENT_TOOL)
        api.call("POST", f"/tools/{pay_tool['id']}/enable")

        # 5. Ingest fixed KB doc via real DashScope + Qdrant
        kb, _ = api.call("POST", "/knowledge-bases", {
            "name": "V11A Hybrid Payment KB",
            "description": "Real DashScope + Qdrant for NATIVE_TOOL_CALL",
        }, expected=201)
        kb_id = kb["id"]
        doc = api.upload(f"/knowledge-bases/{kb_id}/documents", Path(env["V47_DEMO_FILE"]))
        doc_id = doc["id"]
        api.call("POST", f"/knowledge-bases/{kb_id}/documents/process-pending", timeout=60)
        api.call("POST", f"/knowledge-bases/{kb_id}/chunks/vectorize-pending", timeout=180)
        deadline = time.monotonic() + 90
        while True:
            detail, _ = api.call("GET", f"/documents/{doc_id}")
            if detail.get("retrievalReadiness") == "READY":
                break
            if time.monotonic() > deadline:
                raise RunError("KB_READY_TIMEOUT")
            time.sleep(1)
        evidence["checks"]["knowledgeReady"] = True

        # 6. Create Agent explicitly configured for NATIVE_TOOL_CALL
        system_prompt = (
            "你是支付诊断助手。针对 order_1024 支付失败问题，你必须通过原生工具调用依次查询三个只读工具各一次："
            "1) order_query（orderNo='order_1024'）；"
            "2) payment_log_query（orderNo='order_1024'）；"
            "3) mcp__demo_pay__payment_channel_status_query（channelCode='ALIPAY', windowMinutes=30）。"
            "每次只调用一个工具，不要重复调用已成功返回相同参数的工具。"
            "集齐三个工具的结果后停止调用工具，简要说明可以进入最终回答生成。"
            "最终中文回答中请写出 order_1024 的订单/日志错误码、ALIPAY 渠道实时状态以及处理建议，并引用检索资料的原始 [S1] 标记。"
        )
        agent, _ = api.call("POST", "/agents", {
            "name": "V11A Native Hybrid Payment Agent",
            "description": "Real glm-5.2 NATIVE_TOOL_CALL + BUILTIN + MCP acceptance",
            "modelProvider": "openai-compatible",
            "modelName": model,
            "temperature": 0.1,
            "topP": 0.8,
            "maxSteps": 6,
            "maxToolCalls": 4,
            "maxTokens": 24000,
            "timeoutSeconds": int(env["V47_TASK_TIMEOUT_SECONDS"]),
            "decisionProtocolMode": "NATIVE_TOOL_CALL",
            "systemPrompt": system_prompt,
        }, expected=201)
        agent_id = agent["id"]
        evidence["agentId"] = agent_id

        api.call("PUT", f"/agents/{agent_id}/knowledge-bases", {"knowledgeBaseIds": [kb_id]})
        tools_list, _ = api.call("GET", "/tools")
        catalog = {t["toolCode"]: t for t in tools_list if t.get("toolCode")}
        tool_ids = [catalog[c]["id"] for c in sorted(REQUIRED_TOOLS)]
        api.call("PUT", f"/agents/{agent_id}/tools", {"toolIds": tool_ids})

        # 7. Submit 1 task, 0 automatic retries
        task, _ = api.call("POST", f"/agents/{agent_id}/tasks", {
            "userInput": "帮我分析 order_1024 支付失败的原因，并核实 ALIPAY 支付渠道当前实时状态，给出处理建议。"
        }, expected=201, timeout=60, extra_headers={"Idempotency-Key": str(uuid.uuid4())})
        task_id = str(task["taskId"])
        evidence["taskId"] = task_id

        wall = time.monotonic() + int(env["V47_TASK_TIMEOUT_SECONDS"]) + 30
        while task.get("status") not in TERMINAL_STATUSES and time.monotonic() < wall:
            time.sleep(2)
            task, _ = api.call("GET", f"/tasks/{task_id}")

        trace, trace_text = api.call("GET", f"/tasks/{task_id}/trace", timeout=60)
        episode, episode_text = api.call("GET", f"/tasks/{task_id}/episode", timeout=60)

        evidence["taskStatus"] = task.get("status")
        evidence["terminationReason"] = task.get("terminationReason")
        evidence["errorCode"] = task.get("errorCode")
        evidence["totalTokens"] = task.get("totalTokens")
        evidence["tokenUsageQuality"] = task.get("tokenUsageQuality")
        evidence["finalAnswer"] = task.get("finalAnswer")
        evidence["citations"] = task.get("citations")

        snapshot_mode = ((trace.get("executionSnapshot") or {}).get("executionSettings") or {}).get("decisionProtocolMode")
        llm_calls = [c for s in (trace.get("steps") or []) for c in (s.get("llmCalls") or [])]
        tool_calls = [c for s in (trace.get("steps") or []) for c in (s.get("toolCalls") or [])]
        rag_calls = [c for s in (trace.get("steps") or []) for c in (s.get("ragRetrievals") or [])]
        decisions = [c for c in llm_calls if c.get("callType") == "DECISION"]
        finals = [c for c in llm_calls if c.get("callType") == "FINAL_GENERATION"]

        evidence["decisionCount"] = len(decisions)
        evidence["finalCount"] = len(finals)
        evidence["executedTools"] = [
            {"toolCode": t.get("toolCode"), "toolType": t.get("toolType"),
             "mcpServerCode": t.get("mcpServerCode"), "status": t.get("status"), "retryCount": t.get("retryCount")}
            for t in tool_calls
        ]

        all_decisions_native = bool(decisions) and all(
            (c.get("requestSnapshot") or {}).get("decisionProtocolMode") == "NATIVE_TOOL_CALL"
            and (c.get("requestSnapshot") or {}).get("parallelToolCalls") is False
            and len((c.get("requestSnapshot") or {}).get("tools") or []) == 3
            and "responseFormat" not in (c.get("requestSnapshot") or {})
            and "responseSchema" not in (c.get("requestSnapshot") or {})
            for c in decisions
        )
        succeeded_codes = {
            (t.get("toolCode"), t.get("toolType"))
            for t in tool_calls
            if t.get("status") == "SUCCESS" and int(t.get("retryCount") or 0) == 0
        }
        hybrid_ok = {
            ("order_query", "BUILTIN"),
            ("payment_log_query", "BUILTIN"),
            (PAYMENT_TOOL, "MCP"),
        }.issubset(succeeded_codes)
        citations = task.get("citations") or []
        valid_rag = any(int(r.get("validHitCount") or 0) >= 1 for r in rag_calls)
        final_ok = len(finals) == 1 and finals[0].get("status") == "SUCCESS" and valid_rag and bool(citations)
        episode_ok = ((episode.get("completeness") or {}).get("status") == "COMPLETE")

        mcp_netloc = urllib.parse.urlsplit(env["V11A_REAL_MCP_URL"]).netloc
        combined_public = trace_text + "\n" + episode_text
        zero_leak = all(
            needle not in combined_public
            for needle in (env["V11A_REAL_MCP_TOKEN"], env["V11A_REAL_MCP_SECRET_REF"], mcp_netloc)
            if needle
        )

        evidence["checks"].update({
            "taskCompletedAnswered": task.get("status") == "COMPLETED" and task.get("terminationReason") == "ANSWERED",
            "decisionProtocolNative": snapshot_mode == "NATIVE_TOOL_CALL" and all_decisions_native,
            "hybridToolsExecutedViaRuntime": hybrid_ok,
            "independentFinalGenerationAndCitations": final_ok,
            "episodeComplete": episode_ok,
            "zeroSecretAndEndpointLeakage": zero_leak,
        })
        passed = all(evidence["checks"].values())
        evidence["passed"] = passed
    finally:
        out = control / "v11a-hybrid-evidence.json"
        out.write_text(json.dumps(sanitize(evidence, secrets), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"passed": passed, "checks": evidence["checks"], "taskId": evidence.get("taskId")}, ensure_ascii=False))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
