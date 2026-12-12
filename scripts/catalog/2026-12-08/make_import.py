#!/usr/bin/env python3
"""Write guarded V73 PostgreSQL catalogue changes to stdout; the caller owns the transaction."""

import argparse
import json
from pathlib import Path
import re


HOST = "https://api.sequoservice.com/test-catalog/"
SHOPS = {
    "bistro": ("food", "meal"),
    "saveurs": ("food", "meal"),
    "grains": ("grocery", "kg"),
    "marche": ("grocery", "kg"),
    "boissons": ("grocery", "l"),
    "mode": ("fashion", "clothes"),
    "petits": ("fashion", "kids"),
    "pas": ("fashion", "shoes"),
    "tech": ("electronics", "unit"),
    "maison": ("home", "unit"),
    "tissus": ("fashion", "m"),
    "essentiels": ("home", "unit"),
}
LEGACY_SHOPS = {
    "attieke-poisson-braise": "merchant-chez-ramatou",
    "riz-gras-poulet": "merchant-chez-ramatou",
    "pagne-wax-6-yards": "merchant-grand-marche-assigame",
    "tomato-onion-basket": "merchant-grand-marche-assigame",
    "iphone-15-rose": "merchant-hedzranawoe-electronics",
    "hp-laptop-15": "merchant-hedzranawoe-electronics",
    "hydrafizz-fraise": "merchant-pharmacie-du-golfe",
    "paracetamol-500-mg": "merchant-pharmacie-du-golfe",
    "graphic-black-tee": "merchant-tokoin-urban-wear",
    "blue-office-shirt": "merchant-tokoin-urban-wear",
    "lait-frais-1l": "merchant-ablogame-grocery",
    "noix-de-coco": "merchant-ablogame-grocery",
}
STALE_CAMERA = {"lait-frais-1l", "noix-de-coco"}
# (source suffix, option type, measurement unit, minimum selections, number of options)
MODE_GROUPS = {
    "meal": [("portion", "PREPARATION", None, 1, 2), ("spice", "PREPARATION", None, 0, 3)],
    "kg": [("amount", "MEASURE", "KG", 1, 4)],
    "l": [("amount", "MEASURE", "L", 1, 4)],
    "m": [("amount", "MEASURE", "M", 1, 4)],
    "clothes": [("size", "SIZE", None, 1, 6), ("color", "COLOR", None, 1, 3)],
    "kids": [("size", "SIZE", None, 1, 6)],
    "shoes": [("size", "SIZE", None, 1, 11)],
    "unit": [],
}
FILENAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,195}\.(?:jpg|jpeg)", re.IGNORECASE)


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def text(value, maximum, field):
    require(isinstance(value, str) and 1 <= len(value) <= maximum and value == value.strip(), f"Invalid {field}")
    require(not any(ord(char) < 32 or ord(char) == 127 for char in value), f"Invalid {field}")
    return value


def integer(value, minimum, maximum, field):
    require(type(value) is int and minimum <= value <= maximum, f"Invalid {field}")
    return value


def generated_ids(first, last):
    return {f"demo-v1-{shop}-{n:02d}": shop for shop in SHOPS for n in range(first, last + 1)}


def asset_url(value):
    require(isinstance(value, str) and bool(FILENAME.fullmatch(value)) and ".." not in value, "Invalid asset filename")
    return HOST + value


def normalized_name(value, fixture):
    label = text(value, 180, "product name")
    if fixture and label.startswith("[TEST] "):
        label = text(label.removeprefix("[TEST] "), 173, "fixture name")
    require(not label.startswith("[TEST]"), f"Invalid repeated fixture label: {label}")
    if fixture:
        text(label, 173, "fixture name")
    return label


