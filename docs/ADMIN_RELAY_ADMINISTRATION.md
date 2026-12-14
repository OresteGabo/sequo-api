# Relay administration and SEQUO physical receipt

Signed scope: clauses16 and108 permit the existing simple relay web module;56–58 cover approved rerouting, exclusions and code/QR plus identity validation;59 excludes physical storage hardware;60–61 retain conditional fees strictly after8 days and explicit review/disposition at30 days;126 permits SEQUO or rider deposit;127–130 require credentials, operator withdrawal and custody/deadline history.

The existing rider deposit/release/returns policies remain authoritative. This addition supplies setup and SEQUO confirmation through the current authenticated admin website; it introduces no provider transfer, hardware command, storage tariff, automatic disposition, identity-image collection or new role grant.

## Routes

Locker reads and daily operations use the existing Operations, Staff manager and Owner permissions. Site configuration and operator assignment retain their existing restrictions. Setup and mutation responses use `Cache-Control: no-store`. Prefix: `/api/admin/web/relay-sites`.

| Method/path | Request / response |
| --- | --- |
| `GET /` | Recorded relay points with locker counts for the hub switcher. Availability follows the locker and grid intake settings. A damaged locker with a stored parcel contributes to both the broken and occupied counts. |
| `GET /{id}/setup` | `{site,grids,slots,history}`. Grids include their intake state and exact revision. Each slot reports its recorded state, current custody and whether it can accept deposits under its grid and locker settings. History contains up to 50 recorded setup and receipt operations. |
| `POST /` | `{name,latitude,longitude,city?,neighborhood?,landmark?,reason,idempotencyKey}`. Generates a server site ID; no operator is assigned. |
| `PATCH /{id}/details` | Same site fields plus exact site `expectedUpdatedAt`. Established sites with slots cannot be relocated; complete legacy unknown coordinates or create a new site for a physical move. |
| `POST /{id}/slots` | `{lockerCode,gridId?,expectedUpdatedAt,reason,idempotencyKey}`. Uses the selected site-owned grid, or the default grid for existing callers. The locker code is unique within the site. The expected timestamp belongs to the site. |
| `PUT /{id}/slots/{slotId}/availability` | `{status:AVAILABLE|MAINTENANCE,maintenanceReason?,expectedUpdatedAt,reason,idempotencyKey}`. A locker may be marked out of service while its recorded parcel remains in custody. Verified pickup or collection is required before restoring an occupied locker. Unverified legacy occupancy requires a custody review. |
| `PUT /{id}/grids/{gridId}/availability` | `{active,expectedUpdatedAt,reason,idempotencyKey}`. Timestamp belongs to the selected site-owned grid. Pausing intake applies to the whole grid. Reopening it leaves any individual locker hold in place. |
| `POST /{id}/deposits` | `{missionId,lockerId,expectedMissionUpdatedAt,expectedSlotUpdatedAt,physicalReceiptConfirmed:true,reason,idempotencyKey}`. Confirms actual SEQUO physical relay receipt after an authorized recorded rider pickup. |

Mutations return `{record,operation,parcelId?,mission?}`. `operation` contains ID, site ID, action, authenticated actor, reason, stable retry key, before/after state maps and server time. Reasons are required and bounded to1000 characters. Timestamps must be sent exactly as read; do not normalize away PostgreSQL precision. Keys bind actor/action/site/source/payload/reason/revisions. Exact replay is checked before freshness, returns canonical operation plus current state and never rewinds later edits. Changed intent/actor/target conflicts.

V58 adds only an append-only `relay_administration_operations` table. No existing records, applied migration checksums, fee history, pickup credentials or operator assignments are rewritten. A unique key protects competing create attempts; a racing conflict must refresh/retry the same key. Site/slot operations also recheck replay after acquiring their authoritative row locks.

## Eligibility and custody

A new site appears in checkout after it has an operator, valid coordinates, suitable opening hours, the required services enabled and at least one deposit-ready locker. A locker counts toward capacity when its grid accepts deposits, its own state allows intake and it has no recorded parcel in custody. Checkout, rerouting and physical deposit check this centrally. A physical deposit locks the site and locker so it cannot race with a grid pause or another deposit.

