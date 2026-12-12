#!/usr/bin/env python3
"""Build the reviewed 120-offer V73 catalogue expansion without opening a DB connection."""

import argparse
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
import json
from pathlib import Path
import re
import runpy
import unicodedata


EXISTING_KEYS = {"food", "grocery", "fashion", "electronics", "pharmacy", "home"}
NEW_TITLES = {"accessories": "Accessoires", "footwear": "Shoes"}
NEW_KEYS = set(NEW_TITLES)
EXPECTED = {
    "marche": {"grocery": 12},
    "tech": {"electronics": 12, "accessories": 12},
    "mode": {"fashion": 12},
    "petits": {"fashion": 12},
    "pas": {"footwear": 12},
    "essentiels": {"accessories": 24},
    "maison": {"pharmacy": 24},
}
OPTION_TYPES = {"PREPARATION", "SIZE", "COLOR", "MEASURE", "OTHER"}
UNITS = {"KG", "G", "L", "ML", "M", "CM", "UNIT"}
KEY_PATTERN = re.compile(r"[a-z0-9][a-z0-9-]{0,40}")
MEASURE = re.compile(r"[0-9]{1,4}(?:\.[0-9]{1,3})?")
PROHIBITED_CARE = re.compile(
    r"\b(?:medicaments?|comprim(?:e|es)|gelules?|capsules?|antibiotiques?|"
    r"paracetamol|ibuprofene|aspirine|vaccins?|suppositoires?|antiseptiques?|"
    r"anti-inflammatoires?|ordonnances?|a\s+avaler|voie\s+orale|a\s+ingerer|"
    r"medical(?:e|es)?|medicamenteu(?:x|se)|cliniquement|therapeutiques?|"
    r"traitement|guerit|soigne|spf(?:\s*\d+)?|fps(?:\s*\d+)?|"
    r"ecran\s+solaire|protection\s+(?:solaire|uv)|aerosols?)\b"
)
MAX_CFA = 2_147_483_647
PREVIOUS_PATH = Path(__file__).resolve().parents[1] / "2026-12-08" / "make_import.py"


def load_import_helpers():
    adjacent = Path(__file__).with_name("make_import.py")
    for path in (adjacent, Path.cwd() / PREVIOUS_PATH):
        if path.is_file():
            previous = runpy.run_path(str(path))
            return tuple(previous[name] for name in ("require", "text", "integer", "asset_url", "normalized_name", "recordset"))
    raise SystemExit(f"Run from the API repository or place this script beside make_import.py ({PREVIOUS_PATH}).")


require, text, integer, asset_url, normalized_name, recordset = load_import_helpers()


def key(value, field):
    require(isinstance(value, str) and KEY_PATTERN.fullmatch(value) is not None, f"Invalid {field}")
    return value


def boolean(value, field):
    require(type(value) is bool, f"Invalid {field}")
    return value


def normalized_label(value):
    return "".join(char for char in unicodedata.normalize("NFKD", value.casefold()) if not unicodedata.combining(char))


def ensure_care_copy(value, product_id):
    require(PROHIBITED_CARE.search(normalized_label(value)) is None, f"Unapproved cosmetic wording for {product_id}: {value}")


