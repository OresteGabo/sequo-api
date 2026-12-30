create table delivery_incident_photos (
    report_id varchar(255) primary key references delivery_mission_idempotency_keys(id) on delete cascade,
    byte_size integer not null check (byte_size between 1 and 1048576),
    file_bytes bytea not null check (byte_size = octet_length(file_bytes))
);