V104 adds persisted grid intake and administrator locker holds. It supplies missing grid records where existing lockers establish the same site ownership. It preserves recorded locker codes and parcel custody. Report an unexpected item with the unrecorded-contents reason to hold the locker for investigation. Use the existing receipt and pickup or collection workflows to establish and clear recorded occupancy. A grid or locker intake hold leaves authorized pickup and collection available under their existing rules.

SEQUO receipt requires a paid active persisted order, the mission's existing relay destination, recorded pickup and PICKED_UP_FROM_SELLER state with no open problem. Actual slot ownership, free capacity, current revisions and the existing food/perishable/sensitive exclusions are checked under the normal custody transaction. This action cannot force rider acceptance/pickup, change destination/assignment or validate a customer handoff. Normal mission, parcel, slot, customer credential and settlement transitions commit together. The actual administrator is recorded in mission receipt proof, parcel deposit history and the new operation audit; the assigned rider is retained. Fees and any accrued rider liability retain the existing policy; no provider transfer is implied.

The legacy raw `POST /api/relay/parcels` is now unavailable for new HTTP custody. It previously trusted client locker availability, source references and deposit timestamps. After normal role/site checks it returns400 `relay_guided_deposit_required`, directing callers to the assigned-rider or SEQUO receipt workflow. Runtime client search found no normal client caller; legacy records and internal service fixtures remain supported for reads, withdrawal and overdue decisions. Their historical unknown actors are preserved; new internal deposits can supply a server-owned actor without adding any actor field to the HTTP DTO.

The Hub slot-availability HTTP route locks an existing site-owned slot and checks parcel custody and administrator holds. A relay operator cannot create an occupied record manually or clear an administrator hold. Hub reads use the same grid availability and custody as Admin.

## Admin panel

`RelayAdministrationPanel.vue` accepts the existing authenticated `request` function and `actorId`; it emits `changed` after confirmed readback. It uses required reasons, explicit target/consequence confirmation, frozen actor-scoped pending payloads, exact server-operation/history readback and safe reload/retry. Pending drafts use `sequo_relay_admin_pending:<actorId>` and are cleared by the parent on logout. Malformed, mismatched-site or mismatched-mission responses never become current editable previews.

Open Relay points, select a site and open Lockers to see the available, occupied and out-of-service lockers. Select a locker for its condition and actions. The hub name opens a searchable list with locker counts and keeps the current tab when switching hubs. Open the grid action when changing whether that grid can receive parcels.

Operator assignment remains the existing guarded management route. Code/QR validation, identity confirmation, overdue review and seller return remain in the selected relay operator module. No dedicated Hub application or physical locker integration is claimed.

## Verification

- `AdminRelayAdministrationHttpTest`: site and grid scope, role denial, exact retry, stale changes, grid pause and reopening, broken and occupied locker handling, verified pickup while intake is paused, and the existing physical receipt requirements.
- `CustomerCartCheckoutHttpTest`: a site with no usable capacity is omitted. Rider receipt and pickup use the same centrally recorded grid and locker state.
- `RelayOperatorHttpTest`: existing two-site ownership, guessed IDs, credential issue/release, wrong proof, one-time/concurrent release, overdue history and operator-controlled disposition, using explicit internal legacy fixtures.
- `HubMobileControllerTest`, `HubMobileServiceTest`: existing scoped operator and supported internal behavior.
- `H2V51FlywayCompatibilityTest` validates the current schema. `RelayLockerAvailabilityMigrationTest` tests the PostgreSQL upgrade with recorded grids, a broken locker and an occupied legacy locker.
- Admin contract tests, type/build and `scripts/relay-administration-browser-check.cjs`: confirmation cancellation, frozen retry/readback failure, site/slot forms, physical receipt, lost-response reload recovery, actor history and expired-session clearing.

Exact commands, counts and limitations are recorded in the task's local evidence report. No staging, production, live fixture data, provider or physical device was mutated by these checks.
