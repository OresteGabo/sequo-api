alter table admin_party_changes drop constraint chk_admin_party_action;
alter table admin_party_changes add constraint chk_admin_party_action
    check (action in ('SET_WORKFORCE', 'ASSIGN_OPERATOR', 'REMOVE_OPERATOR', 'ASSIGN_COURIER',
        'REASSIGN_COURIER', 'OFFER_MISSION', 'UNPAUSE_COURIER', 'ASSIGN_POLICY', 'RIDER_RELEASE_ASSIGNMENT'));
