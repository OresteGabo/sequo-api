alter table rider_application_review_requests
    add column required_photo_kinds varchar(120) default '' not null;

alter table rider_application_review_requests add constraint ck_rider_review_required_photo_kinds
    check (required_photo_kinds in ('', 'IDENTITY_PHOTO,PROFILE_PHOTO',
        'IDENTITY_PHOTO,DRIVING_LICENCE,VEHICLE_DOCUMENT,PROFILE_PHOTO'));

-- Preserve legacy attachment order while replacing the original column's three-photo check.
alter table rider_application_review_attachments add column new_file_position integer;
update rider_application_review_attachments set new_file_position = file_position;
alter table rider_application_review_attachments drop constraint uk_rider_review_attachment_position;
alter table rider_application_review_attachments drop column file_position;
alter table rider_application_review_attachments rename column new_file_position to file_position;
alter table rider_application_review_attachments alter column file_position set not null;
alter table rider_application_review_attachments add constraint ck_rider_review_attachment_position
    check (file_position between 0 and 3);
alter table rider_application_review_attachments add constraint uk_rider_review_attachment_position
    unique (request_id, file_position);
