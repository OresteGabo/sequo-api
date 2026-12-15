#!/usr/bin/env python3
"""Stage and attach reviewed color photos to existing synthetic clothing offers."""

import argparse
import base64
import json
from pathlib import Path
import re

from catalog_gallery import (
    API_ORIGIN,
    MEDIA_BASE,
    SHA256,
    image_filename,
    public_bytes,
    require,
    stage,
    verified_image,
    verify_assets,
)


CLOTHING_ID = re.compile(r"demo-v1-(mode|petits)-(0[1-9]|1[0-9]|2[0-4])")


def color_name(name, product_id):
    require(
        isinstance(name, str) and 1 <= len(name) <= 60
        and name == name.strip() and name.isprintable(),
        f"Invalid color name for {product_id}",
    )
    return name


def build_plan(manifest, assets):
    require(isinstance(manifest, dict) and manifest.keys() == {"products"}, "Expected a products manifest")
    products = manifest["products"]
    require(isinstance(products, list) and 1 <= len(products) <= 48, "Expected 1–48 existing demo clothing offers")

    plan = []
    seen_products = set()
    seen_images = set()
    for product in products:
        require(
            isinstance(product, dict) and product.keys() == {
                "productId", "merchantId", "expectedCoverUrl", "originalColor", "views",
            },
            "Expected productId, merchantId, expectedCoverUrl, originalColor and views",
        )
        product_id = product["productId"]
        match = CLOTHING_ID.fullmatch(product_id) if isinstance(product_id, str) else None
        require(match is not None, f"Product is outside the synthetic clothing catalog: {product_id}")
        require(product_id not in seen_products, f"Duplicate product: {product_id}")
        seen_products.add(product_id)
        merchant_id = f"demo-v1-shop-{match[1]}"
        require(product["merchantId"] == merchant_id, f"Unexpected merchant for {product_id}")
        cover = product["expectedCoverUrl"]
        require(
            isinstance(cover, str) and cover.startswith(MEDIA_BASE)
            and image_filename(cover.removeprefix(MEDIA_BASE)),
            f"Expected an existing first-party cover for {product_id}",
        )
        group_id = f"sequo-demo-color-v1-{product_id}"
        original_color = color_name(product["originalColor"], product_id)
        choices = [{"id": f"{group_id}-00", "name": original_color, "sort_order": 0, "image_id": None}]
        seen_colors = {original_color.casefold()}
        views = product["views"]
        require(isinstance(views, list) and 1 <= len(views) <= 8, f"Expected 1–8 color photos for {product_id}")
        for position, view in enumerate(views, start=1):
            require(
                isinstance(view, dict) and view.keys() == {"color", "file", "sha256"},
                f"Expected color, file and sha256 for {product_id}",
            )
            name = color_name(view["color"], product_id)
            require(name.casefold() not in seen_colors, f"Duplicate color for {product_id}: {name}")
            seen_colors.add(name.casefold())
            file, digest = view["file"], view["sha256"]
            require(
                image_filename(file) and file.lower().endswith((".jpg", ".jpeg")),
                f"Expected a local JPEG for {product_id}",
            )
            require(
                isinstance(digest, str) and SHA256.fullmatch(digest) and digest not in seen_images,
                f"Expected a distinct JPEG checksum for {product_id}",
            )
            seen_images.add(digest)
            verified_image(assets / file, digest)
            public_name = f"{product_id}-color-{digest}.jpg"
            public_url = MEDIA_BASE + public_name
            require(public_url != cover, f"A color photo cannot replace the original cover for {product_id}")
            choices.append({
                "id": f"{group_id}-{position:02d}",
                "name": name,
                "sort_order": position,
                "image_id": f"{group_id}-{position:02d}-{digest}",
                "storage_key": f"test-catalog/{public_name}",
                "public_url": public_url,
                "file": file,
                "sha256": digest,
            })
        plan.append({
            "product_id": product_id,
            "merchant_id": merchant_id,
            "expected_cover": cover,
            "group_id": group_id,
            "choices": choices,
        })
    return plan


def photo_rows(plan):
    return [choice for product in plan for choice in product["choices"] if choice["image_id"] is not None]


