alter table relay_parcels add column rider_pickup_mission_id varchar(255);
alter table relay_parcels add constraint fk_relay_parcels_rider_pickup_mission
    foreign key (rider_pickup_mission_id) references delivery_missions (id);
alter table relay_parcels add constraint uk_relay_parcels_rider_pickup_mission
    unique (rider_pickup_mission_id);

alter table relay_parcels drop constraint chk_relay_parcels_status;
alter table relay_parcels add constraint chk_relay_parcels_status
    check (status in ('CREATED','DEPOSITED','PICKED_UP','COLLECTED_BY_SEQUO','COLLECTED_BY_COURIER',
        'DELAYED','RETURN_TO_SELLER_REVIEW','RETURNED_TO_SELLER','PROBLEM'));

alter table relay_custody_events drop constraint chk_relay_custody_events_type;
alter table relay_custody_events add constraint chk_relay_custody_events_type
    check (event_type in ('DEPOSIT','PICKUP','RELAY_RELEASE','SEQUO_COLLECTION','RIDER_PICKUP_RESERVED',
        'RIDER_COLLECTION','RETURN_DROPOFF','PROBLEM','DELAY','REVIEW'));
