alter table user_devices add column admin_web_authenticated boolean not null default false;
alter table user_devices add constraint chk_user_devices_admin_web_authenticated
    check (not admin_web_authenticated or app_source = 'SEQUO_ADMIN');

create table apple_owner_links (
    id varchar(255) primary key,
    token_hash varchar(96) not null unique,
    owner_user_id varchar(255) not null references users(id) on delete cascade,
    owner_email_normalized varchar(254) not null,
    admin_session_id varchar(255) not null references user_devices(id) on delete cascade,
    authorization_version varchar(64),
    created_at timestamp(6) with time zone not null,
    expires_at timestamp(6) with time zone not null,
    consumed_at timestamp(6) with time zone,
    invalidated_at timestamp(6) with time zone,
    check (expires_at > created_at),
    check (consumed_at is null or invalidated_at is null)
);

create index idx_apple_owner_links_owner on apple_owner_links (owner_user_id);
create index idx_apple_owner_links_session on apple_owner_links (admin_session_id);
