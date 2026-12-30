alter table delivery_mission_idempotency_keys add column report_latitude double precision;
alter table delivery_mission_idempotency_keys add column report_longitude double precision;
alter table delivery_mission_idempotency_keys add column report_accuracy_meters double precision;
alter table delivery_mission_idempotency_keys add column report_parcel_transfer_requested boolean not null default false;

alter table delivery_mission_idempotency_keys add constraint ck_rider_incident_location check (
    (report_latitude is null and report_longitude is null and report_accuracy_meters is null)
    or (event_type = 'ReportProblem' and report_latitude is not null and report_longitude is not null
        and report_latitude between -90 and 90 and report_longitude between -180 and 180
        and (report_accuracy_meters is null or report_accuracy_meters between 0 and 1.7976931348623157e308))
);

alter table delivery_mission_idempotency_keys add constraint ck_rider_incident_parcel_transfer check (
    not report_parcel_transfer_requested
    or (event_type = 'ReportProblem' and report_holder is not null and report_holder = 'RIDER')
);
