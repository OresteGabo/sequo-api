#!/usr/bin/env python3
"""Stage and insert five reviewed demo kits without changing their constituent offers."""

import argparse
import base64
import json
from pathlib import Path

from catalog_gallery import MEDIA_BASE, SHA256, image_filename, require, stage, verified_image, verify_assets


# Each constituent is one whole unit at its reviewed standalone list price.
KITS = {
    "demo-v1-tech-37": ("electronics", {"Charge et alimentation"}, {"tech-13": 6500, "tech-22": 3800}),
    "demo-v1-tech-38": ("electronics", {"Périphériques"}, {"tech-17": 12500, "tech-18": 14500}),
    "demo-v1-maison-37": ("home", {"Maison et cuisine"}, {"maison-03": 2500, "maison-04": 2650}),
    "demo-v1-essentiels-37": ("home", {"Quotidien et bureau"}, {"essentiels-01": 1700, "essentiels-02": 1850, "essentiels-03": 2000}),
    "demo-v1-petits-25": ("fashion", {"Bébés"}, {"petits-21": 1500, "petits-23": 3500}),
}


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def text(value, limit, field):
    require(isinstance(value, str) and 0 < len(value) <= limit and value == value.strip()
            and all(char.isprintable() for char in value), f"Invalid {field}")
    return value


def build_plan(manifest, images):
    require(isinstance(manifest, dict) and manifest.keys() == {"kits"}, "Expected a kits manifest")
    rows = manifest["kits"]
    require(isinstance(rows, list) and len(rows) == len(KITS), "Expected all five reviewed kits")
    seen = set()
    seen_covers = set()
    seen_titles = set()
    plan = []
    for row in rows:
        require(isinstance(row, dict) and row.keys() == {"id", "name", "category", "subcategory", "detail", "cover"},
                "A kit requires id, name, category, subcategory, detail and cover")
        identifier = row["id"]
        require(isinstance(identifier, str) and identifier in KITS and identifier not in seen,
                f"Unexpected or duplicate kit: {identifier}")
        seen.add(identifier)
        category, subcategories, components = KITS[identifier]
        subcategory = text(row["subcategory"], 128, f"subcategory for {identifier}")
        require(row["category"] == category and subcategory in subcategories, f"Wrong category for {identifier}")
        name = text(row["name"], 180, f"name for {identifier}")
        detail = text(row["detail"], 500, f"description for {identifier}")
        require(not name.startswith("[TEST]") and name.casefold() not in seen_titles, f"Duplicate or prefixed title for {identifier}")
        seen_titles.add(name.casefold())
        cover = row["cover"]
        require(isinstance(cover, dict) and cover.keys() == {"file", "sha256"}, f"Wrong cover structure for {identifier}")
        file, digest = cover["file"], cover["sha256"]
        require(image_filename(file) and file.lower().endswith((".jpg", ".jpeg")), f"Expected a relative JPEG basename for {identifier}")
        require(isinstance(digest, str) and SHA256.fullmatch(digest) and digest not in seen_covers,
                f"Expected lower-case SHA-256 and one distinct cover for {identifier}")
        seen_covers.add(digest)
        verified_image(images / file, digest)
        plan.append({
            "id": identifier,
            "merchant_id": "demo-v1-shop-" + identifier.removeprefix("demo-v1-").rsplit("-", 1)[0],
            "name": name,
            "category": category,
            "subcategory": subcategory,
            "detail": detail,
            "price": sum(components.values()),
            "sort_order": 400 + list(KITS).index(identifier),
            "components": [{"id": f"demo-v1-{part}", "price": price} for part, price in components.items()],
            "public_url": f"{MEDIA_BASE}{identifier}-kit-{digest}.jpg",
            "file": file,
            "sha256": digest,
        })
    return plan


