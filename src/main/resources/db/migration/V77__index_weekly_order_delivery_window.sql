create index idx_customer_orders_status_payment_delivered_at
    on customer_orders (order_status, payment_status, delivered_at);
