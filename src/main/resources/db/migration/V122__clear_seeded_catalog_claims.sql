-- Remove unchanged display values inserted by V31. Keep edited values and all listing and order identities.
MERGE INTO merchant_storefronts AS storefront
USING (
    VALUES
        ('merchant-chez-ramatou', 1.8, '22 min', '4.8', 'Hot meals', 'Open until 22:30', 'Packed warm'),
        ('merchant-grand-marche-assigame', 3.1, '45 min', '4.6', 'Fresh picks', 'Open now', 'Grouped order'),
        ('merchant-hedzranawoe-electronics', 5.6, 'Tomorrow', '4.7', 'Phones & laptops', 'Ships today', 'Sealed box'),
        ('merchant-pharmacie-du-golfe', 4.7, '35 min', '4.7', 'Care items', 'Open until 23:00', 'Care items sealed'),
        ('merchant-tokoin-urban-wear', 2.3, '35 min', '4.5', 'Clothes', 'Open now', 'Folded pack'),
        ('merchant-ablogame-grocery', 5.9, 'Today 19:00', '4.6', 'Pantry', 'Open until 21:00', 'Heavy bag')
) AS sample(merchant_id, distance_km, eta, rating, photo_status, open_status, consolidation)
ON storefront.merchant_id = sample.merchant_id
WHEN MATCHED AND (
       storefront.distance_km = sample.distance_km
    OR storefront.eta = sample.eta
    OR storefront.rating = sample.rating
    OR storefront.photo_status = sample.photo_status
    OR storefront.open_status = sample.open_status
    OR storefront.consolidation = sample.consolidation
) THEN UPDATE SET
    distance_km = NULLIF(storefront.distance_km, sample.distance_km),
    eta = NULLIF(storefront.eta, sample.eta),
    rating = NULLIF(storefront.rating, sample.rating),
    photo_status = NULLIF(storefront.photo_status, sample.photo_status),
    open_status = NULLIF(storefront.open_status, sample.open_status),
    consolidation = NULLIF(storefront.consolidation, sample.consolidation),
    updated_at = CURRENT_TIMESTAMP,
    version = storefront.version + 1;

UPDATE catalog_promotions
SET active = false
WHERE active
  AND (
       (id = 'promo-hot-food' AND product_id = 'attieke-poisson-braise' AND headline = 'Ready now' AND subtitle = 'Warm meal from Chez Ramatou Attieke')
    OR (id = 'promo-bargain-market' AND product_id = 'pagne-wax-6-yards' AND headline = 'Bargain available' AND subtitle = 'Try an offer before checkout')
    OR (id = 'promo-fresh-grocery' AND product_id = 'lait-frais-1l' AND headline = 'Camera verified' AND subtitle = 'Fresh item photographed today')
  );

UPDATE products AS product
SET camera_verified = false,
    captured_at_label = NULL,
    updated_at = CURRENT_TIMESTAMP,
    version = product.version + 1
WHERE product.id IN ('lait-frais-1l', 'noix-de-coco')
  AND product.merchant_id = 'merchant-ablogame-grocery'
  AND product.camera_verified
  AND product.captured_at_label = 'Taken today'
  AND NOT EXISTS (SELECT 1 FROM catalog_camera_payloads AS photo WHERE photo.product_id = product.id);

-- Unpublish untouched onboarding samples that no seller has adopted. Keep identifiers for order history.
MERGE INTO products AS product
USING (
    VALUES
        ('attieke-poisson-braise', 'merchant-chez-ramatou', 'Attieke poisson braise', 4200),
        ('riz-gras-poulet', 'merchant-chez-ramatou', 'Riz gras poulet', 3300),
        ('pagne-wax-6-yards', 'merchant-grand-marche-assigame', 'Pagne wax 6 yards', 17500),
        ('tomato-onion-basket', 'merchant-grand-marche-assigame', 'Tomato and onion basket', 5200),
        ('iphone-15-rose', 'merchant-hedzranawoe-electronics', 'iPhone 15 rose', 420000),
        ('hp-laptop-15', 'merchant-hedzranawoe-electronics', 'HP laptop 15', 245000),
        ('hydrafizz-fraise', 'merchant-pharmacie-du-golfe', 'HydraFizz fraise', 4800),
        ('paracetamol-500-mg', 'merchant-pharmacie-du-golfe', 'Paracetamol 500 mg', 1200),
        ('graphic-black-tee', 'merchant-tokoin-urban-wear', 'Graphic black tee', 8500),
        ('blue-office-shirt', 'merchant-tokoin-urban-wear', 'Blue office shirt', 14500),
        ('lait-frais-1l', 'merchant-ablogame-grocery', 'Lait frais 1L', 1900),
        ('noix-de-coco', 'merchant-ablogame-grocery', 'Noix de coco', 1200)
) AS sample(id, merchant_id, name, price_cfa)
ON product.id = sample.id AND product.merchant_id = sample.merchant_id
WHEN MATCHED AND product.name = sample.name
    AND product.base_price_cfa = sample.price_cfa
    AND product.status = 'ACTIVE'
    AND EXISTS (
        SELECT 1 FROM merchants AS shop
        WHERE shop.id = product.merchant_id AND shop.owner_user_id IS NULL
    )
    AND NOT EXISTS (
        SELECT 1 FROM merchant_memberships AS membership
        WHERE membership.merchant_id = product.merchant_id AND membership.active
    )
THEN UPDATE SET
    status = 'INACTIVE',
    updated_at = CURRENT_TIMESTAMP,
    version = product.version + 1;
