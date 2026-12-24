"""Offline V0.3-B metrics, immutable human revisions and conservative comparisons.

No HTTP client, execution engine or model gateway is imported by this module.
"""
from __future__ import annotations

import collections
import copy
import datetime as dt
from decimal import Decimal
import hashlib
from pathlib import Path
import re

VERSION = "agent-eval-metrics-v1"
DIMENSIONS = ("factualCorrectness", "evidenceSupport", "recommendationReasonableness", "uncertaintyExpression")
FINAL = {"TASK_TERMINAL", "ADMISSION_REJECTED"}
LIMITATIONS = [
    "Small fixed engineering dataset; no industry benchmark or generalization claim.",
    "Single-run observations do not establish stable improvement, causality or statistical significance.",
    "Remote provider internal model revisions may be unobservable; alias and returned model are retained.",
    "Human judgments are supplied records; the CLI does not infer reviewer identity or perform an LLM judgment.",
]


def metric(value=None, status="NOT_EVALUATED", reason="EVIDENCE_MISSING", evidence=(), source="DETERMINISTIC_RULE"):
    return {"metricVersion": VERSION, "value": value, "status": status, "reason": reason,
            "evidenceRefs": list(evidence), "judgmentSource": source}


def verdict(passed, reason, evidence=(), source="DETERMINISTIC_RULE"):
    return metric(1 if passed else 0, "PASS" if passed else "FAIL", reason, evidence, source)


def combine(items, reason="ALL_REQUIRED_CHECKS"):
    if any(x["status"] == "FAIL" for x in items):
        return verdict(False, reason)
    if not items or any(x["status"] == "NOT_EVALUATED" for x in items):
        return metric(reason="REQUIRED_CHECK_UNASSESSED")
    if all(x["status"] == "NOT_APPLICABLE" for x in items):
        return metric(status="NOT_APPLICABLE", reason="RUBRIC_NOT_APPLICABLE")
    return verdict(True, reason)


def calls(trace, field):
    return [call for step in sorted(trace.get("steps", []), key=lambda s: s.get("stepIndex", 0))
            for call in step.get(field, [])]