def build_rows(manifest):
    current = generated_ids(1, 10)
    planned = generated_ids(11, 12)
    require(isinstance(manifest, dict), "Manifest must be an object")
    require(isinstance(manifest.get("existing"), list), "Missing existing list")
    require(isinstance(manifest.get("new"), list), "Missing new list")
    existing = []
    additions = []
    group_specs = []
    seen_ids = set()
    urls = set()
    for item in manifest["existing"]:
        identifier = item["id"]
        require(identifier not in seen_ids, f"Duplicate product {identifier}")
        seen_ids.add(identifier)
        fixture = identifier in current
        merchant = f"demo-v1-shop-{current[identifier]}" if fixture else LEGACY_SHOPS.get(identifier)
        require(merchant is not None and item["merchantId"] == merchant, f"Unexpected seller for {identifier}")
        expected_url = HOST + identifier + ".jpg" if fixture else None
        require(item["oldUrl"] == expected_url, f"Unexpected old image for {identifier}")
        require(item["cameraVerified"] is (identifier in STALE_CAMERA), f"Unrecognized camera state for {identifier}")
        require(item["photoRequired"] is False, f"Unexpected photo requirement for {identifier}")
        image = asset_url(item["file"])
        require(image != expected_url and image not in urls, f"Image must be a new unique URL for {identifier}")
        urls.add(image)
        existing.append(dict(id=identifier, merchant_id=merchant, name=normalized_name(item["name"], fixture),
                             old_url=expected_url, camera_verified=item["cameraVerified"],
                             photo_required=False, image_url=image, legacy=not fixture))
    require(seen_ids == set(current) | set(LEGACY_SHOPS), "Expected exactly 120 existing fixture offers and 12 legacy offers")
    old_urls = {row["old_url"] for row in existing if row["old_url"] is not None}
    require(urls.isdisjoint(old_urls), "A replacement would overwrite an existing image URL")
    seen_sorts = set()
    for item in manifest["new"]:
        identifier = item["id"]
        require(identifier in planned and identifier not in seen_ids, f"Unexpected or duplicate new product {identifier}")
        seen_ids.add(identifier)
        shop = planned[identifier]
        merchant = f"demo-v1-shop-{shop}"
        category, mode = SHOPS[shop]
        require(item["merchantId"] == merchant, f"Unexpected seller for {identifier}")
        require(item["category"] == category and item["mode"] == mode, f"Unexpected category or option mode for {identifier}")
        subcategory = text(item["subcategory"], 128, f"subcategory for {identifier}")
        price = integer(item["price"], 1, 2_147_483_647, f"price for {identifier}")
        # V73 has no weight column. Validate the manifest value for subsequent delivery work.
        if item["weight"] is not None:
            integer(item["weight"], 1, 2_147_483_647, f"weight in grams for {identifier}")
        sort_order = integer(item["sortOrder"], 120, 2_147_483_647, f"sort order for {identifier}")
        require(sort_order not in seen_sorts, f"Duplicate new sort order for {identifier}")
        seen_sorts.add(sort_order)
        image = asset_url(item["file"])
        require(image not in urls and image not in old_urls, f"Image must be a new unique URL for {identifier}")
        urls.add(image)
        template_id = f"demo-v1-{shop}-01"
        additions.append(dict(id=identifier, merchant_id=merchant, name=normalized_name(item["name"], True),
                              price=price, category=category, subcategory=subcategory, image_url=image,
                              sort_order=sort_order, template_id=template_id))
        for suffix, option_type, unit, minimum, option_count in MODE_GROUPS[mode]:
            group_specs.append(dict(product_id=identifier, id=f"{identifier}-{suffix}",
                                    template_id=f"{template_id}-{suffix}", option_type=option_type,
                                    measure_unit=unit, min_choices=minimum, option_count=option_count))
    require(seen_ids == set(current) | set(LEGACY_SHOPS) | set(planned), "Expected exactly variants 11 and 12 for each of the 12 shops")
    return existing, additions, group_specs


