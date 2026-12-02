create table customer_referral_codes (
    customer_id varchar(255) primary key references users(id),
    code varchar(24) not null unique
);

alter table referral_delivery_credits add column qualifying_order_id varchar(255) references customer_orders(id);

alter table pending_payment_checkouts add column welcome_credit_applied_cfa integer not null default 0
    check (welcome_credit_applied_cfa >= 0);

alter table order_pricing_snapshots add column welcome_credit_applied_cfa integer not null default 0
    check (welcome_credit_applied_cfa between 0 and item_subtotal_cfa);