def options_for(source, product_id, category, price):
    group_rows = []
    option_rows = []
    group_keys = set()
    group_orders = set()
    active_measure_count = 0
    max_measured_price = price
    max_supplements = 0
    require(isinstance(source, list) and len(source) <= 20, f"Invalid groups for {product_id}")
    for group in source:
        prefix = f"{product_id}-{key(group['key'], 'group key')}"
        require(prefix not in group_keys, f"Duplicate choice group {prefix}")
        group_keys.add(prefix)
        name = text(group["name"], 120, f"group name for {prefix}")
        kind = group["type"]
        require(kind in OPTION_TYPES, f"Invalid option type for {prefix}")
        unit = group.get("unit")
        require((kind == "MEASURE" and unit in UNITS) or (kind != "MEASURE" and unit is None), f"Invalid unit for {prefix}")
        active = boolean(group.get("active", True), 'group active flag')
        if kind == "MEASURE" and active:
            active_measure_count += 1
            require(active_measure_count == 1, f"Multiple active measurement groups for {product_id}")
        items = group["options"]
        require(isinstance(items, list) and 1 <= len(items) <= 50, f"Invalid option count for {prefix}")
        minimum = integer(group["minChoices"], 0, len(items), f"minimum choices for {prefix}")
        maximum = integer(group["maxChoices"], max(1, minimum), len(items), f"maximum choices for {prefix}")
        if kind in {"SIZE", "COLOR", "MEASURE"}:
            require(minimum == maximum == 1, f"Exactly one choice is required for {prefix}")
        sort = integer(group["sortOrder"], 0, MAX_CFA, f"group sort order for {prefix}")
        require(sort not in group_orders, f"Duplicate choice group sort order for {product_id}")
        group_orders.add(sort)
        group_rows.append(dict(id=prefix, product_id=product_id, name=name, option_type=kind, measure_unit=unit,
                               min_choices=minimum, max_choices=maximum, sort_order=sort, active=active))
        item_keys = set()
        item_names = set()
        item_orders = set()
        active_deltas = []
        active_amounts = []
        if category == "pharmacy":
            ensure_care_copy(name, product_id)
        for item in items:
            option_id = f"{prefix}-{key(item['key'], 'option key')}"
            label = text(item["name"], 140, f"option name for {option_id}")
            sort = integer(item["sortOrder"], 0, MAX_CFA, f"option sort order for {option_id}")
            folded = normalized_label(label)
            require(option_id not in item_keys and folded not in item_names and sort not in item_orders,
                    f"Duplicate option key, name, or sort order in {prefix}")
            item_keys.add(option_id)
            item_names.add(folded)
            item_orders.add(sort)
            delta = integer(item["priceDeltaCfa"], 0, MAX_CFA, f"option amount for {option_id}")
            available = boolean(item["active"], f"option availability for {option_id}")
            raw_amount = item.get("measureAmount")
            amount = None
            if kind == "MEASURE":
                require(delta == 0, f"Measured prices must derive from base unit price for {option_id}")
                require(type(raw_amount) in (str, int, float) and MEASURE.fullmatch(str(raw_amount)) is not None,
                        f"Invalid amount for {option_id}")
                measure = Decimal(str(raw_amount))
                require(Decimal(0) < measure <= Decimal(1000), f"Out-of-range amount for {option_id}")
                amount = str(measure)
                total = int((price * measure).quantize(Decimal(1), rounding=ROUND_HALF_UP))
                require(0 < total <= MAX_CFA, f"Resulting measured price is invalid for {option_id}")
                if available:
                    active_amounts.append(total)
            else:
                require(raw_amount is None, f"A non-measured choice cannot specify an amount for {option_id}")
            if available:
                active_deltas.append(delta)
            if category == "pharmacy":
                ensure_care_copy(label, product_id)
            option_rows.append(dict(id=option_id, group_id=prefix, name=label, price_delta_cfa=delta,
                                    sort_order=sort, active=available, measure_amount=amount))
        if active:
            require(len(active_deltas) >= max(1, minimum), f"Not enough selectable choices for {prefix}")
            max_supplements += sum(sorted(active_deltas, reverse=True)[:maximum])
            if kind == "MEASURE":
                max_measured_price = max(active_amounts)
    require(max_measured_price + max_supplements <= MAX_CFA, f"Option price exceeds the CFA integer range for {product_id}")
    return group_rows, option_rows


