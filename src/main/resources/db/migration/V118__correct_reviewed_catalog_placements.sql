-- Match the reviewed offers and their previous placement to preserve later catalog edits.
WITH reviewed_subcategories (product_id, merchant_id, product_name, category, previous_subcategory, subcategory) AS (
    VALUES
        ('lait-frais-1l', 'merchant-ablogame-grocery', 'Lait frais 1L', 'grocery', 'Pantry', 'Dairy'),
        ('demo-v1-bistro-10', 'demo-v1-shop-bistro', 'Salade fraiche', 'food', 'Repas chauds', 'Salads'),
        ('76a84728-a550-30cb-b326-c82d09dc6adb', 'merchant-dce63d97-70ab-45d7-bf48-4d82a926c3f0',
         'macbook pro m4', 'electronics', 'Laptop', 'Laptops'),
        ('99ca0572-fcab-3b2c-a7df-ab078cebf3a1', 'merchant-dce63d97-70ab-45d7-bf48-4d82a926c3f0',
         'honor', 'electronics', 'telephone', 'Phones'),
        ('demo-v1-tech-24', 'demo-v1-shop-tech', 'Lampe de bureau LED réglable', 'electronics', 'Périphériques', 'Lighting')
)
UPDATE products p
SET subcategory = placement.subcategory, updated_at = CURRENT_TIMESTAMP, version = p.version + 1
FROM reviewed_subcategories placement
WHERE p.id = placement.product_id
  AND p.merchant_id = placement.merchant_id
  AND p.name = placement.product_name
  AND p.category = placement.category
  AND p.subcategory = placement.previous_subcategory
  AND p.status = 'ACTIVE'
  AND p.product_library_item_id IS NULL;

-- Move the compact umbrella alongside the other umbrellas when Accessories is available.
-- Reclassify its legacy family only while it belongs solely to the reviewed offer.
WITH umbrella_family AS (
    SELECT r.id
    FROM catalog_product_references r
    WHERE r.id = 'ref-custom-f6b1639bf0319d0988c29f953e96a1ab'
      AND r.name = 'Parapluie compact'
      AND r.category IN ('home', 'accessories')
      AND r.essential = FALSE
      AND r.canonical_reference_id IS NULL
      AND NOT EXISTS (
          SELECT 1 FROM products p
          WHERE p.product_reference_id = r.id AND p.id <> 'demo-v1-essentiels-05'
      )
      AND NOT EXISTS (SELECT 1 FROM product_library_items i WHERE i.family_id = r.id)
      AND NOT EXISTS (SELECT 1 FROM catalog_product_references alias WHERE alias.canonical_reference_id = r.id)
), moved_umbrella AS (
    UPDATE products p
    SET category = 'accessories', subcategory = 'Parapluies', updated_at = CURRENT_TIMESTAMP, version = p.version + 1
    WHERE p.id = 'demo-v1-essentiels-05'
      AND p.merchant_id = 'demo-v1-shop-essentiels'
      AND p.name = 'Parapluie compact'
      AND p.category = 'home'
      AND p.subcategory = 'Quotidien et bureau'
      AND p.status = 'ACTIVE'
      AND p.product_library_item_id IS NULL
      AND (p.product_reference_id IS NULL OR p.product_reference_id IN (SELECT id FROM umbrella_family))
      AND EXISTS (SELECT 1 FROM catalog_categories c WHERE c.category_key = 'accessories' AND c.active)
    RETURNING p.product_reference_id
)
UPDATE catalog_product_references r
SET category = 'accessories'
WHERE r.id IN (SELECT product_reference_id FROM moved_umbrella)
  AND r.category = 'home';
