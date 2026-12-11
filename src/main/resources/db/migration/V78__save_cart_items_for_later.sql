alter table customer_cart_items
    add column saved_for_later boolean not null default false;