def sql(plan, commit):
    payload = base64.b64encode(json.dumps(plan, ensure_ascii=False).encode("utf-8")).decode("ascii")
    end = "COMMIT;" if commit else "ROLLBACK;"
    return f"""\\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE reviewed_clothing ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(convert_from(decode('{payload}', 'base64'), 'UTF8')::jsonb)
AS product(product_id text, merchant_id text, expected_cover text, group_id text, choices jsonb);

CREATE TEMP TABLE reviewed_colors ON COMMIT DROP AS
SELECT p.product_id, p.group_id, c.*
FROM reviewed_clothing p
CROSS JOIN LATERAL jsonb_to_recordset(p.choices)
AS c(id text, name text, sort_order integer, image_id text, storage_key text, public_url text);

DO $preflight$
BEGIN
    PERFORM id FROM merchants WHERE id IN (SELECT merchant_id FROM reviewed_clothing) ORDER BY id FOR SHARE;
    PERFORM id FROM users WHERE id IN (SELECT merchant_id || '-owner' FROM reviewed_clothing) ORDER BY id FOR SHARE;
    -- The API takes the same product lock before changing options or writing a cart or checkout.
    PERFORM id FROM products WHERE id IN (SELECT product_id FROM reviewed_clothing) ORDER BY id FOR UPDATE;

    IF EXISTS (
        SELECT 1 FROM reviewed_clothing r
        LEFT JOIN products p ON p.id = r.product_id
        LEFT JOIN merchants m ON m.id = r.merchant_id
        LEFT JOIN users u ON u.id = m.owner_user_id
        WHERE p.merchant_id IS DISTINCT FROM r.merchant_id
           OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.category IS DISTINCT FROM 'fashion'
           OR p.kind IS DISTINCT FROM 'GenericSealedItem'
           OR p.camera_verified IS DISTINCT FROM false
           OR p.photo_required IS DISTINCT FROM false
           OR p.image_url IS DISTINCT FROM r.expected_cover
           OR m.status IS DISTINCT FROM 'ACTIVE'
           OR m.owner_user_id IS DISTINCT FROM r.merchant_id || '-owner'
           OR u.email IS NULL OR u.email NOT LIKE '%@demo.invalid'
           OR u.is_active IS DISTINCT FROM true OR u.status IS DISTINCT FROM 'ACTIVE'
           OR NOT EXISTS (
               SELECT 1 FROM product_customization_groups g
               JOIN product_customization_options o ON o.group_id = g.id AND o.active
               WHERE g.product_id = r.product_id AND g.option_type = 'SIZE'
                 AND g.active AND g.min_choices = 1 AND g.max_choices = 1
           )
    ) THEN
        RAISE EXCEPTION 'A reviewed clothing offer, cover, size choice or fictional owner changed';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_clothing r
        JOIN product_customization_groups g ON g.product_id = r.product_id
        WHERE g.id <> r.group_id AND (g.option_type = 'COLOR' OR lower(g.name) = 'couleur')
    ) THEN
        RAISE EXCEPTION 'A reviewed clothing offer already has a different color group';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_clothing r
        JOIN product_customization_groups g ON g.id = r.group_id
        WHERE g.product_id IS DISTINCT FROM r.product_id OR g.name IS DISTINCT FROM 'Couleur'
           OR g.option_type IS DISTINCT FROM 'COLOR' OR g.min_choices IS DISTINCT FROM 1
           OR g.max_choices IS DISTINCT FROM 1 OR g.active IS DISTINCT FROM true OR g.measure_unit IS NOT NULL
           OR (SELECT count(*) FROM product_customization_options o WHERE o.group_id = r.group_id)
              <> (SELECT count(*) FROM reviewed_colors c WHERE c.group_id = r.group_id)
           OR EXISTS (
               SELECT 1 FROM reviewed_colors c LEFT JOIN product_customization_options o ON o.id = c.id
               WHERE c.group_id = r.group_id AND (
                   o.group_id IS DISTINCT FROM c.group_id OR o.name IS DISTINCT FROM c.name
                   OR o.sort_order IS DISTINCT FROM c.sort_order OR o.active IS DISTINCT FROM true
                   OR o.price_delta_cfa IS DISTINCT FROM 0 OR o.measure_amount IS NOT NULL
                   OR o.catalog_image_id IS DISTINCT FROM c.image_id
               )
           )
    ) THEN
        RAISE EXCEPTION 'Existing color options differ from this exact import; nothing was overwritten';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_colors c JOIN catalog_images i
          ON i.id = c.image_id OR i.storage_key = c.storage_key OR i.public_url = c.public_url
        WHERE i.id IS DISTINCT FROM c.image_id OR i.product_id IS DISTINCT FROM c.product_id
           OR i.storage_key IS DISTINCT FROM c.storage_key OR i.public_url IS DISTINCT FROM c.public_url
           OR i.source IS DISTINCT FROM 'SequoManaged' OR i.moderation_status IS DISTINCT FROM 'Approved'
    ) THEN
        RAISE EXCEPTION 'A color photo conflicts with existing catalog media';
    END IF;

    IF EXISTS (
        SELECT 1 FROM products p JOIN reviewed_clothing r ON r.product_id = p.id
        WHERE p.gallery_selection IS NOT NULL AND (
            jsonb_typeof(p.gallery_selection::jsonb -> 'imageIds') IS DISTINCT FROM 'array'
            OR p.gallery_selection::jsonb ->> 'coverId' IS DISTINCT FROM 'primary'
            OR p.gallery_selection::jsonb -> 'imageIds' ->> 0 IS DISTINCT FROM 'primary'
        )
    ) THEN
        RAISE EXCEPTION 'A custom gallery uses a different cover; review it before adding colors';
    END IF;
END
$preflight$;

CREATE TEMP TABLE new_color_products ON COMMIT DROP AS
SELECT r.product_id, r.group_id,
       (SELECT max(sort_order) + 1 FROM product_customization_groups WHERE product_id = r.product_id) AS sort_order,
       p.version, p.image_url, p.base_price_cfa, p.original_price_cfa,
       CASE WHEN p.gallery_selection IS NULL THEN NULL ELSE jsonb_set(
           p.gallery_selection::jsonb, '{{imageIds}}',
           (p.gallery_selection::jsonb -> 'imageIds') || COALESCE(
               (SELECT jsonb_agg('catalog:' || c.image_id ORDER BY c.sort_order)
                FROM reviewed_colors c WHERE c.product_id = r.product_id AND c.image_id IS NOT NULL
                  AND NOT ((p.gallery_selection::jsonb -> 'imageIds') ? ('catalog:' || c.image_id))),
               '[]'::jsonb
           )
       ) END AS gallery
FROM reviewed_clothing r JOIN products p ON p.id = r.product_id
WHERE NOT EXISTS (SELECT 1 FROM product_customization_groups g WHERE g.id = r.group_id);

DO $check_new$
BEGIN
    IF EXISTS (
        SELECT 1 FROM new_color_products n
        WHERE (SELECT count(*) FROM product_customization_groups g WHERE g.product_id = n.product_id) >= 20
    ) THEN
        RAISE EXCEPTION 'A reviewed clothing offer has no room for a new option group';
    END IF;

    IF EXISTS (
        SELECT 1 FROM new_color_products n JOIN customer_cart_items c ON c.product_id = n.product_id
    ) OR EXISTS (
        SELECT 1 FROM pending_payment_checkouts p
        CROSS JOIN LATERAL jsonb_array_elements(p.request_payload::jsonb -> 'lines') AS line
        JOIN new_color_products n ON n.product_id = line ->> 'productId'
        WHERE p.status = 'AWAITING_WEBHOOK'
    ) THEN
        RAISE EXCEPTION 'A reviewed clothing offer is in a cart or pending checkout; adding a required color would invalidate it';
    END IF;
END
$check_new$;

INSERT INTO catalog_images (id, product_id, storage_key, public_url, source, moderation_status)
SELECT c.image_id, c.product_id, c.storage_key, c.public_url, 'SequoManaged', 'Approved'
FROM reviewed_colors c JOIN new_color_products n ON n.product_id = c.product_id
WHERE c.image_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM catalog_images i WHERE i.id = c.image_id)
ORDER BY c.product_id, c.sort_order;

INSERT INTO product_customization_groups (id, product_id, name, min_choices, max_choices, sort_order, active, option_type)
SELECT group_id, product_id, 'Couleur', 1, 1, sort_order, true, 'COLOR'
FROM new_color_products ORDER BY product_id;

INSERT INTO product_customization_options (id, group_id, name, sort_order, price_delta_cfa, active, catalog_image_id)
SELECT c.id, c.group_id, c.name, c.sort_order, 0, true, c.image_id
FROM reviewed_colors c JOIN new_color_products n ON n.group_id = c.group_id
ORDER BY c.product_id, c.sort_order;

UPDATE products p SET version = p.version + 1,
    updated_at = current_timestamp, gallery_selection = n.gallery::text
FROM new_color_products n WHERE p.id = n.product_id;

DO $readback$
BEGIN
    IF EXISTS (
        SELECT 1 FROM reviewed_colors c JOIN products p ON p.id = c.product_id
        LEFT JOIN product_customization_options o ON o.id = c.id
        LEFT JOIN catalog_images i ON i.id = c.image_id
        WHERE o.group_id IS DISTINCT FROM c.group_id OR o.name IS DISTINCT FROM c.name
           OR o.catalog_image_id IS DISTINCT FROM c.image_id
           OR (c.image_id IS NOT NULL AND (
               i.product_id IS DISTINCT FROM c.product_id OR i.public_url IS DISTINCT FROM c.public_url
               OR i.source IS DISTINCT FROM 'SequoManaged' OR i.moderation_status IS DISTINCT FROM 'Approved'
               OR (p.gallery_selection IS NOT NULL AND
                   NOT ((p.gallery_selection::jsonb -> 'imageIds') ? ('catalog:' || c.image_id)))
           ))
    ) OR EXISTS (
        SELECT 1 FROM new_color_products n JOIN products p ON p.id = n.product_id
        WHERE p.version IS DISTINCT FROM n.version + 1
           OR p.image_url IS DISTINCT FROM n.image_url
           OR p.base_price_cfa IS DISTINCT FROM n.base_price_cfa
           OR p.original_price_cfa IS DISTINCT FROM n.original_price_cfa
           OR p.gallery_selection::jsonb IS DISTINCT FROM n.gallery
    ) THEN
        RAISE EXCEPTION 'Saved colors, gallery or product revision differs from the reviewed plan';
    END IF;
END
$readback$;

SELECT (SELECT count(*) FROM reviewed_clothing) AS verified_products,
       (SELECT count(*) FROM new_color_products) AS changed_products,
       (SELECT count(*) FROM reviewed_colors) AS verified_colors,
       (SELECT count(image_id) FROM reviewed_colors) AS verified_color_photos;
{end}
"""


