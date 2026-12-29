import json
import tempfile
import unittest
from pathlib import Path
from shutil import copyfile

from validate import DATASETS, ROOT, product_errors, valid_gtin, validate_dataset


class ResearchValidationTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.directory = Path(scratch.name)
        for filename in DATASETS:
            copyfile(ROOT / "fixtures" / filename, self.directory / filename)

    def test_synthetic_files_pass(self):
        counts, errors = validate_dataset(self.directory)
        self.assertEqual([], errors)
        self.assertTrue(all(count > 0 for count in counts.values()))

    def test_batch_with_supplemental_registries(self):
        prefix = self.directory / "pilot"
        for filename in ("sources.jsonl", "brands.jsonl"):
            (self.directory / filename).rename(self.directory / f"pilot-{filename}")
            (self.directory / filename).write_text("", encoding="utf-8")
        batch = self.directory / "pilot.jsonl"
        (self.directory / "product-suggestions.jsonl").rename(batch)
        counts, errors = validate_dataset(self.directory, batch=batch, supplements=[prefix])
        self.assertEqual([], errors)
        self.assertEqual(4, counts["product-suggestions.jsonl"])

        copyfile(self.directory / "pilot-sources.jsonl", self.directory / "sources.jsonl")
        _, errors = validate_dataset(self.directory, batch=batch, supplements=[prefix])
        self.assertTrue(any("pilot-sources.jsonl:" in error and "duplicate record ID" in error for error in errors))

    def test_reports_duplicate_keys_and_ids_separately(self):
        path = self.directory / "sources.jsonl"
        first_record = path.read_text(encoding="utf-8").splitlines()[0]
        with path.open("a", encoding="utf-8") as source_file:
            source_file.write(f'\n{first_record}\n{{"id":"first","id":"repeated"}}\n')
        _, errors = validate_dataset(self.directory)
        self.assertTrue(any("sources.jsonl:" in error and "duplicate record ID" in error for error in errors))
        self.assertTrue(any("sources.jsonl:" in error and "duplicate JSON key" in error for error in errors))

    def test_reports_missing_source_and_brand_links_with_line_number(self):
        path = self.directory / "product-suggestions.jsonl"
        rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
        index, row = next((index, row) for index, row in enumerate(rows) if row["brandId"] and row["fieldEvidence"])
        row["brandId"] = "tgo-brand-never-listed"
        evidence = next(entries[0] for entries in row["fieldEvidence"].values() if entries)
        evidence["sourceId"] = "tgo-source-never-listed"
        path.write_text("".join(json.dumps(value) + "\n" for value in rows), encoding="utf-8")
        _, errors = validate_dataset(self.directory)
        location = f"product-suggestions.jsonl:{index + 1}"
        self.assertTrue(any(location in error and "unknown brand ID" in error for error in errors))
        self.assertTrue(any(location in error and "unknown source ID" in error for error in errors))

    def test_net_amount_and_barcode_requirements(self):
        product = {
            "familyId": "ref-water",
            "netQuantity": "1000000.5",
            "netUnit": "UNIT",
            "packCount": 12,
            "barcode": {"value": "0123456789013", "level": "SINGLE_ITEM"},
        }
        errors = list(product_errors(product, set()))
        for check in ("1,000,000", "whole number", "ref-water", "check digit", "OUTER_PACK"):
            self.assertTrue(any(check in error for error in errors), check)
        code = "10012345678902"
        product.update(
            netQuantity="0.5", netUnit="L", barcode={"value": code, "level": "OUTER_PACK"},
            fieldEvidence={"barcode": [{"status": "CONFIRMED", "method": "ON_PACK", "observedValue": code}]},
        )
        self.assertEqual([], list(product_errors(product, set())))
        product["packCount"] = 1
        self.assertEqual([], list(product_errors(product, set())))

    def test_promoted_gtin_requires_evidence_of_the_same_code(self):
        path = self.directory / "product-suggestions.jsonl"
        rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]
        item = next(row for row in rows if row["barcode"])
        item["fieldEvidence"]["barcode"][0]["observedValue"] = "10012345678902"
        path.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
        _, errors = validate_dataset(self.directory)
        self.assertTrue(any("confirmed evidence must contain the same printed GTIN" in error for error in errors))

    def test_gtin_keeps_printed_digits(self):
        self.assertTrue(valid_gtin("0123456789012"))
        self.assertFalse(valid_gtin("0123456789013"))
        self.assertFalse(valid_gtin("0000000000000"))
        self.assertFalse(valid_gtin("٠١٢٣٤٥٦٧٨٩٠١٢"))


if __name__ == "__main__":
    unittest.main()
