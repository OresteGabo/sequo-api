alter table partner_applications add column applicant_user_id varchar(255);
alter table partner_applications add constraint fk_partner_application_applicant
    foreign key (applicant_user_id) references users (id);
alter table partner_applications add constraint uk_partner_application_applicant
    unique (kind, applicant_user_id);
