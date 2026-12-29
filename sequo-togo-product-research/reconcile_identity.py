"""Reconcile research records in memory while preserving source observations."""

from __future__ import annotations

from collections import defaultdict
from copy import deepcopy
from decimal import Decimal, InvalidOperation
from itertools import combinations
import re
import unicodedata

from validate import valid_gtin


_UNITS = {
    "ML": ("ML", 1),
    "CL": ("ML", 10),  # For documented names; not a stored net unit.
    "L": ("ML", 1000),
    "G": ("G", 1),
    "KG": ("G", 1000),
    "UNIT": ("UNIT", 1),
}
_NAME_FIELDS = ("name", "nameFr", "nameEn")
_NAME_AMOUNT = re.compile(r"(?<![\w.,])([0-9]+(?:[.,][0-9]+)?)\s*(ml|cl|kg|l|g)(?!\w)", re.IGNORECASE)
_WORD = re.compile(r"[^\W_]+", re.UNICODE)
_BARCODE_METHODS = {
    "ON_PACK", "MANUFACTURER_SPEC", "SUPPLIER_CATALOG", "PRODUCT_REGISTRY", "STAFF_OBSERVATION",
}
_MEASUREMENT_METHODS = {"DOCUMENTED_MEASUREMENT", "MANUFACTURER_SPEC", "SUPPLIER_CATALOG"}
_RELEVANT_FIELDS = {
    *_NAME_FIELDS, "brandId", "brandStatus", "category", "subcategory", "familyId", "variant",
    "packType", "packagingMaterial", "netQuantity", "netUnit", "packCount", "barcode",
}
_MARKET_ORDER = {"NOT_CHECKED": 0, "INCONCLUSIVE": 1, "EVIDENCED": 2}
_GENERIC_WORDS = set(
    "a au aux avec bottle bouteilles bouteille box can canette carton case de des du en et eau freshwater "
    "grocery g kg l la le les lot ml of pack pet sachet sac the un une unite unites verre water x"
    .split()
)


def normalize_text(value: str | None) -> str:
    """Fold accents, case, punctuation, and spacing without translating words."""
    folded = unicodedata.normalize("NFKD", (value or "").casefold())
    return " ".join(_WORD.findall("".join(char for char in folded if not unicodedata.combining(char))))


def _amount(value, unit):
    if value is None or unit not in _UNITS:
        return None
    try:
        quantity = Decimal(str(value).replace(",", "."))
    except InvalidOperation:
        return None
    if not quantity.is_finite() or quantity <= 0:
        return None
    normalized_unit, multiplier = _UNITS[unit]
    return normalized_unit, quantity * multiplier


def _brand(product):
    if product.get("brandStatus") == "BRANDED" and product.get("brandId"):
        return "BRANDED", product["brandId"]
    if product.get("brandStatus") == "UNBRANDED":
        return "UNBRANDED",
    return None


def _material(value):
    text = normalize_text(value)
    names = {
        "glass": "verre",
        "verre": "verre",
        "pet": "pet",
        "plastique pet": "pet",
        "pet plastic": "pet",
        "polyethylene terephthalate": "pet",
        "plastic": "plastique",
        "carton": "carton",
        "paperboard": "carton",
        "aluminum": "aluminium",
    }
    return names.get(text, text) or None


def _dimensions(product):
    return {
        "brandStatus": _brand(product),
        "category": product.get("category"),
        "familyId": product.get("familyId"),
        "variant": normalize_text(product.get("variant")) or None,
        "packType": product.get("packType"),
        "packagingMaterial": _material(product.get("packagingMaterial")),
        "netQuantity": _amount(product.get("netQuantity"), product.get("netUnit")),
        "packCount": product.get("packCount"),
    }


def candidate_key(product: dict) -> tuple | None:
    """Return a structured pack key when the core fields are known.

    A shared key is a candidate. Confirm it with a sufficiently specific title or
    barcode before linking. Optional unknowns are kept distinct from known values.
    """
    fields = _dimensions(product)
    essentials = ("brandStatus", "category", "packType", "netQuantity", "packCount")
    if any(fields[field] is None for field in essentials):
        return None
    return tuple(fields.values())