def recordset(rows, columns):
    payload = json.dumps(rows, ensure_ascii=False, separators=(",", ":"))
    delimiter = "$sequo_payload$"
    while delimiter in payload:
        delimiter = delimiter[:-1] + "_$"
    return f"SELECT * FROM jsonb_to_recordset({delimiter}{payload}{delimiter}::jsonb) AS data({columns})"


def make_sql(manifest):
    existing, additions, groups = build_rows(manifest)
    return f"""-- Catalogue expansion V73: execute only inside a caller-managed transaction.
CREATE TEMP TABLE sequo_catalog_existing ON COMMIT DROP AS
{recordset(existing, 'id text, merchant_id text, name text, old_url text, camera_verified boolean, photo_required boolean, image_url text, legacy boolean')};
CREATE TEMP TABLE sequo_catalog_new ON COMMIT DROP AS
{recordset(additions, 'id text, merchant_id text, name text, price integer, category text, subcategory text, image_url text, sort_order integer, template_id text')};
CREATE TEMP TABLE sequo_catalog_groups ON COMMIT DROP AS
{recordset(groups, 'product_id text, id text, template_id text, option_type text, measure_unit text, min_choices integer, option_count integer')};

DO $preflight$
BEGIN
    IF (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '73' THEN
        RAISE EXCEPTION 'This catalogue transaction requires schema V73';
    END IF;

    -- Acquire locks in deterministic order and check row contents after acquiring the locks.
    PERFORM m.id FROM merchants m
    WHERE m.id IN (SELECT merchant_id FROM sequo_catalog_existing)
    ORDER BY m.id FOR UPDATE;
    PERFORM p.id FROM products p JOIN sequo_catalog_existing e ON e.id = p.id
    ORDER BY p.id FOR UPDATE OF p;

    IF EXISTS (
        SELECT 1 FROM sequo_catalog_existing e
        LEFT JOIN products p ON p.id = e.id
        LEFT JOIN merchants m ON m.id = e.merchant_id
        WHERE p.id IS NULL OR m.status IS DISTINCT FROM 'ACTIVE' OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.merchant_id IS DISTINCT FROM e.merchant_id
           OR NOT (p.name = e.name OR (NOT e.legacy AND p.name = '[TEST] ' || e.name))
           OR p.image_url IS DISTINCT FROM e.old_url
           OR p.camera_verified IS DISTINCT FROM e.camera_verified
           OR p.photo_required IS DISTINCT FROM e.photo_required
    ) THEN
        RAISE EXCEPTION 'Catalog product or seller changed after the reviewed snapshot';
    END IF;
    IF EXISTS (
        SELECT 1 FROM sequo_catalog_existing e JOIN catalog_images i ON i.product_id = e.id
        WHERE e.legacy OR i.source = 'LiveCamera'
    ) THEN
        RAISE EXCEPTION 'An original catalog image exists; stop before replacing it';
    END IF;
    IF EXISTS (
        SELECT 1 FROM sequo_catalog_existing e JOIN products p ON p.id = e.id
        WHERE e.legacy AND char_length(concat_ws(' ', NULLIF(p.detail, ''), 'Image d’illustration.')) > 500
    ) THEN
        RAISE EXCEPTION 'A legacy detail does not have room for the illustration disclosure';
    END IF;
    IF EXISTS (
        SELECT 1 FROM products p JOIN sequo_catalog_new n ON p.id = n.id
    ) OR EXISTS (
        SELECT 1 FROM product_customization_groups g JOIN sequo_catalog_groups e ON g.id = e.id
    ) OR EXISTS (
        SELECT 1 FROM products p JOIN sequo_catalog_new n ON p.sort_order = n.sort_order
        WHERE p.merchant_id = n.merchant_id
    ) THEN
        RAISE EXCEPTION 'A new product ID, group ID or shop sort order is already occupied';
    END IF;
    IF EXISTS (
        SELECT 1 FROM sequo_catalog_new n JOIN merchants m ON m.id = n.merchant_id
        LEFT JOIN products t ON t.id = n.template_id
        LEFT JOIN merchant_storefronts s ON s.merchant_id = m.id
        WHERE m.owner_user_id IS DISTINCT FROM (m.id || '-owner')
           OR m.status IS DISTINCT FROM 'ACTIVE' OR s.active IS DISTINCT FROM TRUE
           OR t.status IS DISTINCT FROM 'ACTIVE' OR t.merchant_id IS DISTINCT FROM m.id
           OR t.category IS DISTINCT FROM n.category OR t.kind IS DISTINCT FROM 'GenericSealedItem'
           OR NOT EXISTS (
               SELECT 1 FROM merchant_memberships mm
               WHERE mm.merchant_id = m.id AND mm.user_id = m.owner_user_id AND mm.active
                 AND mm.role_code = 'MERCHANT_OWNER'
           )
    ) THEN
        RAISE EXCEPTION 'A synthetic shop or its representative product is outside the expected scope';
    END IF;

    -- Old option rows are read as templates only. Hold share locks across validation and copying.
    PERFORM g.id FROM product_customization_groups g
    WHERE g.product_id IN (SELECT template_id FROM sequo_catalog_new)
    ORDER BY g.id FOR SHARE;
    PERFORM o.id FROM product_customization_options o
    WHERE o.group_id IN (SELECT template_id FROM sequo_catalog_groups)
    ORDER BY o.id FOR SHARE;
    IF EXISTS (
        SELECT 1 FROM sequo_catalog_new n
        WHERE (SELECT count(*) FROM product_customization_groups g WHERE g.product_id = n.template_id AND g.active)
              <> (SELECT count(*) FROM sequo_catalog_groups e WHERE e.product_id = n.id)
    ) OR EXISTS (
        SELECT 1 FROM sequo_catalog_groups e JOIN sequo_catalog_new n ON n.id = e.product_id
        LEFT JOIN product_customization_groups g ON g.id = e.template_id
        WHERE g.product_id IS DISTINCT FROM n.template_id OR g.active IS DISTINCT FROM TRUE
           OR g.option_type IS DISTINCT FROM e.option_type OR g.measure_unit IS DISTINCT FROM e.measure_unit
           OR g.min_choices IS DISTINCT FROM e.min_choices OR g.max_choices IS DISTINCT FROM 1
           OR (SELECT count(*) FROM product_customization_options o WHERE o.group_id = g.id) <> e.option_count
           OR (SELECT count(*) FROM product_customization_options o WHERE o.group_id = g.id AND o.active)
               < GREATEST(1, e.min_choices)
           OR EXISTS (
               SELECT 1 FROM product_customization_options o WHERE o.group_id = g.id
               AND (left(o.id, length(g.id) + 1) <> g.id || '-'
                    OR (e.option_type = 'MEASURE' AND (o.measure_amount IS NULL OR o.price_delta_cfa <> 0))
                    OR (e.option_type <> 'MEASURE' AND o.measure_amount IS NOT NULL))
           )
    ) THEN
        RAISE EXCEPTION 'A representative fixture selling option differs from the reviewed mode';
    END IF;

    PERFORM p.id FROM catalog_promotions p WHERE p.id = 'promo-fresh-grocery' FOR UPDATE;
    IF NOT EXISTS (
        SELECT 1 FROM catalog_promotions p WHERE p.id = 'promo-fresh-grocery' AND p.product_id = 'lait-frais-1l'
        AND p.headline = 'Camera verified' AND p.title = 'Lait frais 1L' AND p.subtitle = 'Fresh item photographed today'
    ) THEN
        RAISE EXCEPTION 'The dairy promotion differs from the reviewed baseline';
    END IF;
END;
$preflight$;

UPDATE products p SET
    image_url = e.image_url,
    camera_verified = CASE WHEN e.legacy THEN FALSE ELSE p.camera_verified END,
    captured_at_label = CASE WHEN e.legacy THEN NULL ELSE p.captured_at_label END,
    detail = CASE WHEN e.legacy THEN concat_ws(' ', NULLIF(p.detail, ''), 'Image d’illustration.') ELSE p.detail END,
    updated_at = CURRENT_TIMESTAMP,
    version = p.version + 1
FROM sequo_catalog_existing e WHERE p.id = e.id;

UPDATE catalog_promotions SET headline = 'Illustration', subtitle = 'Visuel d’illustration du lait frais.'
WHERE id = 'promo-fresh-grocery';

INSERT INTO products (
    id, merchant_id, name, kind, status, category, subcategory, detail, base_price_cfa,
    camera_verified, captured_at_label, sort_order, photo_required, image_url, product_reference_id
)
SELECT n.id, n.merchant_id, '[TEST] ' || n.name, 'GenericSealedItem', 'ACTIVE', n.category, n.subcategory,
       'Produit fictif de démonstration. Visuel d’illustration. Aucun achat réel.', n.price,
       FALSE, NULL, n.sort_order, FALSE, n.image_url,
       (SELECT CASE WHEN count(*) = 1 THEN min(r.id) END
        FROM catalog_product_references r
        WHERE r.canonical_reference_id IS NULL AND r.category = n.category
          AND EXISTS (SELECT 1 FROM unnest(string_to_array(r.name || '|' || r.aliases, '|')) a
                      WHERE lower(btrim(a)) = lower(n.name)))
FROM sequo_catalog_new n ORDER BY n.id;

INSERT INTO product_customization_groups (
    id, product_id, name, min_choices, max_choices, sort_order, active, option_type, measure_unit
)
SELECT e.id, e.product_id, g.name, g.min_choices, g.max_choices, g.sort_order, g.active, g.option_type, g.measure_unit
FROM sequo_catalog_groups e JOIN product_customization_groups g ON g.id = e.template_id ORDER BY e.id;

INSERT INTO product_customization_options (id, group_id, name, price_delta_cfa, sort_order, active, measure_amount)
SELECT e.id || substring(o.id FROM length(e.template_id) + 1), e.id, o.name, o.price_delta_cfa,
       o.sort_order, o.active, o.measure_amount
FROM sequo_catalog_groups e JOIN product_customization_options o ON o.group_id = e.template_id ORDER BY e.id, o.id;

DO $postflight$
BEGIN
    IF EXISTS (
        SELECT 1 FROM sequo_catalog_existing e JOIN products p ON p.id = e.id
        WHERE p.image_url IS DISTINCT FROM e.image_url OR p.camera_verified OR (e.legacy AND p.captured_at_label IS NOT NULL)
    ) OR EXISTS (
        SELECT 1 FROM sequo_catalog_new n LEFT JOIN products p ON p.id = n.id
        WHERE p.merchant_id IS DISTINCT FROM n.merchant_id OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.base_price_cfa IS DISTINCT FROM n.price OR p.image_url IS DISTINCT FROM n.image_url
           OR p.camera_verified OR p.photo_required
    ) OR EXISTS (
        SELECT 1 FROM sequo_catalog_groups e LEFT JOIN product_customization_groups g ON g.id = e.id
        WHERE g.product_id IS DISTINCT FROM e.product_id
           OR (SELECT count(*) FROM product_customization_options o WHERE o.group_id = e.id) <> e.option_count
    ) THEN
        RAISE EXCEPTION 'Catalogue postconditions failed';
    END IF;
END;
$postflight$;

SELECT (SELECT count(*) FROM sequo_catalog_existing) AS replacement_images,
       (SELECT count(*) FROM sequo_catalog_new) AS new_products,
       (SELECT count(*) FROM sequo_catalog_groups) AS new_choice_groups,
       (SELECT coalesce(sum(option_count), 0) FROM sequo_catalog_groups) AS new_choices;
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    args = parser.parse_args()
    try:
        print(make_sql(json.loads(args.manifest.read_text(encoding="utf-8"))), end="")
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
