alter table merchant_storefronts
    add column description varchar(1000),
    add column contact_email varchar(254),
    add column contact_phone varchar(16),
    add column logo_asset_id varchar(36),
    add column cover_asset_id varchar(36);
