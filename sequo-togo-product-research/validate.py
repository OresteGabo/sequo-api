#!/usr/bin/env python3
"""Validate research JSONL files offline against the local Sequo schemas."""

import argparse
import json
import re
import sys
from decimal import Decimal
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker
from jsonschema.exceptions import SchemaError
from referencing import Registry, Resource


ROOT = Path(__file__).resolve().parent
DATASETS = {
    "sources.jsonl": "source",
    "brands.jsonl": "brand",
    "product-suggestions.jsonl": "product-suggestion",
}
GTIN = re.compile(r"[0-9]{8}|[0-9]{12,14}")


def unique_object(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError(f"duplicate JSON key {key!r}")
        obj[key] = value
    return obj


def reject_nonfinite(value):
    raise ValueError(f"invalid JSON number {value!r}")


def schema_validators(schema_dir):
    documents = {}
    for name in (*DATASETS.values(), "common"):
        path = schema_dir / f"{name}.schema.json"
        document = json.loads(path.read_text(encoding="utf-8"))
        Draft202012Validator.check_schema(document)
        documents[name] = document
    registry = Registry().with_resources(
        (document["$id"], Resource.from_contents(document)) for document in documents.values()
    )
    return {
        filename: Draft202012Validator(documents[name], registry=registry, format_checker=FormatChecker())
        for filename, name in DATASETS.items()
    }


def validated_rows(path, validator, errors, seen):
    try:
        with path.open("rb") as research_file:
            for number, line in enumerate(research_file, 1):
                location = f"{path}:{number}"
                if not line.strip():
                    continue
                try:
                    row = json.loads(line.decode("utf-8"), object_pairs_hook=unique_object, parse_constant=reject_nonfinite)
                except ValueError as exc:
                    errors.append(f"{location}: {exc}")
                    continue
                schema_errors = sorted(validator.iter_errors(row), key=lambda error: error.json_path)
                if schema_errors:
                    errors.extend(f"{location}: {error.json_path}: {error.message}" for error in schema_errors)
                    continue
                record_id = row["id"]
                if record_id in seen:
                    errors.append(f"{location}: duplicate record ID {record_id!r}")
                    continue
                seen.add(record_id)
                yield location, row
    except OSError as exc:
        errors.append(f"{path}: {exc.strerror}")


def valid_gtin(code):
    if not GTIN.fullmatch(code) or not any(digit != "0" for digit in code):
        return False
    weighted_sum = sum(int(digit) * (3 if index % 2 == 0 else 1) for index, digit in enumerate(reversed(code[:-1])))
    return -weighted_sum % 10 == int(code[-1])


def product_errors(product, brand_ids):
    brand_id = product.get("brandId")
    if brand_id is not None and brand_id not in brand_ids:
        yield f"$.brandId: unknown brand ID {brand_id!r}"

    quantity = product.get("netQuantity")
    unit = product.get("netUnit")
    if quantity is not None:
        amount = Decimal(quantity)
        if not 0 < amount <= 1_000_000:
            yield "$.netQuantity: enter an amount greater than zero and at most 1,000,000"
        if unit == "UNIT" and amount != amount.to_integral_value():
            yield "$.netQuantity: UNIT requires a whole number"
    if product.get("familyId") == "ref-water" and unit not in {None, "ML", "L"}:
        yield "$.netUnit: ref-water requires ML or L when a unit is known"

    barcode = product.get("barcode")
    if barcode is not None:
        if not valid_gtin(barcode["value"]):
            yield "$.barcode.value: invalid GTIN or check digit"
        count = product.get("packCount")
        if count is not None and count > 1 and barcode["level"] != "OUTER_PACK":
            yield f"$.barcode.level: packCount {count} requires OUTER_PACK"
        entries = product.get("fieldEvidence", {}).get("barcode", [])
        if not any(
            entry["status"] == "CONFIRMED"
            and entry["method"] in {"ON_PACK", "MANUFACTURER_SPEC", "SUPPLIER_CATALOG", "PRODUCT_REGISTRY", "STAFF_OBSERVATION"}
            and entry["observedValue"] == barcode["value"]
            for entry in entries
        ):
            yield "$.barcode.value: confirmed evidence must contain the same printed GTIN"


def source_links(row):
    for field, entries in row.get("fieldEvidence", {}).items():
        for index, entry in enumerate(entries):
            yield f"$.fieldEvidence.{field}[{index}].sourceId", entry["sourceId"]
    for index, entry in enumerate(row.get("photoEvidence", [])):
        yield f"$.photoEvidence[{index}].sourceId", entry["sourceId"]


def validate_dataset(data_dir, schema_dir=ROOT / "schema", *, batch=None, supplements=()):
    validators = schema_validators(schema_dir)
    errors = []
    counts = {}
    source_ids = set()
    brand_ids = set()
    for filename, validator in validators.items():
        counts[filename] = 0
        paths = [data_dir / filename]
        if filename == "product-suggestions.jsonl" and batch is not None:
            paths = [batch]
        elif filename in {"brands.jsonl", "sources.jsonl"}:
            paths.extend(prefix.with_name(f"{prefix.name}-{filename}") for prefix in supplements)
        seen = set()
        for path in paths:
            for location, row in validated_rows(path, validator, errors, seen):
                counts[filename] += 1
                if filename == "sources.jsonl":
                    source_ids.add(row["id"])
                if filename == "brands.jsonl":
                    brand_ids.add(row["id"])
                for field, source_id in source_links(row):
                    if source_id not in source_ids:
                        errors.append(f"{location}: {field}: unknown source ID {source_id!r}")
                if filename == "product-suggestions.jsonl":
                    errors.extend(f"{location}: {error}" for error in product_errors(row, brand_ids))
    return counts, errors


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", nargs="?", type=Path, default=ROOT, help="directory containing the three JSONL files")
    parser.add_argument("--batch", type=Path, help="validate this product JSONL file against the directory's registries")
    parser.add_argument("--supplement", type=Path, action="append", default=[], help="filename prefix for an additional -brands.jsonl and -sources.jsonl pair")
    args = parser.parse_args(argv)
    try:
        counts, errors = validate_dataset(args.directory, batch=args.batch, supplements=args.supplement)
    except (OSError, ValueError, SchemaError) as exc:
        print(f"Could not load the local schemas: {exc}", file=sys.stderr)
        return 1
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    for filename, count in counts.items():
        print(f"{filename}: {count} validated rows")
    return 0


if __name__ == "__main__":
    sys.exit(main())