def sql(plan, commit):
    payload = base64.b64encode(json.dumps(plan, ensure_ascii=False).encode("utf-8")).decode("ascii")
    end = "COMMIT;" if commit else "ROLLBACK;"
    return f"""\\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE reviewed_kits ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(convert_from(decode('{payload}', 'base64'), 'UTF8')::jsonb)
AS row(id text, merchant_id text, name text, category text, subcategory text, detail text, price integer,
       sort_order integer, public_url text, components jsonb);

CREATE TEMP TABLE reviewed_parts ON COMMIT DROP AS
SELECT k.merchant_id, k.category, part.id, part.price
FROM reviewed_kits k CROSS JOIN LATERAL jsonb_to_recordset(k.components) AS part(id text, price integer);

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

    PERFORM id FROM merchants WHERE id IN (SELECT merchant_id FROM reviewed_kits) ORDER BY id FOR UPDATE;
    PERFORM id FROM products WHERE id IN (SELECT id FROM reviewed_parts UNION SELECT id FROM reviewed_kits)
        ORDER BY id FOR UPDATE;
    PERFORM merchant_id FROM merchant_storefronts WHERE merchant_id IN (SELECT merchant_id FROM reviewed_kits)
        ORDER BY merchant_id FOR SHARE;

    IF EXISTS (
        SELECT 1 FROM reviewed_kits k
        LEFT JOIN merchants m ON m.id = k.merchant_id
        LEFT JOIN merchant_storefronts s ON s.merchant_id = m.id
        LEFT JOIN catalog_categories c ON c.category_key = k.category
        WHERE m.status IS DISTINCT FROM 'ACTIVE' OR s.active IS DISTINCT FROM true
           OR c.active IS DISTINCT FROM true OR m.owner_user_id IS DISTINCT FROM k.merchant_id || '-owner'
           OR NOT EXISTS (
               SELECT 1 FROM merchant_memberships mm JOIN users u ON u.id = mm.user_id
               WHERE mm.merchant_id = m.id AND mm.user_id = m.owner_user_id AND mm.active
                 AND mm.role_code = 'MERCHANT_OWNER' AND u.is_active AND u.status = 'ACTIVE'
           )
    ) THEN
        RAISE EXCEPTION 'A reviewed synthetic shop, owner or category is unavailable';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_parts r LEFT JOIN products p ON p.id = r.id
        WHERE p.merchant_id IS DISTINCT FROM r.merchant_id OR p.category IS DISTINCT FROM r.category
           OR p.kind IS DISTINCT FROM 'GenericSealedItem' OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.base_price_cfa IS DISTINCT FROM r.price OR p.original_price_cfa IS NOT NULL
           OR p.bargaining_enabled IS DISTINCT FROM false
           OR EXISTS (SELECT 1 FROM product_customization_groups g WHERE g.product_id = r.id AND g.active)
    ) THEN
        RAISE EXCEPTION 'A constituent seller, category, availability, price or options changed';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_kits k JOIN products p ON p.id <> k.id
          AND (lower(p.image_url) = lower(k.public_url) OR p.sort_order = k.sort_order
               OR (p.merchant_id = k.merchant_id
                   AND lower(regexp_replace(p.name, '^\\\\[TEST\\\\] ', '')) = lower(k.name)))
    ) OR EXISTS (
        SELECT 1 FROM reviewed_kits k JOIN catalog_images i ON lower(i.public_url) = lower(k.public_url)
           OR lower(i.storage_key) = lower(replace(k.public_url, 'https://api.sequoservice.com/', ''))
    ) THEN
        RAISE EXCEPTION 'A kit cover, catalogue position or name conflicts with an existing offer';
    END IF;
END
$preflight$;

INSERT INTO products (id, merchant_id, name, kind, status, category, subcategory, detail, base_price_cfa,
                      sort_order, image_url, photo_required, camera_verified, bargaining_enabled)
SELECT k.id, k.merchant_id, k.name, 'GenericSealedItem', 'ACTIVE', k.category, k.subcategory,
       k.detail, k.price, k.sort_order, k.public_url, false, false, false
FROM reviewed_kits k ORDER BY k.sort_order
ON CONFLICT (id) DO NOTHING;

DO $verify$
BEGIN
    IF EXISTS (
        SELECT 1 FROM reviewed_kits k LEFT JOIN products p ON p.id = k.id
        WHERE p.merchant_id IS DISTINCT FROM k.merchant_id OR p.kind IS DISTINCT FROM 'GenericSealedItem'
           OR p.status IS DISTINCT FROM 'ACTIVE' OR p.name IS DISTINCT FROM k.name
           OR p.category IS DISTINCT FROM k.category OR p.subcategory IS DISTINCT FROM k.subcategory
           OR p.detail IS DISTINCT FROM k.detail OR p.base_price_cfa IS DISTINCT FROM k.price
           OR p.sort_order IS DISTINCT FROM k.sort_order OR p.image_url IS DISTINCT FROM k.public_url
           OR p.original_price_cfa IS NOT NULL OR p.bargain_floor_cfa IS NOT NULL OR p.bargaining_enabled
           OR p.captured_at_label IS NOT NULL OR p.photo_required OR p.camera_verified
           OR p.option_hint IS NOT NULL OR p.product_reference_id IS NOT NULL
           OR EXISTS (SELECT 1 FROM product_customization_groups g WHERE g.product_id = k.id AND g.active)
    ) THEN
        RAISE EXCEPTION 'A kit identifier already exists with different metadata';
    END IF;
END
$verify$;
{end}"""


