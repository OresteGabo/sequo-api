create table apple_account_authorizations (
    user_id varchar(255) not null references users(id),
    client_id varchar(255) not null,
    encrypted_refresh_token text not null,
    revoke_after timestamp with time zone,
    primary key (user_id, client_id)
);

create index ix_apple_authorizations_revocation
    on apple_account_authorizations(client_id, revoke_after);
