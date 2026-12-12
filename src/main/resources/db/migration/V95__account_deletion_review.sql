alter table account_deletion_requests add column access_revocation_deferred boolean not null default false;

-- A pending request from an older release may not have locked the account yet.
-- Preserve access only when an active account still has a protected responsibility.
update account_deletion_requests as pending
set access_revocation_deferred = true
where pending.status in ('REQUESTED', 'UNDER_REVIEW')
  and exists (
    select 1
    from users affected_user
    where affected_user.id = pending.user_id
      and affected_user.is_active and affected_user.status = 'ACTIVE'
      and (
        (
            exists (select 1 from user_roles ur where ur.user_id = affected_user.id and ur.role_code = 'SUPER_ADMIN')
            and not exists (
                select 1
                from users other_owner
                join user_roles ur on ur.user_id = other_owner.id and ur.role_code = 'SUPER_ADMIN'
                where other_owner.id <> affected_user.id and other_owner.is_active and other_owner.status = 'ACTIVE'
                  and not exists (
                    select 1 from account_deletion_requests other_request
                    where other_request.user_id = other_owner.id
                      and other_request.status in ('REQUESTED', 'UNDER_REVIEW', 'APPROVED', 'COMPLETED')
                  )
            )
        )
        or exists (select 1 from relay_points hub where hub.operator_user_id = affected_user.id and hub.status = 'ACTIVE')
        or exists (
            select 1
            from merchant_memberships own_membership
            join merchants shop on shop.id = own_membership.merchant_id and upper(shop.status) = 'ACTIVE'
            where own_membership.user_id = affected_user.id and own_membership.active and own_membership.role_code = 'MERCHANT_OWNER'
              and not exists (
                select 1
                from merchant_memberships other_membership
                join users other_owner on other_owner.id = other_membership.user_id
                join user_roles ur on ur.user_id = other_owner.id and ur.role_code = 'MERCHANT_OWNER'
                where other_membership.merchant_id = shop.id and other_membership.user_id <> affected_user.id
                  and other_membership.active and other_membership.role_code = 'MERCHANT_OWNER'
                  and other_owner.is_active and other_owner.status = 'ACTIVE'
                  and not exists (
                    select 1 from account_deletion_requests other_request
                    where other_request.user_id = other_owner.id
                      and other_request.status in ('REQUESTED', 'UNDER_REVIEW', 'APPROVED', 'COMPLETED')
                  )
              )
        )
        or exists (
            select 1
            from couriers rider
            join delivery_missions mission on mission.courier_id = rider.id
            where rider.user_id = affected_user.id
              and mission.status in ('CREATED', 'OFFERED_TO_COURIER', 'ACCEPTED_BY_COURIER', 'PICKED_UP_FROM_SELLER', 'PROBLEM_REPORTED')
        )
      )
  );

create table account_deletion_reviews (
    id varchar(255) primary key,
    request_id varchar(255) not null references account_deletion_requests(id),
    actor_user_id varchar(255) not null,
    previous_status varchar(64) not null,
    status varchar(64) not null,
    reason varchar(1000) not null,
    completion_evidence varchar(255),
    idempotency_key varchar(128) not null unique,
    occurred_at timestamp(6) with time zone not null,
    constraint chk_account_deletion_completion_evidence check ((status = 'COMPLETED') = (completion_evidence is not null))
);

create index idx_account_deletion_reviews_history on account_deletion_reviews (request_id, occurred_at, id);
create trigger account_deletion_review_immutable before update or delete or truncate on account_deletion_reviews
    for each statement execute function reject_activity_journal_mutation();
