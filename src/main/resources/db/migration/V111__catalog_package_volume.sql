ALTER TABLE products ADD COLUMN package_volume_ml INTEGER;
ALTER TABLE products ADD CONSTRAINT ck_products_package_volume_positive CHECK (package_volume_ml > 0);
