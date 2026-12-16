create table customer_order_feedback (
    id varchar(255) primary key,
    order_id varchar(255) not null references customer_orders(id) on delete cascade,
    target_kind varchar(16) not null check (target_kind in ('MERCHANT', 'COURIER')),
    target_id varchar(255) not null,
    target_label varchar(255) not null,
    rating integer not null check (rating between 1 and 5),
    comment varchar(1000),
    submitted_at timestamp(6) with time zone not null,
    constraint uk_customer_order_feedback_target unique (order_id, target_kind, target_id)
);
