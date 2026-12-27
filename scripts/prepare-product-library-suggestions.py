#!/usr/bin/env python3
"""Project Sequo's approved pilot selection into a read-only API snapshot."""

import argparse
from collections import Counter, defaultdict
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re
import sys
import tempfile
import unicodedata


RESOURCE = Path(__file__).resolve().parents[1] / "src/main/resources/product-library-suggestions/snapshot.json"
PILOT_SCOPE = Path(__file__).with_name("product-library-pilot-v1.json")
RELEASE_INPUTS = {
    "product-suggestions.jsonl": ("tgo-pack-", "productRecords", 128 * 1024 * 1024),
    "brands.jsonl": ("tgo-brand-", "brands", 32 * 1024 * 1024),
    "sources.jsonl": ("tgo-source-", "sources", 32 * 1024 * 1024),
    "identity-reviews.jsonl": (None, None, 16 * 1024 * 1024),
}
MAX_ITEMS = 20_000
MAX_SNAPSHOT_BYTES = 32 * 1024 * 1024
TEXT_FIELDS = {
    "name": 120, "nameFr": 120, "nameEn": 120, "subcategory": 120,
    "variant": 100, "packagingMaterial": 120,
}
PACK_FIELDS = {"variant", "packagingMaterial", "packType", "netQuantity", "netUnit", "packCount", "barcode"}
IDENTITY_FIELDS = {"category", "brand", "packType", "netQuantity", "netUnit", "packCount"}
VERIFIED_BARCODE_METHODS = {"ON_PACK", "MANUFACTURER_SPEC", "SUPPLIER_CATALOG", "PRODUCT_REGISTRY", "STAFF_OBSERVATION"}
WEIGHT_METHODS = {"DOCUMENTED_MEASUREMENT", "MANUFACTURER_SPEC", "SUPPLIER_CATALOG"}
PACK_TYPES = {
    "BOTTLE", "CAN", "BAG", "BOX", "JAR", "POUCH", "CARTON", "TUB", "SACHET", "PACK", "TIN", "TUBE", "OTHER",
}
UNITS = {"ML", "L", "G", "KG", "UNIT"}
SAFE_TOKEN = re.compile(r"[a-z0-9][a-z0-9-]{0,99}\Z")
FIELD_NAME = re.compile(r"[a-z][A-Za-z0-9]{0,39}\Z")
GTIN = re.compile(r"(?:[0-9]{8}|[0-9]{12,14})\Z")
DECIMAL = re.compile(r"(?:0|[1-9][0-9]{0,6})(?:\.[0-9]{1,6})?\Z")
UNSAFE_TEXT = re.compile(
    r"[<>]|&(?:lt|gt|#0*60|#x0*3c);|(?:https?|ftp|mailto|data|javascript)\s*:|www\.|"
    r"\b[\w.+-]+@[\w.-]+\.[a-z]{2,}\b|\b(?:FCFA|CFA|XOF|USD|EUR)\b|[€$]",
    re.IGNORECASE,
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def strict_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "Duplicate JSON object key.")
        result[key] = value
    return result


def invalid_number(_value):
    raise ValueError("Non-finite JSON number.")


def decode(data):
    value = json.loads(data, object_pairs_hook=strict_object, parse_constant=invalid_number)
    require(isinstance(value, dict), "Expected a JSON object.")
    return value


def read_bounded(path, limit):
    with path.open("rb") as stream:
        content = stream.read(limit + 1)
    require(len(content) <= limit, f"Release file exceeds its limit: {path.name}.")
    return content


def read_release(directory):
    manifest_data = read_bounded(directory / "manifest.json", 8 * 1024 * 1024)
    manifest = decode(manifest_data)
    version = manifest["releaseVersion"]
    require(manifest["schemaVersion"] == 1 and re.fullmatch(r"v[1-9][0-9]{0,5}", version),
            "Unsupported research manifest version.")
    datasets = {}
    for filename, (prefix, count_key, limit) in RELEASE_INPUTS.items():
        payload = read_bounded(directory / filename, limit)
        expected = manifest["files"][filename]
        require(expected["bytes"] == len(payload) and expected["sha256"] == sha256(payload),
                f"Release file does not match the manifest: {filename}.")
        rows = [decode(line) for line in payload.splitlines() if line.strip()]
        if prefix is None:
            datasets[filename] = rows
            continue
        require(len(rows) == manifest["counts"][count_key], f"Unexpected row count: {filename}.")
        index = {}
        for row in rows:
            id_value = row["id"]
            require(SAFE_TOKEN.fullmatch(id_value) and id_value.startswith(prefix) and id_value not in index,
                    f"Invalid or duplicate record ID: {filename}.")
            require(row["schemaVersion"] == 1 and row.get("synthetic") is False,
                    f"Unsupported or synthetic record in reviewed release: {filename}.")
            index[id_value] = row
        datasets[filename] = index
    require(len(datasets["product-suggestions.jsonl"]) <= MAX_ITEMS, "Too many suggestions for one snapshot.")
    return version, sha256(manifest_data), datasets