def build_rows(manifest):
    require(isinstance(manifest, dict), "Manifest must be an object")
    categories = []
    category_keys = set()
    category_orders = set()
    for item in manifest["categories"]:
        slug = key(item["key"], "category key")
        require(slug in NEW_KEYS and slug not in category_keys, f"Unexpected or duplicate category {slug}")
        title = text(item["title"], 120, f"title for {slug}")
        require(title == NEW_TITLES[slug], f"Unexpected title for {slug}")
        support = text(item["supportLabel"], 160, f"support label for {slug}")
        accent = item["accentHex"]
        require(isinstance(accent, str) and re.fullmatch(r"#[0-9A-Fa-f]{6}", accent) is not None, f"Invalid color for {slug}")
        sort = integer(item["sortOrder"], 0, MAX_CFA, f"category sort order for {slug}")
        require(sort not in category_orders, f"Duplicate category sort order for {slug}")
        category_keys.add(slug)
        category_orders.add(sort)
        categories.append(dict(key=slug, title=title, support_label=support, accent_hex=accent, sort_order=sort))
    require(category_keys == NEW_KEYS, "Exactly accessories and footwear must be added")

    expected_ids = {f"demo-v1-{shop}-{number:02d}": shop for shop, counts in EXPECTED.items()
                    for number in range(13, 13 + sum(counts.values()))}
    seen_ids = set()
    seen_files = set()
    seen_product_orders = set()
    seen_names = set()
    counts = Counter()
    products = []
    groups = []
    options = []
    for item in manifest["products"]:
        identifier = item["id"]
        require(identifier in expected_ids and identifier not in seen_ids, f"Unexpected or duplicate product {identifier}")
        seen_ids.add(identifier)
        shop = expected_ids[identifier]
        merchant_id = f"demo-v1-shop-{shop}"
        require(item["merchantId"] == merchant_id, f"Unexpected seller for {identifier}")
        category = item["category"]
        require(category in EXPECTED[shop], f"Unexpected category for {identifier}")
        counts[shop, category] += 1
        subcategory = text(item["subcategory"], 128, f"subcategory for {identifier}")
        name = normalized_name(item["name"], True)
        name_key = (merchant_id, normalized_label(name))
        require(name_key not in seen_names, f"Duplicate product name inside {merchant_id}")
        seen_names.add(name_key)
        if category == "pharmacy":
            ensure_care_copy(name, identifier)
            ensure_care_copy(subcategory, identifier)
        price = integer(item["price"], 1, MAX_CFA, f"price for {identifier}")
        sort = integer(item["sortOrder"], 0, MAX_CFA, f"sort order for {identifier}")
        require(sort not in seen_product_orders, f"Duplicate new sort order for {identifier}")
        seen_product_orders.add(sort)
        url = asset_url(item["file"])
        require(url.casefold() not in seen_files, f"Duplicate image filename for {identifier}")
        seen_files.add(url.casefold())
        product_groups, product_options = options_for(item.get("groups", []), identifier, category, price)
        groups.extend(product_groups)
        options.extend(product_options)
        products.append(dict(id=identifier, merchant_id=merchant_id, name=name, category=category, subcategory=subcategory,
                             price=price, sort_order=sort, image_url=url, template_id=f"demo-v1-{shop}-01"))
    require(seen_ids == set(expected_ids), "Expected 120 exact sequential fixture IDs across the seven reviewed shops")
    require(counts == Counter({(shop, category): count for shop, distribution in EXPECTED.items() for category, count in distribution.items()}),
            "Product categories do not match the reviewed per-shop distribution")
    return categories, products, groups, options


