#!/usr/bin/env python3
"""Reconcile local research inputs into a reproducible, offline staff release."""

import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
import sys
from tempfile import TemporaryDirectory

from reconcile_identity import reconcile_products
from staff_guide import render_guide
from validate import (
    ROOT, product_errors, reject_nonfinite, schema_validators, source_links, unique_object,
    validate_dataset, validated_rows,
)


GOAL = 10_000
SCHEMA_DIR = ROOT / "schema"
VERSION = re.compile(r"v[1-9][0-9]*")
RELEASE_FILES = (
    "product-suggestions.jsonl", "brands.jsonl", "sources.jsonl", "identity-reviews.jsonl",
    "manifest.json", "guide-produits-togo.html",
)


def discover_batches(folder):
    """Keep the original pilot ahead of the subsequent batches."""
    excluded = ("-leads", "-sources", "-brands")
    return sorted(
        (path for path in folder.glob("*.jsonl") if not path.stem.endswith(excluded)),
        key=lambda path: (path.stem != "pilot-100", path.name),
    )


def input_files(data_dir, batch_files):
    files = {name: [data_dir / name] for name in RELEASE_FILES[:3]}
    for batch in batch_files:
        files["product-suggestions.jsonl"].append(batch)
        for suffix, name in (("leads", "product-suggestions.jsonl"), ("brands", "brands.jsonl"),
                             ("sources", "sources.jsonl")):
            path = batch.with_name(f"{batch.stem}-{suffix}.jsonl")
            if path.exists():
                files[name].append(path)
    if any(len({path.resolve() for path in paths}) != len(paths) for paths in files.values()):
        raise ValueError("The same input file was selected more than once.")
    return files


def load_inputs(files):
    validators = schema_validators(SCHEMA_DIR)
    errors = []
    records = {name: {} for name in files}
    for name in ("sources.jsonl", "brands.jsonl", "product-suggestions.jsonl"):
        for path in files[name]:
            for location, record in validated_rows(path, validators[name], errors, set()):
                record_id = record["id"]
                if record_id in records[name]:
                    previous_location, previous = records[name][record_id]
                    if previous != record:
                        errors.append(f"{location}: conflicting ID {record_id!r}, first defined at {previous_location}")
                    continue
                records[name][record_id] = (location, record)

    source_ids, brand_ids = records["sources.jsonl"].keys(), records["brands.jsonl"].keys()
    for name, entries in records.items():
        for location, row in entries.values():
            for field, source_id in source_links(row):
                if source_id not in source_ids:
                    errors.append(f"{location}: {field}: unknown source ID {source_id!r}")
            if name == "product-suggestions.jsonl":
                errors.extend(f"{location}: {message}" for message in product_errors(row, brand_ids))

    if errors:
        raise ValueError("\n".join(errors))
    products = [row for _, row in records["product-suggestions.jsonl"].values() if not row["synthetic"]]
    brands = [row for _, row in records["brands.jsonl"].values() if not row["synthetic"]]
    sources = [row for _, row in records["sources.jsonl"].values() if not row["synthetic"]]
    real_sources = {row["id"] for row in sources}
    real_brands = {row["id"] for row in brands}
    for row in (*brands, *products):
        if any(source_id not in real_sources for _, source_id in source_links(row)):
            raise ValueError(f"{row['id']}: real record references a synthetic source.")
        if row.get("brandId") is not None and row["brandId"] not in real_brands:
            raise ValueError(f"{row['id']}: real record references a synthetic brand.")
    return products, sorted(brands, key=lambda row: row["id"]), sorted(sources, key=lambda row: row["id"])


def local_market_sources(product, by_source):
    if product["marketStatus"] != "EVIDENCED":
        return set()
    return {
        entry["sourceId"]
        for entry in product["fieldEvidence"].get("marketStatus", [])
        if entry["status"] == "CONFIRMED" and by_source[entry["sourceId"]]["marketCountry"] == "TG"
    }


def still_to_check(row):
    review_fields = ("category", "subcategory", "familyId", "grossWeightGrams", "barcode")
    return (
        any(check["reason"] != "NOT_APPLICABLE" for check in row["missingChecks"])
        or any(row[field] is None for field in review_fields)
        or not row["photoEvidence"]
    )


