#!/usr/bin/env python3
"""Publish the original photos as color choices on the reviewed fictional clothing offers."""

import argparse
import base64
import json
from pathlib import Path

from catalog_gallery import API_ORIGIN, MEDIA_BASE, MAX_IMAGE_BYTES, checksum, public_bytes, require, stage, verify_assets
from publish_demo_clothing_colors import color_name


CATALOG = Path(__file__).resolve().parent
SHIRT_STALE_SUFFIX = " Choisissez parmi les coloris indigo, sable et corail."
REUSED_COVER_PRODUCTS = {"demo-v1-mode-04", "demo-v1-mode-06", "demo-v1-mode-11"}


def products_from(batch, id_field="productId"):
    data = json.loads((CATALOG / batch / "manifest.json").read_text(encoding="utf-8"))
    rows = data["products"] if "products" in data else data["existing"] + data["new"]
    return {row[id_field]: row for row in rows}


def color_photo(product_id, option_id, digest):
    filename = f"{product_id}-color-{digest}.jpg"
    return {
        "image_id": f"{option_id}-{digest}", "public_url": MEDIA_BASE + filename,
        "storage_key": f"test-catalog/{filename}", "sha256": digest,
    }


def before_state(product_id, earlier, backfill):
    product = earlier.get(product_id) or backfill[product_id]
    group_id = f"sequo-demo-color-v1-{product_id}" if product_id in earlier else f"{product_id}-color"
    choices, photos = [], []
    if product_id in earlier:
        choices.append({"id": f"{group_id}-00", "name": product["originalColor"], "rank": 0, "image": None})
    for position, view in enumerate(product["views"], start=len(choices)):
        option_id = f"{group_id}-{position:02d}" if product_id in earlier else f"{group_id}-{position}"
        photo = color_photo(product_id, option_id, view["sha256"])
        choices.append({"id": option_id, "name": view["color"], "rank": position, "image": photo["image_id"]})
        photos.append(photo)
    return product, group_id, choices, photos


def build_plan(manifest, assets):
    earlier = products_from("2026-12-15-clothing-colors")
    backfill = products_from("2026-12-15-existing-clothing-colors")
    cover_assets = {
        f"{batch}/images/{row['file']}": row["imageSha256"]
        for batch in ("2026-12-08", "2026-12-08-expanded")
        for row in products_from(batch, "id").values()
    }
    require(isinstance(manifest, dict) and set(manifest) == {"products"}, "Expected a products manifest")
    items = manifest["products"]
    require(isinstance(items, list) and len(items) == len(earlier) + len(backfill), "Expected every reviewed clothing offer")
    seen, plan = set(), []
    for item in items:
        require(isinstance(item, dict) and set(item) == {
            "productId", "merchantId", "expectedCoverUrl", "file", "sha256", "originalColor", "action", "optionId",
        }, "Unexpected original color manifest fields")
        product_id = item["productId"]
        require(product_id in (earlier | backfill) and product_id not in seen, f"Unexpected demo product: {product_id}")
        seen.add(product_id)
        old, group_id, choices, photos = before_state(product_id, earlier, backfill)
        require(item["merchantId"] == old["merchantId"] and item["expectedCoverUrl"] == old["expectedCoverUrl"],
                f"Unexpected seller or legacy cover for {product_id}")
        expected_action = "link" if product_id in earlier else "reuse" if product_id in REUSED_COVER_PRODUCTS else "add"
        require(item["action"] == expected_action, f"Unexpected original color action for {product_id}")
        name = color_name(item["originalColor"], product_id)
        option_id = item["optionId"]
        digest = item["sha256"]
        source_files = [path for path, known in cover_assets.items() if known == digest
                        and path.rsplit("/", 1)[-1] == old["expectedCoverUrl"].removeprefix(MEDIA_BASE)]
        require(len(source_files) == 1, f"Original cover differs from published bytes for {product_id}")
        alias = color_photo(product_id, option_id, digest)
        after = [dict(choice) for choice in choices]
        if expected_action == "add":
            require(option_id == f"{group_id}-cover" and all(c["name"].casefold() != name.casefold() for c in choices),
                    f"Expected a distinct original color for {product_id}")
            after.append({"id": option_id, "name": name, "rank": -1, "image": alias["image_id"]})
        else:
            matched = next((choice for choice in after if choice["id"] == option_id), None)
            require(matched is not None and matched["name"] == name, f"Existing original color differs for {product_id}")
            expected_image = alias["image_id"] if expected_action == "reuse" else None
            require(matched["image"] == expected_image, f"Existing original photo differs for {product_id}")
            matched["image"] = alias["image_id"]
        alias["file"] = item["file"] if assets else source_files[0]
        require(expected_action == "reuse" or item["file"] == f"{product_id}-original.jpg", "Unexpected staged filename")
        plan.append({
            **alias, "product_id": product_id, "merchant_id": item["merchantId"],
            "expected_cover": item["expectedCoverUrl"], "group_id": group_id, "option_id": option_id,
            "action": expected_action, "name": name, "before": sorted(choices, key=lambda x: x["id"]),
            "after": sorted(after, key=lambda x: x["id"]), "old_photos": photos,
        })
    return plan


