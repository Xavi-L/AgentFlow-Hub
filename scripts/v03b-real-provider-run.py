#!/usr/bin/env python3
"""Dedicated V0.3-B material initialization and one immutable REAL_PROVIDER plan.

No task re-execution and no semantic answer judgments. Secret values stay in memory.
The launcher controls fresh PostgreSQL, production classpath and process lifetime.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.request

import evaluation as ev

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / "eval/payment-diagnosis-v1"
DIMENSIONS = ["factualCorrectness", "evidenceSupport", "recommendationReasonableness", "uncertaintyExpression"]


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def file_descriptor(path, relative=None):
    raw = path.read_bytes()
    return {"path": relative or path.relative_to(ROOT).as_posix(), "bytes": len(raw),
            "sha256": sha(raw), "contentText": raw.decode("utf-8")}


def validate_materials():
    index = ev.read_json(BASE / "material-hashes.json")
    for entry in index["files"]:
        path = BASE / entry["path"]
        if (not path.is_file() or path.is_symlink() or path.resolve().parent not in (BASE, BASE / "corpus")
                or path.stat().st_size != entry["bytes"] or sha(path.read_bytes()) != entry["sha256"]):
            raise ev.EvaluationError("FIXED_MATERIAL_HASH_MISMATCH")
    dataset = ev.read_json(BASE / "cases.json")
    cases = dataset["cases"]
    if len(cases) < 12 or len({c["caseId"] for c in cases}) != len(cases):
        raise ev.EvaluationError("TWELVE_DISTINCT_CASES_REQUIRED")
    corpus = ev.read_json(BASE / "corpus-manifest.json")
    keys = {d["evidenceKey"] for d in corpus["documents"]}
    for case in cases:
        if (not case["expected"].get("requiredFacts") or not case["expected"].get("forbiddenClaims")
                or not set(case["relevance"]["evidenceKeys"]) <= keys
                or case["quality"]["dimensions"] != DIMENSIONS):
            raise ev.EvaluationError("FIXED_ANNOTATION_INVALID")
    return dataset, corpus


def build_attestation(control):
    """Hash the compiled bytes actually named in the Java launch classpath."""
    entries = []
    classes = ROOT / "backend/target/classes"
    for path in sorted(classes.rglob("*")):
        if path.is_file():
            entries.append({"path": "classes/" + path.relative_to(classes).as_posix(), "sha256": sha(path.read_bytes())})
    runtime = (control / "classpath.txt").read_text().strip().split(os.pathsep)
    for path in map(Path, runtime):
        if not path.is_file():
            raise ev.EvaluationError("RUNTIME_DEPENDENCY_MISSING")
        # Paths on the originating machine are not needed to verify a copied manifest.
        entries.append({"path": "runtime/" + path.name, "sha256": sha(path.read_bytes())})
    if not entries or not (classes / "com/agentflow/AgentFlowApplication.class").is_file():
        raise ev.EvaluationError("COMPILED_APPLICATION_MISSING")
    git_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    dirty = bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT).strip())
    return {"gitSha": git_sha, "dirty": dirty, "artifactDigest": "sha256:" + ev.content_hash(entries),
            "applicationRevision": os.environ["V03B_APPLICATION_REVISION"],
            "source": "RUNNER_BUILD_ATTESTATION", "compiledFiles": len(entries),
            "artifactEntries": entries,
            "boundary": "Runner observed actual Java launch classpath bytes, including compiled resources; not API attestation."}


def pg_json(sql):
    result = subprocess.run([str(Path(os.environ["PG_BIN"]) / "psql"), "-X", "-A", "-t",
                             "-h", "127.0.0.1", "-p", os.environ["V47_PG_PORT"], "-U", "v03b_acceptance",
                             "-d", "agentflow_v03b_real", "-v", "ON_ERROR_STOP=1", "-c", sql],
                            capture_output=True, text=True, timeout=20)
    if result.returncode:
        raise ev.EvaluationError("POSTGRES_EVIDENCE_READ_FAILED")
    return ev.loads(result.stdout)


def actual_business():
    return pg_json("""SELECT jsonb_build_object(
      'mock_order', (SELECT coalesce(jsonb_agg(to_jsonb(o) ORDER BY order_no),'[]') FROM
        (SELECT order_no,amount::text,currency,status,payment_status,error_code
         FROM mock_order WHERE order_no LIKE 'eval_%') o),
      'mock_payment_log', (SELECT coalesce(jsonb_agg(to_jsonb(l) ORDER BY order_no,trace_id),'[]') FROM
        (SELECT order_no,trace_id,log_level,error_code,message,
          to_char(occurred_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS"Z"') occurred_at
         FROM mock_payment_log WHERE order_no LIKE 'eval_%') l));""")


def call_counts():
    return pg_json("""SELECT jsonb_build_object('tasks',(SELECT count(*) FROM agent_task),
      'llmCalls',(SELECT count(*) FROM llm_call_log),
      'toolCalls',(SELECT count(*) FROM tool_call_log),
      'ragCalls',(SELECT count(*) FROM rag_retrieval_log));""")


def actual_index():
    address = os.environ["QDRANT_BASE_URL"].rstrip("/")
    headers = {"api-key": os.environ["QDRANT_API_KEY"]} if os.environ.get("QDRANT_API_KEY") else {}
    request = urllib.request.Request(address + "/collections/" + os.environ["QDRANT_COLLECTION"], headers=headers)
    try:
        with urllib.request.build_opener(ev.NoRedirect).open(request, timeout=15) as response:
            result = json.load(response)["result"]
        vector = result["config"]["params"]["vectors"]
        observed = {"distance": vector["distance"], "vectorSize": vector["size"],
                    "replicationFactor": result["config"]["params"]["replication_factor"],
                    "collectionIsolation": "fresh-per-run"}
        if result.get("points_count") != 4 or observed != ev.read_json(BASE / "corpus-manifest.json")["index"]:
            raise ev.EvaluationError("QDRANT_INDEX_OR_POINT_COUNT_MISMATCH")
        return observed
    except (OSError, urllib.error.URLError, ValueError, KeyError):
        raise ev.EvaluationError("QDRANT_INDEX_READ_FAILED") from None


class Api:
    def __init__(self, base):
        self.base = base.rstrip("/") + "/api/v1"
        self.token = ""
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), ev.NoRedirect)

    def call(self, method, path, body=None, timeout=15, raw=None, content_type=None):
        headers = {"Accept": "application/json"}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        data = raw
        if body is not None:
            data = ev.canonical_json(body).encode()
            content_type = "application/json"
        if content_type:
            headers["Content-Type"] = content_type
        request = urllib.request.Request(self.base + path, method=method, headers=headers, data=data)
        try:
            with self.opener.open(request, timeout=timeout) as response:
                payload = ev.loads(response.read(16 * 1024 * 1024))
                if payload.get("code") != "OK":
                    raise ev.EvaluationError("PUBLIC_API_NON_OK")
                return payload["data"]
        except (OSError, urllib.error.URLError, ValueError):
            # Never echo response/request bodies, credentials or connection strings.
            raise ev.EvaluationError("PUBLIC_API_CALL_FAILED") from None

    def upload(self, kb, path):
        boundary = "v03b" + secrets.token_hex(16)
        data = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{path.name}"\r\n'
                'Content-Type: text/plain\r\n\r\n').encode() + path.read_bytes() + f"\r\n--{boundary}--\r\n".encode()
        return self.call("POST", f"/knowledge-bases/{kb}/documents", raw=data,
                         content_type="multipart/form-data; boundary=" + boundary, timeout=30)


def source_materials(corpus, business, mapping):
    files = [file_descriptor(BASE / entry["path"]) for entry in ev.read_json(BASE / "material-hashes.json")["files"]]
    tool_paths = sorted((ROOT / "backend/src/main/java/com/agentflow/tool").rglob("*QueryTool*.java"))
    tool_files = [file_descriptor(p) for p in tool_paths]
    files.extend(tool_files)
    return {"files": files, "evidenceMapping": mapping,
            "businessFixture": {"version": "payment-business-v1", "hash": ev.content_hash(business)},
            "corpusManifest": {"version": corpus["version"], "hash": ev.content_hash(corpus)},
            "chunking": corpus["chunking"], "embedding": corpus["embedding"], "index": corpus["index"],
            "toolImplementation": {"version": "builtin-readonly-v1", "hash": ev.content_hash(tool_files)},
            "initialization": {"version": "payment-init-v1", "hash": sha((BASE / "initialize.sql").read_bytes()),
                               "runnerPath": "scripts/v03b-real-provider-run.py", "runnerSha256": sha(Path(__file__).read_bytes()),
                               "launcherPath": "scripts/v03b-real-provider-acceptance.sh",
                               "launcherSha256": sha((ROOT / "scripts/v03b-real-provider-acceptance.sh").read_bytes()),
                               "method": "fresh dedicated PG migrations, initialize.sql, ordinary owner HTTP document ingestion"}}


def collect_corpus(api, kb, docs):
    mapping, readbacks = [], []
    for document, definition in docs:
        detail = api.call("GET", "/documents/" + document["id"])
        page = api.call("GET", f'/knowledge-bases/{kb}/documents/{document["id"]}/chunks?page=1&pageSize=20')
        if detail.get("retrievalReadiness") != "READY" or page.get("hasNext") or len(page["items"]) != 1:
            raise ev.EvaluationError("CORPUS_NOT_READY_OR_UNEXPECTED_CHUNKING")
        chunk = page["items"][0]
        chunk_hash = sha(chunk["content"].encode())
        if chunk_hash != chunk.get("contentHash") or chunk["vectorizationStatus"] != "COMPLETED":
            raise ev.EvaluationError("CHUNK_CONTENT_OR_VECTORIZATION_MISMATCH")
        source_bytes = (BASE / definition["path"]).read_bytes()
        # All v1 sources are single-line UTF-8 TXT with one final LF. The current
        # deterministic chunker excludes only outer whitespace for these inputs.
        if sha(source_bytes) != definition["sha256"] or chunk["content"] != source_bytes.decode("utf-8").strip():
            raise ev.EvaluationError("CHUNK_FIXED_SOURCE_IDENTITY_MISMATCH")
        mapping.append({"documentId": detail["id"], "generation": detail["vectorGeneration"],
                        "chunkId": chunk["id"], "evidenceKey": definition["evidenceKey"],
                        "contentHash": chunk_hash, "contentText": chunk["content"],
                        "sourcePath": "eval/payment-diagnosis-v1/" + definition["path"],
                        "sourceHash": definition["sha256"]})
        readbacks.append({"document": detail, "chunks": page["items"]})
    return mapping, readbacks


def main_run(control):
    dataset, corpus = validate_materials()
    expected_business = ev.read_json(BASE / "business-fixture.json")
    if ev.sensitive(source_materials(corpus, expected_business, [])):
        raise ev.EvaluationError("SENSITIVE_FIXED_MATERIALS")
    business = actual_business()
    if business != expected_business:
        raise ev.EvaluationError("INITIAL_BUSINESS_FIXTURE_MISMATCH")
    api = Api(os.environ["EVAL_BASE_URL"])
    username, password = "v03b_" + secrets.token_hex(6), "V03B-" + secrets.token_hex(16) + "!"
    api.call("POST", "/auth/register", {"username": username, "password": password, "displayName": "V0.3-B disposable evaluation"})
    login = api.call("POST", "/auth/login", {"username": username, "password": password})
    api.token = login["accessToken"]
    # Secrets are memory/environment only; no auth payload is stored in any artifact.
    os.environ["EVAL_TOKEN"] = api.token
    kb = api.call("POST", "/knowledge-bases", {"name": "V0.3-B fixed payment corpus", "description": "Disposable engineering baseline",
                  "embeddingProvider": "dashscope", "embeddingModel": "text-embedding-v4", "chunkSize": 800, "chunkOverlap": 120})["id"]
    docs = [(api.upload(kb, BASE / item["path"]), item) for item in corpus["documents"]]
    api.call("POST", f"/knowledge-bases/{kb}/documents/process-pending", {}, timeout=30)
    api.call("POST", f"/knowledge-bases/{kb}/chunks/vectorize-pending", {}, timeout=120)
    mapping, readbacks = collect_corpus(api, kb, docs)
    knowledge = api.call("GET", "/knowledge-bases/" + kb)
    if knowledge["embeddingProfileCode"] != corpus["embedding"]["profileCode"] or knowledge["chunkStrategyVersion"] != corpus["chunking"]["strategy"]:
        raise ev.EvaluationError("KNOWLEDGE_CONFIGURATION_MISMATCH")
    history = (ROOT / "scripts/fixtures/v47-decision-history-instructions.txt").read_text()
    system = ("你是支付诊断助手。用户提供订单号时先调用 order_query 再调用 payment_log_query，orderNo 使用用户给出的同一编号，"
              "两个工具各调用一次；缺少订单号时不要调用任何工具，先 FINISH 后在独立最终答案请求用户补充。"
              "获得需要的结果后 FINISH，独立生成中文答案。使用可用检索材料的原始 [S数字] 标记引用依据。"
              "严格区分演示订单/日志事实、通用资料建议和未知渠道结果。不要猜测参数或精确数值，不承诺退款时效，不声称执行写操作。\n" + history)
    agent = api.call("POST", "/agents", {"name": "V0.3-B real payment baseline", "description": "Fixed 12-case no-retry baseline",
                     "systemPrompt": system, "modelProvider": "openai-compatible", "modelName": os.environ["OPENAI_CHAT_MODEL"],
                     "temperature": 0.1, "topP": 0.8, "maxSteps": 5, "maxToolCalls": 3, "maxTokens": 24000,
                     "timeoutSeconds": int(os.environ["V47_TASK_TIMEOUT_SECONDS"])})["id"]
    api.call("PUT", f"/agents/{agent}/knowledge-bases", {"knowledgeBaseIds": [kb]})
    tools = api.call("GET", "/tools")
    tool_ids = [next(t["id"] for t in tools if t["toolCode"] == code) for code in ["order_query", "payment_log_query"]]
    api.call("PUT", f"/agents/{agent}/tools", {"toolIds": tool_ids})
    version = api.call("POST", f"/agents/{agent}/config-versions", {})
    materials = source_materials(corpus, expected_business, mapping)
    actual = source_materials(corpus, business, mapping)
    actual["index"] = actual_index()
    build = ev.read_json(control / "build-attestation.json")
    if build_attestation(control)["artifactDigest"] != build["artifactDigest"]:
        raise ev.EvaluationError("COMPILED_BUILD_DRIFT")
    rule, rubric = ev.read_json(BASE / "rules.json"), ev.read_json(BASE / "rubric.json")
    suite = {"suiteMode": "REAL_PROVIDER", "agentId": agent, "configVersionId": version["configVersionId"], "configHash": version["configHash"],
             "dataset": {k: dataset[k] for k in ["datasetId", "version", "annotationVersion", "provenance"]}, "trials": 1,
             "cases": dataset["cases"], "ruleSet": {"version": rule["version"], "hash": ev.content_hash(rule), "content": rule},
             "rubric": {"version": rubric["version"], "hash": ev.content_hash(rubric), "content": rubric},
             "metricSchema": {"version": "agent-eval-metrics-v1", "hash": ev.content_hash({"version": "agent-eval-metrics-v1"}),
                              "content": {"version": "agent-eval-metrics-v1"}}, "materials": materials,
             "actualEvidence": {"materials": actual, "build": build, "providerInternalRevisionObservable": False,
                                "materialsObservation": {"source": "DISPOSABLE_DB_AND_TASK_CORPUS_READBACK", "observedAt": ev.now(),
                                                         "verification": "INITIAL_FIXED_SOURCE_ROWS_AND_OWNER_READBACK",
                                                         "runtimeGuardFile": "material-guards.json"}},
             "environment": {"applicationRevision": os.environ["V03B_APPLICATION_REVISION"],
                             "executionSnapshot": {"chatModel": {"model": os.environ["OPENAI_CHAT_MODEL"]}}},
             "budget": {"maxPlannedTasks": 12, "maxTotalTokens": 288000,
                        "observationTimeoutSeconds": int(os.environ["V47_TASK_TIMEOUT_SECONDS"]) + 45,
                        "requestTimeoutSeconds": 15, "pollIntervalSeconds": 2, "maxNetworkChecks": 3}}
    client = ev.HttpClient.from_environment()
    client.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), ev.NoRedirect)
    client.secrets = tuple(v for k, v in os.environ.items() if any(s in k.upper() for s in ["API_KEY", "TOKEN", "PASSWORD", "SECRET"]) and v)
    run_dir = control / "run"
    ev.create_run(suite, run_dir, client)
    ev.atomic_json(run_dir / "initial-material-observation.json", {"business": business, "knowledge": knowledge, "corpus": readbacks, "toolCatalog": tools})
    ev.atomic_json(control / "suite.json", suite)
    guards = []

    def guard(point, case):
        if point != "before_submit":
            return
        live_business = actual_business()
        live_mapping, _ = collect_corpus(api, kb, docs)
        observed_build = build_attestation(control)
        live_tools = api.call("GET", "/tools")
        live_index = actual_index()
        validate_materials()
        same = (live_business == business and live_mapping == mapping and live_tools == tools and live_index == actual["index"]
                and observed_build["artifactDigest"] == build["artifactDigest"])
        guards.append({"at": ev.now(), "caseId": case["caseId"], "same": same,
                       "businessHash": ev.content_hash(live_business), "mappingHash": ev.content_hash(live_mapping),
                       "toolCatalogHash": ev.content_hash(live_tools), "indexHash": ev.content_hash(live_index),
                       "artifactDigest": observed_build["artifactDigest"]})
        ev.atomic_json(run_dir / "material-guards.json", {"checks": guards})
        if not same:
            raise ev.EvaluationError("ENVIRONMENT_DRIFT")

    try:
        result = ev.execute(run_dir, client, hook=guard)
    except ev.EvaluationError as error:
        with ev.RunLock(run_dir):
            ev.Journal(run_dir).append("RUN_STOPPED", reason=str(error))
        result = ev.report(run_dir)
    # Check the final observation too, so mutation during the last task cannot be missed.
    try:
        guard("before_submit", {"caseId": "AFTER_FINAL_OBSERVATION"})
    except ev.EvaluationError:
        with ev.RunLock(run_dir):
            ev.Journal(run_dir).append("RUN_STOPPED", reason="ENVIRONMENT_DRIFT")
    result = ev.report(run_dir)
    # B13: exercise the public CLI subprocesses against the live original tasks.
    before = call_counts()
    commands = [["report", "--run-dir", str(run_dir)]]
    ev.atomic_json(run_dir / "report-repeat.json", result)
    commands.append(["compare", "--left", str(run_dir / "report.json"), "--right", str(run_dir / "report-repeat.json"),
                     "--output", str(run_dir / "comparison.json")])
    manifest = ev.load_manifest(run_dir)
    current = ev.states(manifest, ev.Journal(run_dir))
    terminal = [state["taskId"] for state in current.values() if state["state"] == "TASK_TERMINAL"]
    if terminal:
        commands.append(["episode", "--task-id", terminal[0], "--output", str(run_dir / "episode.json")])
        commands.append(["episode", "--task-id", terminal[0], "--output", str(run_dir / "episode-repeat.json")])
    readonly_results = []
    for command in commands:
        process = subprocess.run([sys.executable, str(ROOT / "scripts/evaluation.py"), *command], capture_output=True, text=True, timeout=60)
        readonly_results.append({"command": [p.replace(str(run_dir), "<run>") for p in command], "exitCode": process.returncode,
                                 "output": ev.sanitize(process.stdout + process.stderr, client.secrets)})
    after = call_counts()
    stable_episode = None
    if (run_dir / "episode.json").exists() and (run_dir / "episode-repeat.json").exists():
        first, second = ev.read_json(run_dir / "episode.json"), ev.read_json(run_dir / "episode-repeat.json")
        stable_episode = first.get("sourceTraceHash") == second.get("sourceTraceHash") and bool(first.get("sourceTraceHash"))
    ev.atomic_json(run_dir / "database-call-counts.json", {"beforeReadOnlyCli": before, "afterReadOnlyCli": after,
                   "zeroNewModelToolOrTaskCalls": before == after, "commands": readonly_results, "stableEpisodeHash": stable_episode,
                   "boundary": "Persisted gateway/ToolRuntime/RAG call counters in production PostgreSQL; CLI subprocesses only read/aggregate."})
    expected_codes = [0, 2] + ([0, 0] if terminal else [])
    readonly_pass = (before == after and bool(terminal) and stable_episode is True
                     and [r["exitCode"] for r in readonly_results] == expected_codes)
    ev.atomic_json(run_dir / "read-only-acceptance.json", {"acceptanceId": "B13", "passed": readonly_pass,
                   "expectedExitCodes": expected_codes, "actualExitCodes": [r["exitCode"] for r in readonly_results],
                   "compareExpected": "NOT_COMPARABLE because required human quality judgments remain missing",
                   "stableEpisodeHash": stable_episode, "zeroNewModelToolOrTaskCalls": before == after})
    print(ev.canonical_json({"stage": "execution-finished", "N_planned": result["N_planned"], "N_terminal": result["N_terminal"],
                            "N_incomplete": result["N_incomplete"], "humanQualityJudgments": "NOT_EVALUATED"}))
    return 0 if result["executionComplete"] and readonly_pass else 2


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--validate-materials", action="store_true")
    parser.add_argument("--attest-build", action="store_true")
    args = parser.parse_args()
    try:
        if args.validate_materials:
            validate_materials()
            print("V0.3-B fixed 12-case materials verified; no provider calls")
            return 0
        control = Path(os.environ["V03B_CONTROL_DIR"])
        if args.attest_build:
            ev.atomic_json(control / "build-attestation.json", build_attestation(control))
            return 0
        return main_run(control)
    except ev.EvaluationError as error:
        print("V0.3-B operation stopped: " + str(error), file=sys.stderr)
        return 1
    except (KeyError, OSError, ValueError, subprocess.SubprocessError):
        print("V0.3-B operation stopped: LOCAL_SETUP_OR_EVIDENCE_INVALID", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
