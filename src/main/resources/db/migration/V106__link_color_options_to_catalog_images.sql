alter table product_customization_options add column catalog_image_id varchar(255);

alter table product_customization_options
    add constraint fk_product_customization_options_catalog_image
    foreign key (catalog_image_id) references catalog_images (id) on delete set null;