def sql(plan, commit):
    payload = base64.b64encode(json.dumps(plan, ensure_ascii=False).encode()).decode("ascii")
    end = "COMMIT;" if commit else "ROLLBACK;"
    return f"""\\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE reviewed_cover_colors ON COMMIT DROP AS
SELECT * FROM jsonb_to_recordset(convert_from(decode('{payload}', 'base64'), 'UTF8')::jsonb) AS plan(
    product_id text, merchant_id text, expected_cover text, group_id text, option_id text,
    action text, name text, before jsonb, after jsonb, old_photos jsonb,
    image_id text, public_url text, storage_key text
);

DO $preflight$
BEGIN
    PERFORM id FROM merchants WHERE id IN (SELECT merchant_id FROM reviewed_cover_colors) ORDER BY id FOR SHARE;
    PERFORM id FROM users WHERE id IN (SELECT merchant_id || '-owner' FROM reviewed_cover_colors) ORDER BY id FOR SHARE;
    PERFORM id FROM products WHERE id IN (SELECT product_id FROM reviewed_cover_colors) ORDER BY id FOR UPDATE;
    PERFORM id FROM product_customization_groups WHERE product_id IN (SELECT product_id FROM reviewed_cover_colors)
        ORDER BY id FOR UPDATE;
    PERFORM id FROM product_customization_options WHERE group_id IN (SELECT group_id FROM reviewed_cover_colors)
        ORDER BY id FOR UPDATE;
    IF EXISTS (
        SELECT 1 FROM reviewed_cover_colors r
        LEFT JOIN products p ON p.id = r.product_id
        LEFT JOIN merchants m ON m.id = r.merchant_id
        LEFT JOIN users u ON u.id = m.owner_user_id
        LEFT JOIN product_customization_groups g ON g.id = r.group_id
        WHERE p.merchant_id IS DISTINCT FROM r.merchant_id OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.kind IS DISTINCT FROM 'GenericSealedItem' OR p.category IS DISTINCT FROM 'fashion'
           OR p.camera_verified IS DISTINCT FROM false OR p.image_url IS DISTINCT FROM r.expected_cover
           OR m.status IS DISTINCT FROM 'ACTIVE' OR m.owner_user_id IS DISTINCT FROM r.merchant_id || '-owner'
           OR u.email IS NULL OR u.email NOT LIKE '%@demo.invalid'
           OR u.is_active IS DISTINCT FROM true OR u.status IS DISTINCT FROM 'ACTIVE'
           OR g.product_id IS DISTINCT FROM r.product_id OR g.name IS DISTINCT FROM 'Couleur'
           OR g.option_type IS DISTINCT FROM 'COLOR' OR g.min_choices IS DISTINCT FROM 1
           OR g.max_choices IS DISTINCT FROM 1 OR g.active IS DISTINCT FROM true OR g.measure_unit IS NOT NULL
           OR (SELECT count(*) FROM product_customization_groups other
               WHERE other.product_id = r.product_id AND other.option_type = 'COLOR') <> 1
           OR (p.gallery_selection IS NOT NULL AND (
               jsonb_typeof(p.gallery_selection::jsonb -> 'imageIds') IS DISTINCT FROM 'array'
               OR p.gallery_selection::jsonb ->> 'coverId' NOT IN ('primary', 'catalog:' || r.image_id)
               OR p.gallery_selection::jsonb -> 'imageIds' ->> 0 IS DISTINCT FROM p.gallery_selection::jsonb ->> 'coverId'
           ))
    ) THEN
        RAISE EXCEPTION 'A fictional seller, active product, original cover or color group differs from the review';
    END IF;
    IF EXISTS (
        SELECT 1 FROM reviewed_cover_colors r
        CROSS JOIN LATERAL jsonb_to_recordset(r.old_photos) AS old_photo(image_id text, public_url text, storage_key text)
        LEFT JOIN catalog_images i ON i.id = old_photo.image_id
        WHERE i.product_id IS DISTINCT FROM r.product_id OR i.public_url IS DISTINCT FROM old_photo.public_url
           OR i.storage_key IS DISTINCT FROM old_photo.storage_key OR i.source IS DISTINCT FROM 'SequoManaged'
           OR i.moderation_status IS DISTINCT FROM 'Approved'
    ) OR EXISTS (
        SELECT 1 FROM reviewed_cover_colors r JOIN catalog_images i
            ON (i.id = r.image_id OR i.public_url = r.public_url OR i.storage_key = r.storage_key)
        WHERE i.id IS DISTINCT FROM r.image_id OR i.product_id IS DISTINCT FROM r.product_id
           OR i.public_url IS DISTINCT FROM r.public_url OR i.storage_key IS DISTINCT FROM r.storage_key
           OR i.source IS DISTINCT FROM 'SequoManaged' OR i.moderation_status IS DISTINCT FROM 'Approved'
    ) THEN
        RAISE EXCEPTION 'An original-color image conflicts with existing catalog media';
    END IF;
END
$preflight$;

CREATE TEMP VIEW reviewed_cover_state AS
SELECT r.*, p.version, p.gallery_selection::jsonb AS gallery, p.detail,
       COALESCE(p.gallery_selection::jsonb -> 'imageIds', jsonb_build_array('primary') || COALESCE((
           SELECT jsonb_agg('catalog:' || distinct_image.id ORDER BY distinct_image.created_at, distinct_image.id)
           FROM (
               SELECT DISTINCT ON (i.public_url) i.id, i.created_at
               FROM catalog_images i WHERE i.product_id = r.product_id AND i.public_url <> p.image_url
                 AND i.moderation_status = 'Approved'
                 AND i.public_url ~ '^https://api[.]sequoservice[.]com/test-catalog/[A-Za-z0-9][A-Za-z0-9_.-]{{0,195}}[.](jpg|jpeg|png|webp)$'
               ORDER BY i.public_url, i.created_at, i.id
           ) distinct_image
       ), '[]'::jsonb)) AS visible_ids,
       (SELECT jsonb_agg(jsonb_build_object('id', o.id, 'name', o.name, 'rank', o.sort_order,
                                            'image', o.catalog_image_id) ORDER BY o.id)
        FROM product_customization_options o WHERE o.group_id = r.group_id) AS actual_options,
       EXISTS (SELECT 1 FROM catalog_images i WHERE i.id = r.image_id) AS has_alias,
       NOT EXISTS (SELECT 1 FROM product_customization_options o WHERE o.group_id = r.group_id
                   AND (o.active IS DISTINCT FROM true OR o.price_delta_cfa IS DISTINCT FROM 0 OR o.measure_amount IS NOT NULL))
           AS valid_option_terms
FROM reviewed_cover_colors r JOIN products p ON p.id = r.product_id;

CREATE TEMP TABLE reviewed_original_changes ON COMMIT DROP AS
SELECT state.product_id, state.action, state.version,
       jsonb_build_object('coverId', 'catalog:' || state.image_id, 'imageIds', jsonb_build_array('catalog:' || state.image_id)
           || COALESCE((SELECT jsonb_agg(id ORDER BY ordinal) FROM jsonb_array_elements_text(state.visible_ids)
                        WITH ORDINALITY AS items(id, ordinal) WHERE id <> 'primary' AND id <> 'catalog:' || state.image_id), '[]'::jsonb))
            AS new_gallery,
       CASE WHEN state.product_id = 'demo-v1-mode-01' AND right(state.detail, length('{SHIRT_STALE_SUFFIX}')) = '{SHIRT_STALE_SUFFIX}'
            THEN left(state.detail, -length('{SHIRT_STALE_SUFFIX}')) ELSE state.detail END AS new_detail
FROM reviewed_cover_state state WHERE state.visible_ids ->> 0 = 'primary';

DO $verify_before$
BEGIN
    IF EXISTS (
        SELECT 1 FROM reviewed_cover_state s LEFT JOIN reviewed_original_changes c ON c.product_id = s.product_id
        WHERE NOT s.valid_option_terms
           OR EXISTS (SELECT 1 FROM jsonb_to_recordset(s.old_photos) AS photo(image_id text)
                      WHERE NOT (s.visible_ids ? ('catalog:' || photo.image_id)))
           OR (c.product_id IS NOT NULL AND (s.actual_options IS DISTINCT FROM s.before OR s.has_alias <> (s.action = 'reuse')))
           OR (c.product_id IS NULL AND (s.actual_options IS DISTINCT FROM s.after OR NOT s.has_alias
                                         OR s.visible_ids ->> 0 IS DISTINCT FROM 'catalog:' || s.image_id
                                         OR s.visible_ids ? 'primary'))
    ) OR (EXISTS (SELECT 1 FROM reviewed_original_changes)
           AND (SELECT count(*) FROM reviewed_original_changes) <> (SELECT count(*) FROM reviewed_cover_colors)) THEN
        RAISE EXCEPTION 'A reviewed color, price, photo or prior publication differs from the expected state';
    END IF;
END
$verify_before$;

INSERT INTO catalog_images (id, product_id, storage_key, public_url, source, moderation_status)
SELECT r.image_id, r.product_id, r.storage_key, r.public_url, 'SequoManaged', 'Approved'
FROM reviewed_cover_colors r JOIN reviewed_original_changes c USING (product_id) WHERE r.action <> 'reuse';

INSERT INTO product_customization_options (id, group_id, name, sort_order, price_delta_cfa, active, catalog_image_id)
SELECT r.option_id, r.group_id, r.name, -1, 0, true, r.image_id
FROM reviewed_cover_colors r JOIN reviewed_original_changes c USING (product_id) WHERE r.action = 'add';

UPDATE product_customization_options option SET catalog_image_id = r.image_id
FROM reviewed_cover_colors r JOIN reviewed_original_changes c USING (product_id)
WHERE r.action = 'link' AND option.id = r.option_id;

UPDATE products p SET version = p.version + 1, updated_at = current_timestamp,
    gallery_selection = c.new_gallery::text, detail = c.new_detail
FROM reviewed_original_changes c WHERE p.id = c.product_id;

DO $verify_after$
BEGIN
    IF EXISTS (
        SELECT 1 FROM reviewed_cover_state s LEFT JOIN reviewed_original_changes c ON c.product_id = s.product_id
        WHERE s.actual_options IS DISTINCT FROM s.after OR NOT s.has_alias OR NOT s.valid_option_terms
           OR s.visible_ids ->> 0 IS DISTINCT FROM 'catalog:' || s.image_id OR s.visible_ids ? 'primary'
           OR (c.product_id IS NOT NULL AND (s.gallery IS DISTINCT FROM c.new_gallery OR s.version <> c.version + 1
                                             OR s.detail IS DISTINCT FROM c.new_detail))
    ) THEN
        RAISE EXCEPTION 'Saved photos, color choices or product revisions differ from the review';
    END IF;
END
$verify_after$;

SELECT (SELECT count(*) FROM reviewed_cover_colors), count(*), count(*) FILTER (WHERE action = 'add'),
       count(*) FILTER (WHERE action = 'link'), count(*) FILTER (WHERE action <> 'reuse')
FROM reviewed_original_changes;
DROP VIEW reviewed_cover_state;
{end}
"""


