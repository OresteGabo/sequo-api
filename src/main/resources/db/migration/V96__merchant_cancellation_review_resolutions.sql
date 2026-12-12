create table merchant_cancellation_review_resolutions (
    operation_id varchar(255) primary key references merchant_cancellation_operations(id),
    decision varchar(32) not null,
    actor_user_id varchar(255) not null,
    reason varchar(1000) not null,
    idempotency_key varchar(128) not null,
    reviewed_at timestamp with time zone not null,
    constraint chk_merchant_cancellation_review_decision check (decision in ('CONTINUE_FULFILLMENT', 'CANCEL_ORDER'))
);

create trigger merchant_cancellation_review_immutable before update or delete or truncate on merchant_cancellation_review_resolutions
    for each statement execute function reject_activity_journal_mutation();
