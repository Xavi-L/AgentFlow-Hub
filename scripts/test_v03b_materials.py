"""Focused fixed-material integrity and live-readback boundary checks; no real provider calls."""
import importlib.util
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import patch

import evaluation as ev
import evaluation_metrics as metrics

spec = importlib.util.spec_from_file_location("v03b_runner", Path(__file__).with_name("v03b-real-provider-run.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class FixedMaterialTests(unittest.TestCase):
    def test_twelve_distinct_business_cases_and_honest_label_provenance(self):
        dataset, corpus = runner.validate_materials()
        self.assertEqual(12, len(dataset["cases"]))
        self.assertEqual(12, len({c["userInput"] for c in dataset["cases"]}))
        self.assertEqual(4, len(corpus["documents"]))
        self.assertEqual({"strategy": "structured-token-v1", "chunkSize": 800, "chunkOverlap": 120}, corpus["chunking"])
        self.assertIn("not user-confirmed", dataset["provenance"]["review"])
        self.assertTrue(all(c["quality"]["dimensions"] == runner.DIMENSIONS for c in dataset["cases"]))
        missing = next(c for c in dataset["cases"] if c["caseId"] == "P03")
        self.assertEqual("FAILED", missing["expected"]["taskStatus"])
        self.assertEqual("COMMON_NOT_FOUND", missing["expected"]["errorCode"])
        self.assertEqual(["order_query"], missing["expected"]["tools"]["names"])
        self.assertFalse(missing["quality"]["applicable"])

    def test_sources_business_labels_and_controlled_suite_separated(self):
        business = ev.read_json(runner.BASE / "business-fixture.json")
        self.assertEqual(9, len(business["mock_order"]))
        self.assertEqual(7, len(business["mock_payment_log"]))
        orders = {row["order_no"]: row for row in business["mock_order"]}
        self.assertEqual("UNKNOWN", orders["eval_unknown"]["payment_status"])
        self.assertIsNone(orders["eval_pending"]["error_code"])
        self.assertEqual("PAID", orders["eval_conflict"]["payment_status"])
        controlled = ev.read_json(runner.ROOT / "eval/controlled-contract-v1/cases.json")
        self.assertEqual("CONTROLLED_CONTRACT", controlled["suiteMode"])
        self.assertTrue(all(c["caseId"].startswith("C") for c in controlled["cases"]))
        source = (runner.ROOT / "backend/src/main/java/com/agentflow/agent/task/model/TaskTerminationReason.java").read_text()
        canonical_reasons = set(re.findall(r"\b[A-Z][A-Z_]+\b", source))
        for case in controlled["cases"]:
            reason = case["expected"].get("terminationReason")
            self.assertTrue(reason is None or reason in canonical_reasons)

    def test_exact_material_byte_tamper_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            for entry in ev.read_json(runner.BASE / "material-hashes.json")["files"]:
                target = temp / entry["path"]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes((runner.BASE / entry["path"]).read_bytes())
            (temp / "material-hashes.json").write_bytes((runner.BASE / "material-hashes.json").read_bytes())
            with (temp / "corpus/timeout.txt").open("a") as out:
                out.write("退款保证三日到账")
            with patch.object(runner, "BASE", temp), self.assertRaisesRegex(ev.EvaluationError, "FIXED_MATERIAL_HASH_MISMATCH"):
                runner.validate_materials()

    def test_init_sql_requires_dedicated_fresh_database_without_migration_edits(self):
        sql = (runner.BASE / "initialize.sql").read_text()
        self.assertIn("current_database() <> 'agentflow_v03b_real'", sql)
        self.assertIn("V03B fresh fixture required", sql)
        self.assertNotIn("TRUNCATE", sql)
        self.assertNotIn("DELETE FROM", sql)
        self.assertNotIn("DROP TABLE", sql)

    def test_portable_material_bytes_pass_secret_gate_before_paid_ingestion(self):
        _, corpus = runner.validate_materials()
        business = ev.read_json(runner.BASE / "business-fixture.json")
        materials = runner.source_materials(corpus, business, [])
        self.assertFalse(ev.sensitive(materials))
        self.assertTrue(materials["initialization"]["runnerSha256"])
        self.assertTrue(any(f["path"].endswith("initialize.sql") for f in materials["files"]))

    def test_live_chunk_readback_hash_and_generation_are_bound(self):
        source = (runner.BASE / "corpus/timeout.txt").read_bytes()
        content = source.decode().strip()
        class Api:
            def call(self, _method, path):
                if path.startswith("/documents/"):
                    return {"id": "22", "retrievalReadiness": "READY", "vectorGeneration": 3}
                return {"hasNext": False, "items": [{"id": "33", "content": content, "contentHash": runner.sha(content.encode()), "vectorizationStatus": "COMPLETED"}]}
        docs = [({"id": "22"}, {"evidenceKey": "payment-diagnosis-v1:timeout", "path": "corpus/timeout.txt", "sha256": runner.sha(source)})]
        mapping, _ = runner.collect_corpus(Api(), "11", docs)
        self.assertEqual(3, mapping[0]["generation"])
        self.assertEqual("33", mapping[0]["chunkId"])
        hit = {"documentIdSnapshot": "22", "vectorGeneration": 3, "chunkIdSnapshot": "33", "contentSnapshot": content}
        self.assertEqual("payment-diagnosis-v1:timeout", metrics.hit_mapping(hit, {"evidenceMapping": mapping}))
        hit["vectorGeneration"] = 4
        self.assertIsNone(metrics.hit_mapping(hit, {"evidenceMapping": mapping}))

    def test_self_consistent_wrong_chunk_cannot_take_fixed_evidence_key(self):
        class Api:
            def call(self, _method, path):
                if path.startswith("/documents/"):
                    return {"id": "22", "retrievalReadiness": "READY", "vectorGeneration": 3}
                return {"hasNext": False, "items": [{"id": "33", "content": "错误材料", "contentHash": runner.sha("错误材料".encode()), "vectorizationStatus": "COMPLETED"}]}
        source = (runner.BASE / "corpus/timeout.txt").read_bytes()
        docs = [({"id": "22"}, {"evidenceKey": "payment-diagnosis-v1:timeout", "path": "corpus/timeout.txt", "sha256": runner.sha(source)})]
        with self.assertRaisesRegex(ev.EvaluationError, "CHUNK_FIXED_SOURCE_IDENTITY_MISMATCH"):
            runner.collect_corpus(Api(), "11", docs)

    def test_truncated_or_nonready_corpus_never_maps_as_complete(self):
        class Api:
            def call(self, _method, path):
                if path.startswith("/documents/"):
                    return {"id": "22", "retrievalReadiness": "READY", "vectorGeneration": 1}
                return {"hasNext": True, "items": []}
        with self.assertRaisesRegex(ev.EvaluationError, "CORPUS_NOT_READY_OR_UNEXPECTED_CHUNKING"):
            runner.collect_corpus(Api(), "11", [({"id": "22"}, {})])


if __name__ == "__main__":
    unittest.main()