def sha_text(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def bare_hash(value):
    return value.removeprefix("sha256:") if isinstance(value, str) else None


def material_checks(materials):
    """Validate portable bytes and stable identities. A generation number alone is insufficient."""
    reasons = []
    if not isinstance(materials, dict):
        return ["MATERIAL_EVIDENCE_MISSING"]
    files = materials.get("files")
    if not isinstance(files, list) or not files:
        reasons.append("PORTABLE_MATERIAL_BYTES_MISSING")
    else:
        names = set()
        for item in files:
            name = item.get("path")
            text = item.get("contentText", item.get("bytesText"))
            claimed = bare_hash(item.get("sha256", item.get("hash")))
            if (not isinstance(name, str) or Path(name).is_absolute() or ".." in Path(name).parts
                    or name in names or not isinstance(text, str) or sha_text(text) != claimed):
                reasons.append("MATERIAL_FILE_UNVERIFIABLE")
            names.add(name)
    for name in ("businessFixture", "corpusManifest", "chunking", "embedding", "index", "toolImplementation", "initialization"):
        if not materials.get(name):
            reasons.append("MATERIAL_COMPONENT_MISSING:" + name)
    mapping = materials.get("evidenceMapping")
    if not isinstance(mapping, list) or not mapping:
        reasons.append("EVIDENCE_MAPPING_MISSING")
    else:
        physical = set()
        for item in mapping:
            key = (str(item.get("documentId")), str(item.get("generation")), str(item.get("chunkId")))
            if (any(v in ("None", "") for v in key) or not item.get("evidenceKey")
                    or not re.fullmatch(r"[0-9a-f]{64}", bare_hash(item.get("contentHash")) or "") or key in physical):
                reasons.append("EVIDENCE_MAPPING_INVALID")
            physical.add(key)
    return sorted(set(reasons))


def hit_mapping(hit, materials):
    key = (str(hit.get("documentIdSnapshot")), str(hit.get("vectorGeneration")), str(hit.get("chunkIdSnapshot")))
    entries = [m for m in (materials or {}).get("evidenceMapping", [])
               if (str(m.get("documentId")), str(m.get("generation")), str(m.get("chunkId"))) == key]
    if len(entries) != 1:
        return None
    item = entries[0]
    if not isinstance(hit.get("contentSnapshot"), str) or sha_text(hit["contentSnapshot"]) != bare_hash(item.get("contentHash")):
        return None
    return item["evidenceKey"]


def trace_problems(trace):
    reasons = []
    if not isinstance(trace, dict) or not isinstance(trace.get("steps"), list) or not isinstance(trace.get("events"), list):
        return ["TRACE_COLLECTIONS_MISSING"]
    if trace.get("truncated") or trace.get("hasMore"):
        reasons.append("TRACE_TRUNCATED")
    indices = [step.get("stepIndex") for step in trace["steps"]]
    if indices != list(range(len(indices))):
        reasons.append("TRACE_STEP_SEQUENCE_INCOMPLETE")
    for step in trace["steps"]:
        if any(not isinstance(step.get(key), list) for key in ("llmCalls", "ragRetrievals", "toolCalls")):
            reasons.append("TRACE_CALL_COLLECTION_MISSING")
        required = {"PRE_RETRIEVAL": "ragRetrievals", "LLM_DECISION": "llmCalls", "LLM_DECISION_REPAIR": "llmCalls", "LLM_FINAL_GENERATION": "llmCalls", "TOOL_CALL": "toolCalls"}.get(step.get("stepType"))
        if step.get("status") == "SUCCESS" and required and not step.get(required):
            reasons.append("TRACE_SUCCESS_STEP_CALL_MISSING")
        for query in step.get("ragRetrievals", []):
            if not isinstance(query.get("hits"), list) or query.get("validHitCount") != len(query.get("hits", [])):
                reasons.append("TRACE_HITS_INCOMPLETE")
    task = trace.get("task", {})
    llm = calls(trace, "llmCalls")
    if task.get("status") == "COMPLETED" and not any(c.get("callType") == "FINAL_GENERATION" and c.get("status") == "SUCCESS" for c in llm):
        reasons.append("TRACE_FINAL_GENERATION_MISSING")
    if isinstance(task.get("decisionTurnsUsed"), int) and sum(c.get("callType") == "DECISION" for c in llm) < task["decisionTurnsUsed"]:
        reasons.append("TRACE_DECISION_CALLS_MISSING")
    if isinstance(task.get("toolCallsUsed"), int) and len(calls(trace, "toolCalls")) < task["toolCallsUsed"]:
        reasons.append("TRACE_TOOL_CALLS_MISSING")
    if (task.get("recovery") or {}).get("recordCompleteness") not in (None, "COMPLETE"):
        reasons.append("RECOVERY_RECORDS_INCOMPLETE")
    last = task.get("lastEventSequence")
    sequences = [e.get("sequenceNo") for e in trace["events"]]
    if not isinstance(last, int) or sequences != list(range(1, last + 1)):
        reasons.append("TRACE_EVENT_SEQUENCE_INCOMPLETE")
    return sorted(set(reasons))


def relevance_for(case):
    relevance = case.get("relevance") or {}
    keys = relevance.get("evidenceKeys")
    k = relevance.get("k")
    eligible = (relevance.get("reviewStatus") == "REVIEWED" and isinstance(keys, list) and bool(keys)
                and all(isinstance(x, str) and x for x in keys)
                and isinstance(k, int) and not isinstance(k, bool) and k > 0)
    return relevance, eligible


def retrieval_metrics(case, row, trace, materials):
    annotation, eligible = relevance_for(case)
    result = {"eligible": eligible, "k": annotation.get("k"), "relevantEvidenceKeys": annotation.get("evidenceKeys"),
              "executionFailed": False, "hitAtK": metric(reason="RELEVANCE_NOT_REVIEWED"), "mrrAtK": metric(reason="RELEVANCE_NOT_REVIEWED")}
    if not eligible:
        return result
    if row["state"] != "TASK_TERMINAL" or not trace or trace_problems(trace):
        reason = "TASK_OR_TERMINAL_TRACE_MISSING"
    else:
        retrievals = calls(trace, "ragRetrievals")
        if not retrievals:
            reason = "RETRIEVAL_NOT_ENTERED"
        elif len(retrievals) != 1:
            reason = "MULTIPLE_RETRIEVALS_UNSUPPORTED"
        else:
            query = retrievals[0]
            ref = ["ragRetrieval:" + str(query.get("id"))]
            if query.get("topK") != annotation["k"]:
                result["hitAtK"] = metric(reason="RETRIEVAL_K_MISMATCH_OR_MISSING")
                result["mrrAtK"] = metric(reason="RETRIEVAL_K_MISMATCH_OR_MISSING")
                return result
            if query.get("status") in ("FAILED", "TIMED_OUT", "CANCELLED"):
                result.update(executionFailed=True, hitAtK=metric(0, "FAIL", "RETRIEVAL_EXECUTION_FAILED", ref),
                              mrrAtK=metric(0, "FAIL", "RETRIEVAL_EXECUTION_FAILED", ref))
                return result
            if query.get("status") != "SUCCESS":
                reason = "RETRIEVAL_STATUS_UNCONFIRMED"
            else:
                hits = sorted(query.get("hits", []), key=lambda h: h.get("rankNo", 0))
                ranks = [h.get("rankNo") for h in hits]
                if (query.get("validHitCount") != len(hits) or ranks != list(range(1, len(hits) + 1))):
                    reason = "RETRIEVAL_HITS_INCOMPLETE_OR_RANK_INVALID"
                else:
                    mapped = [hit_mapping(hit, materials) for hit in hits]
                    if any(key is None for key in mapped):
                        reason = "EVIDENCE_MAPPING_OR_CONTENT_MISSING"
                    else:
                        rank = next((i for i, key in enumerate(mapped[:annotation["k"]], 1)
                                     if key in annotation["evidenceKeys"]), None)
                        result.update(hitAtK=metric(1 if rank else 0, "PASS" if rank else "FAIL", "VALID_HITS_AT_K", ref),
                                      mrrAtK=metric(Decimal(1) / rank if rank else 0, "PASS" if rank else "FAIL", "FIRST_RELEVANT_RANK_AT_K", ref))
                        return result
    result["hitAtK"] = metric(reason=reason)
    result["mrrAtK"] = metric(reason=reason)
    return result


def execution_metrics(case, row, task, trace, judgment):
    expected = case.get("expected") or {}
    refs = ["task:" + str(row.get("taskId"))] if row.get("taskId") else []
    result = {}
    expected_admission = expected.get("expectedAdmissionError", case.get("expectedAdmissionError"))
    if expected_admission:
        code = expected_admission.get("code") if isinstance(expected_admission, dict) else expected_admission
        result["taskOutcome"] = (verdict(row.get("admissionError", {}).get("code") == code, "EXPECTED_ADMISSION", refs)
                                 if row["state"] in FINAL else metric(reason="COORDINATION_INCOMPLETE"))
    elif expected.get("taskStatus"):
        result["taskOutcome"] = (verdict(task.get("status") == expected["taskStatus"]
                                         and (not expected.get("terminationReason") or task.get("terminationReason") == expected["terminationReason"])
                                         and (not expected.get("errorCode") or task.get("errorCode") == expected["errorCode"]),
                                         "EXPECTED_TASK_OUTCOME", refs)
                                 if row["state"] == "TASK_TERMINAL" else verdict(False, "UNEXPECTED_ADMISSION")
                                 if row["state"] == "ADMISSION_REJECTED" else metric(reason="COORDINATION_INCOMPLETE"))
    else:
        result["taskOutcome"] = metric(reason="EXPECTED_OUTCOME_UNDECLARED")
    if trace_problems(trace):
        trace = {}
    tools = expected.get("tools")
    if tools is not None:
        if not trace:
            result["toolSet"] = metric(status="NOT_APPLICABLE", reason="EXPECTED_ADMISSION_HAS_NO_TASK") if expected_admission and row["state"] == "ADMISSION_REJECTED" else metric(reason="TOOL_TRACE_MISSING")
        else:
            # A persisted ToolRuntime call is execution evidence. A CALL_TOOL model decision is not.
            tool_calls = calls(trace, "toolCalls")
            actual = [call.get("toolCode") for call in tool_calls if call.get("status") in ("SUCCESS", "FAILED")]
            names = tools.get("names", [])
            correct = set(names) <= set(actual) if tools.get("mode", "EXACT") == "SUBSET" else set(names) == set(actual)
            result["toolSet"] = (metric(reason="TOOL_EXECUTION_UNCONFIRMED") if any(call.get("status") not in ("SUCCESS", "FAILED", "REJECTED") for call in tool_calls)
                                 else verdict(correct, "PERSISTED_HANDLER_CALL_SET_EXCLUDES_REJECTED", refs))
            if "order" in tools:
                result["toolOrder"] = verdict(actual == tools["order"], "PERSISTED_STEP_CALL_ORDER", refs)
    if "answerRequired" in expected:
        answer_present = isinstance(task.get("finalAnswer"), str) and bool(task["finalAnswer"].strip())
        result["answerAvailability"] = (verdict(answer_present == expected["answerRequired"],
                                               "ANSWER_PRESENCE_MATCH" if answer_present == expected["answerRequired"] else "MISSING_REQUIRED_ANSWER" if expected["answerRequired"] else "UNEXPECTED_ANSWER", refs)
                                        if row["state"] in FINAL else metric(reason="COORDINATION_INCOMPLETE"))
    citations = task.get("citations")
    if trace:
        allowed = {hit.get("citationId") for query in calls(trace, "ragRetrievals") for hit in query.get("hits", [])}
        if isinstance(citations, list):
            used = [item.get("citationId") if isinstance(item, dict) else item for item in citations]
            answer = task.get("finalAnswer") or ""
            markers = re.findall(r"\[+[SC][^\]]*(?:]+|$)", answer)
            body_ids = re.findall(r"\[(S\d+)]", answer)
            valid = (all(isinstance(x, str) and x in allowed for x in used)
                     and all(re.fullmatch(r"\[S\d+]", marker) for marker in markers)
                     and set(body_ids) == set(used) and all(x in allowed for x in body_ids))
            if expected.get("citationsRequired"):
                valid = valid and bool(used)
            result["citationWhitelist"] = verdict(valid, "CITATION_IDS_ONLY_NOT_SEMANTIC_SUPPORT", refs)
        else:
            result["citationWhitelist"] = metric(reason="CITATION_EVIDENCE_MISSING")
    elif expected_admission and row["state"] == "ADMISSION_REJECTED":
        result["citationWhitelist"] = metric(status="NOT_APPLICABLE", reason="EXPECTED_ADMISSION_HAS_NO_TASK")
    elif expected.get("citationsRequired"):
        result["citationWhitelist"] = metric(reason="CITATION_TRACE_INCOMPLETE")
    if expected.get("requiredBehavior"):
        item = (judgment or {}).get("behavior")
        result["requiredBehavior"] = (metric(1 if item["status"] == "PASS" else 0, item["status"], item["reason"], refs, "HUMAN")
                                     if item else metric(reason="BEHAVIOR_REQUIRES_HUMAN_JUDGMENT", source="HUMAN"))
    required = [v for k, v in result.items() if k != "citationWhitelist" or expected.get("citationsRequired")]
    result["expectedBehavior"] = combine(required)
    return result


def quality_metrics(case, row, task, judgment):
    expected = case.get("expected") or {}
    applicable = (case.get("quality") or {}).get("applicable", expected.get("qualityApplicable"))
    result = {"applicable": applicable, "dimensions": {}}
    if applicable is False:
        result["overall"] = metric(status="NOT_APPLICABLE", reason="CASE_RUBRIC_NOT_APPLICABLE")
        return result
    if applicable is not True:
        result["overall"] = metric(reason="QUALITY_APPLICABILITY_UNDECLARED")
        return result
    for name in DIMENSIONS:
        item = (judgment or {}).get("dimensions", {}).get(name)
        result["dimensions"][name] = (metric(1 if item["status"] == "PASS" else 0, item["status"], item["reason"],
                                               ["judgment:" + judgment["recordHash"]], "HUMAN")
                                      if item else metric(reason="HUMAN_JUDGMENT_MISSING", source="HUMAN"))
    result["overall"] = combine(list(result["dimensions"].values()), "ALL_FOUR_HUMAN_DIMENSIONS")
    if row["state"] in FINAL and expected.get("answerRequired") and not task.get("finalAnswer"):
        result["overall"] = verdict(False, "MISSING_REQUIRED_ANSWER")
    return result


def usage_metrics(task, trace):
    result = {key: task.get(key) for key in ("inputTokens", "outputTokens", "totalTokens", "tokenUsageQuality")}
    recovery = task.get("recovery") or {}
    interrupted = bool(recovery) or task.get("terminationReason") == "RESTART_INTERRUPTED"
    observed = calls(trace, "llmCalls") + calls(trace, "ragRetrievals") + calls(trace, "toolCalls")
    latencies = [c.get("latencyMs") for c in observed if isinstance(c.get("latencyMs"), (int, Decimal))]
    result.update(observedCallCount=len(observed), observedCallLatencyMs=sum(latencies) if latencies else None,
                  observedLatencyCoverage={"known": len(latencies), "calls": len(observed)},
                  executionLatencyMs=None, executionLatencyReason="RECOVERY_INCLUDES_DOWNTIME" if interrupted else "WALL_CLOCK_IS_NOT_CALL_LATENCY",
                  recovery=recovery or None)
    return result


def load_judgments(E, directory, manifest):
    path = directory / "judgments.jsonl"
    if not path.exists():
        return []
    if path.is_symlink():
        raise E.EvaluationError("SYMLINK_NOT_ALLOWED")
    data = path.read_bytes()
    if data and not data.endswith(b"\n"):
        raise E.EvaluationError("JUDGMENT_LOG_INCOMPLETE")
    records = []
    for raw in data.splitlines():
        row = E.loads(raw)
        if (row.get("revision") != len(records) + 1 or row.get("manifestHash") != manifest["manifestHash"]
                or row.get("previousHash") != (records[-1]["recordHash"] if records else None)
                or row.get("recordHash") != E.content_hash({k: v for k, v in row.items() if k != "recordHash"})):
            raise E.EvaluationError("JUDGMENT_LOG_CORRUPT")
        records.append(row)
    return records


def append_judgment(E, run_dir, supplied):
    directory = Path(run_dir)
    with E.RunLock(directory):
        manifest = E.load_manifest(directory)
        if E.sensitive(supplied) or not isinstance(supplied, dict):
            raise E.EvaluationError("INVALID_OR_SENSITIVE_JUDGMENT")
        current = E.states(manifest, E.Journal(directory))
        cid = supplied.get("caseExecutionId")
        if cid not in current or current[cid]["state"] not in FINAL:
            raise E.EvaluationError("JUDGMENT_CASE_NOT_TERMINAL")
        if supplied.get("taskId") != current[cid].get("taskId"):
            raise E.EvaluationError("JUDGMENT_TASK_MISMATCH")
        rubric = supplied.get("rubric")
        if not isinstance(rubric, dict) or not rubric.get("version") or not rubric.get("hash"):
            raise E.EvaluationError("JUDGMENT_RUBRIC_IDENTITY_REQUIRED")
        for field in ("reviewerId", "judgedAt", "reason"):
            if not isinstance(supplied.get(field), str) or not supplied[field].strip():
                raise E.EvaluationError("JUDGMENT_PROVENANCE_REQUIRED")
        try:
            judged = dt.datetime.fromisoformat(supplied["judgedAt"].replace("Z", "+00:00"))
            if judged.tzinfo is None or judged.utcoffset() is None:
                raise ValueError()
        except ValueError:
            raise E.EvaluationError("JUDGMENT_TIME_INVALID") from None
        dimensions = supplied.get("dimensions", {})
        if not isinstance(dimensions, dict) or set(dimensions) - set(DIMENSIONS):
            raise E.EvaluationError("JUDGMENT_DIMENSION_INVALID")
        for item in list(dimensions.values()) + ([supplied["behavior"]] if "behavior" in supplied else []):
            if not isinstance(item, dict) or item.get("status") not in ("PASS", "FAIL") or not item.get("reason"):
                raise E.EvaluationError("JUDGMENT_CONCLUSION_INVALID")
        records = load_judgments(E, directory, manifest)
        prior = [r for r in records if r["caseExecutionId"] == cid]
        expected_previous = prior[-1]["recordHash"] if prior else None
        if supplied.get("supersedes") != expected_previous:
            raise E.EvaluationError("JUDGMENT_SUPERSEDES_REQUIRED")
        row = {"schemaVersion": "agent-eval-judgment-v1", "revision": len(records) + 1,
               "manifestHash": manifest["manifestHash"], "previousHash": records[-1]["recordHash"] if records else None,
               **{key: supplied.get(key) for key in ("caseExecutionId", "taskId", "rubric", "reviewerId", "judgedAt", "reason", "dimensions", "behavior", "supersedes")}}
        if row["behavior"] is None:
            del row["behavior"]
        row["dimensions"] = dimensions
        row["recordHash"] = E.content_hash(row)
        path = directory / "judgments.jsonl"
        if path.is_symlink():
            raise E.EvaluationError("SYMLINK_NOT_ALLOWED")
        import os
        fd = os.open(path, os.O_CREAT | os.O_APPEND | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "ab") as out:
            out.write((E.canonical_json(row) + "\n").encode())
            out.flush()
            os.fsync(out.fileno())
        E.fsync_directory(directory)
        return row


def aggregate(rows):
    n = len(rows)
    behavior = [r["metrics"]["execution"]["expectedBehavior"] for r in rows]
    quality = [r["metrics"]["quality"] for r in rows]
    applicable = [q for q in quality if q["applicable"] is True]
    scored = [q for q in applicable if q["overall"]["status"] in ("PASS", "FAIL")]
    eligible = [r["metrics"]["retrieval"] for r in rows if r["metrics"]["retrieval"]["eligible"]]
    retrieved = [r for r in eligible if r["hitAtK"]["value"] is not None]
    exact_usage = [r["metrics"]["usage"] for r in rows if r["metrics"]["usage"].get("tokenUsageQuality") == "EXACT"
                   and isinstance(r["metrics"]["usage"].get("totalTokens"), int)
                   and not r["metrics"]["usage"].get("recovery")]
    known_usage = [r["metrics"]["usage"] for r in rows if isinstance(r["metrics"]["usage"].get("totalTokens"), int)]
    b_scored = sum(m["status"] in ("PASS", "FAIL") for m in behavior)
    ratio = lambda a, b: Decimal(a) / b if b else None
    return {"completedTaskRate": ratio(sum(r.get("taskStatus") == "COMPLETED" for r in rows), n),
            "expectedBehaviorPassRate": ratio(sum(m["status"] == "PASS" for m in behavior), n),
            "expectedBehaviorCoverage": ratio(b_scored, n), "N_behaviorScored": b_scored,
            "qualityPassRate": ratio(sum(q["overall"]["status"] == "PASS" for q in scored), len(scored)),
            "qualityCoverage": ratio(len(scored), len(applicable)), "N_qualityApplicable": len(applicable),
            "N_qualityScored": len(scored), "N_qualityNotEvaluated": len(applicable) - len(scored),
            "N_qualityHumanComplete": sum(all(q["dimensions"].get(d, {}).get("status") in ("PASS", "FAIL") for d in DIMENSIONS) for q in applicable),
            "N_qualityApplicabilityUnknown": sum(q["applicable"] is None for q in quality),
            "N_relevanceAnnotated": len(eligible), "N_retrievalScored": len(retrieved),
            "N_retrievalFailed": sum(r["executionFailed"] for r in eligible), "N_retrievalNotEvaluated": len(eligible) - len(retrieved),
            "hitAtK": sum((r["hitAtK"]["value"] for r in retrieved), Decimal(0)) / len(retrieved) if retrieved else None,
            "mrrAtK": sum((r["mrrAtK"]["value"] for r in retrieved), Decimal(0)) / len(retrieved) if retrieved else None,
            "usage": {"N_exact": len(exact_usage), "N_knownPartialOrEstimated": len(known_usage) - len(exact_usage),
                      "N_missing": n - len(known_usage), "exactCoverage": ratio(len(exact_usage), n),
                      "knownObservedTotalTokens": sum(u["totalTokens"] for u in known_usage) if known_usage else None,
                      "exactTotalTokens": sum(u["totalTokens"] for u in exact_usage) if exact_usage else None,
                      "exactCostComparisonAvailable": len(exact_usage) == n and bool(n)}}


def enrich_report(E, directory, manifest, result, evidence_by_case):
    if manifest["judgment"]["metricSchema"].get("version") != VERSION:
        raise E.EvaluationError("METRIC_SCHEMA_VERSION_UNSUPPORTED")
    records = load_judgments(E, directory, manifest)
    selected_rubric = manifest["judgment"].get("rubric")
    if records:
        selected_rubric = records[-1]["rubric"]
    latest = {}
    for row in records:
        latest[row["caseExecutionId"]] = row
    materials = (manifest.get("actualEvidence") or {}).get("materials") or manifest.get("materials")
    for case, row in zip(manifest["cases"], result["cases"]):
        evidence = evidence_by_case.get(case["caseExecutionId"], {})
        task, trace = evidence.get("task", {}), evidence.get("trace", {})
        judgment = latest.get(case["caseExecutionId"])
        if judgment and judgment["rubric"] != selected_rubric:
            judgment = None
        row["metrics"] = {"execution": execution_metrics(case, row, task, trace, judgment),
                          "retrieval": retrieval_metrics(case, row, trace, materials),
                          "quality": quality_metrics(case, row, task, judgment), "usage": usage_metrics(task, trace)}
        row["judgmentRef"] = {"revision": judgment["revision"], "hash": judgment["recordHash"]} if judgment else None
        row["actualEvidence"] = evidence
    summary = aggregate(result["cases"])
    result.update(schemaVersion="agent-eval-report-v2", metricSchemaVersion=VERSION, metricImplementationHash=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), manifest=manifest,
                  metrics=summary, N_scored=summary["N_qualityScored"],
                  qualityEvaluation="COMPLETE" if summary["N_qualityScored"] == summary["N_qualityApplicable"] and summary["N_qualityHumanComplete"] == summary["N_qualityApplicable"] and not summary["N_qualityApplicabilityUnknown"] else "NOT_EVALUATED" if not summary["N_qualityScored"] else "PARTIAL",
                  judgmentRevision=len(records), judgmentHash=records[-1]["recordHash"] if records else None,
                  judgments=records, effectiveRubric=selected_rubric, limitations=LIMITATIONS,
                  conclusion="DESCRIPTIVE_BASELINE_ONLY_NO_IMPROVEMENT_CLAIM")
    guard_path = directory / "material-guards.json"
    if guard_path.exists():
        result["materialGuards"] = E.read_json(guard_path)
        result["materialGuardsHash"] = E.content_hash(result["materialGuards"])
    result["reportHash"] = E.content_hash(result)
    archive = directory / "reports"
    archive.mkdir(mode=0o700, exist_ok=True)
    if archive.is_symlink():
        raise E.EvaluationError("SYMLINK_NOT_ALLOWED")
    path = archive / (result["reportHash"] + ".json")
    if path.exists():
        if E.read_json(path) != result:
            raise E.EvaluationError("REPORT_ARCHIVE_MISMATCH")
    else:
        E.atomic_json(path, result)
    return result