def coverage(products, sources, reviews):
    by_source = {row["id"]: row for row in sources}
    blocking = [review for review in reviews if review.get("blocking")]
    blocked_ids = {record_id for review in blocking for record_id in review["recordIds"]}
    counts = dict(
        exactGoal=GOAL, verifiedUnique=0, verifiedWithChecks=0, incomplete=0, marketUnconfirmed=0,
        conflicts=len(blocking), affectedByConflicts=0,
        awaitingCategory=0,
        reviewEntries=sum("survivorId" not in review for review in reviews),
    )
    categories = defaultdict(Counter)
    channels = defaultdict(set)
    for row in products:
        category = categories[row["category"] or "UNASSIGNED"]
        market_sources = local_market_sources(row, by_source)
        if row["id"] in blocked_ids:
            key = "affectedByConflicts"
        elif row["identityStatus"] != "EVIDENCE_BACKED":
            key = "incomplete"
        elif not market_sources:
            key = "marketUnconfirmed"
        else:
            key = "verifiedUnique"
            if not row["category"]:
                counts["awaitingCategory"] += 1
            if still_to_check(row):
                counts["verifiedWithChecks"] += 1
                category["verifiedWithChecks"] += 1
            for source_id in market_sources:
                channels[by_source[source_id]["kind"]].add(row["id"])
        counts[key] += 1
        category[key] += 1
    counts["remainingToGoal"] = max(GOAL - counts["verifiedUnique"], 0)
    counts["productRecords"] = len(products)
    return counts, dict(categories), {kind: len(pack_ids) for kind, pack_ids in channels.items()}


def source_rights(sources):
    return {
        "factsReuse": dict(Counter(source["factsReuse"] for source in sources)),
        "imageReuse": dict(Counter(source["imageReuse"] for source in sources)),
        "bySource": [
            {"id": source["id"], "factsReuse": source["factsReuse"], "imageReuse": source["imageReuse"]}
            for source in sources
        ],
    }


