create table cooperative_membership_emails (
    membership_id varchar(128) primary key references merchant_cooperative_members(id) on delete cascade,
    created_at timestamp(6) with time zone not null,
    status varchar(16) not null check (status in ('QUEUED', 'SENT', 'SKIPPED', 'FAILED')),
    attempt_count integer not null check (attempt_count between 0 and 5),
    first_attempt_at timestamp(6) with time zone,
    next_attempt_at timestamp(6) with time zone,
    lease_token varchar(36),
    provider_payload text,
    completed_at timestamp(6) with time zone,
    check ((attempt_count > 0) = (first_attempt_at is not null)),
    check ((status = 'QUEUED' and next_attempt_at is not null and completed_at is null)
        or (status <> 'QUEUED' and next_attempt_at is null and lease_token is null
            and provider_payload is null and completed_at is not null))
);

create index idx_cooperative_membership_email_due on cooperative_membership_emails (status, next_attempt_at);
