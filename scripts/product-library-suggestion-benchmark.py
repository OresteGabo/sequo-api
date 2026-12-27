#!/usr/bin/env python3
"""Generate synthetic suggestions and measure the real suggestions route on an isolated local API."""

import argparse
from contextlib import closing
import hashlib
import http.client
import json
import math
from pathlib import Path
import platform
import sys
import tempfile
import time
from urllib.parse import urlencode, urlsplit


SNAPSHOT = Path("product-library-suggestions/snapshot.json")
SUGGESTIONS_PATH = "/api/admin/web/catalog/packaged-items/suggestions"
ID_PREFIX = "tgo-pack-acceptance-"
DEFAULT_GENERATED = 10_000
ACCEPTANCE_COUNT = 7
LEADING_ZERO_GTIN = "040281000016"
OUTER_GTIN = "10040281000013"
KNOWN_BRAND = {
    "researchId": "tgo-brand-acceptance-clairive",
    "name": "Clairive Démo",
    "aliases": ["Clairive Essai"],
}
NEW_BRAND = {
    "researchId": "tgo-brand-acceptance-bellecime",
    "name": "Bellecime Démo",
    "aliases": ["Bellecime Essai"],
}
CONFIRMED_WATER_FIELDS = (
    "name", "nameFr", "nameEn", "brand", "unbranded", "category", "subcategory", "familyId",
    "variant", "packagingMaterial", "packType", "netQuantity", "netUnit", "packCount",
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def dataset_revision(generated_count):
    return f"acceptance-synthetic-v1-{generated_count + ACCEPTANCE_COUNT}"


def water_pack(key, name_en, name_fr, quantity, unit, barcode=None, *, brand=KNOWN_BRAND,
               pack_type="BOTTLE", count=1, material="Plastique", aliases=()):
    return {
        "id": ID_PREFIX + key,
        "name": name_en,
        "nameFr": name_fr,
        "nameEn": name_en,
        "brand": brand,
        "unbranded": False,
        "category": "grocery",
        "subcategory": "Boissons",
        "familyId": "ref-water",
        "variant": "Plate",
        "packagingMaterial": material,
        "packType": pack_type,
        "netQuantity": quantity,
        "netUnit": unit,
        "packCount": count,
        "barcode": None if barcode is None else {
            "value": barcode, "level": "OUTER_PACK" if count > 1 else "SINGLE_ITEM",
        },
        "aliases": list(aliases),
        "completeness": "COMPLETE" if barcode else "NEEDS_REVIEW",
        "evidence": {
            "identityStatus": "EVIDENCE_BACKED" if barcode else "NEEDS_REVIEW",
            "marketStatus": "EVIDENCED",
            "confirmedFields": [
                *CONFIRMED_WATER_FIELDS, *(["barcode"] if barcode else []), *(["aliases"] if aliases else []),
            ],
            "sourceCount": 2,
            "marketSourceCount": 1,
        },
        "missingFields": ["grossWeightGrams"],
        "conflictingFields": [] if barcode else ["barcode"],
    }


def acceptance_packs():
    return [
        water_pack(
            "bottle-500", "Clairive Demo mineral water 500 mL", "Eau minérale Clairive Démo 500 mL",
            500, "ML", LEADING_ZERO_GTIN, aliases=("Source d'essai Clairive",),
        ),
        water_pack(
            "bottle-1l", "Clairive Demo mineral water 1 L", "Eau minérale Clairive Démo 1 L",
            1, "L", "040281000023",
        ),
        water_pack(
            "glass-500", "Clairive Demo mineral water 500 mL glass bottle",
            "Eau minérale Clairive Démo 500 mL en verre", 500, "ML", "040281000030", material="Verre",
        ),
        water_pack(
            "carton-12", "Clairive Demo mineral water carton of 12",
            "Carton de 12 eaux minérales Clairive Démo", 500, "ML", OUTER_GTIN,
            pack_type="CARTON", count=12, material="Carton",
        ),
        water_pack(
            "missing-brand", "Bellecime Demo mineral water 330 mL", "Eau minérale Bellecime Démo 330 mL",
            330, "ML", "040281000054", brand=NEW_BRAND,
        ),
        water_pack(
            "barcode-conflict", "Clairive Demo mineral water 600 mL", "Eau minérale Clairive Démo 600 mL",
            600, "ML",
        ),
        water_pack(
            "existing-item", "Clairive Demo mineral water 750 mL", "Eau minérale Clairive Démo 750 mL",
            750, "ML", "040281000078",
        ),
    ]


def performance_pack(index):
    suffix = f"{index:05d}"
    grocery = index % 2 == 0
    category = "grocery" if grocery else "home"
    code = "040282" + suffix
    check_digit = -sum(int(digit) * (3 if offset % 2 == 0 else 1)
                       for offset, digit in enumerate(reversed(code))) % 10
    return {
        "id": ID_PREFIX + "load-" + suffix,
        "name": f"Synthetic batch item {suffix}",
        "nameFr": f"Essai volumétrique article {suffix}",
        "brand": {
            "researchId": f"tgo-brand-acceptance-load-{index % 97:02d}",
            "name": f"Gamme synthétique {index % 97:02d}",
            "aliases": [],
        },
        "unbranded": False,
        "category": category,
        "subcategory": "Boissons" if grocery else "Entretien",
        "familyId": "ref-water" if grocery else None,
        "variant": "Lot de charge " + suffix,
        "packagingMaterial": "Plastique",
        "packType": "BOTTLE",
        "netQuantity": 500,
        "netUnit": "ML",
        "packCount": 1,
        "barcode": {"value": code + str(check_digit), "level": "SINGLE_ITEM"},
        "aliases": [f"Stress vignette {suffix}"],
        "completeness": "COMPLETE",
        "evidence": {
            "identityStatus": "EVIDENCE_BACKED",
            "marketStatus": "EVIDENCED",
            "confirmedFields": ["name", "nameFr", "packType", "netQuantity", "netUnit", "packCount", "barcode"],
            "sourceCount": 1,
            "marketSourceCount": 1,
        },
        "missingFields": ["grossWeightGrams"],
        "conflictingFields": [],
    }


def generate(args):
    directory = args.directory.resolve()
    require(any(directory.is_relative_to(base.resolve()) for base in (Path(tempfile.gettempdir()), Path("/tmp"))),
            "Generate this synthetic snapshot in a temporary directory.")
    records = acceptance_packs() + [performance_pack(index) for index in range(args.generated_count)]
    data = {"revision": dataset_revision(args.generated_count), "items": records}
    encoded = (json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
    target = directory / SNAPSHOT
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("xb") as file:
        file.write(encoded)
    print(json.dumps({
        "resourceRoot": str(directory), "snapshot": str(target), "revision": data["revision"],
        "count": len(records), "synthetic": True, "bytes": len(encoded), "sha256": hashlib.sha256(encoded).hexdigest(),
    }, ensure_ascii=False, indent=2))


class API:
    def __init__(self, base_url, token_file):
        parsed = urlsplit(base_url)
        require(parsed.scheme == "http" and parsed.hostname in {"127.0.0.1", "::1"} and parsed.port
                and not parsed.username and not parsed.password and parsed.path in {"", "/"}
                and not parsed.query and not parsed.fragment,
                "Use the isolated API on an explicit loopback port, such as http://127.0.0.1:18083.")
        token = token_file.read_text().strip()
        require(token and not any(character.isspace() for character in token), "Invalid fixture token file.")
        self.authorization = {"Authorization": "Bearer " + token, "Accept": "application/json"}
        self.connection = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=10)
        self.rate_limit_retries = 0
        self.next_request = 0.0

    def close(self):
        self.connection.close()

    def get(self, params, *, status=200, suffix="", signed_in=True):
        headers = self.authorization if signed_in else {"Accept": "application/json"}
        expected = (status,) if isinstance(status, int) else status
        path = SUGGESTIONS_PATH + suffix + "?" + urlencode(params)
        for attempt in range(4):
            time.sleep(max(self.next_request - time.perf_counter(), 0))
            started = time.perf_counter()
            self.next_request = started + 0.225
            self.connection.request("GET", path, headers=headers)
            with self.connection.getresponse() as response:
                data = response.read(2_000_001)
                require(len(data) <= 2_000_000, "Suggestion response exceeded the benchmark safety bound.")
                code = response.status
                retry_after = response.getheader("Retry-After")
            if code == 429 and attempt < 3 and code not in expected:
                require(retry_after and retry_after.isdecimal() and 1 <= int(retry_after) <= 60,
                        "The local API throttled without a usable Retry-After header.")
                self.rate_limit_retries += 1
                time.sleep(int(retry_after))
                continue
            require(code in expected, f"GET {path} returned {code}, expected {status}.")
            value = json.loads(data)
            return value, (time.perf_counter() - started) * 1_000


def rows_with_revision(page, revision):
    require(page.get("datasetRevision") == revision, "The API must use the generated synthetic snapshot.")
    return [result["suggestion"] for result in page["items"]]


def check_response_contract(api, revision, args):
    for query in ("Eau minerale Clairive Demo 500 mL", "Clairive Demo mineral water 500 mL",
                  "Clairive Essai", "Source d'essai Clairive"):
        page, _ = api.get({"q": query})
        require(ID_PREFIX + "bottle-500" in {row["id"] for row in rows_with_revision(page, revision)},
                f"Expected the fixture for search {query}.")
    for params, target, code, level in (
        ({"q": LEADING_ZERO_GTIN}, "bottle-500", LEADING_ZERO_GTIN, "SINGLE_ITEM"),
        ({"barcode": LEADING_ZERO_GTIN.zfill(14)}, "bottle-500", LEADING_ZERO_GTIN, "SINGLE_ITEM"),
        ({"barcode": OUTER_GTIN}, "carton-12", OUTER_GTIN, "OUTER_PACK"),
    ):
        page, _ = api.get(params)
        rows = rows_with_revision(page, revision)
        require([row["id"] for row in rows] == [ID_PREFIX + target], "Expected exactly one barcode result.")
        require(rows[0]["barcode"] == {"value": code, "level": level}, "Printed barcode or level was changed.")
    page, _ = api.get({"q": "Clairive", "category": "grocery", "completeness": "NEEDS_REVIEW"})
    conflicts = rows_with_revision(page, revision)
    require(len(conflicts) == 1 and conflicts[0]["conflictingFields"] == ["barcode"] and not conflicts[0].get("barcode"),
            "A barcode conflict should be visible without a verified barcode.")
    for invalid in ({"limit": 51}, {"page": 10_001}, {"q": "x" * 121}):
        api.get(invalid, status=400)
    api.get({}, status=(401, 403), signed_in=False)
    detail, _ = api.get({"datasetRevision": revision}, suffix="/" + ID_PREFIX + "existing-item")
    require(detail["item"]["suggestion"]["id"] == ID_PREFIX + "existing-item", "Wrong detail suggestion returned.")
    if args.expect_existing_match:
        exact = detail["item"]["matches"].get("exact") or {}
        require(exact.get("reason") == "VERIFIED_BARCODE",
                "The seeded existing item should match the verified barcode.")
    api.get({"datasetRevision": "acceptance-synthetic-outdated"}, status=409, suffix="/" + ID_PREFIX + "bottle-500")
    first, _ = api.get({"q": "essai volumetrique", "limit": 50})
    last_index = (args.generated_count - 1) // 50
    last, _ = api.get({"q": "synthetic batch", "page": last_index, "limit": 50})
    remaining = args.generated_count - 50 * last_index
    require(len(rows_with_revision(first, revision)) == 50 and first["hasMore"],
            "Expected a full first page and a continuation.")
    require(len(rows_with_revision(last, revision)) == remaining and not last["hasMore"],
            "Expected the final page to end exactly at the generated record count.")
    next_page, _ = api.get({"q": "synthetic batch", "page": last_index + 1, "limit": 50})
    require(not rows_with_revision(next_page, revision) and not next_page["hasMore"],
            "Expected an empty page beyond the generated record count.")


def benchmark(args):
    require(args.generated_count >= DEFAULT_GENERATED, "Generate at least 10,000 rows for this benchmark.")
    revision = dataset_revision(args.generated_count)
    searches = {
        "french_accent_folded": {"q": "essai volumetrique", "limit": 12},
        "english_first_page": {"q": "synthetic batch", "limit": 12},
        "filtered_late_page": {
            "q": "synthetic batch", "category": "grocery", "completeness": "COMPLETE",
            "page": args.generated_count // 40, "limit": 12,
        },
        "verified_gtin": {"barcode": LEADING_ZERO_GTIN, "limit": 12},
        "no_results": {"q": "fixture missing term", "limit": 12},
    }
    timings = {name: [] for name in searches}
    with closing(API(args.base_url, args.token_file)) as api:
        check_response_contract(api, revision, args)
        for batch in range(args.warmup + args.samples):
            for name, params in searches.items():
                payload, elapsed = api.get(params)
                rows_with_revision(payload, revision)
                if batch >= args.warmup:
                    timings[name].append(elapsed)
    print(json.dumps({
        "revision": revision, "syntheticCount": args.generated_count + ACCEPTANCE_COUNT,
        "platform": f"{platform.system()} {platform.machine()}",
        "transport": "loopback HTTP, sequential, keep-alive, 225 ms between request starts",
        "checked": ["French and English search", "brand and alias search", "exact and padded GTIN",
                    "carton level", "category and completeness", "unresolved conflict", "pagination bounds",
                    "anonymous access", "detail and stale revision"],
        "warmupPerQuery": args.warmup, "samplesPerQuery": args.samples,
        "rateLimitRetries": api.rate_limit_retries, "seededExactMatchChecked": args.expect_existing_match,
        "milliseconds": {name: percentile_summary(samples) for name, samples in timings.items()},
    }, indent=2))


def percentile_summary(samples):
    ordered = sorted(samples)
    return {f"p{percentile}": round(ordered[math.ceil(percentile * len(samples) / 100) - 1], 2)
            for percentile in (50, 95, 99)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    generator = commands.add_parser("generate", help="Create a synthetic classpath resource in a temporary directory.")
    generator.add_argument("directory", type=Path)
    generator.add_argument("--generated-count", type=int, default=DEFAULT_GENERATED)
    meter = commands.add_parser("benchmark", help="Check and time the loopback API using a synthetic staff token.")
    meter.add_argument("base_url")
    meter.add_argument("--token-file", type=Path, required=True)
    meter.add_argument("--generated-count", type=int, default=DEFAULT_GENERATED)
    meter.add_argument("--warmup", type=int, default=5)
    meter.add_argument("--samples", type=int, default=30)
    meter.add_argument("--expect-existing-match", action="store_true")
    args = parser.parse_args()
    try:
        require(0 <= args.generated_count <= 20_000 - ACCEPTANCE_COUNT, "Generated count exceeds snapshot bounds.")
        if args.command == "generate":
            generate(args)
        else:
            require(0 <= args.warmup <= 100 and 1 <= args.samples <= 500, "Set 0–100 warmups and 1–500 samples.")
            benchmark(args)
    except (OSError, ValueError, http.client.HTTPException) as cause:
        sys.exit(str(cause))


if __name__ == "__main__":
    main()
