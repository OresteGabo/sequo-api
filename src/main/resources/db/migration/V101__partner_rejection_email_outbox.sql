create table partner_rejection_emails (
    operation_id varchar(255) primary key references partner_onboarding_operations(id),
    application_id varchar(255) not null unique references partner_applications(id),
    created_at timestamp(6) with time zone not null,
    status varchar(16) not null check (status in ('QUEUED', 'SENT', 'FAILED')),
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

create index idx_partner_rejection_email_due on partner_rejection_emails (status, next_attempt_at);
