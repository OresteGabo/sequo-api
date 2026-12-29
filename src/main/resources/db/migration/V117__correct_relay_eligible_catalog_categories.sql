-- The six-yard wax fabric pack belongs in Fashion.
UPDATE products
SET category = 'fashion', subcategory = NULL, updated_at = CURRENT_TIMESTAMP, version = version + 1
WHERE id = 'pagne-wax-6-yards'
  AND merchant_id = 'merchant-grand-marche-assigame'
  AND name = 'Pagne wax 6 yards'
  AND lower(trim(category)) = 'grocery';

-- Keep the existing shared reference in sync when all linked offers agree.
UPDATE catalog_product_references r
SET category = 'fashion'
WHERE r.id = 'ref-custom-725509d0054bcdb920a90a16f0d524a0'
  AND r.name = 'Pagne wax 6 yards'
  AND r.category = 'grocery'
  AND r.essential = FALSE
  AND r.canonical_reference_id IS NULL
  AND EXISTS (
      SELECT 1 FROM products p
      WHERE p.product_reference_id = r.id
        AND p.id = 'pagne-wax-6-yards'
        AND p.merchant_id = 'merchant-grand-marche-assigame'
        AND p.name = 'Pagne wax 6 yards'
        AND p.category = 'fashion'
  )
  AND NOT EXISTS (
      SELECT 1 FROM products p
      WHERE p.product_reference_id = r.id
        AND p.category IS DISTINCT FROM 'fashion'
  );
