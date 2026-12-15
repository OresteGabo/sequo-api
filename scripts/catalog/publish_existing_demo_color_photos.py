#!/usr/bin/env python3
"""Attach reviewed photos to the existing Indigo, Sable and Corail demo choices."""

import argparse
import base64
import json
from pathlib import Path
import re

from catalog_gallery import MEDIA_BASE, SHA256, image_filename, require, stage, verified_image, verify_assets
from publish_demo_clothing_colors import photo_rows, verify_catalogue


PRODUCT_ID = re.compile(r"demo-v1-mode-(0[1-9]|1[0-2])")
MERCHANT_ID = "demo-v1-shop-mode"
COLORS = ("Indigo", "Sable", "Corail")


def build_plan(manifest, assets):
    require(isinstance(manifest, dict) and manifest.keys() == {"products"}, "Expected a products manifest")
    products = manifest["products"]
    require(isinstance(products, list) and 1 <= len(products) <= 12, "Expected 1–12 existing Mode Demo offers")
    seen_products = set()
    seen_hashes = set()
    plan = []
    for product in products:
        require(isinstance(product, dict) and product.keys() == {
            "productId", "merchantId", "expectedCoverUrl", "views",
        }, "Expected a product ID, merchant ID, cover and color photos")
        product_id = product["productId"]
        require(isinstance(product_id, str) and PRODUCT_ID.fullmatch(product_id), f"Unexpected demo product: {product_id}")
        require(product_id not in seen_products and product["merchantId"] == MERCHANT_ID, f"Unexpected seller or duplicate product: {product_id}")
        seen_products.add(product_id)
        cover = product["expectedCoverUrl"]
        require(isinstance(cover, str) and cover.startswith(MEDIA_BASE) and image_filename(cover.removeprefix(MEDIA_BASE)),
                f"Expected the existing managed cover for {product_id}")
        views = product["views"]
        require(isinstance(views, list) and len(views) == len(COLORS), f"Expected three color photos for {product_id}")
        group_id = f"{product_id}-color"
        choices = []
        for position, (name, view) in enumerate(zip(COLORS, views)):
            require(isinstance(view, dict) and view.keys() == {"color", "file", "sha256"} and view["color"] == name,
                    f"Expected a {name} photo for {product_id}")
            file, digest = view["file"], view["sha256"]
            require(image_filename(file) and file.lower().endswith((".jpg", ".jpeg")), f"Expected a local JPEG for {product_id}")
            require(isinstance(digest, str) and SHA256.fullmatch(digest) and digest not in seen_hashes,
                    f"Expected a distinct JPEG checksum for {product_id} {name}")
            seen_hashes.add(digest)
            verified_image(assets / file, digest)
            public_name = f"{product_id}-color-{digest}.jpg"
            public_url = MEDIA_BASE + public_name
            require(public_url != cover, f"The color photo cannot overwrite the cover of {product_id}")
            option_id = f"{group_id}-{position}"
            choices.append({
                "id": option_id, "name": name, "sort_order": position,
                "image_id": f"{option_id}-{digest}", "storage_key": f"test-catalog/{public_name}",
                "public_url": public_url, "file": file, "sha256": digest,
            })
        plan.append({
            "product_id": product_id, "merchant_id": MERCHANT_ID, "expected_cover": cover,
            "group_id": group_id, "choices": choices,
        })
    return plan