def verified_kit(row, product):
    expected = {
        "merchantId": row["merchant_id"], "name": row["name"], "status": "ACTIVE", "kind": "GenericSealedItem",
        "category": row["category"], "subcategory": row["subcategory"], "detail": row["detail"],
        "priceCfa": row["price"], "imageUrl": row["public_url"], "hasDiscount": False, "bargainingEnabled": False,
        "originalPriceCfa": None, "cameraVerified": False, "photoRequired": False, "capturedAtLabel": None,
        "customizations": [],
    }
    require(all(product.get(key) == value for key, value in expected.items()),
            f"Public kit differs from the planned offer: {row['id']}")
    require(product.get("imageUrls", []) in ([], [row["public_url"]]), f"Unexpected supplementary kit images: {row['id']}")


def check_public(plan, document, expect_new):
    products = {p["id"]: p for p in document["products"]}
    merchants = {m["id"]: m for m in document["merchants"]}
    active_categories = {c["key"] for c in document["categories"]}
    for row in plan:
        identifier = row["id"]
        merchant = merchants.get(row["merchant_id"], {})
        require(merchant.get("status") == "ACTIVE" and row["category"] in active_categories,
                f"Public kit shop or category is unavailable: {identifier}")
        offers = {p["id"]: p for p in merchant["products"]}
        for part in row["components"]:
            product = products.get(part["id"], {})
            require(offers.get(part["id"]) == product and product.get("merchantId") == row["merchant_id"]
                    and product.get("category") == row["category"] and product.get("status") == "ACTIVE"
                    and product.get("kind") == "GenericSealedItem" and product.get("priceCfa") == part["price"]
                    and not product.get("customizations") and not product.get("bargainingEnabled")
                    and not product.get("hasDiscount") and product.get("originalPriceCfa") is None,
                    f"Public component changed: {part['id']}")
        if expect_new or identifier in products:
            require(identifier in products and offers.get(identifier) == products[identifier],
                    f"Missing kit on the public catalogue or storefront: {identifier}")
            verified_kit(row, products[identifier])
        else:
            require(identifier not in offers, f"Kit exists only in the storefront: {identifier}")


def without_kits(document):
    # The public catalogue can return offers tied on both sort keys in any order.
    document["products"] = sorted(
        (product for product in document["products"] if product["id"] not in KITS),
        key=lambda product: product["id"],
    )
    for merchant in document["merchants"]:
        merchant["products"] = [product for product in merchant["products"] if product["id"] not in KITS]
    return document


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    actions = parser.add_mutually_exclusive_group(required=True)
    actions.add_argument("--plan", action="store_true")
    actions.add_argument("--sql", action="store_true")
    actions.add_argument("--stage", type=Path)
    actions.add_argument("--verify-assets", action="store_true")
    actions.add_argument("--check-before", type=Path)
    actions.add_argument("--check-after", type=Path)
    parser.add_argument("--commit", action="store_true")
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    if args.commit and not args.sql:
        parser.error("--commit requires --sql")
    if bool(args.baseline) != bool(args.check_after):
        parser.error("--check-after requires --baseline")
    try:
        plan = build_plan(read(args.manifest), args.manifest.parent / "images")
        if args.plan:
            print(json.dumps(plan, indent=2, ensure_ascii=False))
        elif args.sql:
            print(sql(plan, args.commit))
        elif args.stage:
            stage(plan, args.manifest.parent / "images", args.stage)
        elif args.verify_assets:
            verify_assets(plan)
            print("Verified five immutable public kit covers")
        elif args.check_before:
            check_public(plan, read(args.check_before), expect_new=False)
            print("Public catalogue contains all eleven unchanged constituents")
        else:
            after = read(args.check_after)
            check_public(plan, after, expect_new=True)
            require(without_kits(after) == without_kits(read(args.baseline)), "Existing public catalogue changed beyond the five kits")
            print("Verified five public kit offers and all original catalogue data")
    except (ValueError, KeyError, TypeError, OSError) as exc:
        parser.exit(1, f"Catalogue kits: {exc}\n")


if __name__ == "__main__":
    main()
