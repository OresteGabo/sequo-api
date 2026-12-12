create table customer_loyalty_awards (
    order_id varchar(255) primary key references customer_orders(id),
    customer_id varchar(255) not null references users(id),
    points integer not null check (points > 0),
    earned_at timestamp with time zone not null,
    available_at timestamp with time zone not null,
    constraint chk_loyalty_award_available check (available_at >= earned_at)
);

create index idx_loyalty_awards_customer_available on customer_loyalty_awards(customer_id, available_at);

alter table delivery_benefit_applications
    add column loyalty_points_applied integer not null default 0 check (loyalty_points_applied >= 0),
    add column loyalty_points_discount_cfa integer not null default 0 check (loyalty_points_discount_cfa >= 0);