def verify_catalog(plan):
    for item in plan:
        product_id = item["product_id"]
        url = f"{API_ORIGIN}/api/catalog/products/{product_id}"
        product = json.loads(public_bytes(url, "application/json", 512 * 1024))
        groups = json.loads(public_bytes(url + "/customizations", "application/json", 512 * 1024))
        color = next((group for group in groups if group["id"] == item["group_id"]), {})
        expected = {choice["id"]: choice for choice in item["after"]}
        actual = {choice["id"]: choice for choice in color.get("options", [])}
        links = {photo["image_id"]: photo["public_url"] for photo in [*item["old_photos"], item]}
        require(product.get("merchantId") == item["merchant_id"] and product.get("imageUrl") == item["public_url"]
                and product.get("imageUrls", [])[:1] == [item["public_url"]]
                and item["expected_cover"] not in product["imageUrls"], f"Public gallery differs for {product_id}")
        require(color in product.get("customizations", []) and actual.keys() == expected.keys()
                and all(o["imageUrl"] == links[expected[option_id]["image"]] and o["name"] == expected[option_id]["name"]
                        and o["active"] and o["priceDeltaCfa"] == 0 for option_id, o in actual.items()),
                f"Public color choices differ for {product_id}")
        require(product_id != "demo-v1-mode-01" or not (product.get("detail") or "").endswith(SHIRT_STALE_SUFFIX),
                "T-shirt description still lists the old colors")
    print(f"Verified original cover photos and all color choices on {len(plan)} live clothing offers")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--assets", type=Path, help="Use staged originals instead of the earlier committed cover files")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--stage", type=Path, help="Stage new content-addressed JPEGs")
    action.add_argument("--sql", action="store_true", help="Print guarded SQL, rolling back by default")
    action.add_argument("--verify-assets", action="store_true", help="Verify each public original and its alias byte for byte")
    action.add_argument("--verify-public", action="store_true", help="Verify each public original, alias and option association")
    parser.add_argument("--commit", action="store_true", help="Commit after a checked dry run")
    args = parser.parse_args()
    if args.commit and not args.sql:
        parser.error("--commit requires --sql")
    try:
        plan = build_plan(json.loads(args.manifest.read_text(encoding="utf-8")), args.assets)
        if args.stage:
            stage([item for item in plan if item["action"] != "reuse"], args.assets or CATALOG, args.stage)
        elif args.sql:
            print(sql(plan, args.commit))
        elif args.verify_assets or args.verify_public:
            for item in plan:
                original = public_bytes(item["expected_cover"], "image/jpeg", MAX_IMAGE_BYTES)
                require(checksum(original) == item["sha256"], f"Legacy cover bytes differ for {item['product_id']}")
            verify_assets(plan)
            print(f"Verified {len(plan)} public originals and their exact cover aliases")
            if args.verify_public:
                verify_catalog(plan)
        else:
            print(json.dumps(plan, indent=2, ensure_ascii=False))
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.exit(1, f"Original demo colors: {error}\n")


if __name__ == "__main__":
    main()
