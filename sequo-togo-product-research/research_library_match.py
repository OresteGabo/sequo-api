"""Compare against a supplied, authorized read-only export of packaged item identities."""

from collections import defaultdict
from decimal import Decimal
from hashlib import sha256
import json
import re

from reconcile_identity import candidate_key, normalize_text, normalized_gtin
from validate import reject_nonfinite, unique_object, valid_gtin


TEXT_FIELDS = {
    "id", "name", "nameFr", "nameEn", "brandName", "category", "familyId", "variant",
    "packagingMaterial", "netQuantity", "netUnit", "packType",
}
FIELDS = TEXT_FIELDS | {"unbranded", "packCount", "barcode", "aliases"}
PACK_TYPES = {
    "BOTTLE", "CAN", "BAG", "BOX", "JAR", "POUCH", "CARTON", "TUB", "SACHET", "PACK", "TIN",
    "TUBE", "OTHER",
}


def valid_export_row(row):
    if not isinstance(row, dict) or row.keys() - FIELDS or not row.get("id") or not row.get("name"):
        return False
    for field in TEXT_FIELDS:
        value = row.get(field)
        if value is not None and (not isinstance(value, str) or not value.strip() or len(value) > 120):
            return False
    if "unbranded" in row and type(row["unbranded"]) is not bool:
        return False
    if row.get("unbranded") and row.get("brandName"):
        return False
    aliases = row.get("aliases", [])
    if (not isinstance(aliases, list) or len(aliases) > 15
            or any(not isinstance(alias, str) or not alias.strip() or len(alias) > 120 for alias in aliases)):
        return False
    count = row.get("packCount")
    if count is not None and (type(count) is not int or not 1 <= count <= 1000):
        return False
    amount = row.get("netQuantity")
    unit = row.get("netUnit")
    if unit not in (None, "ML", "L", "G", "KG", "UNIT"):
        return False
    if amount is not None:
        if not re.fullmatch(r"(?:0|[1-9][0-9]{0,6})(?:\.[0-9]{1,6})?", amount):
            return False
        number = Decimal(amount)
        if not 0 < number <= 1_000_000 or unit == "UNIT" and number != number.to_integral_value():
            return False
    if row.get("packType") is not None and row["packType"] not in PACK_TYPES:
        return False
    code = row.get("barcode")
    if code is not None:
        if (not isinstance(code, dict) or code.keys() != {"value", "level"}
                or not isinstance(code["value"], str) or not valid_gtin(code["value"])
                or code["level"] not in ("SINGLE_ITEM", "OUTER_PACK")):
            return False
        if count is not None and count > 1 and code["level"] != "OUTER_PACK":
            return False
    return True


def names(row):
    return {
        key for value in (row.get("name"), row.get("nameFr"), row.get("nameEn"), *row.get("aliases", []))
        if (key := normalize_text(value))
    }


def research_brand_id(brand_name, brand_ids):
    hits = brand_ids.get(normalize_text(brand_name), set())
    return next(iter(hits)) if len(hits) == 1 else None


def find_library_matches(path, products, brands):
    by_name = defaultdict(set)
    for brand in brands:
        for label in (brand["canonicalName"], *brand["aliases"]):
            by_name[normalize_text(label)].add(brand["id"])
    by_pack, by_gtin = defaultdict(list), defaultdict(list)
    for product in products:
        if key := candidate_key(product):
            by_pack[key].append(product)
        if key := normalized_gtin(product):
            by_gtin[key].append(product)

    matches, seen = [], set()
    raw = path.read_bytes()
    for line_number, line in enumerate(raw.decode("utf-8").splitlines(), 1):
        if not line.strip():
            continue
        row = json.loads(line, object_pairs_hook=unique_object, parse_constant=reject_nonfinite)
        if not valid_export_row(row):
            raise ValueError(f"{path}:{line_number}: expected an authorized packaged-item identity record.")
        if row["id"] in seen:
            raise ValueError(f"{path}:{line_number}: duplicate library item ID.")
        seen.add(row["id"])

        brand_id = research_brand_id(row.get("brandName"), by_name)
        row.update(brandId=brand_id, brandStatus="UNBRANDED" if row.get("unbranded") else
                   "BRANDED" if brand_id else "UNKNOWN")
        key = candidate_key(row)
        code = normalized_gtin(row)
        hits = {}
        for product in by_pack.get(key, ()):
            if names(row) & names(product):
                hits[product["id"]] = "Nom ou alias et attributs structurés compatibles avec une fiche de la bibliothèque."
        for product in by_gtin.get(code, ()):
            hits[product["id"]] = (
                "GTIN complet équivalent dans la bibliothèque. Vérifier l’emballage, la formulation et le niveau de vente."
            )
        for record_id, reason in sorted(hits.items()):
            matches.append({
                "type": "LIBRARY_MATCH", "recordIds": [record_id], "libraryId": row["id"],
                "reasonFr": reason,
                "actionFr": "Ouvrir cette référence dans Sequo Admin et comparer son identité exacte avant toute saisie.",
                "blocking": False,
            })

    return {
        "status": "CHECKED", "recordsRead": len(seen), "possibleMatches": len(matches),
        "researchRecordsWithMatch": len({record_id for match in matches for record_id in match["recordIds"]}),
        "sha256": sha256(raw).hexdigest(),
    }, sorted(matches, key=lambda match: (match["recordIds"], match["libraryId"]))
