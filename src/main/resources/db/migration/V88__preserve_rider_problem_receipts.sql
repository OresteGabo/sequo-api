alter table delivery_mission_idempotency_keys add column request_fingerprint varchar(64);
alter table delivery_mission_idempotency_keys add column report_holder varchar(32);
alter table delivery_mission_idempotency_keys add column report_reason_code varchar(40);

create index idx_mission_idempotency_event_recorded
    on delivery_mission_idempotency_keys (mission_id, event_type, created_at desc);
