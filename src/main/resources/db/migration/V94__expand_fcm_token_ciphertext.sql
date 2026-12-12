-- A 4096-character registration plus its GCM envelope expands before storage.
alter table device_fcm_tokens alter column fcm_token_ciphertext type varchar(6000);