def verify_catalogue(plan):
    for product in plan:
        product_id = product["product_id"]
        url = f"{API_ORIGIN}/api/catalog/products/{product_id}"
        offer = json.loads(public_bytes(url, "application/json", 512 * 1024))
        require(
            offer.get("merchantId") == product["merchant_id"] and offer.get("imageUrl") == product["expected_cover"],
            f"Public seller or cover differs for {product_id}",
        )
        groups = json.loads(public_bytes(url + "/customizations", "application/json", 512 * 1024))
        color_groups = [group for group in groups if group.get("type") == "COLOR"]
        require(
            len(color_groups) == 1 and color_groups[0].get("id") == product["group_id"]
            and color_groups[0].get("minChoices") == color_groups[0].get("maxChoices") == 1,
            f"Public catalog has no matching required color group for {product_id}",
        )
        require(any(group.get("type") == "SIZE" for group in groups), f"Public catalog lacks sizes for {product_id}")
        expected = [(c["id"], c["name"], c.get("public_url")) for c in product["choices"]]
        actual = [(o["id"], o["name"], o.get("imageUrl")) for o in color_groups[0]["options"]]
        require(actual == expected, f"Public color options or photo mapping differs for {product_id}")
        require(
            offer.get("imageUrls", [])[:1] == [product["expected_cover"]]
            and all(url is None or url in offer["imageUrls"] for _, _, url in expected),
            f"Public gallery differs for {product_id}",
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--assets", type=Path, help="Local JPEG directory (default: images next to the manifest)")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--stage", type=Path, help="Add verified content-addressed JPEGs to the supplied directory")
    action.add_argument("--sql", action="store_true", help="Print guarded PostgreSQL SQL, rolling back by default")
    action.add_argument("--verify-assets", action="store_true", help="Verify staged JPEGs from the public media path")
    action.add_argument("--verify-public", action="store_true", help="Verify both public media and option-to-photo mapping")
    parser.add_argument("--commit", action="store_true", help="End the generated SQL with COMMIT after a verified rollback run")
    args = parser.parse_args()
    if args.commit and not args.sql:
        parser.error("--commit requires --sql")

    assets = args.assets or args.manifest.parent / "images"
    try:
        plan = build_plan(json.loads(args.manifest.read_text(encoding="utf-8")), assets)
        photos = photo_rows(plan)
        if args.stage:
            stage(photos, assets, args.stage)
        elif args.sql:
            print(sql(plan, args.commit))
        elif args.verify_assets or args.verify_public:
            verify_assets(photos)
            if args.verify_public:
                verify_catalogue(plan)
            print(f"Verified {len(photos)} public color photos" + (" and all color mappings" if args.verify_public else ""))
        else:
            print(json.dumps(plan, indent=2, ensure_ascii=False))
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.exit(1, f"Clothing colors: {error}\n")


if __name__ == "__main__":
    main()
