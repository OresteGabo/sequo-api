create table shop_reports (
    id varchar(36) primary key,
    merchant_id varchar(255) not null references merchants(id),
    reporter_user_id varchar(255) references users(id) on delete set null,
    request_id varchar(128) not null,
    reason varchar(40) not null,
    details varchar(1000),
    status varchar(32) not null,
    shared_with_vendor boolean not null,
    revision bigint not null,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint uk_shop_report_retry unique (reporter_user_id, request_id)
);

create index idx_shop_report_reporter_created on shop_reports (reporter_user_id, created_at);
create index idx_shop_report_updated on shop_reports (updated_at desc, id);
create index idx_shop_report_status_updated on shop_reports (status, updated_at desc);
create index idx_shop_report_vendor on shop_reports (merchant_id, shared_with_vendor, updated_at desc);

create table shop_report_entries (
    id varchar(36) primary key,
    report_id varchar(36) not null references shop_reports(id),
    actor_user_id varchar(255) references users(id) on delete set null,
    request_id varchar(128) not null,
    case_revision bigint not null,
    kind varchar(40) not null,
    message varchar(1000) not null,
    created_at timestamp with time zone not null,
    ends_at timestamp with time zone,
    constraint uk_shop_report_entry_retry unique (report_id, actor_user_id, request_id),
    constraint uk_shop_report_entry_revision unique (report_id, case_revision)
);

alter table merchants add column moderation_suspended_until timestamp with time zone;
alter table merchants add column moderation_suspension_case_id varchar(36) references shop_reports(id);
alter table merchants add column moderation_suspension_reason varchar(1000);
alter table merchants add constraint ck_merchant_moderation_suspension check (
    (moderation_suspended_until is null and moderation_suspension_case_id is null and moderation_suspension_reason is null)
    or
    (moderation_suspended_until is not null and moderation_suspension_case_id is not null and moderation_suspension_reason is not null)
);
