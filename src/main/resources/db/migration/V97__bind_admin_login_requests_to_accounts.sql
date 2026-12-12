alter table admin_login_requests add column target_user_id varchar(255);

create index idx_admin_login_requests_target_status_expiry
    on admin_login_requests (target_user_id, status, expires_at desc);
