create table catalog_gallery_camera_payloads (
    image_id varchar(255) primary key references catalog_images(id) on delete cascade,
    captured_at varchar(40) not null,
    jpeg bytea not null
);
