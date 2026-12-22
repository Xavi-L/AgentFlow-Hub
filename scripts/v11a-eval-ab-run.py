#!/usr/bin/env python3
"""V1.1-A V0.3 Evaluation CLI A/B runner: STRICT_JSON vs NATIVE_TOOL_CALL on eval/payment-diagnosis-v1."""
from __future__ import annotations

import importlib.util
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import urllib.request

import evaluation as ev

_spec = importlib.util.spec_from_file_location(
    "v03b_helper", Path(__file__).resolve().parent / "v03b-real-provider-run.py"
)
v03b_helper = importlib.util.module_from_spec(_spec)
sys.modules["v03b_helper"] = v03b_helper
_spec.loader.exec_module(v03b_helper)

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / "eval/payment-diagnosis-v1"


def main():
    control = Path(os.environ["V11A_AB_CONTROL_DIR"])
    dataset, corpus = v03b_helper.validate_materials()
    expected_business = ev.read_json(BASE / "business-fixture.json")
    business = v03b_helper.actual_business()
    if business != expected_business:
        raise ev.EvaluationError("INITIAL_BUSINESS_FIXTURE_MISMATCH")

    api = v03b_helper.Api(os.environ["EVAL_BASE_URL"])
    username = "v11aab_" + secrets.token_hex(6)
    password = "V11AAB-" + secrets.token_hex(16) + "!"
    api.call("POST", "/auth/register", {
        "username": username, "password": password, "displayName": "V1.1-A A/B Evaluation"
    })
    login = api.call("POST", "/auth/login", {"username": username, "password": password})
    api.token = login["accessToken"]
    os.environ["EVAL_TOKEN"] = api.token

    kb = api.call("POST", "/knowledge-bases", {
        "name": "V1.1-A fixed payment corpus",
        "description": "Shared corpus for STRICT_JSON vs NATIVE_TOOL_CALL A/B evaluation",
        "embeddingProvider": "dashscope",
        "embeddingModel": "text-embedding-v4",
        "chunkSize": 800,
        "chunkOverlap": 120,
    })["id"]
    docs = [(api.upload(kb, BASE / item["path"]), item) for item in corpus["documents"]]
    api.call("POST", f"/knowledge-bases/{kb}/documents/process-pending", {}, timeout=30)
    api.call("POST", f"/knowledge-bases/{kb}/chunks/vectorize-pending", {}, timeout=120)
    mapping, readbacks = v03b_helper.collect_corpus(api, kb, docs)

    # Identical protocol-neutral system prompt for both A (STRICT_JSON) and B (NATIVE_TOOL_CALL).
    system_prompt = (
        "你是支付诊断助手。用户提供订单号时先调用 order_query 再调用 payment_log_query，orderNo 使用用户给出的同一编号，"
        "两个工具各调用一次；缺少订单号时不要调用任何工具，直接结束工具规划并在独立最终答案请求用户补充订单号。"
        "获得需要的结果后结束工具规划，独立生成中文答案。使用可用检索材料的原始 [S数字] 标记引用依据。"
        "严格区分演示订单/日志事实、通用资料建议和未知渠道结果。不要猜测参数或精确数值，不承诺退款时效，不声称执行写操作。"
    )
    agent = api.call("POST", "/agents", {
        "name": "V1.1-A A/B Payment Agent",
        "description": "Fixed 12-case STRICT_JSON vs NATIVE_TOOL_CALL comparison",
        "systemPrompt": system_prompt,
        "modelProvider": "openai-compatible",
        "modelName": os.environ["OPENAI_CHAT_MODEL"],
        "temperature": 0.1,
        "topP": 0.8,
        "maxSteps": 5,
        "maxToolCalls": 3,
        "maxTokens": 24000,
        "timeoutSeconds": int(os.environ["V47_TASK_TIMEOUT_SECONDS"]),
        "decisionProtocolMode": "STRICT_JSON",
    })["id"]
    api.call("PUT", f"/agents/{agent}/knowledge-bases", {"knowledgeBaseIds": [kb]})
    tools = api.call("GET", "/tools")
    tool_ids = [next(t["id"] for t in tools if t["toolCode"] == code) for code in ["order_query", "payment_log_query"]]
    api.call("PUT", f"/agents/{agent}/tools", {"toolIds": tool_ids})

    version_strict = api.call("POST", f"/agents/{agent}/config-versions", {})
    api.call("PATCH", f"/agents/{agent}", {"decisionProtocolMode": "NATIVE_TOOL_CALL"})
    version_native = api.call("POST", f"/agents/{agent}/config-versions", {})

    materials = v03b_helper.source_materials(corpus, expected_business, mapping)
    actual = v03b_helper.source_materials(corpus, business, mapping)
    actual["index"] = v03b_helper.actual_index()
    build = ev.read_json(control / "build-attestation.json")
    rule, rubric = ev.read_json(BASE / "rules.json"), ev.read_json(BASE / "rubric.json")

    def run_arm(label, version):
        suite = {
            "suiteMode": "REAL_PROVIDER",
            "agentId": agent,
            "configVersionId": version["configVersionId"],
            "configHash": version["configHash"],
            "dataset": {k: dataset[k] for k in ["datasetId", "version", "annotationVersion", "provenance"]},
            "trials": 1,
            "cases": dataset["cases"],
            "ruleSet": {"version": rule["version"], "hash": ev.content_hash(rule), "content": rule},
            "rubric": {"version": rubric["version"], "hash": ev.content_hash(rubric), "content": rubric},
            "metricSchema": {
                "version": "agent-eval-metrics-v1",
                "hash": ev.content_hash({"version": "agent-eval-metrics-v1"}),
                "content": {"version": "agent-eval-metrics-v1"},
            },
            "materials": materials,
            "actualEvidence": {
                "materials": actual,
                "build": build,
                "providerInternalRevisionObservable": False,
                "materialsObservation": {
                    "source": "DISPOSABLE_DB_AND_TASK_CORPUS_READBACK",
                    "observedAt": ev.now(),
                    "verification": "INITIAL_FIXED_SOURCE_ROWS_AND_OWNER_READBACK",
                    "runtimeGuardFile": "material-guards.json",
                },
            },
            "environment": {
                "applicationRevision": os.environ["V03B_APPLICATION_REVISION"],
                "executionSnapshot": {"chatModel": {"model": os.environ["OPENAI_CHAT_MODEL"]}},
            },
            "budget": {
                "maxPlannedTasks": 12,
                "maxTotalTokens": 288000,
                "observationTimeoutSeconds": int(os.environ["V47_TASK_TIMEOUT_SECONDS"]) + 45,
                "requestTimeoutSeconds": 15,
                "pollIntervalSeconds": 2,
                "maxNetworkChecks": 3,
            },
        }
        client = ev.HttpClient.from_environment()
        client.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), ev.NoRedirect)
        secret_env_names = (
            "OPENAI_API_KEY", "ZHIPU_API_KEY", "DASHSCOPE_API_KEY",
            "JWT_SECRET_BASE64", "EVAL_TOKEN", "QDRANT_API_KEY",
        )
        client.secrets = tuple(
            os.environ[name] for name in secret_env_names if os.environ.get(name)
        ) + (password,)
        run_dir = control / f"run-{label}"
        ev.create_run(suite, run_dir, client)
        guards = []

        def guard(point, case):
            if point != "before_submit":
                return
            live_business = v03b_helper.actual_business()
            live_mapping, _ = v03b_helper.collect_corpus(api, kb, docs)
            observed_build = v03b_helper.build_attestation(control)
            live_tools = api.call("GET", "/tools")
            live_index = v03b_helper.actual_index()
            same = (
                live_business == business
                and live_mapping == mapping
                and live_tools == tools
                and live_index == actual["index"]
                and observed_build["artifactDigest"] == build["artifactDigest"]
            )
            guards.append({
                "at": ev.now(),
                "caseId": case["caseId"],
                "same": same,
                "businessHash": ev.content_hash(live_business),
                "mappingHash": ev.content_hash(live_mapping),
                "toolCatalogHash": ev.content_hash(live_tools),
                "indexHash": ev.content_hash(live_index),
                "artifactDigest": observed_build["artifactDigest"],
            })
            ev.atomic_json(run_dir / "material-guards.json", {"checks": guards})
            if not same:
                raise ev.EvaluationError("ENVIRONMENT_DRIFT")

        try:
            ev.execute(run_dir, client, hook=guard)
        except ev.EvaluationError as error:
            with ev.RunLock(run_dir):
                ev.Journal(run_dir).append("RUN_STOPPED", reason=str(error))
        try:
            guard("before_submit", {"caseId": "AFTER_FINAL_OBSERVATION"})
        except ev.EvaluationError:
            with ev.RunLock(run_dir):
                ev.Journal(run_dir).append("RUN_STOPPED", reason="ENVIRONMENT_DRIFT")
        return run_dir, ev.report(run_dir)

    strict_dir, strict_report = run_arm("strict-json", version_strict)
    native_dir, native_report = run_arm("native-tool-call", version_native)

    comparison_path = control / "comparison.json"
    compare_proc = subprocess.run(
        [
            sys.executable, str(ROOT / "scripts/evaluation.py"), "compare",
            "--left", str(strict_dir / "report.json"),
            "--right", str(native_dir / "report.json"),
            "--changed-path", "configuration.executionSettings.decisionProtocolMode",
            "--output", str(comparison_path),
        ],
        capture_output=True, text=True, timeout=60,
    )
    comparison = ev.read_json(comparison_path) if comparison_path.exists() else {}

    def summarize(report):
        rows = report.get("cases") or []
        tools_called_cases = 0
        total_tool_calls = 0
        for r in rows:
            trace = ((r.get("actualEvidence") or {}).get("trace")) or {}
            calls = [c for s in (trace.get("steps") or []) for c in (s.get("toolCalls") or []) if c.get("status") == "SUCCESS"]
            if calls:
                tools_called_cases += 1
                total_tool_calls += len(calls)
        return {
            "N_planned": report.get("N_planned"),
            "N_terminal": report.get("N_terminal"),
            "N_incomplete": report.get("N_incomplete"),
            "statusCounts": report.get("statusCounts"),
            "casesWithSucceededToolCalls": tools_called_cases,
            "totalSucceededToolCalls": total_tool_calls,
            "metrics": report.get("metrics"),
            "executionComplete": report.get("executionComplete"),
        }

    summary = {
        "model": os.environ["OPENAI_CHAT_MODEL"],
        "dataset": "eval/payment-diagnosis-v1 (12 cases)",
        "strictJson": summarize(strict_report),
        "nativeToolCall": summarize(native_report),
        "compareExitCode": compare_proc.returncode,
        "comparability": comparison.get("comparability"),
        "conclusion": comparison.get("conclusion"),
        "missingRequirements": comparison.get("missingRequirements"),
        "actualDifferences": comparison.get("actualDifferences"),
        "boundary": (
            "Same disposable PostgreSQL 18, fresh Qdrant collection, compiled production build, "
            "and protocol-neutral systemPrompt; B comparison gate is strictly preserved "
            "(human quality judgments remain NOT_EVALUATED)."
        ),
    }
    ev.atomic_json(control / "ab-summary.json", summary)
    print(json.dumps({
        "strictToolCases": summary["strictJson"]["casesWithSucceededToolCalls"],
        "nativeToolCases": summary["nativeToolCall"]["casesWithSucceededToolCalls"],
        "comparability": summary["comparability"],
        "conclusion": summary["conclusion"],
        "actualDifferences": summary["actualDifferences"],
        "missingRequirements": summary["missingRequirements"],
    }, ensure_ascii=False, indent=2))
    both_done = bool(strict_report.get("executionComplete")) and bool(native_report.get("executionComplete"))
    return 0 if both_done and comparison_path.exists() else 2


if __name__ == "__main__":
    sys.exit(main())
