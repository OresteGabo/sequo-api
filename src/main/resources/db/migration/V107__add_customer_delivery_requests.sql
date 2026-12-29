alter table users add column delivery_share_id varchar(19);
alter table users add constraint uk_users_delivery_share_id unique (delivery_share_id);

create table customer_delivery_requests (
    id varchar(36) not null primary key,
    sender_id varchar(255) not null references users(id),
    recipient_id varchar(255) references users(id),
    link_token_hash varchar(64) unique,
    status varchar(16) not null,
    created_at timestamp with time zone not null,
    expires_at timestamp with time zone not null,
    recipient_name varchar(120),
    phone_number varchar(16),
    city varchar(80),
    area varchar(100),
    landmark varchar(180),
    directions varchar(500),
    latitude double precision,
    longitude double precision,
    constraint ck_customer_delivery_request_channel check (
        (recipient_id is not null and link_token_hash is null and recipient_id <> sender_id)
        or (recipient_id is null and link_token_hash is not null)
    ),
    constraint ck_customer_delivery_request_status check (
        status in ('PENDING', 'READY', 'DECLINED', 'EXPIRED', 'CANCELLED', 'USED')
    ),
    constraint ck_customer_delivery_request_destination check (
        (status = 'READY' and recipient_name is not null and phone_number is not null
            and city is not null and area is not null and landmark is not null
            and latitude is not null and longitude is not null)
        or (status <> 'READY' and recipient_name is null and phone_number is null
            and city is null and area is null and landmark is null and directions is null
            and latitude is null and longitude is null)
    )
);

create index ix_delivery_requests_sender_created on customer_delivery_requests (sender_id, created_at desc);
create index ix_delivery_requests_recipient_created on customer_delivery_requests (recipient_id, created_at desc);
create index ix_delivery_requests_expiry on customer_delivery_requests (expires_at);