def normalized_gtin(product: dict) -> str | None:
    """Return the checksum-valid GTIN padded for comparison, never for storage.

    The caller must separately check the observed printed value and package level.
    """
    barcode = product.get("barcode") or {}
    value = barcode.get("value")
    if isinstance(value, str) and valid_gtin(value):
        return value.zfill(14)
    return None


def _entries(product, field):
    return product.get("fieldEvidence", {}).get(field, [])


def _trusted_gtin(product, sources):
    key = normalized_gtin(product)
    barcode = product.get("barcode")
    if not key or barcode.get("level") not in {"SINGLE_ITEM", "OUTER_PACK"}:
        return None
    if any(
        entry["status"] == "CONFIRMED"
        and entry["method"] in _BARCODE_METHODS
        and entry["observedValue"] == barcode["value"]
        and entry["sourceId"] in sources
        for entry in _entries(product, "barcode")
    ):
        return key
    return None


def _pack_names(product, confirmed=False):
    amount = _amount(product.get("netQuantity"), product.get("netUnit"))

    def normalize_name(value):
        def replace_volume(match):
            match_amount = _amount(match[1], match[2].upper())
            return " " if amount and match_amount == amount else match[0]

        return normalize_text(_NAME_AMOUNT.sub(replace_volume, value or ""))

    names = {
        name for field in _NAME_FIELDS
        if (name := normalize_name(product.get(field)))
        and (not confirmed or any(
            entry["status"] == "CONFIRMED" and normalize_name(entry["observedValue"]) == name
            for entry in _entries(product, field)
        ))
    }
    evidenced_aliases = {
        normalize_name(entry["observedValue"]) for entry in _entries(product, "aliases")
        if entry["status"] == "CONFIRMED"
    }
    names.update(normalize_name(alias) for alias in product.get("aliases", [])
                 if normalize_name(alias) in evidenced_aliases)
    return names


def _specific_name(names, brand_id):
    excluded = _GENERIC_WORDS | set(normalize_text(brand_id).split())
    return any(any(word not in excluded and not word.isdecimal() for word in name.split()) for name in names)


def _related_names(first, second):
    for left in first:
        for right in second:
            if left == right:
                return True
            left_words, right_words = set(left.split()), set(right.split())
            if min(len(left_words), len(right_words)) >= 2 and (
                left_words < right_words or right_words < left_words
            ):
                return True
    return False


def _source_ids(records):
    return sorted({
        entry["sourceId"]
        for record in records
        for entries in record.get("fieldEvidence", {}).values()
        for entry in entries
    } | {photo["sourceId"] for record in records for photo in record.get("photoEvidence", [])})


def _review(kind, records, reason, action, blocking=False, **details):
    return {
        "type": kind,
        "recordIds": [record["id"] for record in records],
        "reasonFr": reason,
        "actionFr": action,
        "blocking": blocking,
        "sourceIds": _source_ids(records),
        **details,
    }


def _conflicting_values(first, second):
    return sorted(key for key, value in first.items()
                  if value is not None and second[key] is not None and second[key] != value)


def _distinct_append(values, additions):
    for value in additions:
        if value not in values:
            values.append(deepcopy(value))