def curator_reviews(path, products, sources):
    if not path.is_file():
        return []
    by_id = {row["id"] for row in products}
    rows = []
    for line_number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        review = json.loads(line, object_pairs_hook=unique_object, parse_constant=reject_nonfinite)
        expected = {"type", "recordIds", "candidateRecordIds", "sourceIds", "reasonFr", "actionFr", "blocking"}
        location = f"{path}:{line_number}"
        if (not isinstance(review, dict) or review.keys() != expected or review["type"] != "CURATOR_HOLD"
                or review["blocking"] is not True):
            raise ValueError(f"{location}: invalid curator hold.")
        for field in ("reasonFr", "actionFr"):
            if not isinstance(review[field], str) or not review[field].strip() or len(review[field]) > 500:
                raise ValueError(f"{location}: {field} must contain a short explanation.")
        for field, ids in (("recordIds", by_id), ("candidateRecordIds", by_id), ("sourceIds", sources)):
            values = review[field]
            if (not isinstance(values, list) or not values and field != "candidateRecordIds"
                    or any(not isinstance(value, str) or value not in ids for value in values)):
                raise ValueError(f"{location}: {field} must reference existing IDs.")
        rows.append(review)
    return rows


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def dump_jsonl(path, rows):
    with path.open("w", encoding="utf-8", newline="\n") as output:
        for row in rows:
            output.write(json.dumps(row, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n")


def write_release(stage, version, files, curator_path, library_export):
    raw, brands, sources = load_inputs(files)
    by_source = {row["id"]: row for row in sources}
    holds = curator_reviews(curator_path, raw, by_source)
    held_ids = {record_id for review in holds for record_id in review["recordIds"]}
    candidates = [
        dict(row, identityStatus="NEEDS_REVIEW") if row["id"] in held_ids else row for row in raw
    ]
    products, reviews = reconcile_products(candidates, by_source)
    survivors = {
        record_id: review["survivorId"]
        for review in reviews if "survivorId" in review
        for record_id in review["recordIds"]
    }
    for hold in holds:
        hold["candidateRecordIds"] = list(dict.fromkeys(
            survivors.get(record_id, record_id) for record_id in hold["candidateRecordIds"]
        ))
    reviews.extend(holds)
    products.sort(key=lambda row: row["id"])
    reviews.sort(key=lambda review: (review["type"], review["recordIds"]))
    counts, categories, channels = coverage(products, sources, reviews)
    counts.update(inputProducts=len(raw), brands=len(brands), sources=len(sources),
                  mergedRecords=len(raw) - len(products))
    library = {"status": "NOT_PROVIDED", "possibleMatches": 0}
    if library_export is not None:
        from research_library_match import find_library_matches

        library, matches = find_library_matches(library_export, products, brands)
        reviews.extend(matches)
        counts["libraryMatches"] = library["possibleMatches"]
    manifest = {
        "releaseVersion": version,
        "schemaVersion": 1,
        "counts": counts,
        "byCategory": categories,
        "byMarketSourceKind": channels,
        "sourceRights": source_rights(sources),
        "libraryExport": library,
        "inputs": {
            name: [{"filename": path.name, "sha256": digest(path)} for path in paths]
            for name, paths in files.items()
        },
        "files": {},
    }
    if curator_path.is_file():
        manifest["inputs"]["curatorReviews"] = [{"filename": curator_path.name, "sha256": digest(curator_path)}]
    manifest["schemas"] = {path.name: digest(path) for path in sorted(SCHEMA_DIR.glob("*.json"))}
    for name, rows in zip(RELEASE_FILES[:4], (products, brands, sources, reviews), strict=True):
        dump_jsonl(stage / name, rows)

    _, errors = validate_dataset(stage, schema_dir=SCHEMA_DIR)
    if errors:
        raise ValueError("Generated records failed validation:\n" + "\n".join(errors))

    (stage / "guide-produits-togo.html").write_text(
        render_guide(products, brands, sources, reviews, manifest), encoding="utf-8", newline="\n",
    )
    manifest["files"] = {
        name: {"sha256": digest(stage / name), "bytes": (stage / name).stat().st_size}
        for name in RELEASE_FILES if name != "manifest.json"
    }
    (stage / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, sort_keys=True, indent=2) + "\n", encoding="utf-8", newline="\n",
    )
    return counts


def build_release(data_dir, batch_files, release_root, version, *, library_export=None, check=False):
    if not VERSION.fullmatch(version):
        raise ValueError("Use a release version such as v1 or v2.")
    files = input_files(data_dir, batch_files)
    target = release_root / version
    if not check:
        release_root.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix=".reconcile-", dir=release_root) as tmp:
        stage = Path(tmp) / version
        stage.mkdir()
        counts = write_release(stage, version, files, data_dir / "identity-review.jsonl", library_export)
        if target.is_dir():
            differences = [
                name for name in RELEASE_FILES if not (target / name).is_file()
                or digest(stage / name) != digest(target / name)
            ]
            if differences:
                raise ValueError(f"{target}: release differs in {', '.join(differences)}. Use a new version for updated inputs.")
        elif check:
            raise ValueError(f"{target}: release is missing.")
        else:
            stage.rename(target)
    return target, counts


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, default=ROOT, help="directory with the three input registries")
    parser.add_argument("--batch", action="append", type=Path, help="batch JSONL path in precedence order, repeatable")
    parser.add_argument("--library-export", type=Path, help="optional authorized packaged-item identity export")
    parser.add_argument("--output-root", type=Path, default=ROOT / "releases")
    parser.add_argument("--version", default="v1")
    parser.add_argument("--check", action="store_true", help="compare a rebuild with an existing release")
    args = parser.parse_args(argv)
    try:
        paths = args.batch if args.batch is not None else discover_batches(args.data_dir / "batches")
        target, counts = build_release(
            args.data_dir, paths, args.output_root, args.version,
            library_export=args.library_export, check=args.check,
        )
    except (OSError, ValueError) as exc:
        print(exc, file=sys.stderr)
        return 1
    print(f"{target}: {counts['verifiedUnique']} verified, {counts['incomplete']} incomplete, "
          f"{counts['conflicts']} blocking conflicts, {counts['remainingToGoal']} remaining to target")
    return 0


if __name__ == "__main__":
    sys.exit(main())
