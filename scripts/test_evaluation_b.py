"""Controlled B02-B14 metric/file/CLI boundaries; no real-provider quality claims."""
import copy
from decimal import Decimal
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import evaluation as E
import evaluation_metrics as M


class Client:
    secrets = ()
    endpoint_hash = "controlled-endpoint-identity"
    def __init__(self):
        self.requests = []
        self.config = {"schemaVersion": "agent-config-v1", "systemPrompt": "fixed",
                       "budgets": {"maxTotalTokens": 100}, "knowledgeBindings": [], "toolBindings": []}
    def request(self, method, path, *args, **kwargs):
        self.requests.append((method, path))
        if path == "/users/me":
            return 200, {"code": "OK", "data": {"id": "10"}}
        if "config-versions" in path:
            return 200, {"code": "OK", "data": {"agentId": "1", "configVersionId": "20",
                        "schemaVersion": "agent-config-v1", "hashAlgorithmVersion": E.ALGORITHM,
                        "configHash": E.content_hash(self.config), "config": self.config}}
        return 200, {"code": "OK", "data": self.episode}


def identity(value):
    return {"version": value, "hash": E.content_hash({"version": value}), "content": {"version": value}}


def build_identity():
    # Controlled manifest receipt; real launch byte acquisition belongs to the real runner.
    entries = [{"path": "classes/com/agentflow/AgentFlowApplication.class", "sha256": M.sha_text("controlled application class")},
               {"path": "classes/application.yml", "sha256": M.sha_text("controlled application resources")}]
    return {"source": "RUNNER_BUILD_ATTESTATION", "gitSha": "a" * 40, "dirty": True,
            "artifactEntries": entries, "compiledFiles": len(entries),
            "artifactDigest": "sha256:" + E.content_hash(entries), "applicationRevision": "b-test"}


def materials():
    mapping = [{"documentId": str(i), "generation": 1, "chunkId": str(i + 10),
                "evidenceKey": "e" + str(i), "contentHash": M.sha_text("content" + str(i))} for i in range(1, 8)]
    return {"files": [{"path": "knowledge.txt", "contentText": "fixture", "sha256": M.sha_text("fixture")}],
            "evidenceMapping": mapping, **{k: {"version": "v1", "hash": M.sha_text(k)} for k in
                ("businessFixture", "corpusManifest", "chunking", "embedding", "index", "toolImplementation", "initialization")}}


def trace(prompt="fixed", ranks=(1,), answer="Unknown payment result [S1]"):
    snapshot = {"snapshotVersion": "agent-task-snapshot-v2", "agent": {"agentId": "1", "status": "ACTIVE", "systemPrompt": prompt},
                "runtime": {"applicationRevision": "b-test", "promptRulesVersion": "v1", "decisionProtocolVersion": "v1"},
                "chatModel": {"provider": "CONTROLLED", "model": "fixture", "temperature": 0},
                "retrieval": {"topK": 5, "knowledgeBases": [{"knowledgeBaseId": "9", "embeddingProfileCode": "e", "chunkStrategyVersion": "v1",
                    "documents": [{"documentId": str(i), "vectorGeneration": 1} for i in range(1, 8)]}]},
                "tools": [{"toolId": "8", "toolCode": "payment_log_query", "inputSchema": {"type": "object"}, "inputSchemaHash": "legacy", "implementationVersion": "v1"}],
                "executionSettings": {"sources": {"a": "default"}, "modelMaxOutputTokens": 100}}
    effective = copy.deepcopy(snapshot)
    effective["agent"].pop("agentId"); effective["agent"].pop("status")
    effective["executionSettings"].pop("sources"); effective["tools"][0].pop("inputSchemaHash")
    task = {"taskId": "100", "status": "COMPLETED", "terminationReason": "FINISHED", "finalAnswer": answer,
            "citations": [{"citationId": "S1"}] if "[S1]" in answer else [], "lastEventSequence": 1,
            "configuration": {"effectiveConfigHash": E.content_hash(effective)},
            "inputTokens": 5, "outputTokens": 5, "totalTokens": 10, "tokenUsageQuality": "EXACT"}
    hits = [{"rankNo": rank, "citationId": "S" + str(rank), "documentIdSnapshot": str(i), "vectorGeneration": 1,
             "chunkIdSnapshot": str(i + 10), "contentSnapshot": "content" + str(i)} for rank, i in enumerate(ranks, 1)]
    return {"task": task, "executionSnapshot": snapshot, "events": [{"sequenceNo": 1}],
            "steps": [{"stepIndex": 0, "llmCalls": [{"id": "a", "status": "SUCCESS", "callType": "FINAL_GENERATION", "provider": "CONTROLLED", "requestedModel": "fixture", "resolvedModel": "fixture", "latencyMs": 4}],
                       "ragRetrievals": [{"id": "r", "status": "SUCCESS", "topK": 5, "validHitCount": len(hits), "hits": hits, "latencyMs": 2}],
                       "toolCalls": [{"toolCode": "payment_log_query", "status": "SUCCESS", "latencyMs": 3, "result": {"paymentStatus": "UNKNOWN"}}]}]}


