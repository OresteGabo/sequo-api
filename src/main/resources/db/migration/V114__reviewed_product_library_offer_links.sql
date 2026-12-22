alter table products add column reviewed_product_library_link_id varchar(64) references product_library_changes(id);

alter table products add constraint ck_products_reviewed_library_link
    check (reviewed_product_library_link_id is null or product_library_item_id is not null);
