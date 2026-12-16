alter table customer_orders add column expiry_refund_state varchar(32);
alter table customer_orders add column expiry_refund_updated_at timestamp(6) with time zone;

create index idx_customer_orders_expiry_refund on customer_orders (expiry_refund_state, expiry_refund_updated_at, id);