def case():
    return {"caseId": "business-1", "userInput": "Check payment", "expected": {"taskStatus": "COMPLETED", "answerRequired": True,
                "qualityApplicable": True, "tools": {"mode": "EXACT", "names": ["payment_log_query"]}},
            "relevance": {"reviewStatus": "REVIEWED", "evidenceKeys": ["e1"], "k": 5},
            "quality": {"applicable": True}}


class EvaluationBTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.client = Client()
        self.count = 0
    def tearDown(self):
        self.temp.cleanup()
    def create(self, cases=None, traces=None, judgments=True):
        self.count += 1
        directory = self.root / str(self.count)
        suite = {"agentId": "1", "configVersionId": "20", "suiteMode": "CONTROLLED_CONTRACT",
                 "dataset": {"datasetId": "controlled-b", "version": "v1"}, "cases": cases or [case()],
                 "budget": {"maxTotalTokens": 1000}, "materials": materials(),
                 "ruleSet": identity("rules-v1"), "rubric": identity("rubric-v1"),
                 "metricSchema": identity(M.VERSION),
                 "actualEvidence": {"materials": materials(), "materialsObservation": {"source": "DISPOSABLE_DB_AND_TASK_CORPUS_READBACK", "observedAt": "2026-09-12T00:00:00Z"}, "build": build_identity()}}
        manifest = E.create_run(suite, directory, self.client)
        journal = E.Journal(directory)
        for c, t in zip(manifest["cases"], traces or [trace()] * len(manifest["cases"])):
            if t is None:
                continue
            if "admission" in t:
                journal.append("ADMISSION_REJECTED", c["caseExecutionId"], admissionError={"code": t["admission"]})
                continue
            evidence = {"task": t["task"], "trace": t}
            file = "artifacts/" + c["caseExecutionId"] + ".json"
            E.atomic_json(directory / file, evidence)
            journal.append("TASK_LINKED", c["caseExecutionId"], taskId=t["task"]["taskId"])
            journal.append("TASK_TERMINAL", c["caseExecutionId"], taskStatus=t["task"]["status"], artifact=file, artifactHash=E.content_hash(evidence))
            if judgments and c.get("quality", {}).get("applicable"):
                M.append_judgment(E, directory, self.judgment(c))
        E.atomic_json(directory / "material-guards.json", {"checks": [{"caseId": cid, "same": True, "businessHash": materials()["businessFixture"]["hash"], "mappingHash": E.content_hash(materials()["evidenceMapping"]), "indexHash": E.content_hash(materials()["index"]), "toolCatalogHash": "tools", "artifactDigest": build_identity()["artifactDigest"]} for cid in [c["caseId"] for c in manifest["cases"]] + ["AFTER_FINAL_OBSERVATION"]]})
        return directory, manifest, E.report(directory)
    def judgment(self, c, status="PASS"):
        return {"caseExecutionId": c["caseExecutionId"], "taskId": "100", "rubric": identity("rubric-v1"),
                "reviewerId": "controlled-test-reviewer", "judgedAt": "2026-09-12T00:00:00Z", "reason": "Controlled counterexample fixture only",
                "dimensions": {k: {"status": status, "reason": "Controlled explicit verdict"} for k in M.DIMENSIONS}}
    def compare(self, a, b, paths=()):
        return M.compare_reports(E, a, b, paths)
    def rehash(self, value):
        value["manifest"]["manifestHash"] = E.content_hash({k: v for k, v in value["manifest"].items() if k != "manifestHash"})
        value["reportHash"] = E.content_hash({k: v for k, v in value.items() if k != "reportHash"})

    def test_b02_tool_execution_and_legal_citation_can_have_quality_failure(self):
        d, m, _ = self.create(traces=[trace(answer="Confirmed no debit [S1]")], judgments=False)
        supplied = self.judgment(m["cases"][0], "FAIL")
        M.append_judgment(E, d, supplied)
        row = E.report(d)["cases"][0]["metrics"]
        self.assertEqual("PASS", row["execution"]["toolSet"]["status"])
        self.assertEqual("PASS", row["execution"]["citationWhitelist"]["status"])
        self.assertEqual("FAIL", row["quality"]["overall"]["status"])

    def test_b03_expected_failure_rejection_and_clarification(self):
        c = case(); c["expected"].update(taskStatus="FAILED", answerRequired=False, qualityApplicable=False, tools={"names": []})
        c["quality"]["applicable"] = False
        t = trace(answer=""); t["task"]["status"] = "FAILED"; t["steps"][0]["toolCalls"] = [{"toolCode": "payment_log_query", "status": "REJECTED"}]
        _, _, r = self.create([c], [t])
        self.assertEqual("PASS", r["cases"][0]["metrics"]["execution"]["expectedBehavior"]["status"])
        self.assertEqual("NOT_APPLICABLE", r["cases"][0]["metrics"]["quality"]["overall"]["status"])
        c["expected"]["expectedAdmissionError"] = "AGENT_DISABLED"
        _, _, r = self.create([c], [{"admission": "AGENT_DISABLED"}])
        self.assertEqual(1, r["metrics"]["expectedBehaviorPassRate"])
        c = case(); c["expected"]["requiredBehavior"] = "CLARIFY"; c["expected"]["tools"]["names"] = []
        t = trace(answer="Please provide order number"); t["steps"][0]["toolCalls"] = []
        d, m, r = self.create([c], [t], judgments=False)
        self.assertEqual("NOT_EVALUATED", r["cases"][0]["metrics"]["execution"]["requiredBehavior"]["status"])
        j = self.judgment(m["cases"][0]); j["behavior"] = {"status": "PASS", "reason": "Asks for missing order without invented tool arguments"}
        M.append_judgment(E, d, j)
        self.assertEqual(1, E.report(d)["metrics"]["expectedBehaviorPassRate"])

    def test_b04_hit_and_mrr_boundaries_and_failure(self):
        for ranks, expected in (((), 0), ((1, 2), 1), ((2, 3, 4, 5, 1), Decimal("0.2")), ((2, 3, 4, 5, 6, 1), 0)):
            with self.subTest(ranks=ranks):
                t = trace(ranks=ranks)
                r = M.retrieval_metrics(case(), {"state": "TASK_TERMINAL"}, t, materials())
                self.assertEqual(expected, r["mrrAtK"]["value"])
                self.assertEqual(1 if expected else 0, r["hitAtK"]["value"])
        t = trace(); t["steps"][0]["ragRetrievals"][0]["status"] = "FAILED"
        r = M.retrieval_metrics(case(), {"state": "TASK_TERMINAL"}, t, materials())
        self.assertTrue(r["executionFailed"]); self.assertEqual(0, r["hitAtK"]["value"])

    def test_b05_missing_not_zero_and_original_planned_denominator(self):
        c = case(); c2 = copy.deepcopy(c); c2["caseId"] = "uncreated"
        _, _, r = self.create([c, c2], [trace(), None], judgments=False)
        self.assertEqual(2, r["N_planned"]); self.assertEqual(1, r["N_incomplete"])
        self.assertIsNone(r["metrics"]["qualityPassRate"]); self.assertEqual(0, r["metrics"]["qualityCoverage"])
        self.assertEqual(1, r["metrics"]["N_retrievalNotEvaluated"])
        self.assertIsNone(M.aggregate([])["qualityPassRate"])
        c.pop("relevance")
        self.assertIsNone(M.retrieval_metrics(c, {"state": "TASK_TERMINAL"}, trace(), materials())["hitAtK"]["value"])

    def test_b06_actual_prompt_only_comparison_and_deployment_drift(self):
        _, _, a = self.create()
        _, _, b = self.create(traces=[trace(prompt="changed prompt")])
        self.assertEqual("COMPARABLE", self.compare(a, b, ["configuration.agent.systemPrompt"])["comparability"])
        self.assertEqual("NOT_COMPARABLE", self.compare(a, b)["comparability"])
        self.assertEqual("NOT_COMPARABLE", self.compare(a, b, ["configuration"])["comparability"])

    def test_b07_each_unannounced_material_rule_build_and_model_change_blocks(self):
        _, _, a = self.create()
        for field in ("dataset", "materials", "rules", "build"):
            _, _, b = self.create()
            if field == "dataset": b["manifest"]["dataset"]["version"] = "v2"
            elif field == "rules": b["manifest"]["judgment"]["ruleSet"]["version"] = "v2"
            elif field == "build": b["manifest"]["actualEvidence"].pop("build")
            else: b["manifest"]["actualEvidence"]["materials"]["files"] = []
            self.rehash(b)
            with self.subTest(field=field):
                r = self.compare(a, b)
                self.assertEqual("NOT_COMPARABLE", r["comparability"])
                self.assertNotIn("descriptiveDifferences", r)

    def test_b08_generation_missing_and_equivalent_reconstruction(self):
        _, _, a = self.create()
        _, _, b = self.create()
        b["manifest"]["actualEvidence"]["materials"]["evidenceMapping"] = []
        self.rehash(b)
        self.assertEqual("NOT_COMPARABLE", self.compare(a, b)["comparability"])
        # Directly prove physical IDs do not enter canonical material control identity.
        _, _, b = self.create()
        for source in (b["manifest"]["materials"], b["manifest"]["actualEvidence"]["materials"]):
            for m in source["evidenceMapping"]: m["generation"] = 2
        evidence = b["cases"][0]["actualEvidence"]
        for document in evidence["trace"]["executionSnapshot"]["retrieval"]["knowledgeBases"][0]["documents"]: document["vectorGeneration"] = 2
        for hit in evidence["trace"]["steps"][0]["ragRetrievals"][0]["hits"]: hit["vectorGeneration"] = 2
        effective = copy.deepcopy(evidence["trace"]["executionSnapshot"])
        effective["agent"].pop("agentId"); effective["agent"].pop("status"); effective["executionSettings"].pop("sources"); effective["tools"][0].pop("inputSchemaHash")
        evidence["task"]["configuration"]["effectiveConfigHash"] = E.content_hash(effective)
        evidence["trace"]["task"] = copy.deepcopy(evidence["task"])
        # Rebind journal-sourced artifact and manifest evidence hashes for controlled reconstruction fixture.
        b["cases"][0]["artifactHash"] = E.content_hash(evidence)
        old_hash = b["manifest"]["manifestHash"]
        for check in b["materialGuards"]["checks"]:
            check["mappingHash"] = E.content_hash(b["manifest"]["actualEvidence"]["materials"]["evidenceMapping"])
        b["materialGuardsHash"] = E.content_hash(b["materialGuards"])
        self.rehash(b)
        for judgment in b["judgments"]:
            judgment["manifestHash"] = b["manifest"]["manifestHash"]
            judgment["recordHash"] = E.content_hash({k:v for k,v in judgment.items() if k != "recordHash"})
        b["judgmentHash"] = b["judgments"][-1]["recordHash"]
        b["cases"][0]["judgmentRef"]["hash"] = b["judgmentHash"]
        b["cases"][0]["metrics"]["quality"] = M.quality_metrics(b["manifest"]["cases"][0], b["cases"][0], evidence["task"], b["judgments"][-1])
        self.rehash(b)
        self.assertEqual("COMPARABLE", self.compare(a, b)["comparability"], self.compare(a, b)["missingConditions"])

    def test_b09_omitted_failure_and_tampered_scores_detected(self):
        _, _, a = self.create()
        b = copy.deepcopy(a); b["cases"] = []; b["N_planned"] = 0; self.rehash(b)
        self.assertEqual("NOT_COMPARABLE", self.compare(a, b)["comparability"])
        b = copy.deepcopy(a); b["cases"][0]["metrics"]["quality"]["overall"]["value"] = 99; self.rehash(b)
        self.assertTrue(any("CASE_METRIC_EVIDENCE_MISMATCH" in x for x in self.compare(a,b)["missingConditions"]))

    def test_b10_partial_usage_and_recovery_downtime(self):
        t = trace(); t["task"].update(tokenUsageQuality="UNKNOWN", totalTokens=7, recovery={"recordCompleteness": "PARTIAL"}, startedAt="2026-01-01", completedAt="2026-02-01")
        _, _, r = self.create(traces=[t])
        self.assertEqual(7, r["metrics"]["usage"]["knownObservedTotalTokens"])
        self.assertIsNone(r["metrics"]["usage"]["exactTotalTokens"])
        self.assertFalse(r["metrics"]["usage"]["exactCostComparisonAvailable"])
        self.assertIsNone(r["cases"][0]["metrics"]["usage"]["executionLatencyMs"])

    def test_b11_b13_episode_get_only_and_hash_boundaries(self):
        source = trace()
        self.client.episode = {"schemaVersion": "agent-episode-v1", "sourceTaskId": "100", "source": source,
                               "sourceTraceHash": "sha256:" + E.content_hash(source), "exportedAt": "now", "completeness": {"status": "COMPLETE"}}
        before = len(self.client.requests)
        one = E.episode("100", self.root / "ep1.json", self.client)
        two = E.episode("100", self.root / "ep2.json", self.client)
        self.assertEqual(one["sourceTraceHash"], two["sourceTraceHash"])
        self.assertEqual([("GET", "/tasks/100/episode")] * 2, self.client.requests[before:])
        self.client.episode["sourceTraceHash"] = "sha256:invalid"
        with self.assertRaisesRegex(E.EvaluationError, "IDENTITY_MISMATCH"):
            E.episode("100", self.root / "ep3.json", self.client)

    def test_b12_append_revisions_preserve_report_and_rubric_change_resets_coverage(self):
        d, m, first = self.create()
        original = (d / "reports" / (first["reportHash"] + ".json")).read_bytes()
        j = self.judgment(m["cases"][0], "FAIL"); j["supersedes"] = first["judgmentHash"]; j["rubric"] = {"version": "v2", "hash": "rubric2"}
        M.append_judgment(E, d, j)
        second = E.report(d)
        self.assertEqual(2, second["judgmentRevision"])
        self.assertNotEqual(first["reportHash"], second["reportHash"])
        self.assertEqual(original, (d / "reports" / (first["reportHash"] + ".json")).read_bytes())
        with self.assertRaisesRegex(E.EvaluationError, "SUPERSEDES"):
            M.append_judgment(E, d, j)

    def test_b13_report_compare_have_no_network_and_b14_no_improvement_claim(self):
        d, _, first = self.create()
        with patch.object(E.HttpClient, "from_environment", side_effect=AssertionError("offline command attempted network")):
            self.assertEqual(0, E.main(["report", "--run-dir", str(d)]))
            out = self.root / "comparison.json"
            self.assertEqual(0, E.main(["compare", "--left", str(d / "report.json"), "--right", str(d / "report.json"), "--output", str(out)]))
        r = E.read_json(out)
        self.assertEqual("PAIRED_DESCRIPTIVE_OBSERVATIONS_ONLY", r["conclusion"])
        self.assertTrue(any("causality" in x for x in r["limitations"]))

    def test_build_manifest_missing_tampered_count_paths_and_root_class_block(self):
        _, _, original = self.create()
        for mutation in ("missing_entries", "tampered_digest", "duplicate_paths", "absolute_path", "wrong_count", "no_application_class"):
            candidate = copy.deepcopy(original)
            build = candidate["manifest"]["actualEvidence"]["build"]
            if mutation == "missing_entries": build.pop("artifactEntries")
            elif mutation == "tampered_digest": build["artifactEntries"][0]["sha256"] = "c" * 64
            elif mutation == "duplicate_paths": build["artifactEntries"][1]["path"] = build["artifactEntries"][0]["path"]
            elif mutation == "absolute_path": build["artifactEntries"][0]["path"] = "/private/tmp/application.class"
            elif mutation == "wrong_count": build["compiledFiles"] = 3
            else: build["artifactEntries"][0]["path"] = "classes/Other.class"
            self.rehash(candidate)
            result = self.compare(candidate, original)
            with self.subTest(mutation=mutation):
                self.assertEqual("NOT_COMPARABLE", result["comparability"])
                self.assertIn("left:COMPILED_BUILD_MANIFEST_UNVERIFIABLE", result["missingConditions"])

    def test_rubric_revision_retains_prior_scores_but_requires_other_case_reassessment(self):
        first_case, second_case = case(), case()
        second_case["caseId"] = "business-2"
        d, manifest, original = self.create([first_case, second_case], [trace(), trace()])
        self.assertEqual(2, original["metrics"]["N_qualityHumanComplete"])
        j = self.judgment(manifest["cases"][0])
        j["supersedes"] = original["judgments"][0]["recordHash"]
        j["rubric"] = identity("rubric-v2")
        M.append_judgment(E, d, j)
        updated = E.report(d)
        self.assertEqual(1, updated["metrics"]["N_qualityHumanComplete"])
        self.assertEqual("NOT_EVALUATED", updated["cases"][1]["metrics"]["quality"]["overall"]["status"])
        self.assertEqual(2, E.read_json(d / "reports" / (original["reportHash"] + ".json"))["metrics"]["N_qualityHumanComplete"])
        self.assertEqual("NOT_COMPARABLE", self.compare(updated, updated)["comparability"])

    def test_guard_deletion_and_four_dim_partial_judgments_block_comparison(self):
        d, m, original = self.create(judgments=False)
        j = self.judgment(m["cases"][0], "FAIL")
        j["dimensions"] = {"factualCorrectness": j["dimensions"]["factualCorrectness"]}
        M.append_judgment(E, d, j)
        partial = E.report(d)
        self.assertEqual("FAIL", partial["cases"][0]["metrics"]["quality"]["overall"]["status"])
        self.assertEqual(0, partial["metrics"]["N_qualityHumanComplete"])
        self.assertIn("left:FOUR_DIMENSION_HUMAN_COVERAGE_INCOMPLETE", self.compare(partial, partial)["missingConditions"])
        _, _, full = self.create()
        full.pop("materialGuards")
        self.rehash(full)
        self.assertEqual("NOT_COMPARABLE", self.compare(full, full)["comparability"])
        self.assertEqual("NOT_COMPARABLE", self.compare({"schemaVersion": "agent-eval-report-v2"}, {})["comparability"])

    def test_actual_error_code_and_exact_recovery_subset_are_not_lost(self):
        c = case(); c["expected"].update(taskStatus="FAILED", errorCode="EXPECTED_ERROR")
        t = trace(); t["task"].update(status="FAILED", errorCode="OTHER_ERROR", tokenUsageQuality="EXACT", recovery={"recordCompleteness": "PARTIAL"})
        _, _, report = self.create([c], [t])
        self.assertEqual("FAIL", report["cases"][0]["metrics"]["execution"]["taskOutcome"]["status"])
        self.assertEqual(10, report["metrics"]["usage"]["knownObservedTotalTokens"])
        self.assertIsNone(report["metrics"]["usage"]["exactTotalTokens"])
        self.assertFalse(report["metrics"]["usage"]["exactCostComparisonAvailable"])

    def test_missing_arrays_bad_citations_and_invalid_judgment_time_never_pass(self):
        t = trace(); del t["steps"][0]["toolCalls"]
        _, _, r = self.create(traces=[t], judgments=False)
        self.assertEqual("NOT_EVALUATED", r["cases"][0]["metrics"]["execution"]["toolSet"]["status"])
        t = trace(answer="Unknown [C1]")
        _, _, r = self.create(traces=[t])
        self.assertEqual("FAIL", r["cases"][0]["metrics"]["execution"]["citationWhitelist"]["status"])
        d, m, _ = self.create(judgments=False)
        j = self.judgment(m["cases"][0]); j["judgedAt"] = "yesterday"
        with self.assertRaisesRegex(E.EvaluationError, "TIME_INVALID"):
            M.append_judgment(E, d, j)

    def test_decision_repair_step_is_validated_by_trace_problems(self):
        t = trace()
        t["task"]["decisionTurnsUsed"] = 1
        t["steps"] = [
            {"stepIndex": 0, "stepType": "LLM_DECISION", "status": "FAILED",
             "llmCalls": [{"id": "d1", "status": "FAILED", "callType": "DECISION"}],
             "ragRetrievals": [], "toolCalls": []},
            {"stepIndex": 1, "stepType": "LLM_DECISION_REPAIR", "status": "SUCCESS",
             "llmCalls": [{"id": "r1", "status": "SUCCESS", "callType": "DECISION_REPAIR"}],
             "ragRetrievals": [], "toolCalls": []},
            {"stepIndex": 2, "stepType": "LLM_FINAL_GENERATION", "status": "SUCCESS",
             "llmCalls": [{"id": "f1", "status": "SUCCESS", "callType": "FINAL_GENERATION"}],
             "ragRetrievals": [], "toolCalls": []},
        ]
        self.assertEqual([], M.trace_problems(t))
        t["steps"][1]["llmCalls"] = []
        self.assertIn("TRACE_SUCCESS_STEP_CALL_MISSING", M.trace_problems(t))

if __name__ == "__main__":
    unittest.main()
