create table product_library_csv_imports (
    id varchar(36) primary key,
    actor_id varchar(128) not null references users(id) on delete cascade,
    reviewed_rows text not null,
    selection_fingerprint varchar(64),
    expires_at timestamp with time zone not null
);

create index ix_product_library_csv_imports_actor on product_library_csv_imports(actor_id);
create index ix_product_library_csv_imports_expiry on product_library_csv_imports(expires_at);