def flatten(value, path=""):
    if isinstance(value, dict):
        if not value:
            return {path: {}}
        result = {}
        for key, item in value.items():
            result.update(flatten(item, path + "." + key if path else key))
        return result
    if isinstance(value, list):
        if not value:
            return {path: []}
        result = {}
        for i, item in enumerate(value):
            result.update(flatten(item, path + "." + str(i)))
        return result
    return {path: value}


def _comparable_projection(E, report):
    manifest = report.get("manifest") or {}
    missing = []
    if report.get("metricImplementationHash") != hashlib.sha256(Path(__file__).read_bytes()).hexdigest():
        missing.append("METRIC_IMPLEMENTATION_IDENTITY_MISSING_OR_CHANGED")
    if report.get("schemaVersion") != "agent-eval-report-v2":
        return {}, ["B_REPORT_REQUIRED"]
    if report.get("reportHash") != E.content_hash({k: v for k, v in report.items() if k != "reportHash"}):
        missing.append("REPORT_HASH_INVALID")
    if manifest.get("manifestHash") != E.content_hash({k: v for k, v in manifest.items() if k != "manifestHash"}):
        missing.append("MANIFEST_HASH_INVALID")
    expected_ids = [c["caseExecutionId"] for c in manifest.get("cases", [])]
    rows = report.get("cases", [])
    if (len(set(expected_ids)) != len(expected_ids) or [r.get("caseExecutionId") for r in rows] != expected_ids
            or report.get("N_planned") != len(expected_ids) or manifest.get("plannedTaskCount") != len(expected_ids)):
        missing.append("PLAN_RECONCILIATION_FAILED")
    if not report.get("executionComplete") or any(r.get("state") not in FINAL for r in rows):
        missing.append("PLAN_INCOMPLETE")
    counts = report.get("metrics", {})
    for a, b in (("N_behaviorScored", "N_planned"), ("N_qualityScored", "N_qualityApplicable"), ("N_retrievalScored", "N_relevanceAnnotated")):
        wanted = report.get(b) if b == "N_planned" else counts.get(b)
        if counts.get(a) != wanted or wanted is None:
            missing.append("COVERAGE_INCOMPLETE:" + a)
    if aggregate(rows) != counts:
        missing.append("METRIC_AGGREGATE_MISMATCH")
    if report.get("stopReasons"):
        missing.append("RUN_STOP_REASONS_PRESENT")
    if counts.get("N_qualityHumanComplete") != counts.get("N_qualityApplicable"):
        missing.append("FOUR_DIMENSION_HUMAN_COVERAGE_INCOMPLETE")
    if counts.get("N_qualityApplicabilityUnknown"):
        missing.append("QUALITY_APPLICABILITY_UNKNOWN")
    # Derive per-case metrics again from the bound evidence and append-only judgments.
    latest = {}
    records = report.get("judgments", [])
    previous_hash = None
    for i, record in enumerate(records, 1):
        if (record.get("revision") != i or record.get("previousHash") != previous_hash
                or record.get("manifestHash") != manifest.get("manifestHash")
                or record.get("recordHash") != E.content_hash({k: v for k, v in record.items() if k != "recordHash"})):
            missing.append("JUDGMENT_CHAIN_INVALID")
        previous_hash = record.get("recordHash")
        latest[record.get("caseExecutionId")] = record
    if report.get("judgmentRevision") != len(records) or report.get("judgmentHash") != previous_hash:
        missing.append("JUDGMENT_REVISION_MISMATCH")
    scoring_materials = (manifest.get("actualEvidence") or {}).get("materials") or manifest.get("materials")
    if len(rows) == len(manifest.get("cases", [])):
        for case, row in zip(manifest["cases"], rows):
            evidence = row.get("actualEvidence") or {}
            task, trace = evidence.get("task", {}), evidence.get("trace", {})
            judgment = latest.get(case["caseExecutionId"])
            if judgment and judgment["rubric"] != report.get("effectiveRubric"):
                judgment = None
            derived = {"execution": execution_metrics(case, row, task, trace, judgment),
                       "retrieval": retrieval_metrics(case, row, trace, scoring_materials),
                       "quality": quality_metrics(case, row, task, judgment), "usage": usage_metrics(task, trace)}
            if derived != row.get("metrics"):
                missing.append("CASE_METRIC_EVIDENCE_MISMATCH")
            expected_ref = {"revision": judgment["revision"], "hash": judgment["recordHash"]} if judgment else None
            if row.get("judgmentRef") != expected_ref:
                missing.append("CASE_JUDGMENT_REVISION_MISMATCH")
    actual = manifest.get("actualEvidence") or {}
    materials = actual.get("materials")
    observation = actual.get("materialsObservation") or {}
    guards = report.get("materialGuards") or {}
    checks = guards.get("checks", [])
    if (observation.get("source") != "DISPOSABLE_DB_AND_TASK_CORPUS_READBACK"
            or not observation.get("observedAt")
            or report.get("materialGuardsHash") != E.content_hash(guards)
            or [check.get("caseId") for check in checks] != [c["caseId"] for c in manifest.get("cases", [])] + ["AFTER_FINAL_OBSERVATION"]
            or any(check.get("same") is not True for check in checks)):
        missing.append("OBSERVED_MATERIAL_GUARD_EVIDENCE_MISSING")
    guard_fields = ("businessHash", "mappingHash", "toolCatalogHash", "artifactDigest", "indexHash")
    if checks and any(not all(c.get(k) for k in guard_fields) or any(c.get(k) != checks[0].get(k) for k in guard_fields) for c in checks):
        missing.append("OBSERVED_MATERIAL_GUARD_DRIFT")
    if checks and materials:
        if any(c.get("businessHash") != materials.get("businessFixture", {}).get("hash")
               or c.get("mappingHash") != E.content_hash(materials.get("evidenceMapping"))
               or c.get("artifactDigest") != (actual.get("build") or {}).get("artifactDigest")
               or c.get("indexHash") != E.content_hash(materials.get("index")) for c in checks):
            missing.append("MATERIAL_GUARD_SOURCE_LINK_MISMATCH")
    missing.extend(material_checks(materials))
    # Expected bytes are useful assertions, but actual fixture/corpus acquisition is separately required.
    if materials and manifest.get("materials") and E.canonical_json(materials) != E.canonical_json(manifest["materials"]):
        missing.append("EXPECTED_ACTUAL_MATERIAL_DRIFT")
    build = actual.get("build") or {}
    if not (build.get("source") == "RUNNER_BUILD_ATTESTATION" and isinstance(build.get("dirty"), bool)
            and re.fullmatch(r"[0-9a-f]{40}", build.get("gitSha", ""))
            and re.fullmatch(r"sha256:[0-9a-f]{64}", build.get("artifactDigest", ""))):
        missing.append("STRICT_SERVER_BUILD_EVIDENCE_MISSING")
    entries = build.get("artifactEntries")
    valid_entries = isinstance(entries, list) and bool(entries)
    paths = []
    if valid_entries:
        for entry in entries:
            if not isinstance(entry, dict):
                valid_entries = False
                break
            path = entry.get("path")
            if (not isinstance(path, str) or not path or "\\" in path or Path(path).is_absolute()
                    or any(part in ("", ".", "..") for part in path.split("/"))
                    or not re.fullmatch(r"[0-9a-f]{64}", entry.get("sha256", ""))):
                valid_entries = False
                break
            paths.append(path)
    if (not valid_entries or len(set(paths)) != len(paths)
            or "classes/com/agentflow/AgentFlowApplication.class" not in paths
            or not isinstance(build.get("compiledFiles"), int) or isinstance(build.get("compiledFiles"), bool)
            or build.get("compiledFiles") != len(paths)
            or build.get("artifactDigest") != "sha256:" + E.content_hash(entries)):
        missing.append("COMPILED_BUILD_MANIFEST_UNVERIFIABLE")
    identities = []
    for row in rows:
        if row.get("environmentDrift"):
            missing.append("ENVIRONMENT_DRIFT")
        if row.get("state") == "ADMISSION_REJECTED":
            continue
        evidence = row.get("actualEvidence") or {}
        if E.content_hash(evidence) != row.get("artifactHash"):
            missing.append("TASK_TRACE_ARTIFACT_HASH_MISMATCH")
        task, trace = evidence.get("task") or {}, evidence.get("trace") or {}
        if task != trace.get("task"):
            missing.append("TASK_TRACE_NOT_CONVERGED")
        missing.extend(trace_problems(trace))
        snapshot = copy.deepcopy(trace.get("executionSnapshot"))
        if not isinstance(snapshot, dict) or any(key not in snapshot for key in ("agent", "runtime", "chatModel", "retrieval", "tools", "executionSettings")):
            missing.append("ACTUAL_CONFIGURATION_INCOMPLETE")
            continue
        if build.get("applicationRevision") != snapshot["runtime"].get("applicationRevision"):
            missing.append("BUILD_TASK_REVISION_MISMATCH")
        configuration = task.get("configuration") or {}
        if not configuration.get("effectiveConfigHash"):
            missing.append("EFFECTIVE_CONFIG_HASH_MISSING")
        effective = copy.deepcopy(snapshot)
        effective.pop("conversationContext", None)
        effective["agent"].pop("agentId", None)
        effective["agent"].pop("status", None)
        effective["executionSettings"].pop("sources", None)
        for tool in effective["tools"]:
            tool.pop("inputSchemaHash", None)
        if configuration.get("effectiveConfigHash") != E.content_hash(effective):
            missing.append("EFFECTIVE_CONFIG_HASH_MISMATCH")
        # Physical IDs can be ignored only after source bytes and every actual document/hit map are verified.
        mapping = (materials or {}).get("evidenceMapping", [])
        for kb in snapshot["retrieval"].get("knowledgeBases", []):
            documents = []
            for document in kb.get("documents", []):
                mapped = [m for m in mapping if str(m.get("documentId")) == str(document.get("documentId")) and str(m.get("generation")) == str(document.get("vectorGeneration"))]
                if not mapped:
                    missing.append("SNAPSHOT_GENERATION_MATERIAL_MISSING")
                documents.append(sorted([m["evidenceKey"], bare_hash(m.get("contentHash"))] for m in mapped))
            kb["documents"] = sorted(documents)
            kb.pop("knowledgeBaseId", None)
        for query in calls(trace, "ragRetrievals"):
            if any(hit_mapping(h, materials) is None for h in query.get("hits", [])):
                missing.append("ACTUAL_HIT_MAPPING_MISSING")
        snapshot["agent"].pop("agentId", None)
        snapshot["agent"].pop("status", None)
        snapshot["executionSettings"].pop("sources", None)
        for tool in snapshot["tools"]:
            tool.pop("toolId", None)
            tool.pop("inputSchemaHash", None)
        model_calls = calls(trace, "llmCalls")
        models = sorted({(c.get("provider"), c.get("requestedModel"), c.get("resolvedModel")) for c in model_calls}, key=str)
        if report.get("suiteMode") == "REAL_PROVIDER" and (not models or any(not all(m) for m in models)):
            missing.append("ACTUAL_PROVIDER_MODEL_MISSING")
        identities.append({"configuration": snapshot, "actualModels": [list(m) for m in models]})
    unique = {E.canonical_json(value): value for value in identities}
    if len(unique) > 1:
        missing.append("INTRA_RUN_ACTUAL_CONFIGURATION_DRIFT")
    if not unique:
        missing.append("ACTUAL_CONFIGURATION_EVIDENCE_MISSING")
    material_identity = copy.deepcopy(materials or {})
    material_identity["evidenceMapping"] = [list(pair) for pair in sorted({(m.get("evidenceKey"), bare_hash(m.get("contentHash"))) for m in (materials or {}).get("evidenceMapping", [])}, key=str)]
    plan = [{k: c.get(k) for k in ("caseId", "trialIndex", "userInput", "expected", "relevance", "quality", "requiredJudgments")} for c in manifest.get("cases", [])]
    judgment = manifest.get("judgment", {})
    for key in ("ruleSet", "rubric", "metricSchema"):
        item = report.get("effectiveRubric") if key == "rubric" else judgment.get(key)
        if (not isinstance(item, dict) or not item.get("version") or not item.get("hash")
                or "content" not in item or E.content_hash(item["content"]) != bare_hash(item["hash"])):
            missing.append("JUDGMENT_VERSION_HASH_MISSING:" + key)
    if actual.get("requirePinnedProviderRevision") and not actual.get("providerInternalRevisionObservable"):
        missing.append("PINNED_PROVIDER_REVISION_UNOBSERVABLE")
    projection = {"plan": plan, "suiteMode": report.get("suiteMode"), "dataset": manifest.get("dataset"),
                  "rules": judgment.get("ruleSet"), "rubric": report.get("effectiveRubric"), "metricSchema": judgment.get("metricSchema"),
                  "materials": material_identity, "build": build,
                  "execution": {k: manifest.get("environment", {}).get(k) for k in ("concurrency", "order", "randomSeed")},
                  "resourceLimits": manifest.get("perTaskBudget"), **(next(iter(unique.values())) if unique else {})}
    return projection, sorted(set(missing))


