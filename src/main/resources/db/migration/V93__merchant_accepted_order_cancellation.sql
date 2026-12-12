create table merchant_cancellation_operations (
    id varchar(255) primary key,
    order_id varchar(255) not null references customer_orders(id),
    sub_order_id varchar(255) not null references merchant_sub_orders(id),
    merchant_id varchar(255) not null references merchants(id),
    action varchar(32) not null,
    outcome varchar(32) not null,
    actor_user_id varchar(255) not null,
    reason varchar(255) not null,
    idempotency_key varchar(128) not null,
    created_at timestamp with time zone not null,
    constraint uq_merchant_cancellation_sub_order unique (sub_order_id),
    constraint uq_merchant_cancellation_retry unique (merchant_id, idempotency_key),
    constraint chk_merchant_cancellation_outcome check (
        (action = 'CANCEL' and outcome = 'CANCELLED') or
        (action = 'REQUEST_REVIEW' and outcome = 'REVIEW_REQUESTED')
    )
);

create index idx_merchant_cancellation_order_outcome on merchant_cancellation_operations (order_id, outcome);
create index idx_merchant_cancellation_operations_recent on merchant_cancellation_operations (created_at desc, id desc);

alter table order_events drop constraint chk_order_events_type;
alter table order_events add constraint chk_order_events_type check (event_type in (
    'ACCEPTED_FOR_FULFILLMENT', 'DELIVERED', 'RETURN_WINDOW_OPENED',
    'MERCHANT_RESPONSE_EXPIRED', 'MERCHANT_RESPONSE_REJECTED',
    'MERCHANT_CANCELLED_ORDER', 'MERCHANT_CANCELLATION_REVIEW_REQUESTED'
));

alter table merchant_fulfillment_escalations drop constraint chk_merchant_fulfillment_escalations_reason;
alter table merchant_fulfillment_escalations add constraint chk_merchant_fulfillment_escalations_reason check (
    reason_code in ('SELLER_RESPONSE_SLA_EXCEEDED', 'PACKING_SLA_EXCEEDED', 'MANUAL_SUPPORT_REVIEW', 'MERCHANT_CANCELLATION_REVIEW')
);
