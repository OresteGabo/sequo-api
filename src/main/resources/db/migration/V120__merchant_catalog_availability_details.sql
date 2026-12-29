ALTER TABLE products ADD COLUMN estimated_restock_date DATE;
ALTER TABLE products ADD COLUMN merchant_paused BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE products ADD COLUMN pause_reason VARCHAR(32);
