alter table partner_applications
    add column document_review_required boolean not null default false;

alter table partner_applications
    add column document_access_key_hash varchar(64);

alter table partner_applications
    add constraint ck_partner_application_document_access check (
        (not document_review_required and document_access_key_hash is null)
        or (document_review_required and kind in ('VENDOR', 'HUB')
            and ((applicant_user_id is not null and document_access_key_hash is null)
                or (applicant_user_id is null and document_access_key_hash is not null)))
    );

create table partner_application_documents (
    id varchar(255) primary key,
    application_id varchar(255) not null references partner_applications(id) on delete cascade,
    kind varchar(40) not null check (kind in ('IDENTITY_PHOTO', 'BUSINESS_REGISTRATION', 'PICKUP_SITE_PROOF',
        'OPERATOR_IDENTITY', 'SITE_AUTHORIZATION', 'RELAY_SITE_PHOTO')),
    revision varchar(36) not null,
    file_id varchar(36) unique,
    byte_size integer,
    file_bytes bytea,
    received_from_revision varchar(36),
    replacement_reason varchar(1000),
    replacement_count integer not null check (replacement_count between 0 and 5),
    constraint uk_partner_application_document_kind unique (application_id, kind),
    constraint ck_partner_application_document_file check (
        (file_id is null and byte_size is null and file_bytes is null
            and received_from_revision is null and replacement_reason is null)
        or (file_id is not null and byte_size is not null and file_bytes is not null
            and received_from_revision is not null and byte_size between 1 and 1048576
            and byte_size = octet_length(file_bytes))
    )
);

alter table partner_onboarding_operations drop constraint ck_partner_onboarding_operation_action;
alter table partner_onboarding_operations add constraint ck_partner_onboarding_operation_action
    check (action in ('SUBMIT', 'REGISTER', 'APPROVE', 'REJECT', 'VERIFY_IN_PERSON', 'REQUEST_DOCUMENT_REPLACEMENT'));
