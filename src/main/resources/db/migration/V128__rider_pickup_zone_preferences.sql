create table rider_zone_preferences (
    courier_id varchar(255) primary key references couriers(id) on delete cascade,
    revision bigint not null check (revision > 0)
);

create table rider_zone_opt_outs (
    courier_id varchar(255) not null references rider_zone_preferences(courier_id) on delete cascade,
    zone_id varchar(64) not null,
    primary key (courier_id, zone_id)
);
