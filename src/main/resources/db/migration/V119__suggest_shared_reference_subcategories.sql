ALTER TABLE catalog_product_references ADD COLUMN suggested_subcategory VARCHAR(128);

INSERT INTO catalog_product_references (id, name, category, aliases, suggested_subcategory)
SELECT 'ref-trousers', 'Pantalon', 'fashion', 'pantalons|trousers|pants', 'Clothing'
WHERE NOT EXISTS (
    SELECT 1 FROM catalog_product_references
    WHERE id = 'ref-trousers'
       OR (category = 'fashion' AND canonical_reference_id IS NULL AND LOWER(TRIM(name)) = 'pantalon')
);

-- Review shared references independently from the classifications already saved on seller offers.
UPDATE catalog_product_references
SET suggested_subcategory = 'Clothing'
WHERE category = 'fashion'
  AND (
      id IN ('ref-shirt', 'ref-tshirt', 'ref-jeans', 'ref-dress', 'ref-trousers')
      OR LOWER(TRIM(name)) IN (
          'chemise coton', 'chemise en coton', 'chemise en lin',
          'chemise manches longues', 'chemise à manches longues',
          'pantalon', 'pantalon droit', 'pantalon enfant', 'pantalon chino sable',
          'pantalon cargo olive', 'pantalon à taille élastique', 'pantalon de jogging ado'
      )
  );

UPDATE catalog_product_references
SET suggested_subcategory = 'Shoes'
WHERE category IN ('fashion', 'footwear') AND id IN ('ref-sneakers', 'ref-sandals');

UPDATE catalog_product_references
SET suggested_subcategory = 'Beverages'
WHERE category = 'grocery' AND id = 'ref-water';

UPDATE catalog_product_references
SET suggested_subcategory = 'Phones'
WHERE category = 'electronics' AND id = 'ref-phone';

UPDATE catalog_product_references
SET suggested_subcategory = 'Audio'
WHERE category = 'electronics' AND id = 'ref-headphones';
