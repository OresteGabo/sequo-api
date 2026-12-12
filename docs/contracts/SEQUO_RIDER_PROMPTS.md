# Sequo Rider · 24 launch prompts

The launch test is an approved rider signing in, receiving a real API mission, deciding whether to take it, finding the pickup and destination, and closing the mission with the required proof. A failed delivery has a clear next step and a recorded parcel holder. Completed missions and recorded earnings are visible after relaunch.

Run one prompt at a time in order, together with the shared instructions. Prompts 01–05 establish access and mission intake, 06–08 cover offer decisions and cancellation, 09–16 cover fieldwork and exceptions, and 17–24 cover reliability and release. Use the existing Rider app and live API as the starting point. Local Android evidence already covers sign-in with a scoped account, offer polling, acceptance, pickup, PIN delivery, relay deposit after a reroute, and recorded pay. Verify those paths in the actual release environment. [Rider MVP status](../../../SequoRider/docs/CONTRACT_MVP_PROJECT_STATUS.md) · [MVP contract](contrat_mvp_sequo.tex) · [Rider acceptance builds](../../../SequoRider/ACCEPTANCE_BUILD.md)

## Shared instructions for every prompt

```text
Work from /Users/muhirwagabooreste/AndroidStudioProjects/SequoService.
SequoRider is the Android/iOS courier app. sequo-api owns mission, custody,
dispatch and earnings state. Use Sequo, SequoVendor, sequo-admin and the
deployed relay operator interface to verify the relevant handoffs.

Execute only the selected numbered prompt. Read the repo instructions and
check each affected worktree. Preserve current edits, including work in
progress on Rider session renewal and the route UI. Confirm registered
controllers, stored states and app call sites before making changes.
Keep an existing passing flow and fix the smallest gap. When a missing
write is essential, add a scoped, tested backend action before calling it
from the app. Preserve compatibility with missions already in progress.

Keep the app small. Use the existing Sequo design on Android and iOS, clear
French and English copy, one obvious action at each step, and external Maps
for directions. Leave route optimization, continuous GPS, connected lockers
and provider transfers outside this pack. Use server-confirmed snapshots
for access, mission status, proof, and whole CFA amounts.

Verify the real screen or API path and its most likely failure. Use isolated
fixtures or authorized staging data. Keep PINs, locker codes, phone numbers,
addresses, tokens and signing keys out of logs and shared evidence. Keep
production data, live funds and live deployment out of these tasks.
Report the behavior verified, any gap fixed and any dependency still open.
```

Use the relevant Rider tasks, typically `:shared:testAndroidHostTest`, `:androidApp:compileDebugKotlin`, and `:shared:compileKotlinIosSimulatorArm64`. Run focused API tests for contract changes and native-device checks for Maps, push, signing, or accessibility. Treat fixture, staging, simulator, and physical-device results as distinct evidence.

## Handoffs to prove

| What the rider needs | System that supplies or confirms it | Prompts |
| --- | --- | --- |
| Approved account and permission to take new work | Admin enrollment, auth, courier eligibility and availability | 02–03 |
| Correct mission for a paid order with packages ready | Sequo checkout, Vendor packing, API dispatch | 04–06 |
| Decline an offer or release an accepted pickup | API dispatch and operations recovery | 07–08 |
| Find and receive packages | Vendor, Sequo operations, or authorized relay operator | 09–11 |
| Deliver to a customer, relay, or Sequo consolidation point | Recipient proof, relay custody, or operations receipt | 12–14 |
| Resolve a failed delivery with the parcel accounted for | Rider incident, operations decision, authorized receiving actor | 15–16 |
| See the correct mission and earnings after a restart | Rider API, customer tracking, and remuneration ledger | 17–20 |

## 01 · Verify the baseline and define the smallest launch scope

Read Rider’s current MVP status, `ACCEPTANCE_BUILD.md`, and the contract’s Annex A.4. Trace `SequoRiderShell.kt` and `RiderMissionApiClient.kt` to `RiderMissionController` in `DeliveryMissionController.kt`. Follow one paid customer order through Vendor readiness, dispatch, pickup, and each supported destination. Check which actions are available to riders, dispatchers, and relay operators.

Record a compact checklist with exact API routes, mission states, permitted actors, and what was verified on each platform. Mark existing behavior, actual gaps, and infrastructure dependencies. Use this checklist for the rest of the pack and keep the audit limited to documentation.

## 02 · Make approved rider login and recovery dependable

