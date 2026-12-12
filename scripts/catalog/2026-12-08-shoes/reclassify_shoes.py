#!/usr/bin/env python3
"""Move twelve approved old shoe offers to their existing destination category."""

import argparse
import base64
import json
from pathlib import Path


OLD = ("fashion", "Chaussures")
NEW = "footwear"
STORE = "demo-v1-shop-pas"
REVIEWED = {f"demo-v1-pas-{n:02d}" for n in range(1, 13)}
TARGETS = {identifier: "Sport" if identifier.endswith("-04") else "Quotidien" for identifier in REVIEWED}
OLD_SUPPORT = "Clothes & shoes"
NEW_SUPPORT = "Vêtements et tissus"
REFS = {
    "demo-v1-pas-01": "ref-sneakers",
    "demo-v1-pas-02": "ref-custom-6f26ff75f87187e79a5186fbd6168338",
    "demo-v1-pas-03": "ref-custom-e0e535e6a90cf0dd03b04f72aa435e63",
    "demo-v1-pas-04": "ref-custom-282e901e452749de286f9571c2b34be2",
    "demo-v1-pas-05": "ref-custom-4530a9ca1a2bb08e4ecd33ece1544729",
    "demo-v1-pas-06": "ref-custom-da88f97a7717461262eeb487fad411b4",
    "demo-v1-pas-07": "ref-custom-5747d36d0498f0f26ec04e64049872d9",
    "demo-v1-pas-08": "ref-custom-6d674d0eee0fe5b339093b9c90802ace",
    "demo-v1-pas-09": "ref-custom-0d38ded936f926c1732d8fe7b1ce4242",
    "demo-v1-pas-10": "ref-custom-559261da57d9d21dd172b9341455e584",
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def destinations(document):
    require(isinstance(document, dict) and "destinations" in document
            and document.keys() <= {"destinations", "moveUnusedSandalsReference"}, "Expected a destinations manifest")
    moves = document["destinations"]
    require(moves == TARGETS, "Expected exactly the twelve reviewed shoes, Sport for 04 and Quotidien for all others")
    include_sandals = document.get("moveUnusedSandalsReference", False)
    require(isinstance(include_sandals, bool), "moveUnusedSandalsReference must be true or false")
    return moves, include_sandals


def sql(moves, include_sandals, commit):
    rows = [{"id": identifier, "subcategory": subcategory, "reference_id": REFS.get(identifier)}
            for identifier, subcategory in sorted(moves.items())]
    references = [{"id": ref_id, "product_id": product_id} for product_id, ref_id in REFS.items()]
    if include_sandals:
        references.append({"id": "ref-sandals", "product_id": None})
    payload = {"products": rows, "references": references}
    data = base64.b64encode(json.dumps(payload, ensure_ascii=False).encode("utf-8")).decode("ascii")
    end = "COMMIT;" if commit else "ROLLBACK;"
    return f"""\\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE shoe_manifest ON COMMIT DROP AS
SELECT convert_from(decode('{data}', 'base64'), 'UTF8')::jsonb AS document;
CREATE TEMP TABLE reviewed_shoes ON COMMIT DROP AS
SELECT row.* FROM shoe_manifest,
jsonb_to_recordset(document->'products') AS row(id text, subcategory text, reference_id text);
CREATE TEMP TABLE reviewed_references ON COMMIT DROP AS
SELECT row.* FROM shoe_manifest,
jsonb_to_recordset(document->'references') AS row(id text, product_id text);

DO $preflight$
BEGIN
    IF (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL
        ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '73' THEN
        RAISE EXCEPTION 'This catalogue transaction requires schema V73';
    END IF;
    PERFORM provider_id FROM payment_provider_configurations ORDER BY provider_id FOR SHARE;
    IF EXISTS (SELECT 1 FROM payment_provider_configurations WHERE readiness = 'LIVE_READY' AND customer_checkout_enabled) THEN
        RAISE EXCEPTION 'A payment provider is configured to collect live funds';
    END IF;

    PERFORM m.id FROM merchants m WHERE m.id = 'demo-v1-shop-pas' FOR SHARE;
    PERFORM s.merchant_id FROM merchant_storefronts s WHERE s.merchant_id = 'demo-v1-shop-pas' FOR SHARE;
    PERFORM c.category_key FROM catalog_categories c
    WHERE c.category_key IN ('fashion', 'footwear') ORDER BY c.category_key FOR UPDATE;
    PERFORM r.id FROM catalog_product_references r WHERE r.id IN (SELECT id FROM reviewed_references)
        ORDER BY r.id FOR UPDATE;
    PERFORM p.id FROM products p
    WHERE p.id IN (SELECT id FROM reviewed_shoes) OR p.product_reference_id IN (SELECT id FROM reviewed_references)
    ORDER BY p.id FOR UPDATE;

    IF NOT EXISTS (
        SELECT 1 FROM merchants m JOIN merchant_storefronts s ON s.merchant_id = m.id
        JOIN merchant_memberships mm ON mm.merchant_id = m.id AND mm.user_id = m.owner_user_id
        JOIN users u ON u.id = m.owner_user_id
        WHERE m.id = 'demo-v1-shop-pas' AND m.owner_user_id = m.id || '-owner' AND m.status = 'ACTIVE'
          AND s.active AND mm.active AND mm.role_code = 'MERCHANT_OWNER' AND u.is_active AND u.status = 'ACTIVE'
    ) OR (SELECT count(*) FROM catalog_categories WHERE active AND category_key IN ('fashion', 'footwear')) <> 2 THEN
        RAISE EXCEPTION 'The reviewed synthetic storefront or a category is unavailable';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM catalog_categories c
        WHERE c.category_key = 'fashion' AND c.support_label IN ('{OLD_SUPPORT}', '{NEW_SUPPORT}')
    ) OR EXISTS (
        SELECT 1 FROM products p WHERE p.status = 'ACTIVE' AND p.category = 'fashion'
        AND p.subcategory = 'Chaussures' AND p.id NOT IN (SELECT id FROM reviewed_shoes)
    ) THEN
        RAISE EXCEPTION 'Fashion copy changed or an unreviewed live shoe listing remains in Fashion';
    END IF;
    IF EXISTS (
        SELECT 1 FROM reviewed_shoes r LEFT JOIN products p ON p.id = r.id
        WHERE p.merchant_id IS DISTINCT FROM 'demo-v1-shop-pas'
           OR p.kind IS DISTINCT FROM 'GenericSealedItem' OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.product_reference_id IS DISTINCT FROM r.reference_id
           OR ((p.category, p.subcategory) IS DISTINCT FROM ('fashion', 'Chaussures')
               AND (p.category, p.subcategory) IS DISTINCT FROM ('footwear', r.subcategory))
    ) THEN
        RAISE EXCEPTION 'A reviewed offer, synthetic seller, original category or reference link changed';
    END IF;
    IF EXISTS (
        SELECT 1 FROM reviewed_references target
        LEFT JOIN catalog_product_references r ON r.id = target.id
        WHERE r.id IS NULL OR r.category NOT IN ('fashion', 'footwear') OR r.canonical_reference_id IS NOT NULL
           OR EXISTS (SELECT 1 FROM catalog_product_references child WHERE child.canonical_reference_id = r.id)
           OR EXISTS (
               SELECT 1 FROM products p WHERE p.product_reference_id = r.id AND p.id IS DISTINCT FROM target.product_id
           )
    ) THEN
        RAISE EXCEPTION 'A shoe reference has an unreviewed offer, redirect or category';
    END IF;
END
$preflight$;

CREATE TEMP TABLE original_shoes ON COMMIT DROP AS
SELECT p.id, to_jsonb(p) - ARRAY['category','subcategory','updated_at','version'] AS preserved
FROM products p JOIN reviewed_shoes r ON r.id = p.id;
CREATE TEMP TABLE original_shoe_references ON COMMIT DROP AS
SELECT r.id, to_jsonb(r) - 'category' AS preserved
FROM catalog_product_references r JOIN reviewed_references target ON target.id = r.id;
CREATE TEMP TABLE original_fashion_category ON COMMIT DROP AS
SELECT to_jsonb(c) - 'support_label' AS preserved
FROM catalog_categories c WHERE c.category_key = 'fashion';

UPDATE catalog_product_references r SET category = 'footwear'
FROM reviewed_references target WHERE r.id = target.id AND r.category = 'fashion';

UPDATE catalog_categories SET support_label = '{NEW_SUPPORT}'
WHERE category_key = 'fashion' AND support_label = '{OLD_SUPPORT}';

UPDATE products p SET category = 'footwear', subcategory = r.subcategory,
    updated_at = current_timestamp, version = p.version + 1
FROM reviewed_shoes r
WHERE p.id = r.id AND (p.category, p.subcategory) IS DISTINCT FROM ('footwear', r.subcategory);

DO $verify$
BEGIN
    IF EXISTS (
        SELECT 1 FROM reviewed_shoes r
        JOIN original_shoes original ON original.id = r.id
        LEFT JOIN products p ON p.id = r.id
        WHERE (p.category, p.subcategory) IS DISTINCT FROM ('footwear', r.subcategory)
           OR (to_jsonb(p) - ARRAY['category','subcategory','updated_at','version'])
              IS DISTINCT FROM original.preserved
    ) THEN
        RAISE EXCEPTION 'A reviewed offer changed outside the allowed category fields';
    END IF;
    IF (SELECT count(*) FROM reviewed_references t JOIN catalog_product_references r ON r.id = t.id
        WHERE r.category = 'footwear') <> (SELECT count(*) FROM reviewed_references)
    OR EXISTS (
        SELECT 1 FROM original_shoe_references original LEFT JOIN catalog_product_references r ON r.id = original.id
        WHERE r.category IS DISTINCT FROM 'footwear'
           OR (to_jsonb(r) - 'category') IS DISTINCT FROM original.preserved
    ) OR NOT EXISTS (
        SELECT 1 FROM original_fashion_category original JOIN catalog_categories c ON c.category_key = 'fashion'
        WHERE c.support_label = '{NEW_SUPPORT}' AND (to_jsonb(c) - 'support_label') = original.preserved
    ) THEN
        RAISE EXCEPTION 'A reviewed reference or Fashion label changed outside the approved display fields';
    END IF;
END
$verify$;
{end}"""


def expected_public(moves, snapshot):
    active_categories = {category["key"]: category for category in snapshot["categories"]}
    require({OLD[0], NEW} <= active_categories.keys(), "Catalogue lacks Fashion or Shoes")
    fashion = active_categories[OLD[0]]
    require(fashion["supportLabel"] in (OLD_SUPPORT, NEW_SUPPORT), "Public Fashion support label has changed")
    fashion["supportLabel"] = NEW_SUPPORT
    products = {p["id"]: p for p in snapshot["products"]}
    store = next((m for m in snapshot["merchants"] if m["id"] == STORE), {})
    require(store.get("status") == "ACTIVE", "The reviewed shoe shop is unavailable")
    offers = {p["id"]: p for p in store["products"]}
    require(not any(
        p["id"] not in moves and (p.get("category"), p.get("subcategory")) == OLD for p in products.values()
    ), "An unreviewed shoe offer remains under Fashion")
    for identifier, subcategory in moves.items():
        product = products.get(identifier, {})
        require(offers.get(identifier) == product and product.get("merchantId") == STORE
                and product.get("status") == "ACTIVE" and product.get("kind") == "GenericSealedItem",
                f"Public offer or seller differs for {identifier}")
        require((product.get("category"), product.get("subcategory")) in (OLD, (NEW, subcategory)),
                f"Public offer was already reclassified elsewhere: {identifier}")
        reference = product.get("productReference")
        expected_reference = REFS.get(identifier)
        require((reference or {}).get("id") == expected_reference
                and (expected_reference is None or reference.get("category") in (OLD[0], NEW)),
                f"Public reference has changed for {identifier}")
        for occurrence in (product, offers[identifier]):
            occurrence.update(category=NEW, subcategory=subcategory)
            if occurrence.get("productReference") is not None:
                occurrence["productReference"]["category"] = NEW
    return snapshot


def product_order(product):
    return product["id"]


def canonical_catalogue(snapshot):
    snapshot["products"].sort(key=product_order)
    snapshot["merchants"].sort(key=product_order)
    for merchant in snapshot["merchants"]:
        merchant["products"].sort(key=product_order)
    return snapshot


def check_categories(wanted, fashion, footwear):
    expected_shoes = sorted([product for product in wanted["products"] if product["category"] == NEW], key=product_order)
    require(sorted(footwear["products"], key=product_order) == expected_shoes,
            "The Shoes endpoint differs from the reviewed catalogue")
    require(not fashion["products"], "The old Fashion / Chaussures section is not empty")
    print(f"Verified the Shoes category contains {len(expected_shoes)} products and Fashion / Chaussures is empty")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    actions = parser.add_mutually_exclusive_group(required=True)
    actions.add_argument("--sql", action="store_true")
    actions.add_argument("--check-before", type=Path)
    actions.add_argument("--check-after", type=Path)
    parser.add_argument("--commit", action="store_true")
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--fashion", type=Path)
    parser.add_argument("--footwear", type=Path)
    args = parser.parse_args()
    if args.commit and not args.sql:
        parser.error("--commit requires --sql")
    if args.check_after and not all((args.baseline, args.fashion, args.footwear)):
        parser.error("--check-after requires --baseline, --fashion and --footwear")
    try:
        moves, include_sandals = destinations(read(args.manifest))
        if args.sql:
            print(sql(moves, include_sandals, args.commit))
        elif args.check_before:
            expected_public(moves, read(args.check_before))
            print("Public catalogue contains all twelve reviewed listings")
        else:
            expected = expected_public(moves, read(args.baseline))
            require(canonical_catalogue(read(args.check_after)) == canonical_catalogue(expected),
                    "Public catalogue differs outside the reviewed category fields")
            check_categories(expected, read(args.fashion), read(args.footwear))
            print("Verified moved offers, reference links and all other public catalogue data")
    except (ValueError, KeyError, TypeError, OSError) as exc:
        parser.exit(1, f"Catalogue shoes: {exc}\n")


if __name__ == "__main__":
    main()
