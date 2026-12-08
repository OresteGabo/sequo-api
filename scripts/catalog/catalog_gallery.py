#!/usr/bin/env python3
"""Stage and verify approved supplementary photos for named synthetic SEQUO products."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
from tempfile import NamedTemporaryFile
from urllib.request import Request, urlopen


API_ORIGIN = "https://api.sequoservice.com"
MEDIA_BASE = f"{API_ORIGIN}/test-catalog/"
SHOPS = frozenset({
    "bistro", "saveurs", "grains", "marche", "boissons", "mode",
    "petits", "pas", "tech", "maison", "tissus", "essentiels",
})
PRODUCT_ID = re.compile(r"demo-v1-([a-z]+)-([0-9]{2})")
IMAGE_FILE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,195}\.(?:jpg|jpeg|png|webp)")
SHA256 = re.compile(r"[0-9a-f]{64}")
MAX_IMAGE_BYTES = 8 * 1024 * 1024


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def checksum(data):
    return hashlib.sha256(data).hexdigest()


def image_filename(name):
    return isinstance(name, str) and IMAGE_FILE.fullmatch(name) is not None and ".." not in name


def verified_image(path, sha256):
    require(path.is_file() and not path.is_symlink(), f"Missing or nonregular JPEG: {path.name}")
    require(0 < path.stat().st_size <= MAX_IMAGE_BYTES, f"JPEG exceeds size limit: {path.name}")
    content = path.read_bytes()
    require(content.startswith(b"\xff\xd8\xff") and content.endswith(b"\xff\xd9"), f"Invalid JPEG: {path.name}")
    require(checksum(content) == sha256, f"SHA-256 mismatch: {path.name}")
    return content


def build_plan(manifest, assets):
    require(isinstance(manifest, dict) and set(manifest) == {"products"}, "Manifest requires a products list")
    products = manifest["products"]
    require(isinstance(products, list) and 1 <= len(products) <= 144, "Manifest requires 1–144 explicit demo products")
    seen_products = set()
    for product in products:
        require(isinstance(product, dict) and set(product) == {"productId", "merchantId", "expectedCoverUrl", "views"},
                "A product requires productId, merchantId, expectedCoverUrl and views")
        identifier = product["productId"]
        match = PRODUCT_ID.fullmatch(identifier) if isinstance(identifier, str) else None
        require(match is not None and match[1] in SHOPS and match[2] != "00",
                f"Product is outside the synthetic catalogue: {identifier}")
        require(identifier not in seen_products, f"Duplicate product: {identifier}")
        seen_products.add(identifier)
        merchant_id = f"demo-v1-shop-{match[1]}"
        require(product["merchantId"] == merchant_id, f"Unexpected merchant: {identifier}")
        cover = product["expectedCoverUrl"]
        require(isinstance(cover, str) and cover.startswith(MEDIA_BASE) and image_filename(cover.removeprefix(MEDIA_BASE)),
                f"Expected cover must be an existing first-party catalogue image: {identifier}")
        require(isinstance(product["views"], list) and 1 <= len(product["views"]) <= 8,
                f"Expected 1–8 supplementary views: {identifier}")
        hashes = set()
        for position, view in enumerate(product["views"], start=1):
            require(isinstance(view, dict) and set(view) == {"file", "sha256"},
                    f"A view requires file and sha256: {identifier}")
            name, digest = view["file"], view["sha256"]
            require(image_filename(name) and name.endswith((".jpg", ".jpeg")), f"Expected a local JPEG basename: {identifier}")
            require(isinstance(digest, str) and SHA256.fullmatch(digest) is not None, f"Invalid SHA-256: {identifier}")
            require(digest not in hashes, f"Duplicate view: {identifier}")
            hashes.add(digest)
            verified_image(assets / name, digest)
            public_name = f"{identifier}-view-{digest}.jpg"
            public_url = MEDIA_BASE + public_name
            require(public_url != cover, f"A supplementary view cannot be the existing cover: {identifier}")
            yield {
                "id": f"sequo-demo-view-v1-{identifier}-{position:02d}-{digest}",
                "product_id": identifier,
                "merchant_id": merchant_id,
                "expected_cover": cover,
                "position": position,
                "storage_key": f"test-catalog/{public_name}",
                "public_url": public_url,
                "file": name,
                "sha256": digest,
            }


def stage(plan, assets, destination):
    destination.mkdir(parents=True, exist_ok=True)
    for view in plan:
        digest = view["sha256"]
        path = destination / view["public_url"].removeprefix(MEDIA_BASE)
        if not path.exists():
            content = verified_image(assets / view["file"], digest)
            with NamedTemporaryFile(dir=destination, prefix=".sequo-catalog-", delete=False) as temporary:
                temporary.write(content)
            temp_path = Path(temporary.name)
            try:
                temp_path.chmod(0o644)
                try:
                    os.link(temp_path, path)
                except FileExistsError:
                    pass
            finally:
                temp_path.unlink()
        verified_image(path, digest)
    print(f"Verified {len(plan)} immutable JPEG files in {destination}")


def sql(plan, commit):
    rows = json.dumps(plan, ensure_ascii=True, separators=(",", ":"))
    transaction_end = "COMMIT;" if commit else "ROLLBACK;"
    return f"""\\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE requested_gallery ON COMMIT DROP AS
SELECT id, product_id, merchant_id, expected_cover, position, storage_key, public_url
FROM jsonb_to_recordset($sequo_gallery${rows}$sequo_gallery$::jsonb) AS view(
    id text, product_id text, merchant_id text, expected_cover text, position integer, storage_key text, public_url text
);