def _merge_records(members):
    # Choose the earliest identity with sufficient evidence; always keep the earliest ID.
    primary = next((record for record in members if record["identityStatus"] == "EVIDENCE_BACKED"), members[0])
    records = [primary] + [record for record in members if record is not primary]
    survivor = deepcopy(primary)
    survivor["id"] = members[0]["id"]
    survivor["marketStatus"] = max((record["marketStatus"] for record in records), key=_MARKET_ORDER.get)
    for field in (*_NAME_FIELDS, "description", "descriptionFr", "descriptionEn", "barcode",
                  "subcategory", "familyId", "variant", "packagingMaterial"):
        if survivor.get(field) is None:
            survivor[field] = deepcopy(next((record[field] for record in records if record.get(field) is not None), None))
    weights = {record["grossWeightGrams"] for record in records if record["grossWeightGrams"] is not None}
    survivor["grossWeightGrams"] = next(iter(weights)) if len(weights) == 1 else None
    kept_names = {survivor[field] for field in _NAME_FIELDS}
    for record in records:
        _distinct_append(survivor["aliases"], record["aliases"])
        _distinct_append(survivor["aliases"], [
            record[field] for field in _NAME_FIELDS if record[field] and record[field] not in kept_names
        ])
        _distinct_append(survivor["photoEvidence"], record["photoEvidence"])
        _distinct_append(survivor["missingChecks"], record["missingChecks"])
        for field, entries in record["fieldEvidence"].items():
            _distinct_append(survivor["fieldEvidence"].setdefault(field, []), entries)

    def supports_retained_value(field, entry):
        if entry["status"] != "CONFIRMED":
            return False
        if field == "barcode" and survivor["barcode"]:
            return entry["method"] in _BARCODE_METHODS and entry["observedValue"] == survivor["barcode"]["value"]
        if field == "grossWeightGrams" and survivor["grossWeightGrams"] is not None:
            return entry["method"] in _MEASUREMENT_METHODS
        return True

    # Keep confirmed evidence first when caps are reached. The merge review keeps overflow.
    omitted = {}
    if len(weights) > 1:
        conflict_check = {
            "field": "grossWeightGrams",
            "reason": "CONFLICT",
            "actionFr": "Peser le lot complet avec son emballage pour résoudre les mesures de poids différentes.",
        }
        survivor["missingChecks"] = [conflict_check] + [
            check for check in survivor["missingChecks"] if check != conflict_check
        ]
    for field, cap in (("aliases", 15), ("photoEvidence", 12), ("missingChecks", 32)):
        if len(survivor[field]) > cap:
            omitted[field] = survivor[field][cap:]
            survivor[field] = survivor[field][:cap]
    evidence = survivor["fieldEvidence"]
    prioritized = sorted(evidence, key=lambda field: (
        field not in (_RELEVANT_FIELDS | {"marketStatus", "grossWeightGrams"}), field,
    ))
    overflow = {}
    for field in prioritized[32:]:
        overflow[field] = evidence.pop(field)
    for field, values in evidence.items():
        values.sort(key=lambda entry: not supports_retained_value(field, entry))
        if len(values) > 12:
            overflow[field] = values[12:]
            evidence[field] = values[:12]
    if overflow:
        omitted["fieldEvidence"] = overflow
    return survivor, omitted, weights


