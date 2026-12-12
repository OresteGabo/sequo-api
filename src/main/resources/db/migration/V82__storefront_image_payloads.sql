create table merchant_storefront_images (
    id varchar(36) primary key,
    merchant_id varchar(255) not null references merchants (id) on delete cascade,
    kind varchar(8) not null check (kind in ('LOGO', 'COVER')),
    jpeg bytea not null
);

create table merchant_storefront_image_changes (
    id varchar(36) primary key,
    merchant_id varchar(255) not null references merchants (id) on delete cascade,
    actor_user_id varchar(255) not null,
    kind varchar(8) not null check (kind in ('LOGO', 'COVER')),
    asset_id varchar(36),
    idempotency_key varchar(128) not null,
    intent_hash varchar(64) not null,
    created_at timestamptz not null,
    constraint uk_merchant_storefront_image_retry unique (merchant_id, idempotency_key)
);