def plain_text(value, limit=120):
    if not isinstance(value, str) or not value.strip() or UNSAFE_TEXT.search(value):
        return None
    value = unicodedata.normalize("NFC", value.strip())
    if len(value.encode("utf-16-le")) // 2 > limit or any(unicodedata.category(c).startswith("C") for c in value):
        return None
    return value


def normalized(value):
    decomposed = unicodedata.normalize("NFKD", value.casefold())
    return "".join(character for character in decomposed if character.isalnum())


def safe_token(value):
    return value if isinstance(value, str) and SAFE_TOKEN.fullmatch(value) else None


def observations(row, sources):
    return {
        field: [entry for entry in entries if sources[entry["sourceId"]]["factsReuse"] in {"PERMITTED", "REFERENCE_ONLY"}]
        for field, entries in row.get("fieldEvidence", {}).items()
    }


def supported(evidence, field, value=None, *, methods=None, proposed=False):
    allowed = {"CONFIRMED", "PROPOSED"} if proposed else {"CONFIRMED"}
    return any(
        entry["status"] in allowed
        and (value is None or entry["observedValue"] == str(value))
        and (methods is None or entry["method"] in methods)
        for entry in evidence.get(field, [])
    )


def aliases(row, evidence, display_name):
    return list(dict.fromkeys(
        text for raw in row.get("aliases", [])
        if (text := plain_text(raw)) and text != display_name and supported(evidence, "aliases", raw)
    ))[:15]


def projected_brand(brand, sources):
    evidence = observations(brand, sources)
    name = plain_text(brand.get("canonicalName"))
    if name and supported(evidence, "canonicalName", brand["canonicalName"]):
        return {"researchId": brand["id"], "name": name, "aliases": aliases(brand, evidence, name)}
    return None


def valid_gtin(code):
    return (GTIN.fullmatch(code) and code.strip("0")
            and sum(int(digit) * (3 if index % 2 else 1) for index, digit in enumerate(reversed(code))) % 10 == 0)


def verified_barcode(row, evidence, count):
    barcode = row.get("barcode") or {}
    value, level = barcode.get("value"), barcode.get("level")
    if (count is not None and isinstance(value, str) and valid_gtin(value)
            and level == ("OUTER_PACK" if count > 1 else "SINGLE_ITEM")
            and supported(evidence, "barcode", value, methods=VERIFIED_BARCODE_METHODS)):
        return {"value": value, "level": level}
    return None


def canonical_field(field):
    field = {"brandStatus": "brand", "brandId": "brand", "barcode.level": "barcode"}.get(field, field)
    require(FIELD_NAME.fullmatch(field), "Invalid evidence field name.")
    return field


def blocking_fields(reviews, product_ids):
    result = defaultdict(set)
    for review in reviews:
        if review["blocking"] is not True:
            continue
        for product_id in review["recordIds"]:
            require(product_id in product_ids, "A blocking review references an unknown suggestion.")
            result[product_id].update(map(canonical_field, review.get("fields") or ["identity"]))
    return result


