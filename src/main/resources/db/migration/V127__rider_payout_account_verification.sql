create table rider_payout_account_requests (
    id varchar(36) primary key,
    courier_id varchar(255) not null references couriers(id),
    request_order bigint not null,
    submission_key varchar(128) not null,
    provider varchar(32) not null,
    phone_number varchar(12) not null,
    account_holder_name varchar(160) not null,
    status varchar(16) not null,
    submitted_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    reviewed_at timestamp(6) with time zone,
    reviewed_by_user_id varchar(255) references users(id),
    review_key varchar(128),
    identity_matched boolean,
    wallet_ownership_checked boolean,
    reason varchar(500),
    constraint uk_rider_payout_request_order unique (courier_id, request_order),
    constraint uk_rider_payout_submission_key unique (courier_id, submission_key),
    constraint ck_rider_payout_request_order check (request_order > 0),
    constraint ck_rider_payout_provider check (provider in ('YAS_TOGO', 'MOOV_AFRICA')),
    constraint ck_rider_payout_request_timestamps check (
        updated_at >= submitted_at and (reviewed_at is null or reviewed_at = updated_at)
    ),
    constraint ck_rider_payout_request_review check (
        (status in ('PENDING', 'SUPERSEDED') and reviewed_at is null and reviewed_by_user_id is null
            and review_key is null and identity_matched is null and wallet_ownership_checked is null and reason is null)
        or (status in ('VERIFIED', 'REJECTED') and reviewed_at is not null and reviewed_by_user_id is not null
            and review_key is not null and identity_matched is not null and wallet_ownership_checked is not null
            and ((status = 'VERIFIED' and identity_matched and wallet_ownership_checked and reason is null)
                or (status = 'REJECTED' and reason is not null)))
    )
);

create index ix_rider_payout_accounts_courier_status
    on rider_payout_account_requests (courier_id, status, request_order);
