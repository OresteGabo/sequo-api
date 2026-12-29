import json
import unittest
from copy import deepcopy

from reconcile_identity import candidate_key, normalize_text, normalized_gtin, reconcile_products
from validate import ROOT, product_errors, schema_validators


def fixture_rows(filename):
    return [json.loads(line) for line in (ROOT / "fixtures" / filename).read_text(encoding="utf-8").splitlines()]


class ProductReconciliationTest(unittest.TestCase):
    def setUp(self):
        self.single, self.case, self.glass, self.unknown = fixture_rows("product-suggestions.jsonl")
        self.sources = {source["id"]: source for source in fixture_rows("sources.jsonl")}
        self.brand_ids = {row["id"] for row in fixture_rows("brands.jsonl")}
        self.validator = schema_validators(ROOT / "schema")["product-suggestions.jsonl"]

    def variant(self, tail, **fields):
        record = deepcopy(self.single)
        record.update(id=f"tgo-pack-reconciliation-test-{tail}", **fields)
        return record

    @staticmethod
    def add_barcode(record, code, level="SINGLE_ITEM"):
        record["barcode"] = {"value": code, "level": level}
        evidence = deepcopy(record["fieldEvidence"]["barcode"][0])
        evidence["observedValue"] = code
        record["fieldEvidence"]["barcode"] = [evidence]

    @staticmethod
    def clear_barcode(record):
        record["barcode"] = None
        record["fieldEvidence"].pop("barcode", None)

    def verify_schema(self, records):
        for record in records:
            self.validator.validate(record)
            self.assertEqual([], list(product_errors(record, self.brand_ids)))

    def test_normalizes_volume_and_keeps_the_older_id_values_and_both_sources(self):
        self.clear_barcode(self.single)
        duplicate = self.variant(
            "volume", netQuantity="0.5", netUnit="L", nameEn="Aqualume still water – 0.5 L PET bottle"
        )
        for field in ("name", "nameFr"):
            duplicate[field] = duplicate[field].replace("500 mL", "0,5 L")
            duplicate["fieldEvidence"][field][0]["observedValue"] = duplicate[field]
        duplicate["fieldEvidence"]["nameEn"][0]["observedValue"] = duplicate["nameEn"]
        self.single["nameEn"] = None
        self.single["fieldEvidence"].pop("nameEn")
        alternate_source = next(source_id for source_id in self.sources
                                if source_id != self.single["fieldEvidence"]["netQuantity"][0]["sourceId"])
        duplicate["fieldEvidence"]["netQuantity"][0].update(sourceId=alternate_source, observedValue="0.5", observedUnit="L")
        duplicate["marketStatus"] = "EVIDENCED"
        duplicate["fieldEvidence"]["marketStatus"] = [{
            **duplicate["fieldEvidence"]["netQuantity"][0],
            "observedValue": "Togo",
            "observedUnit": None,
        }]
        duplicate["aliases"].append("Aqualume PET demi-litre")
        inputs = [self.single, duplicate]
        original = deepcopy(inputs)

        results, reviews = reconcile_products(inputs, self.sources)

        self.assertEqual(original, inputs)
        self.assertEqual([self.single["id"]], [record["id"] for record in results])
        self.assertEqual((self.single["netQuantity"], "ML"), (results[0]["netQuantity"], results[0]["netUnit"]))
        self.assertEqual(duplicate["nameEn"], results[0]["nameEn"])
        self.assertEqual("EVIDENCED", results[0]["marketStatus"])
        self.assertIn("Aqualume PET demi-litre", results[0]["aliases"])
        self.assertIn(duplicate["nameFr"], results[0]["aliases"])
        self.assertEqual({"500", "0.5"}, {ref["observedValue"] for ref in results[0]["fieldEvidence"]["netQuantity"]})
        self.assertEqual("EXACT_DUPLICATE_MERGED", reviews[0]["type"])
        self.assertEqual([self.single["id"], duplicate["id"]], reviews[0]["recordIds"])
        self.assertIn(alternate_source, reviews[0]["sourceIds"])
        self.assertEqual(self.single["id"], reviews[0]["survivorId"])
        self.verify_schema(results)

    def test_units_public_comparison_key_never_changes_printed_values(self):
        duplicate = self.variant("mass", netQuantity="0.5", netUnit="KG")
        grams = self.variant("grams", netQuantity="500", netUnit="G")
        self.assertEqual(candidate_key(grams), candidate_key(duplicate))
        self.assertNotEqual(candidate_key(duplicate), candidate_key(self.single))
        self.assertEqual("eau pet creme", normalize_text(" Eau  PET · Crème "))
        self.assertEqual(self.single["barcode"]["value"].zfill(14), normalized_gtin(self.single))
        self.assertEqual("0000000427319", self.single["barcode"]["value"])
        self.assertIsNone(normalized_gtin({"barcode": {"value": "0123456789013"}}))
        self.assertIsNone(candidate_key(self.unknown))

    def test_identical_verified_code_and_title_merge(self):
        duplicate = self.variant("same-code")
        records, reviews = reconcile_products([self.single, duplicate], self.sources)
        self.assertEqual([self.single], records)
        self.assertEqual(["EXACT_DUPLICATE_MERGED"], [review["type"] for review in reviews])
        self.verify_schema(records)

    def test_matching_name_alias_requires_source_evidence(self):
        self.clear_barcode(self.single)
        alternate = self.variant(
            "alias", name="Eau des collines Démo", nameFr="Eau des collines Démo", nameEn=None,
            aliases=[self.single["nameFr"]],
        )
        alternate["fieldEvidence"].pop("nameEn")
        fields = alternate["fieldEvidence"]
        for field in ("name", "nameFr"):
            fields[field] = [{**fields[field][0], "observedValue": alternate[field]}]
        results, _ = reconcile_products([self.single, alternate], self.sources)
        self.assertEqual(2, len(results))

        fields["aliases"] = [{**fields["nameFr"][0], "observedValue": self.single["nameFr"]}]
        results, reviews = reconcile_products([self.single, alternate], self.sources)
        self.assertEqual(1, len(results))
        self.assertEqual("EXACT_DUPLICATE_MERGED", reviews[-1]["type"])

    def test_approximate_names_stay_distinct_even_with_same_exact_dimensions(self):
        self.clear_barcode(self.single)
        first = self.variant("farine", name="Farine de maïs Cadie 1 kg", nameFr=None, nameEn=None,
                             category="grocery", familyId="ref-flour", variant=None, packType="SACHET",
                             packagingMaterial=None, netQuantity="1", netUnit="KG")
        for field in ("nameFr", "nameEn"):
            first["fieldEvidence"].pop(field)
        second = deepcopy(first)
        second.update(id="tgo-pack-reconciliation-test-farine-jaune", name="Farine de maïs jaune Cadie 1 kg")
        results, reviews = reconcile_products([first, second], self.sources)

        self.assertEqual(2, len(results))
        self.assertEqual("POSSIBLE_MATCH", reviews[0]["type"])
        self.assertFalse(reviews[0]["blocking"])
        self.assertEqual("EVIDENCE_BACKED", results[0]["identityStatus"])

    def test_same_code_with_different_confirmed_titles_blocks_both(self):
        self.single.update(name="Eau minérale Montagne", nameFr=None, nameEn=None, variant=None)
        duplicate = self.variant("different-title", name="Eau minérale Vallée")
        for record in (self.single, duplicate):
            record["fieldEvidence"].pop("nameFr")
            record["fieldEvidence"].pop("nameEn")
            record["fieldEvidence"]["name"][0]["observedValue"] = record["name"]

        results, reviews = reconcile_products([self.single, duplicate], self.sources)

        self.assertEqual(["NEEDS_REVIEW", "NEEDS_REVIEW"], [record["identityStatus"] for record in results])
        self.assertEqual(["BARCODE_TITLE_REVIEW"], [row["type"] for row in reviews])
        self.assertTrue(reviews[0]["blocking"])
        self.verify_schema(results)

    def test_leading_zero_equivalence_is_a_review_and_values_stay_printed(self):
        duplicate = self.variant("leading-zero")
        alternate = self.single["barcode"]["value"].zfill(14)
        self.add_barcode(duplicate, alternate)
        records, reviews = reconcile_products([self.single, duplicate], self.sources)

        self.assertEqual(["0000000427319", "00000000427319"], [row["barcode"]["value"] for row in records])
        self.assertEqual("BARCODE_EQUIVALENCE_REVIEW", reviews[0]["type"])
        self.assertTrue(reviews[0]["blocking"])
        self.verify_schema(records)

    def test_matching_code_across_pack_levels_and_brands_blocks_even_other_duplicates(self):
        duplicate = self.variant("healthy-copy")
        disputed = deepcopy(self.case)
        self.add_barcode(disputed, self.single["barcode"]["value"], "OUTER_PACK")
        disputed["brandId"] = "tgo-brand-fixture-other"
        self.brand_ids.add(disputed["brandId"])
        records, reviews = reconcile_products([self.single, duplicate, disputed], self.sources)
        self.assertEqual(3, len(records))
        self.assertTrue(all(record["identityStatus"] == "NEEDS_REVIEW" for record in records))
        self.assertEqual("BARCODE_IDENTITY_CONFLICT", reviews[0]["type"])
        self.assertTrue({"barcode.level", "brandStatus", "packCount", "packType"} <= set(reviews[0]["fields"]))
        self.assertEqual({row["id"] for row in records}, set(reviews[0]["recordIds"]))
        self.verify_schema(records)

    def test_distinct_printed_verified_codes_on_same_identity_remain_separate(self):
        duplicate = self.variant("different-code")
        self.add_barcode(duplicate, "0123456789029")
        records, reviews = reconcile_products([self.single, duplicate], self.sources)

        self.assertEqual(2, len(records))
        self.assertEqual("DIFFERENT_VERIFIED_BARCODES", reviews[0]["type"])
        self.assertTrue(reviews[0]["blocking"])
        self.verify_schema(records)

    def test_code_free_copy_cannot_resolve_a_conflicting_barcode_pair(self):
        different_code = self.variant("other-verified")
        self.add_barcode(different_code, "0123456789029")
        without_code = self.variant("code-free")
        self.clear_barcode(without_code)

        rows, reviews = reconcile_products([self.single, different_code, without_code], self.sources)

        self.assertEqual(["NEEDS_REVIEW"] * 3, [row["identityStatus"] for row in rows])
        self.assertEqual(["DIFFERENT_VERIFIED_BARCODES", "MATCH_DEPENDS_ON_CONFLICT"],
                         [review["type"] for review in reviews])
        self.assertEqual([without_code["id"]], reviews[1]["recordIds"])
        self.assertTrue(all(review["blocking"] for review in reviews))

    def test_single_case_material_volume_brand_family_and_formulation_stay_distinct(self):
        self.clear_barcode(self.single)
        candidates = [
            self.single, self.case, self.glass, self.unknown,
            self.variant("bigger", netQuantity="1000"),
            self.variant("different-brand", brandId="tgo-brand-fixture-other"),
            self.variant("different-family", familyId="ref-demo"),
            self.variant("different-formulation", variant="Citron"),
            self.variant("different-type", packType="CAN"),
            self.variant("unspecified-material", packagingMaterial=None),
        ]
        rows, reviews = reconcile_products(candidates, self.sources)
        self.assertEqual(len(candidates), len(rows))
        self.assertIn("POSSIBLE_MATCH", {row["type"] for row in reviews})
        self.assertTrue(all(not row["blocking"] for row in reviews))

    def test_generic_branded_name_and_real_synthetic_inputs_never_merge(self):
        self.clear_barcode(self.single)
        self.single.update(name="Eau", nameFr=None, nameEn=None)
        one_copy = self.variant("same-generic")
        real = self.variant("real", synthetic=False)
        rows, reviews = reconcile_products([self.single, one_copy, real], self.sources)
        self.assertEqual(3, len(rows))
        self.assertEqual(["POSSIBLE_MATCH"], [review["type"] for review in reviews])

    def test_explicit_conflicting_observation_blocks_a_record(self):
        self.single["fieldEvidence"]["netQuantity"].append({
            **self.single["fieldEvidence"]["netQuantity"][0], "status": "CONFLICTING", "observedValue": "750"
        })
        records, reviews = reconcile_products([self.single], self.sources)
        self.assertEqual("NEEDS_REVIEW", records[0]["identityStatus"])
        self.assertEqual(["netQuantity"], reviews[0]["fields"])
        self.assertTrue(reviews[0]["blocking"])
        self.verify_schema(records)

    def test_field_caps_keep_confirmed_evidence_and_overflow_on_merge_review(self):
        batch = [self.single] + [self.variant(f"many-{i}") for i in range(13)]
        for index, record in enumerate(batch):
            record["aliases"] = [f"alias d’origine {index} A", f"alias d’origine {index} B"]
            record["fieldEvidence"]["name"][0]["locator"] = f"Étiquette observée {index + 1}"
        rows, reviews = reconcile_products(batch, self.sources)
        self.assertEqual(1, len(rows))
        self.assertEqual(15, len(rows[0]["aliases"]))
        self.assertEqual(12, len(rows[0]["fieldEvidence"]["name"]))
        overflow = reviews[0]["omittedEvidence"]
        self.assertEqual(13, len(overflow["aliases"]))
        self.assertEqual(2, len(overflow["fieldEvidence"]["name"]))
        self.verify_schema(rows)

    def test_inconsistent_gross_measurement_does_not_replace_net_identity(self):
        copy = deepcopy(self.case)
        copy["id"] = "tgo-pack-reconciliation-test-gross"
        copy["grossWeightGrams"] = self.case["grossWeightGrams"] + 75
        entry = copy["fieldEvidence"]["grossWeightGrams"][0]
        entry["observedValue"] = str(copy["grossWeightGrams"])
        results, reviews = reconcile_products([self.case, copy], self.sources)
        self.assertEqual(1, len(results))
        self.assertIsNone(results[0]["grossWeightGrams"])
        self.assertEqual(self.case["netQuantity"], results[0]["netQuantity"])
        self.assertEqual(("GROSS_WEIGHT_CONFLICT", False), (reviews[-1]["type"], reviews[-1]["blocking"]))
        self.assertEqual("grossWeightGrams", results[0]["missingChecks"][0]["field"])
        self.verify_schema(results)


if __name__ == "__main__":
    unittest.main()
