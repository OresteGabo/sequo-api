alter table admin_login_requests add column qr_approval_token_hash varchar(43);

create unique index uk_admin_login_requests_qr_approval_token_hash
    on admin_login_requests(qr_approval_token_hash);

alter table admin_login_requests add constraint chk_admin_login_requests_qr_proof check (
    qr_approval_token_hash is null
    or (length(qr_approval_token_hash) = 43
        and browser_exchange_token_hash is not null
        and qr_approval_token_hash <> browser_exchange_token_hash)
);
