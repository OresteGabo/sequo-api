alter table partner_onboarding_operations drop constraint partner_onboarding_operations_action_check;
alter table partner_onboarding_operations add constraint ck_partner_onboarding_operation_action
    check (action in ('SUBMIT', 'REGISTER', 'APPROVE', 'REJECT', 'VERIFY_IN_PERSON'));

alter table rider_application_review_requests add constraint uk_rider_review_application_request
    unique (application_id, id);

create table rider_application_verification_visits (
    application_id varchar(255) primary key references partner_applications(id) on delete cascade,
    review_request_id varchar(255) not null,
    visit_reference varchar(40) not null unique,
    site_id varchar(64) not null,
    site_name varchar(160) not null,
    site_address varchar(400) not null,
    site_hours varchar(200),
    site_latitude double precision,
    site_longitude double precision,
    selected_at timestamp(6) with time zone not null,
    selection_key varchar(128) not null,
    selection_hash varchar(64) not null,
    cancelled_at timestamp(6) with time zone,
    verified_at timestamp(6) with time zone,
    verified_by_user_id varchar(255) references users(id),
    constraint fk_rider_verification_application_review
        foreign key (application_id, review_request_id)
        references rider_application_review_requests (application_id, id) on delete cascade,
    constraint ck_rider_in_person_verification check (
        (verified_at is null and verified_by_user_id is null)
        or (cancelled_at is null and verified_at >= selected_at and verified_by_user_id is not null)
    ),
    constraint ck_rider_verification_site_coordinates check (
        (site_latitude is null and site_longitude is null)
        or (site_latitude is not null and site_longitude is not null
            and site_latitude between -90 and 90 and site_longitude between -180 and 180)
    ),
    constraint ck_rider_verification_visit_cancelled check (cancelled_at is null or cancelled_at >= selected_at)
);