def project(row, brands, sources, held):
    evidence = observations(row, sources)
    checks = row.get("missingChecks", [])
    conflicting = set(held)
    conflicting.update(canonical_field(check["field"]) for check in checks if check["reason"] == "CONFLICT")
    conflicting.update(canonical_field(field) for field, entries in evidence.items()
                       if any(entry["status"] == "CONFLICTING" for entry in entries))
    withheld = conflicting | (PACK_FIELDS if "identity" in conflicting else set())
    result = {"id": row["id"]}
    confirmed = set()

    def put(field, value, is_confirmed):
        if value is not None and field not in withheld:
            result[field] = value
            if is_confirmed:
                confirmed.add(field)

    for field, limit in TEXT_FIELDS.items():
        raw = row.get(field)
        known = supported(evidence, field, raw)
        if known or (field == "subcategory" and supported(evidence, field, raw, proposed=True)):
            put(field, plain_text(raw, limit), known)
    name = next((text for field in ("name", "nameFr", "nameEn") if (text := plain_text(row.get(field)))), None)
    require(name, f"Suggestion has no safe display name: {row['id']}.")
    result.setdefault("name", name)

    brand = brands.get(row.get("brandId"))
    brand_status = row.get("brandStatus")
    if brand_status == "BRANDED" and brand:
        names = {normalized(item) for item in [brand["name"], *brand["aliases"]]}
        known = any(entry["status"] == "CONFIRMED" and normalized(entry["observedValue"]) in names
                    for entry in evidence.get("brandStatus", []))
        # A proposed brand aids review and search. Confirmed fields govern exact matching.
        put("brand", brand, known)
        if "brand" in result and known:
            put("unbranded", False, True)
    elif brand_status == "UNBRANDED" and "brand" not in withheld and supported(evidence, "brandStatus"):
        put("unbranded", True, True)

    for field in ("category", "familyId"):
        raw = row.get(field)
        if supported(evidence, field, raw, proposed=True):
            put(field, safe_token(raw), supported(evidence, field, raw))

    pack_type = row.get("packType")
    if pack_type in PACK_TYPES and supported(evidence, "packType", pack_type):
        put("packType", pack_type, True)
    amount, unit = row.get("netQuantity"), row.get("netUnit")
    if (isinstance(amount, str) and DECIMAL.fullmatch(amount)
            and 0 < Decimal(amount) <= 1_000_000 and unit in UNITS
            and (unit != "UNIT" or Decimal(amount) == Decimal(amount).to_integral_value())
            and {"netQuantity", "netUnit"}.isdisjoint(withheld)
            and all(supported(evidence, field) for field in ("netQuantity", "netUnit"))):
        quantity = Decimal(amount)
        # Six decimal places and the validated range keep every value below
        # the precision limit of the shortest round-trip JSON decimal.
        put("netQuantity", int(quantity) if quantity == quantity.to_integral_value() else float(quantity), True)
        put("netUnit", unit, True)
    count = row.get("packCount")
    if type(count) is int and 1 <= count <= 1000 and supported(evidence, "packCount", count):
        put("packCount", count, True)

    weight = row.get("grossWeightGrams")
    if type(weight) is int and 1 <= weight <= 1_000_000 and supported(evidence, "grossWeightGrams", weight, methods=WEIGHT_METHODS):
        put("grossWeightGrams", weight, True)
    if row["identityStatus"] == "EVIDENCE_BACKED" and not conflicting.intersection(PACK_FIELDS | {"identity", "brand"}):
        put("barcode", verified_barcode(row, evidence, result.get("packCount")), True)

    source_ids = {entry["sourceId"] for entries in evidence.values() for entry in entries if entry["status"] == "CONFIRMED"}
    market_sources = {entry["sourceId"] for entry in evidence.get("marketStatus", [])
                      if entry["status"] == "CONFIRMED" and sources[entry["sourceId"]]["marketCountry"] == "TG"}
    identity_status, market_status = row["identityStatus"], row["marketStatus"]
    require(identity_status in {"LEAD", "EVIDENCE_BACKED", "NEEDS_REVIEW"}
            and market_status in {"NOT_CHECKED", "EVIDENCED", "INCONCLUSIVE"}, "Unsupported evidence status.")
    expected = IDENTITY_FIELDS | {"familyId"}
    if result.get("unbranded") is True:
        expected -= {"brand"}
    completeness = "INCOMPLETE"
    if conflicting or identity_status == "NEEDS_REVIEW":
        completeness = "NEEDS_REVIEW"
    elif (identity_status == "EVIDENCE_BACKED" and (expected - {"familyId"}) <= result.keys() and market_sources
          and confirmed.intersection({"name", "nameFr", "nameEn"})
          and ("brand" in confirmed or result.get("unbranded") is True)):
        completeness = "COMPLETE"
    if "identity" in conflicting:
        confirmed.difference_update({"name", "nameFr", "nameEn"})
    unchecked = {
        canonical_field(check["field"]) for check in checks if check["reason"] not in {"CONFLICT", "NOT_APPLICABLE"}
    }
    result.update(
        aliases=aliases(row, evidence, name) if "identity" not in conflicting else [],
        completeness=completeness,
        evidence={
            "identityStatus": identity_status,
            "marketStatus": "INCONCLUSIVE" if market_status == "EVIDENCED" and not market_sources else market_status,
            "confirmedFields": sorted(confirmed),
            "marketSourceCount": len(market_sources),
            "sourceCount": len(source_ids),
        },
        missingFields=sorted((expected | unchecked) - result.keys() - conflicting),
        conflictingFields=sorted(conflicting),
    )
    return result


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


