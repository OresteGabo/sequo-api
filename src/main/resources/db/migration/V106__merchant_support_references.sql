create table merchant_support_references (
    merchant_id varchar(255) primary key,
    support_reference varchar(17) not null,
    constraint uk_merchant_support_reference unique (support_reference)
);