def sql(plan, commit):
    payload = base64.b64encode(json.dumps(plan, ensure_ascii=False).encode()).decode("ascii")
    transaction_end = "COMMIT;" if commit else "ROLLBACK;"
    return f"""\\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE reviewed_demo_products ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(convert_from(decode('{payload}', 'base64'), 'UTF8')::jsonb)
AS product(product_id text, merchant_id text, expected_cover text, group_id text, choices jsonb);

CREATE TEMP TABLE reviewed_demo_colors ON COMMIT DROP AS
SELECT p.product_id, p.group_id, c.*
FROM reviewed_demo_products p
CROSS JOIN LATERAL jsonb_to_recordset(p.choices)
AS c(id text, name text, sort_order integer, image_id text, storage_key text, public_url text);

DO $preflight$
BEGIN
    PERFORM id FROM merchants WHERE id IN (SELECT merchant_id FROM reviewed_demo_products) FOR SHARE;
    PERFORM id FROM users WHERE id IN (SELECT merchant_id || '-owner' FROM reviewed_demo_products) FOR SHARE;
    -- Merchant option and gallery editors take this same product lock.
    PERFORM id FROM products WHERE id IN (SELECT product_id FROM reviewed_demo_products) ORDER BY id FOR UPDATE;
    PERFORM id FROM product_customization_groups WHERE product_id IN (SELECT product_id FROM reviewed_demo_products)
    ORDER BY id FOR UPDATE;
    PERFORM id FROM product_customization_options WHERE group_id IN (SELECT group_id FROM reviewed_demo_products)
    ORDER BY id FOR UPDATE;

    IF EXISTS (
        SELECT 1 FROM reviewed_demo_products r
        LEFT JOIN products p ON p.id = r.product_id
        LEFT JOIN merchants m ON m.id = r.merchant_id
        LEFT JOIN users u ON u.id = m.owner_user_id
        WHERE p.merchant_id IS DISTINCT FROM r.merchant_id
           OR p.status IS DISTINCT FROM 'ACTIVE' OR p.category IS DISTINCT FROM 'fashion'
           OR p.kind IS DISTINCT FROM 'GenericSealedItem' OR p.camera_verified IS DISTINCT FROM false
           OR p.image_url IS DISTINCT FROM r.expected_cover
           OR m.status IS DISTINCT FROM 'ACTIVE' OR m.owner_user_id IS DISTINCT FROM r.merchant_id || '-owner'
           OR u.email IS NULL OR u.email NOT LIKE '%@demo.invalid'
           OR u.is_active IS DISTINCT FROM true OR u.status IS DISTINCT FROM 'ACTIVE'
           OR (p.gallery_selection IS NOT NULL AND (
               jsonb_typeof(p.gallery_selection::jsonb -> 'imageIds') IS DISTINCT FROM 'array'
               OR p.gallery_selection::jsonb ->> 'coverId' IS DISTINCT FROM 'primary'
               OR p.gallery_selection::jsonb -> 'imageIds' ->> 0 IS DISTINCT FROM 'primary'
           ))
    ) THEN
        RAISE EXCEPTION 'A reviewed product, original cover or fictional merchant changed';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_demo_products r
        LEFT JOIN product_customization_groups g ON g.id = r.group_id
        WHERE g.product_id IS DISTINCT FROM r.product_id OR g.name IS DISTINCT FROM 'Couleur'
           OR g.option_type IS DISTINCT FROM 'COLOR' OR g.min_choices IS DISTINCT FROM 1
           OR g.max_choices IS DISTINCT FROM 1 OR g.active IS DISTINCT FROM true OR g.measure_unit IS NOT NULL
           OR (SELECT count(*) FROM product_customization_groups other
               WHERE other.product_id = r.product_id AND other.option_type = 'COLOR') <> 1
           OR (SELECT count(*) FROM product_customization_options o WHERE o.group_id = r.group_id) <> 3
    ) OR EXISTS (
        SELECT 1 FROM reviewed_demo_colors c
        LEFT JOIN product_customization_options o ON o.id = c.id
        WHERE o.group_id IS DISTINCT FROM c.group_id OR o.name IS DISTINCT FROM c.name
           OR o.sort_order IS DISTINCT FROM c.sort_order OR o.active IS DISTINCT FROM true
           OR o.price_delta_cfa IS DISTINCT FROM 0 OR o.measure_amount IS NOT NULL
           OR (o.catalog_image_id IS NOT NULL AND o.catalog_image_id <> c.image_id)
    ) THEN
        RAISE EXCEPTION 'Existing color choices differ from the reviewed plan';
    END IF;

    IF EXISTS (
        SELECT 1 FROM reviewed_demo_colors c
        JOIN product_customization_options o ON o.id = c.id
        JOIN catalog_images i ON i.id = c.image_id OR i.storage_key = c.storage_key OR i.public_url = c.public_url
        WHERE i.id IS DISTINCT FROM c.image_id OR i.id IS DISTINCT FROM o.catalog_image_id
           OR i.product_id IS DISTINCT FROM c.product_id OR i.storage_key IS DISTINCT FROM c.storage_key
           OR i.public_url IS DISTINCT FROM c.public_url OR i.source IS DISTINCT FROM 'SequoManaged'
           OR i.moderation_status IS DISTINCT FROM 'Approved'
    ) THEN
        RAISE EXCEPTION 'A reviewed photo conflicts with existing catalog media';
    END IF;

    IF EXISTS (SELECT 1 FROM reviewed_demo_colors c JOIN product_customization_options o ON o.id = c.id
               WHERE o.catalog_image_id IS NULL)
       AND EXISTS (SELECT 1 FROM reviewed_demo_colors c JOIN product_customization_options o ON o.id = c.id
                   WHERE o.catalog_image_id IS NOT NULL) THEN
        RAISE EXCEPTION 'The reviewed batch contains partially linked color photos';
    END IF;
END
$preflight$;

CREATE TEMP TABLE changed_demo_products ON COMMIT DROP AS
SELECT r.product_id, p.version, to_jsonb(p) - 'gallery_selection' - 'version' - 'updated_at' AS previous_product,
       CASE WHEN p.gallery_selection IS NOT NULL THEN jsonb_set(p.gallery_selection::jsonb, '{{imageIds}}',
           (p.gallery_selection::jsonb -> 'imageIds') || (
               SELECT jsonb_agg('catalog:' || c.image_id ORDER BY c.sort_order)
               FROM reviewed_demo_colors c WHERE c.product_id = r.product_id
           )) END AS gallery
FROM reviewed_demo_products r JOIN products p ON p.id = r.product_id
WHERE EXISTS (SELECT 1 FROM reviewed_demo_colors c JOIN product_customization_options o ON o.id = c.id
              WHERE c.product_id = r.product_id AND o.catalog_image_id IS NULL);

INSERT INTO catalog_images (id, product_id, storage_key, public_url, source, moderation_status)
SELECT c.image_id, c.product_id, c.storage_key, c.public_url, 'SequoManaged', 'Approved'
FROM reviewed_demo_colors c JOIN changed_demo_products p ON p.product_id = c.product_id
ORDER BY c.product_id, c.sort_order;

-- Saved selections keep the same option identities, availability and pricing.
UPDATE product_customization_options o SET catalog_image_id = c.image_id
FROM reviewed_demo_colors c JOIN changed_demo_products p ON p.product_id = c.product_id WHERE o.id = c.id;

UPDATE products p SET version = p.version + 1, updated_at = current_timestamp, gallery_selection = c.gallery::text
FROM changed_demo_products c WHERE p.id = c.product_id;

DO $readback$
BEGIN
    IF EXISTS (
        SELECT 1 FROM reviewed_demo_colors c JOIN products p ON p.id = c.product_id
        JOIN product_customization_options o ON o.id = c.id
        LEFT JOIN catalog_images i ON i.id = o.catalog_image_id
        WHERE i.id IS DISTINCT FROM c.image_id OR i.product_id IS DISTINCT FROM c.product_id
           OR i.public_url IS DISTINCT FROM c.public_url OR i.storage_key IS DISTINCT FROM c.storage_key
           OR i.source IS DISTINCT FROM 'SequoManaged' OR i.moderation_status IS DISTINCT FROM 'Approved'
           OR (p.gallery_selection IS NOT NULL AND
               NOT ((p.gallery_selection::jsonb -> 'imageIds') ? ('catalog:' || c.image_id)))
    ) OR EXISTS (
        SELECT 1 FROM changed_demo_products c JOIN products p ON p.id = c.product_id
        WHERE p.version IS DISTINCT FROM c.version + 1 OR p.gallery_selection::jsonb IS DISTINCT FROM c.gallery
           OR (to_jsonb(p) - 'gallery_selection' - 'version' - 'updated_at') IS DISTINCT FROM c.previous_product
    ) THEN
        RAISE EXCEPTION 'Saved photos, galleries or product revisions differ from the reviewed plan';
    END IF;
END
$readback$;

SELECT (SELECT count(*) FROM reviewed_demo_products) AS verified_products,
       (SELECT count(*) FROM changed_demo_products) AS changed_products,
       (SELECT count(*) FROM reviewed_demo_colors) AS verified_colors,
       (SELECT count(image_id) FROM reviewed_demo_colors) AS verified_color_photos;
{transaction_end}
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--assets", type=Path, help="Local JPEG directory (default: images next to the manifest)")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--stage", type=Path, help="Stage verified content-addressed JPEGs in the given directory")
    action.add_argument("--sql", action="store_true", help="Print guarded SQL, rolling back by default")
    action.add_argument("--verify-assets", action="store_true", help="Verify staged JPEGs from the public media path")
    action.add_argument("--verify-public", action="store_true", help="Verify public media and option-to-photo mapping")
    parser.add_argument("--commit", action="store_true", help="End the SQL with COMMIT after a verified rollback run")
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
        parser.exit(1, f"Existing demo colors: {error}\n")


if __name__ == "__main__":
    main()