def pilot_ids(version, manifest_digest, products):
    scope = decode(read_bounded(PILOT_SCOPE, 16 * 1024))
    require(scope["researchRelease"] == version and scope["manifestSha256"] == manifest_digest,
            "The research manifest does not match the approved pilot release.")
    ids = scope["productIds"]
    require(isinstance(ids, list) and len(ids) == 100
            and all(isinstance(key, str) and key in products for key in ids)
            and len(set(ids)) == 100,
            "The approved pilot must contain exactly 100 distinct suggestions from the release.")
    return set(ids)


def prepare(directory):
    version, manifest_digest, datasets = read_release(directory)
    sources = datasets["sources.jsonl"]
    products = datasets["product-suggestions.jsonl"]
    approved = pilot_ids(version, manifest_digest, products)
    brands = {
        key: brand for key, row in datasets["brands.jsonl"].items()
        if (brand := projected_brand(row, sources))
    }
    holds = blocking_fields(datasets["identity-reviews.jsonl"], products.keys())
    items = [project(row, brands, sources, holds[key]) for key, row in sorted(products.items())]
    codes = Counter(row["barcode"]["value"].zfill(14) for row in items if "barcode" in row)
    for row in items:
        if "barcode" in row and codes[row["barcode"]["value"].zfill(14)] > 1:
            del row["barcode"]
            row["completeness"] = "NEEDS_REVIEW"
            row["conflictingFields"] = sorted(set(row["conflictingFields"]) | {"barcode"})
            row["missingFields"] = [field for field in row["missingFields"] if field != "barcode"]
            row["evidence"]["confirmedFields"].remove("barcode")
    items = [row for row in items if row["id"] in approved]
    for row in items:
        require(row["completeness"] == "COMPLETE" and not row["conflictingFields"]
                and row["evidence"]["identityStatus"] == "EVIDENCE_BACKED"
                and row["evidence"]["marketStatus"] == "EVIDENCED",
                f"Approved suggestion is missing exact-pack or Togo evidence: {row['id']}.")
    revision = f"{version}-pilot-{sha256(encode([manifest_digest, items]).encode())[:24]}"
    # One row per line keeps the generated resource diff reviewable.
    payload = ('{"revision":' + encode(revision) + ',"items":[\n' + ",\n".join(map(encode, items)) + '\n]}\n').encode()
    require(len(payload) <= MAX_SNAPSHOT_BYTES, "The snapshot exceeds the API resource size limit.")
    return payload


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("release", type=Path, help="Local reviewed research release directory")
    parser.add_argument("--output", type=Path, default=RESOURCE)
    parser.add_argument("--check", action="store_true", help="Compare the existing resource with the projection")
    args = parser.parse_args(argv)
    try:
        snapshot = prepare(args.release)
        if args.check:
            require(args.output.read_bytes() == snapshot, "The reviewed release differs from the snapshot.")
        else:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.NamedTemporaryFile(dir=args.output.parent, prefix=".snapshot-", delete=False) as temporary:
                staged = Path(temporary.name)
                try:
                    temporary.write(snapshot)
                    temporary.close()
                    staged.chmod(0o644)
                    staged.replace(args.output)
                finally:
                    staged.unlink(missing_ok=True)
    except (OSError, ValueError, TypeError, KeyError) as error:
        print(f"Snapshot generation failed: {error}", file=sys.stderr)
        return 1
    status = Counter(row["completeness"] for row in decode(snapshot)["items"])
    print(f"Reviewed suggestion snapshot: {sum(status.values())} rows ({', '.join(f'{key}={value}' for key, value in sorted(status.items()))}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