def comparable_projection(E, report):
    try:
        return _comparable_projection(E, report)
    except (KeyError, TypeError, ValueError, AttributeError, E.EvaluationError):
        return {}, ["REPORT_REQUIRED_STRUCTURE_OR_EVIDENCE_INVALID"]


def compare_reports(E, left, right, changed_paths):
    a, missing_a = comparable_projection(E, left)
    b, missing_b = comparable_projection(E, right)
    fa, fb = flatten(a), flatten(b)
    missing = ["left:" + x for x in missing_a] + ["right:" + x for x in missing_b]
    allowed = list(dict.fromkeys(changed_paths))
    # A specific leaf must exist in at least one actual projection. Roots and wildcards cannot exempt subtrees.
    for path in allowed:
        if (not isinstance(path, str) or not re.fullmatch(r"[A-Za-z][A-Za-z0-9]*(?:\.[A-Za-z0-9_]+)+", path)
                or path not in fa and path not in fb or isinstance(fa.get(path, fb.get(path)), (dict, list))
                or not path.startswith(("configuration.", "actualModels.", "materials.", "build.", "resourceLimits."))):
            missing.append("CHANGED_PATH_NOT_CONCRETE:" + str(path))
    differences = [{"path": p, "left": fa.get(p), "right": fb.get(p),
                    "leftPresent": p in fa, "rightPresent": p in fb}
                   for p in sorted(set(fa) | set(fb)) if p not in fa or p not in fb or E.canonical_json(fa[p]) != E.canonical_json(fb[p])]
    unexpected = [d for d in differences if d["path"] not in allowed]
    comparable = not missing and not unexpected
    result = {"schemaVersion": "agent-eval-compare-v1", "comparability": "COMPARABLE" if comparable else "NOT_COMPARABLE",
              "changedPaths": allowed, "actualDifferences": differences, "unexpectedDifferences": unexpected,
              "missingConditions": missing, "limitations": LIMITATIONS,
              "left": left, "right": right,
              "conclusion": "PAIRED_DESCRIPTIVE_OBSERVATIONS_ONLY" if comparable else "NO_QUALITY_IMPROVEMENT_CONCLUSION"}
    if comparable:
        pairs = []
        for lrow, rrow in zip(left["cases"], right["cases"]):
            pairs.append({"caseId": lrow["caseId"], "trialIndex": lrow["trialIndex"], "left": lrow["metrics"], "right": rrow["metrics"]})
        result["pairedResults"] = pairs
        result["descriptiveDifferences"] = {key: right["metrics"][key] - left["metrics"][key]
                                            if left["metrics"].get(key) is not None and right["metrics"].get(key) is not None else None
                                            for key in ("qualityPassRate", "expectedBehaviorPassRate", "hitAtK", "mrrAtK")}
    return result
