alter table partner_applications add column applicant_decision_message varchar(1000);

alter table admin_party_changes drop constraint chk_admin_party_action;
alter table admin_party_changes add constraint chk_admin_party_action
    check (action in ('SET_WORKFORCE', 'ASSIGN_OPERATOR', 'REMOVE_OPERATOR', 'ASSIGN_COURIER',
        'REASSIGN_COURIER', 'OFFER_MISSION', 'UNPAUSE_COURIER', 'ASSIGN_POLICY', 'RIDER_RELEASE_ASSIGNMENT',
        'PAUSE_COURIER'));

create table rider_application_review_requests (
    id varchar(255) primary key,
    application_id varchar(255) not null references partner_applications(id) on delete cascade,
    requested_by_user_id varchar(255) not null references users(id),
    message varchar(1000) not null,
    attachment_required boolean not null,
    requested_at timestamp(6) with time zone not null,
    request_idempotency_key varchar(128) not null,
    request_intent_hash varchar(64) not null,
    open_slot boolean,
    responded_at timestamp(6) with time zone,
    response_note varchar(2000),
    response_idempotency_key varchar(128),
    response_intent_hash varchar(64),
    version bigint not null default 0,
    constraint uk_rider_review_request_key unique (application_id, request_idempotency_key),
    constraint uk_rider_review_open_slot unique (application_id, open_slot),
    constraint ck_rider_review_response check (
        (open_slot is true and responded_at is null and response_note is null and
            response_idempotency_key is null and response_intent_hash is null)
        or
        (open_slot is null and responded_at is not null and
            response_idempotency_key is not null and response_intent_hash is not null)
    )
);

create table rider_application_review_attachments (
    id varchar(255) primary key,
    request_id varchar(255) not null references rider_application_review_requests(id) on delete cascade,
    file_position integer not null check (file_position between 0 and 2),
    file_name varchar(120) not null,
    content_type varchar(40) not null check (content_type in ('application/pdf', 'image/jpeg', 'image/png')),
    byte_size integer not null check (byte_size between 1 and 5242880),
    file_bytes bytea not null check (byte_size = octet_length(file_bytes)),
    constraint uk_rider_review_attachment_position unique (request_id, file_position)
);