Use `RiderAuthScreen.kt`, `AuthRepository.kt`, `RiderSessionRequests.kt`, and the existing Google sign-in and secure session stores. Verify the normal provider path with an approved courier provisioned through `AdminEnrollment.kt` or the supported partner workflow. Use server roles and courier identity for access. For a signed-in person who cannot take missions, explain their approval status or next step. Keep fixture sign-in isolated.

Verify approved login, account without a courier role, suspension or paused access as defined by policy, cancelled login, expiry, relaunch during an active mission, account switch, and sign-out. Verify one session renewal under concurrent requests. Keep the existing provider path as the launch baseline.

## 03 · Show availability and eligibility for new work

Read `CourierAvailability.kt` and existing dispatcher roles. Show the rider’s effective status and a human-readable reason when they cannot take new assignments. Add a minimal rider-scoped status read if the existing availability route is operations-only. Add a rider-controlled ready or unavailable setting only if the launch dispatch model needs it. Make it a scoped server preference that filters eligible new offers and respects suspension, fleet, and capacity. Leave capacity and workforce management with operations.

Verify that an unavailable rider receives no new work but retains their current mission and proof actions. Check suspended, newly approved, salaried, and independent riders. Keep the current dispatcher-controlled model usable if no self-service toggle is required.

## 04 · Load actual API missions and show the right queue

Build on `GET /api/rider/missions`, scoped detail, and Rider’s existing foreground polling, resume, and manual refresh. Show offered missions and active work clearly, with history reachable separately. Trace the paid order and packed-ready part through `DeliveryReadinessDispatch.kt` and the existing operations Assign and Offer actions. Use the same server eligibility for list, detail, and accept wherever an offer is shared. Keep recipient details limited to when the rider needs them.

Verify a newly dispatched offer appears without relaunch, a claimed or expired offer disappears, an assigned mission survives relaunch, and a different rider cannot open its private details. Keep live API errors explicit and demo data isolated.

## 05 · Make offer and route screens clear at a glance

Use `SequoRiderShell.kt`, `ActiveRouteScreen.kt`, and `RiderMissionStep.kt`. On an offer, display the short mission reference, pickup and destination area, package count, and any trustworthy timing or estimated pay the API provides. On an active mission, lead with the current step, place, and one main action. Keep manual refresh and a clear way to get help. Use a server expiry only when the contract supplies it. Avoid adding Start taps for endpoints that only check the current status.

Verify the offer, assigned pickup, destination, problem, and completed states on a small phone. Use a saved history snapshot to check missing legacy fields. Present a readable unavailable state when an offer changes while its detail is open.

## 06 · Accept an offer exactly once

Finish the existing `POST /api/rider/missions/{id}/accept` flow. Use the server to resolve ownership, fleet, capacity, and current offer eligibility. Check concurrency when two riders claim one offer and when one rider accepts two offers. Prevent duplicate taps and show the active route only after confirmed assignment. On failure or an uncertain response, refresh the mission and open the assigned route if the server already accepted it for this rider.

Verify one rider accepting twice, two riders claiming the same shared offer, an expired or reassigned offer, and a timeout after commit. Confirm exactly one assignment and consistent dispatch and Rider states afterward.

## 07 · Let the rider decline an offer

Add the smallest rider-scoped decline action that fits the dispatch contract. In a shared offer, record and hide or suppress the offer for the declining rider for that offer attempt while leaving it available to others. For a targeted offer, use the dispatch flow to release or requeue it as appropriate. Capture a reason only if operations uses it. Keep customer order, payment, and parcel state intact.

Verify a second rider can still accept, an already claimed offer responds safely, and a decline survives refresh and relaunch. Check duplicate submit, expiry, and a legitimately reoffered mission.

## 08 · Let the rider release an accepted mission safely

Add a scoped Cancel mission action for eligible accepted missions before pickup. Collect a reason and use existing dispatch recovery to release or requeue the mission with an audit record. Put the pickup and cancellation race under a single server-controlled state check. Once the parcel is in the rider’s custody, offer Report a problem and follow the authorized recovery path. Keep the existing operations-only cancellation protected.

Verify accepted-then-cancelled, pickup winning the race, repeat submit, another rider, and a lost response after commit. Confirm the customer order stays active as appropriate, the next rider can be assigned, and custody is never lost from the record.

## 09 · Give the rider directions and a way to contact the right person

Inspect `DeliveryMissionPersistence.kt` rider route projection and the Rider DTO mapping. Show the authorized pickup or destination address with neighborhood, landmark, pin when available, and concise handoff instructions. Open the installed Maps app using the pin or address, with address copy as fallback. Use an existing authorized contact action or operations contact. Limit recipient contact information to the assigned rider and relevant step.

Verify both platforms with a pin, landmark only, missing address details, and no Maps app available. Check the rider can return to the same step after launching directions and that old or unassigned routes do not expose private contact details.

