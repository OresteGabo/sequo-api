ALTER TABLE products
    ADD COLUMN unit_delivery_weight_grams integer CHECK (unit_delivery_weight_grams > 0),
    ADD COLUMN bulky boolean NOT NULL DEFAULT false;