def reconcile_products(products: list[dict], sources: dict[str, dict]) -> tuple[list[dict], list[dict]]:
    """Return schema-safe survivor records and a separate reconciliation ledger.

    Input order is precedence order, normally older batches first. Merges are
    conservative, preserve the original printed GTIN and never cross a blocking
    review. This function performs no writes and never mutates its inputs.
    """
    by_id = {}
    for record in products:
        existing = by_id.setdefault(record["id"], record)
        if existing != record:
            raise ValueError(f"Different records share the same ID: {record['id']}")
    products = list(by_id.values())
    dimensions = [_dimensions(record) for record in products]
    names = [_pack_names(record) for record in products]
    confirmed_names = [_pack_names(record, confirmed=True) for record in products]
    keys = [candidate_key(record) for record in products]
    trusted = [_trusted_gtin(record, sources) for record in products]
    barcode_groups = defaultdict(list)
    structured_groups = defaultdict(list)
    matches = defaultdict(set)
    reviews = []
    blocked = set()
    barcode_pairs = set()

    def report(kind, indexes, reason, action, blocking=False, **details):
        indexes = sorted(set(indexes))
        reviews.append(_review(kind, [products[index] for index in indexes], reason, action, blocking, **details))
        if blocking:
            blocked.update(indexes)

    def connect(left, right):
        matches[left].add(right)
        matches[right].add(left)

    for index, record in enumerate(products):
        conflicting = sorted(field for field in _RELEVANT_FIELDS
                             if any(entry["status"] == "CONFLICTING" for entry in _entries(record, field)))
        if conflicting:
            report("PACK_FIELD_CONFLICT", [index], "Des sources se contredisent sur l’identité du conditionnement.",
                   "Comparer les sources et l’emballage exact, puis documenter la valeur retenue.", True, fields=conflicting)
        if record.get("barcode") and not trusted[index]:
            report("BARCODE_EVIDENCE_INCOMPLETE", [index], "Le code enregistré manque d’une preuve admissible et concordante.",
                   "Vérifier le code imprimé et son niveau d’emballage.", True, fields=["barcode"])
        if trusted[index]:
            barcode_groups[(record.get("synthetic"), trusted[index])].append(index)
        fields = dimensions[index]
        if all(fields[field] is not None for field in ("brandStatus", "packType", "netQuantity", "packCount")):
            coarse = tuple(fields[field] for field in ("brandStatus", "packType", "netQuantity", "packCount"))
            structured_groups[(record.get("synthetic"), coarse)].append(index)

    for group in barcode_groups.values():
        conflicts = set()
        printed_codes = {products[index]["barcode"]["value"] for index in group}
        for left, right in combinations(group, 2):
            barcode_pairs.add((left, right))
            conflicts.update(_conflicting_values(dimensions[left], dimensions[right]))
            if products[left]["barcode"]["level"] != products[right]["barcode"]["level"]:
                conflicts.add("barcode.level")

        if conflicts:
            report("BARCODE_IDENTITY_CONFLICT", group, "Un même identifiant GTIN renvoie à des données d’identité ou à des niveaux d’emballage différents.",
                   "Comparer les codes imprimés, le contenu annoncé et le nombre d’unités sur chaque emballage.",
                   True, fields=sorted(conflicts))
        elif len(printed_codes) > 1:
            report("BARCODE_EQUIVALENCE_REVIEW", group, "Les codes s’alignent après ajout de zéros à gauche, avec des chaînes imprimées différentes.",
                   "Vérifier le format et les chiffres imprimés sur chaque emballage avant de rapprocher les fiches.",
                   True, fields=["barcode"])
        elif len(group) > 1 and blocked.intersection(group):
            report("BARCODE_IDENTITY_CONFLICT", group, "Une des fiches qui partagent ce GTIN contient des preuves contradictoires.",
                   "Résoudre les contradictions de la fiche en consultant l’emballage associé au GTIN.",
                   True, fields=["barcode"])
        else:
            for left, right in combinations(group, 2):
                sufficient = keys[left] is not None and keys[right] is not None
                backed = all(products[index]["identityStatus"] == "EVIDENCE_BACKED" for index in (left, right))
                corroboration = _specific_name(confirmed_names[left] & confirmed_names[right], products[left]["brandId"])
                if sufficient and backed and corroboration:
                    connect(left, right)
                elif sufficient and backed:
                    report("BARCODE_TITLE_REVIEW", group, "Le GTIN et les dimensions concordent, mais aucun nom précis confirmé ne relie ces fiches.",
                           "Comparer les noms complets et les formulations. Confirmer une traduction ou un alias à l’aide de l’étiquette.",
                           True, fields=["barcode", "name"])
                    break
                else:
                    report("POSSIBLE_MATCH", [left, right], "Code et niveau identiques, identité du conditionnement incomplète.",
                           "Confirmer la marque, le contenant, la quantité par unité et le lot avant tout rapprochement.",
                           fields=["barcode"])

    for group in structured_groups.values():
        for left, right in combinations(group, 2):
            if (left, right) in barcode_pairs or not _related_names(names[left], names[right]):
                continue
            first, second = products[left], products[right]
            conflicts = _conflicting_values(dimensions[left], dimensions[right])
            if conflicts:
                continue
            same_key = keys[left] is not None and keys[left] == keys[right]
            shared_names = confirmed_names[left] & confirmed_names[right]
            specific_name = _specific_name(shared_names, first["brandId"])
            backed = all(record["identityStatus"] == "EVIDENCE_BACKED" for record in (first, second))
            if same_key and specific_name and trusted[left] and trusted[right] and trusted[left] != trusted[right]:
                report("DIFFERENT_VERIFIED_BARCODES", [left, right], "Deux codes confirmés différents accompagnent des données et des noms de conditionnement identiques.",
                       "Vérifier si les codes identifient deux références distinctes ou un changement d’emballage documenté.", True, fields=["barcode"])
            elif (
                same_key and specific_name and backed
                and first["brandStatus"] == "BRANDED"
                and (first["packType"] != "BOTTLE" or dimensions[left]["packagingMaterial"])
            ):
                connect(left, right)
            else:
                report("POSSIBLE_MATCH", [left, right], "Les noms et les dimensions sont proches, sans preuve suffisante d’une référence identique.",
                       "Comparer les dénominations complètes et relever les différences de formulation ou de contenant.")

    # A code-free copy cannot evade a blocking conflict on the same supported identity.
    discovered = set(blocked)
    pending = list(blocked)
    while pending:
        neighbors = matches.get(pending.pop(), set()) - discovered
        discovered.update(neighbors)
        pending.extend(neighbors)
    implicated = discovered - blocked
    if implicated:
        report("MATCH_DEPENDS_ON_CONFLICT", implicated, "Un rapprochement renvoie à une fiche dont l’identité est contestée.",
               "Résoudre le conflit sur la fiche liée avant de retenir un conditionnement.", True)

    # A bridge cannot merge records that lack direct corroboration.
    visited = set()
    replacement = {}
    for origin in sorted(matches.keys() - blocked):
        if origin in visited:
            continue
        pending = [origin]
        cluster = set()
        while pending:
            index = pending.pop()
            if index not in cluster:
                cluster.add(index)
                pending.extend(matches[index] - blocked - cluster)
        visited.update(cluster)
        indexes = sorted(cluster)
        if len(indexes) < 2:
            continue
        if any(right not in matches[left] for left, right in combinations(indexes, 2)):
            report("AMBIGUOUS_DUPLICATE_GROUP", indexes, "Des rapprochements partiels relient plusieurs fiches sans confirmer qu’elles partagent toutes le même conditionnement.",
                   "Comparer chaque référence directement avant de sélectionner un rapprochement.", True)
            continue
        members = [products[index] for index in indexes]
        survivor, omitted, weights = _merge_records(members)
        replacement[origin] = survivor
        replacement.update((index, None) for index in indexes[1:])
        report("EXACT_DUPLICATE_MERGED", indexes, "Identité exacte concordante. Les observations et références propres à chaque fiche restent traçables.",
               "Utiliser la fiche conservée pour la recherche et conserver les preuves d’origine.", survivorId=survivor["id"],
               **({"omittedEvidence": omitted} if omitted else {}))
        if len(weights) > 1:
            reviews.append(_review("GROSS_WEIGHT_CONFLICT", [survivor], "Les poids bruts documentés diffèrent pour ce lot.",
                "Peser le lot complet avec son emballage avant de renseigner le poids de livraison.", False,
                fields=["grossWeightGrams"], observedWeights=sorted(weights)))

    outputs = []
    for index, record in enumerate(products):
        value = replacement[index] if index in replacement else deepcopy(record)
        if value is not None:
            if index in blocked:
                value["identityStatus"] = "NEEDS_REVIEW"
            outputs.append(value)
    output_ids = {row["id"] for row in outputs}
    survivor_ids = {member_id: review["survivorId"] for review in reviews if review["type"] == "EXACT_DUPLICATE_MERGED"
                    for member_id in review["recordIds"] if member_id not in output_ids}
    for review in reviews:
        if review["type"] != "EXACT_DUPLICATE_MERGED":
            review["recordIds"] = list(dict.fromkeys(survivor_ids.get(record_id, record_id) for record_id in review["recordIds"]))
    return outputs, reviews