def generate_sql(manifest):
    categories, products, groups, options = build_rows(manifest)
    return f"""-- V73 catalogue expansion. The caller must wrap the statements in a transaction.
CREATE TEMP TABLE sequo_expansion_categories ON COMMIT DROP AS
{recordset(categories, 'key text, title text, support_label text, accent_hex text, sort_order integer')};
CREATE TEMP TABLE sequo_expansion_products ON COMMIT DROP AS
{recordset(products, 'id text, merchant_id text, name text, category text, subcategory text, price integer, sort_order integer, image_url text, template_id text')};
CREATE TEMP TABLE sequo_expansion_groups ON COMMIT DROP AS
{recordset(groups, 'id text, product_id text, name text, option_type text, measure_unit text, min_choices integer, max_choices integer, sort_order integer, active boolean')};
CREATE TEMP TABLE sequo_expansion_options ON COMMIT DROP AS
{recordset(options, 'id text, group_id text, name text, price_delta_cfa integer, sort_order integer, active boolean, measure_amount numeric')};

DO $preflight$
BEGIN
    IF (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '73' THEN
        RAISE EXCEPTION 'This catalogue transaction requires schema V73';
    END IF;
    PERFORM provider_id FROM payment_provider_configurations ORDER BY provider_id FOR SHARE;
    IF EXISTS (SELECT 1 FROM payment_provider_configurations WHERE readiness = 'LIVE_READY' AND customer_checkout_enabled) THEN
        RAISE EXCEPTION 'A provider is configured to collect live payments';
    END IF;

    -- Keep review rows stable while verifying the exact existing demo actors.
    PERFORM m.id FROM merchants m
    WHERE m.id IN (SELECT merchant_id FROM sequo_expansion_products)
    ORDER BY m.id FOR UPDATE;
    PERFORM p.id FROM products p
    WHERE p.id IN (SELECT template_id FROM sequo_expansion_products)
    ORDER BY p.id FOR SHARE;
    PERFORM c.category_key FROM catalog_categories c WHERE c.category_key = 'pharmacy' FOR UPDATE;
    PERFORM c.category_key FROM catalog_categories c WHERE c.category_key <> 'pharmacy' ORDER BY c.category_key FOR SHARE;
    IF NOT EXISTS (SELECT 1 FROM catalog_categories WHERE category_key = 'pharmacy' AND title = 'Pharmacy' AND active)
       OR EXISTS (SELECT 1 FROM catalog_categories WHERE category_key <> 'pharmacy' AND lower(title) = 'care & health') THEN
        RAISE EXCEPTION 'The reviewed pharmacy category title baseline has changed';
    END IF;
    IF (SELECT count(*) FROM catalog_categories WHERE active AND category_key IN ('food','grocery','fashion','electronics','pharmacy','home')) <> 6 THEN
        RAISE EXCEPTION 'One or more existing categories are unavailable';
    END IF;
    IF EXISTS (
        SELECT 1 FROM catalog_categories c JOIN sequo_expansion_categories e
          ON c.category_key = e.key OR c.sort_order = e.sort_order OR lower(c.title) = lower(e.title)
    ) THEN
        RAISE EXCEPTION 'A new category key, title or ordering slot is already occupied';
    END IF;
    IF EXISTS (
        SELECT 1 FROM sequo_expansion_products p LEFT JOIN merchants m ON m.id = p.merchant_id
        LEFT JOIN merchant_storefronts s ON s.merchant_id = m.id
        LEFT JOIN products t ON t.id = p.template_id
        WHERE m.id IS NULL OR m.status IS DISTINCT FROM 'ACTIVE' OR s.active IS DISTINCT FROM TRUE
           OR m.owner_user_id IS DISTINCT FROM (m.id || '-owner')
           OR t.merchant_id IS DISTINCT FROM m.id OR t.status IS DISTINCT FROM 'ACTIVE'
           OR t.kind IS DISTINCT FROM 'GenericSealedItem'
           OR NOT EXISTS (
               SELECT 1 FROM merchant_memberships mm JOIN users u ON u.id = mm.user_id
               WHERE mm.merchant_id = m.id AND mm.user_id = m.owner_user_id AND mm.active
                 AND mm.role_code = 'MERCHANT_OWNER' AND u.is_active AND u.status = 'ACTIVE'
           )
    ) THEN
        RAISE EXCEPTION 'An existing fixture shop, owner or representative offer is outside the expected scope';
    END IF;
    IF EXISTS (
        SELECT 1 FROM products p JOIN sequo_expansion_products e ON p.id = e.id OR lower(p.image_url) = lower(e.image_url)
        OR (p.merchant_id = e.merchant_id AND (p.sort_order = e.sort_order
            OR lower(regexp_replace(p.name, '^\\[TEST\\] ', '')) = lower(e.name)))
    ) OR EXISTS (
        SELECT 1 FROM product_customization_groups g JOIN sequo_expansion_groups e ON g.id = e.id
    ) OR EXISTS (
        SELECT 1 FROM product_customization_options o JOIN sequo_expansion_options e ON o.id = e.id
    ) THEN
        RAISE EXCEPTION 'An expected new image, product or choice conflicts with an existing row';
    END IF;
END;
$preflight$;

UPDATE catalog_categories SET title = 'Care & health' WHERE category_key = 'pharmacy' AND title = 'Pharmacy';

INSERT INTO catalog_categories (category_key, title, support_label, accent_hex, sort_order, active)
SELECT key, title, support_label, accent_hex, sort_order, TRUE FROM sequo_expansion_categories ORDER BY sort_order;

INSERT INTO products (
    id, merchant_id, name, kind, status, category, subcategory, detail, base_price_cfa,
    camera_verified, captured_at_label, sort_order, photo_required, image_url, product_reference_id
)
SELECT p.id, p.merchant_id, '[TEST] ' || p.name, 'GenericSealedItem', 'ACTIVE', p.category, p.subcategory,
       'Produit fictif de démonstration. Visuel d’illustration. Aucun achat réel.', p.price,
       FALSE, NULL, p.sort_order, FALSE, p.image_url,
       (SELECT CASE WHEN count(*) = 1 THEN min(r.id) END
        FROM catalog_product_references r
        WHERE r.canonical_reference_id IS NULL AND r.category = p.category
          AND EXISTS (SELECT 1 FROM unnest(string_to_array(r.name || '|' || r.aliases, '|')) a
                      WHERE lower(btrim(a)) = lower(p.name)))
FROM sequo_expansion_products p ORDER BY p.id;

INSERT INTO product_customization_groups (
    id, product_id, name, min_choices, max_choices, sort_order, active, option_type, measure_unit
)
SELECT id, product_id, name, min_choices, max_choices, sort_order, active, option_type, measure_unit
FROM sequo_expansion_groups ORDER BY id;

INSERT INTO product_customization_options (id, group_id, name, price_delta_cfa, sort_order, active, measure_amount)
SELECT id, group_id, name, price_delta_cfa, sort_order, active, measure_amount FROM sequo_expansion_options ORDER BY id;

DO $verify$
BEGIN
    IF (SELECT count(*) FROM catalog_categories c JOIN sequo_expansion_categories e ON c.category_key = e.key AND c.active) <> 2
       OR NOT EXISTS (SELECT 1 FROM catalog_categories WHERE category_key = 'pharmacy' AND title = 'Care & health' AND active)
       OR EXISTS (
           SELECT 1 FROM sequo_expansion_products e LEFT JOIN products p ON p.id = e.id
           LEFT JOIN catalog_categories c ON c.category_key = p.category
           WHERE p.id IS NULL OR p.merchant_id IS DISTINCT FROM e.merchant_id OR p.category IS DISTINCT FROM e.category
              OR c.active IS DISTINCT FROM TRUE OR p.status IS DISTINCT FROM 'ACTIVE'
              OR p.image_url IS DISTINCT FROM e.image_url OR p.base_price_cfa IS DISTINCT FROM e.price
              OR p.camera_verified OR p.photo_required OR p.captured_at_label IS NOT NULL
       ) OR EXISTS (
           SELECT 1 FROM sequo_expansion_groups e LEFT JOIN product_customization_groups g ON g.id = e.id
           WHERE g.product_id IS DISTINCT FROM e.product_id OR g.option_type IS DISTINCT FROM e.option_type
              OR g.min_choices IS DISTINCT FROM e.min_choices OR g.max_choices IS DISTINCT FROM e.max_choices
       ) OR EXISTS (
           SELECT 1 FROM sequo_expansion_options e LEFT JOIN product_customization_options o ON o.id = e.id
           WHERE o.group_id IS DISTINCT FROM e.group_id OR o.measure_amount IS DISTINCT FROM e.measure_amount
              OR o.price_delta_cfa IS DISTINCT FROM e.price_delta_cfa OR o.active IS DISTINCT FROM e.active
       ) THEN
       RAISE EXCEPTION 'Catalogue expansion did not preserve the reviewed category, product and choice expectations';
    END IF;
END;
$verify$;

SELECT (SELECT count(*) FROM sequo_expansion_categories) AS new_categories,
       (SELECT count(*) FROM sequo_expansion_products) AS new_products,
       (SELECT count(*) FROM sequo_expansion_groups) AS new_choice_groups,
       (SELECT count(*) FROM sequo_expansion_options) AS new_choices;
SELECT category, count(*) AS new_offers FROM sequo_expansion_products GROUP BY category ORDER BY category;
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    args = parser.parse_args()
    try:
        print(generate_sql(json.loads(args.manifest.read_text(encoding="utf-8"))), end="")
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
