alter table delivery_missions add column offer_attempt bigint not null default 0;

update delivery_missions set offer_attempt = 1 where status = 'OFFERED_TO_COURIER';

create table delivery_offer_declines (
    id varchar(255) not null primary key,
    mission_id varchar(255) not null references delivery_missions(id) on delete cascade,
    offer_attempt bigint not null,
    courier_id varchar(255) not null references couriers(id),
    declined_at timestamp with time zone not null,
    constraint uk_delivery_offer_declines_attempt unique (mission_id, offer_attempt, courier_id)
);