## 10 · Pick up a parcel from a merchant

Start from Vendor’s packed-ready action, the mission detail, and Rider’s `/pickup/complete` action. Show the merchant, package reference and expected count, and the proof the route actually needs. Ask for the existing custody note or supported proof, confirm only when the parcel is physically received, and check readiness and rider ownership on the server. Establish how the Vendor handoff and rider pickup relate in the current flow before adding any extra tap. Provide a clear issue action for closed, unavailable, incomplete, or damaged pickup.

Verify a newly packed order passes from Vendor to the assigned rider once. Exercise wrong assignment, absent proof, a count mismatch, and a repeated submit after interruption. Check both workspaces show the same custody outcome.

## 11 · Pick up from Sequo or a relay when assigned

The signed Rider journey includes pickup from a merchant, Sequo, or a relay. Trace how current API supported mission types identify pickup sources. Reuse the same pickup form with source-specific site name, instructions, package reference, and proof. If a promised source lacks an operator-to-rider custody transfer, add that minimal contract with the existing site-scoped holder and assignment checks.

Verify one pickup from Sequo and one from a relay through their real operator interfaces. Check the parcel leaves the prior holder only after authorized transfer. Keep rider collection distinct from the final customer’s relay-release action and from generic pickup with a free-form note.

## 12 · Deliver to the customer with server-validated proof

Finish `/delivery/complete` with the existing `DeliveryPinService` and route proof rules. Verify how the recipient securely receives the PIN in normal operation. Reuse authorized issuance and add a minimal recipient-scoped delivery path if required by the launch flow. Where a PIN is required, enforce it across the relevant write routes. Ask for it only at the applicable step and keep it ephemeral. Use a stable idempotency key and server result before showing delivery complete. Give the rider an actionable response for an incorrect or expired PIN, unavailable recipient, or unsupported destination.

Verify wrong PIN preserves rider custody, correct proof completes once, and a retry or stale screen cannot duplicate events or ledger entries. Check the customer sees Delivered and the return window begins only when the backend considers the delivery complete.

## 13 · Deposit at the assigned relay

Use Rider’s `/relay-deposit` action and `RelayFulfillment.kt`. Show the assigned relay and parcel reference, use the stored route, and collect the required storage-slot code and proof. Submit the deposit as one idempotent custody change. Give the rider a useful error when the site or slot is wrong, unavailable, or closed, with an operations path for a different destination.

Verify correct site and slot, wrong site, occupied slot, duplicate attempts, and a lost response. Confirm the parcel becomes ready for customer collection. Verify the separate customer release through the deployed relay interface, including code and identity checks.

## 14 · Complete a grouped-order handoff at Sequo

Use `ConsolidationController.kt`, the existing manifest, and the Rider `SequoReceipt` step. Show the package reference, receiving location, and whether the receipt is awaiting operations confirmation. Let the authorized receiver record physical custody, then refresh Rider. Keep the final sealed package as a separate server-assigned mission and reuse the normal destination flow for its rider.

Verify two sellers’ packages, authorized receipt of both, and dispatch and pickup of the separate final mission. Confirm the customer tracking screen keeps the order in progress during first-leg collection and updates after the final handoff.

## 15 · Report a field problem and keep the active parcel visible

Use `POST /api/rider/missions/{id}/problem` for realistic cases such as a package missing or damaged at pickup, an unreachable recipient, an unclear address, or a full relay. Use short localized reasons and a concise note where needed. Display who currently holds the parcel, the next safe action, and how to reach operations. Keep incidents with unresolved custody visible in active work.

Verify an incident before pickup and an incident after pickup. Refresh after operations resolves either one and show the actual new route or instruction. Check duplicate reports, weak connectivity, and a second rider attempting to act.

## 16 · Recover a failed delivery without losing custody

Trace existing operations problem resolution, relay reroute, and supported parcel receipt or return paths. If a recipient is absent, show the next authorized action and let operations reassign a pickup, approve an eligible relay reroute with customer approval, or direct a physical return as policy allows. Present the new destination only after server confirmation and require an authorized recipient for any new transfer. Keep product-return inspection and refunds in their existing workflows.

Verify one post-pickup recovery end to end through the actual receiving actor. Prove a courier-held parcel cannot be silently requeued or closed. If the assigned return path lacks a custody contract, keep operations responsible for the exception and expose the rider’s pending instructions.

## 17 · Recover from weak network, session expiry, and restart

