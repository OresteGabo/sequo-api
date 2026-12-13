alter table admin_login_requests add column keypad_keys varchar(13);
alter table admin_login_requests add column browser_exchange_token_hash varchar(96);

alter table admin_login_requests add constraint chk_admin_login_requests_compact_proof check (
    (keypad_keys is null and browser_exchange_token_hash is null and code_hash not like 'compact:%')
    or (keypad_keys is not null and length(keypad_keys) = 13
        and browser_exchange_token_hash is not null and length(browser_exchange_token_hash) = 43
        and code_hash like 'compact:%')
);
