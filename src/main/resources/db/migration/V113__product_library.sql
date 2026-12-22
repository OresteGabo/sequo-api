create table product_library_brands (
    id varchar(36) primary key,
    name varchar(120) not null,
    aliases text not null,
    search_text text not null,
    revision bigint not null
);

create table product_library_brand_names (
    normalized_name varchar(180) primary key,
    brand_id varchar(36) not null references product_library_brands(id)
);
create index ix_product_library_brand_names_brand on product_library_brand_names (brand_id);

create table product_library_items (
    id varchar(36) primary key,
    family_id varchar(128) references catalog_product_references(id),
    category varchar(128) references catalog_categories(category_key),
    subcategory varchar(100),
    name varchar(120) not null,
    name_fr varchar(120),
    brand_id varchar(36) references product_library_brands(id),
    unbranded boolean not null,
    variant varchar(100),
    pack_type varchar(24),
    net_quantity numeric(18, 6),
    net_unit varchar(8),
    pack_count integer check (pack_count between 1 and 1000),
    barcode varchar(14),
    barcode_key varchar(14) unique,
    identity_key varchar(64) unique,
    description text,
    description_fr text,
    aliases text not null,
    gross_weight_grams integer check (gross_weight_grams > 0),
    search_text text not null,
    cover_image_id varchar(36),
    replacement_item_id varchar(36) references product_library_items(id),
    status varchar(12) not null check (status in ('DRAFT', 'PUBLISHED', 'RETIRED')),
    revision bigint not null
);
create index ix_product_library_items_list on product_library_items (status, category, name, id);
create index ix_product_library_items_family on product_library_items (family_id);
create index ix_product_library_items_brand on product_library_items (brand_id);

create table product_library_images (
    id varchar(36) primary key,
    item_id varchar(36) not null references product_library_items(id),
    status varchar(12) not null check (status in ('PENDING', 'APPROVED', 'REMOVED')),
    position integer not null,
    source varchar(300) not null,
    created_at timestamp with time zone not null,
    jpeg bytea not null
);
create index ix_product_library_images_item on product_library_images (item_id, position, id);

create table product_library_requests (
    id varchar(36) primary key,
    merchant_id varchar(128) not null references merchants(id),
    name varchar(120) not null,
    category varchar(128) references catalog_categories(category_key),
    brand varchar(120),
    unbranded boolean,
    variant varchar(100),
    pack_type varchar(24),
    net_quantity numeric(18, 6),
    net_unit varchar(8),
    pack_count integer check (pack_count between 1 and 1000),
    barcode varchar(14),
    status varchar(16) not null check (status in ('PENDING', 'NEEDS_DETAILS', 'RESOLVED')),
    linked_item_id varchar(36) references product_library_items(id),
    message text,
    created_at timestamp with time zone not null,
    revision bigint not null
);
create index ix_product_library_requests_merchant on product_library_requests (merchant_id, created_at, id);
create index ix_product_library_requests_status on product_library_requests (status, created_at, id);

create table product_library_changes (
    id varchar(64) primary key,
    target_id varchar(36) not null,
    actor_id varchar(128) not null,
    action varchar(40) not null,
    reason text not null,
    fingerprint varchar(64) not null,
    revision_before bigint,
    revision_after bigint not null,
    before_state text,
    after_state text not null,
    created_at timestamp with time zone not null
);
create index ix_product_library_changes_target on product_library_changes (target_id, created_at);

alter table products add column product_library_item_id varchar(36) references product_library_items(id);
create index ix_products_library_item on products (product_library_item_id) where product_library_item_id is not null;
create unique index uq_products_merchant_library_item on products (merchant_id, product_library_item_id)
    where product_library_item_id is not null and status <> 'ARCHIVED';