Build on `RiderSessionRequests.kt` and the existing read and write policies. Preserve the active mission reference across relaunch, refresh on resume and reconnect, and mark cached data clearly when the API is unavailable. Reconcile a timed-out mutation by reading the mission and replaying only with the same operation identity where supported. Prevent actions while mission ownership is uncertain. Keep proof fields out of persistent offline storage.

Verify a connection drop before and after a pickup or delivery write, expired auth during a mission, process death, two devices, and switching riders. Use a small recovery path without building a general offline sync engine.

## 18 · Notify riders about offers and mission changes

Keep the foreground API refresh as the baseline. Verify existing Rider inbox and preference support. If dispatch expects riders to respond with Rider in the background, wire existing `SEQUO_RIDER` events and native device registration for that workflow. Publish to the authorized recipient, use a mission reference to refresh on tap, and show fresh availability if the offer was claimed or expired. Clear registration on account change according to the existing auth contract.

Verify foreground updates. For background dispatch, verify Android and iPhone with provider setup on physical devices, including permission denied, expired offer, and logout. If background delivery is unavailable, exercise the dispatcher’s agreed fallback and report the launch impact.

## 19 · Give the rider reliable mission history

Use `HistoryScreen.kt` and the rider-scoped API snapshots. Show the short mission reference, time, route type, and final outcome. Distinguish home delivered, handed to relay, handed to Sequo, declined or cancelled where returned by the API, and unresolved problems. Show concise authorized summaries rather than raw internal metadata. Keep ongoing missions in active work and format dates in the rider’s locale.

Verify relaunch after a completed home, relay, or consolidation leg. Check a cancelled assignment, incident under operations review, historical missing fields, and another rider’s private history. Keep mission references separate from pay ledger references.

## 20 · Show recorded earnings with the right meaning

Use `RiderPayoutApiClient.kt`, `PayoutScreen.kt`, and `GET /api/rider/payouts/summary` and `/history`. Show server-recorded independent earnings and relevant held or corrected amounts in whole CFA. Label estimates on offers separately. Keep salaried work clear and preserve any legitimate historical freelancer earnings after a workforce change. Display transfer information only to the extent the API verifies it.

Verify one payable independent completion posts exactly one credit, one salaried completion posts zero per-delivery credit, and repeated delivery proof leaves balances intact. Use an earning-enabled isolated fixture for this check.

## 21 · Polish the field UI and essential settings

Reuse Sequo’s canonical design system and Rider’s existing navigation. Make offers, active work, history, earnings, and account easy to reach. Keep the next action visible on small screens and variants clear under large text. Use concise French and English, recognizable states, readable forms, keyboard-safe PIN entry, and obvious offline, retry, sign-out, and support actions. Remove inactive scanner controls and other placeholders from the field flow.

Verify critical screens in light and dark themes, at large text size, with VoiceOver and TalkBack. Review screen captures on Android and iOS, and run `sequo-api/scripts/mobile-design.py` to check the shared design source.

## 22 · Prove the direct delivery journey against the real API

In an isolated or approved staging environment, sign in through Rider’s normal release path with an approved courier. Use Sequo to place a synthetic paid order, Vendor to mark it packed, and operations to offer it through the real dispatch controls. Have Rider accept, open directions, confirm physical pickup, and deliver with a securely issued PIN. Check Customer tracking, Vendor and admin records, and Rider history.

Verify rejection of a wrong PIN and safe retry after a network interruption. Record build identities and sanitized API results. Run an earnings check with the appropriate isolated ledger fixture and verify both Android and iOS release targets separately.

## 23 · Prove the relay, grouped, and exception journeys

Run the supported paid relay flow through rider deposit and the deployed relay operator’s customer release. Exercise merchant, Sequo, and relay pickup source handling and a grouped order through operations receipt and final dispatch. Include an offer declined by one rider and claimed by another, cancellation before pickup, an unavailable recipient, and post-pickup recovery through an authorized recipient.

Verify the owner of the parcel and customer-visible status at each handoff. Use `Sequo/TEST_ORDER_FLOW.md` where applicable, `RelayOperatorHttpTest`, and the repository’s guarded fixtures. Treat no-funds staging flows and earning-enabled tests as different evidence.

## 24 · Prepare the minimum release handoff

Update the readiness checklist with environment, build, and results for each launch path. Use `SequoRider/ACCEPTANCE_BUILD.md` and the existing acceptance scripts to validate APK and iOS builds and confirm their API target and auth environment. Verify signed device behavior when the approved signing and provider setup is available. Record who handles approval, assignment, incident recovery, relay receipt, and earnings questions.

Confirm an approved rider can sign in and complete the core journey on the devices intended for launch. Document any remaining dependency, its owner, and the evidence needed to clear it. Keep advanced dispatch features outside this release.