DO $verify$
BEGIN
    PERFORM products.id FROM products
    WHERE id IN (SELECT product_id FROM requested_gallery)
    ORDER BY id FOR UPDATE;

    IF EXISTS (
        SELECT 1 FROM requested_gallery r
        LEFT JOIN products p ON p.id = r.product_id
        LEFT JOIN merchants m ON m.id = r.merchant_id
        WHERE p.merchant_id IS DISTINCT FROM r.merchant_id
           OR p.status IS DISTINCT FROM 'ACTIVE'
           OR p.kind IS DISTINCT FROM 'GenericSealedItem'
           OR p.image_url IS DISTINCT FROM r.expected_cover
           OR m.status IS DISTINCT FROM 'ACTIVE'
           OR m.owner_user_id IS DISTINCT FROM r.merchant_id || '-owner'
    ) THEN
        RAISE EXCEPTION 'A product, synthetic storefront or cover differs from the reviewed manifest';
    END IF;

    IF EXISTS (
        SELECT 1 FROM requested_gallery r
        JOIN catalog_images i ON i.id = r.id OR i.storage_key = r.storage_key OR i.public_url = r.public_url
        WHERE i.product_id IS DISTINCT FROM r.product_id
           OR i.storage_key IS DISTINCT FROM r.storage_key
           OR i.public_url IS DISTINCT FROM r.public_url
           OR i.source IS DISTINCT FROM 'SequoManaged'
           OR i.moderation_status IS DISTINCT FROM 'Approved'
    ) THEN
        RAISE EXCEPTION 'A requested image conflicts with existing media; existing media was preserved';
    END IF;
END
$verify$;

INSERT INTO catalog_images (id, product_id, storage_key, public_url, source, moderation_status)
SELECT r.id, r.product_id, r.storage_key, r.public_url, 'SequoManaged', 'Approved'
FROM requested_gallery r
WHERE NOT EXISTS (
    SELECT 1 FROM catalog_images i WHERE i.product_id = r.product_id AND i.public_url = r.public_url
)
ORDER BY r.product_id, r.position;

DO $check$
BEGIN
    IF EXISTS (
        SELECT 1 FROM requested_gallery r
        WHERE NOT EXISTS (
            SELECT 1 FROM catalog_images i
            WHERE i.product_id = r.product_id AND i.storage_key = r.storage_key AND i.public_url = r.public_url
              AND i.source = 'SequoManaged' AND i.moderation_status = 'Approved'
        )
    ) THEN
        RAISE EXCEPTION 'Not all requested catalogue views were saved';
    END IF;
END
$check$;

SELECT count(*) AS verified_images FROM requested_gallery;

{transaction_end}
"""


def public_bytes(url, content_type, limit):
    request = Request(url, headers={"Accept": content_type})
    with urlopen(request, timeout=15) as response:
        require(response.geturl() == url and response.headers.get_content_type() == content_type,
                f"Unexpected public response: {url}")
        body = response.read(limit + 1)
    require(len(body) <= limit, f"Public response exceeds size limit: {url}")
    return body


def verify_assets(plan):
    for view in plan:
        url = view["public_url"]
        require(checksum(public_bytes(url, "image/jpeg", MAX_IMAGE_BYTES)) == view["sha256"],
                f"Public JPEG differs from staged bytes: {url}")


def verify_catalogue(plan):
    payload = json.loads(public_bytes(f"{API_ORIGIN}/api/catalog/home", "application/json", 8 * 1024 * 1024))
    offers = {item["id"]: item for item in payload["products"]}
    view_positions = {}
    for view in plan:
        product_id = view["product_id"]
        actual = offers.get(product_id, {})
        urls = actual.get("imageUrls", [])
        require(actual.get("merchantId") == view["merchant_id"] and actual.get("imageUrl") == view["expected_cover"],
                f"Public catalogue does not match the reviewed seller or cover: {product_id}")
        require(isinstance(urls, list) and urls[:1] == [view["expected_cover"]] and view["public_url"] in urls[1:],
                f"Public catalogue does not expose the supplementary view: {product_id}")
        view_positions.setdefault(product_id, []).append(urls.index(view["public_url"]))
    for product_id, positions in view_positions.items():
        require(positions == sorted(positions), f"Public catalogue returned the requested views out of order: {product_id}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--assets", type=Path, help="Local JPEG directory (default: images next to the manifest)")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--stage", type=Path, help="Add verified content-addressed JPEGs to the supplied directory")
    action.add_argument("--sql", action="store_true", help="Print guarded PostgreSQL SQL, rolling back by default")
    action.add_argument("--verify-assets", action="store_true", help="Read back JPEGs through the existing public Caddy path")
    action.add_argument("--verify-public", action="store_true", help="Read back public JPEGs and catalogue DTOs")
    parser.add_argument("--commit", action="store_true", help="End the emitted SQL with COMMIT; use only after staging and a rollback run")
    args = parser.parse_args()
    if args.commit and not args.sql:
        parser.error("--commit requires --sql")

    assets = args.assets or args.manifest.parent / "images"
    try:
        plan = list(build_plan(json.loads(args.manifest.read_text(encoding="utf-8")), assets))
        if args.stage:
            stage(plan, assets, args.stage)
        elif args.sql:
            print(sql(plan, args.commit))
        elif args.verify_assets or args.verify_public:
            verify_assets(plan)
            if args.verify_public:
                verify_catalogue(plan)
            print(f"Verified {len(plan)} public JPEGs" + (" and catalogue records" if args.verify_public else ""))
        else:
            print(json.dumps(plan, indent=2))
    except (OSError, ValueError, KeyError) as error:
        parser.exit(1, f"Catalogue gallery: {error}\n")


if __name__ == "__main__":
    main()
