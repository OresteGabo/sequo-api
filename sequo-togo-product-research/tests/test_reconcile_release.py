import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from reconcile import RELEASE_FILES, ROOT, build_release, dump_jsonl


FIXTURES = ROOT / "fixtures"


def read_jsonl(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


class ReconcileReleaseTest(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.folder = Path(scratch.name)
        self.data = self.folder / "inputs"
        self.data.mkdir()
        self.output = self.folder / "releases"

        # Simulate one record with local market proof, a foreign listing and a
        # synthetic record. The exported fixture is used only in this test.
        sources = read_jsonl(FIXTURES / "sources.jsonl")
        for source in sources:
            source.update(synthetic=False, factsReuse="REFERENCE_ONLY", imageReuse="PENDING")
        sources[0]["marketCountry"] = "TG"
        sources[1]["marketCountry"] = "FR"
        brands = read_jsonl(FIXTURES / "brands.jsonl")
        brands[0]["synthetic"] = False
        self.products = read_jsonl(FIXTURES / "product-suggestions.jsonl")
        for product, source in zip(self.products[:2], sources[:2]):
            product.update(synthetic=False, marketStatus="EVIDENCED")
            product["fieldEvidence"]["marketStatus"] = [{
                "sourceId": source["id"], "method": "RETAIL_LISTING", "status": "CONFIRMED",
                "observedValue": product["name"], "observedUnit": None, "observedOn": "2026-12-01",
                "locator": "Fiche de test, conditionnement vendu.",
            }]
        for filename, rows in zip(RELEASE_FILES[:3], (self.products, brands, sources), strict=True):
            dump_jsonl(self.data / filename, rows)

    def test_release_is_reproducible_and_requires_local_market_proof(self):
        path, counts = build_release(self.data, [], self.output, "v1")
        rebuilt, repeated_counts = build_release(self.data, [], self.folder / "fresh", "v1")
        build_release(self.data, [], self.output, "v1", check=True)
        self.assertEqual(counts, repeated_counts)
        self.assertEqual(1, counts["verifiedUnique"])
        self.assertEqual(1, counts["marketUnconfirmed"])
        self.assertEqual(9999, counts["remainingToGoal"])
        self.assertEqual(2, len(read_jsonl(path / "product-suggestions.jsonl")))
        for filename in RELEASE_FILES:
            self.assertEqual((path / filename).read_bytes(), (rebuilt / filename).read_bytes())

    def test_optional_export_only_adds_read_only_suggestions(self):
        item = self.products[0]
        export = self.folder / "library.jsonl"
        dump_jsonl(export, [
            {"id": "test-item-for-staff", "name": item["name"], "barcode": item["barcode"]},
        ])
        path, counts = build_release(self.data, [], self.output, "v1", library_export=export)
        match, = read_jsonl(path / "identity-reviews.jsonl")
        self.assertEqual("test-item-for-staff", match["libraryId"])
        self.assertEqual([item["id"]], match["recordIds"])
        self.assertEqual(1, counts["libraryMatches"])
        consolidated = next(row for row in read_jsonl(path / "product-suggestions.jsonl") if row["id"] == item["id"])
        self.assertEqual(item["barcode"], consolidated["barcode"])
        dump_jsonl(export, [{"id": "invalid", "name": "Demo", "price": 1000}])
        with self.assertRaisesRegex(ValueError, "packaged-item identity record"):
            build_release(self.data, [], self.output, "v2", library_export=export)
        self.assertFalse((self.output / "v2").exists())
