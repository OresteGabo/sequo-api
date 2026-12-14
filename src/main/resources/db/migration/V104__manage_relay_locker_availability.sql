alter table relay_locker_grids add column active boolean not null default true;
alter table relay_lockers add column admin_blocked boolean not null default false;

-- Early lockers could have a grid ID before grid records were introduced.
insert into relay_locker_grids (id, relay_point_id, grid_code, label, created_at, updated_at)
select missing.grid_id, missing.relay_point_id,
       'MIGRATED-' || cast(
           coalesce((
               select max(cast(substring(g.grid_code, 10) as numeric(54, 0)))
               from relay_locker_grids g
               where g.relay_point_id = missing.relay_point_id and regexp_like(g.grid_code, '^MIGRATED-[1-9][0-9]{0,53}$')
           ), 0) + row_number() over (partition by missing.relay_point_id order by missing.grid_id)
           as varchar(55)),
       'Locker grid', missing.created_at, missing.updated_at
from (
    select l.relay_locker_grid_id as grid_id, min(l.relay_point_id) as relay_point_id,
           min(l.created_at) as created_at, max(l.updated_at) as updated_at
    from relay_lockers l
    where not exists (select 1 from relay_locker_grids g where g.id = l.relay_locker_grid_id)
    group by l.relay_locker_grid_id
    having count(distinct l.relay_point_id) = 1
) missing
join relay_points p on p.id = missing.relay_point_id;

create index idx_relay_parcels_locker_custody on relay_parcels (locker_id, status);
