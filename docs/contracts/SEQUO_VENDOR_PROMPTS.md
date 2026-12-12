# Sequo Vendor · 38 launch prompts

The launch test is a new shop going from sign-in and approval to a live customer storefront, then handling a real paid order from arrival through handoff. The same shop must be able to update its details and catalog, decline a new order, cancel an eligible accepted order, and see what happened to returns and payouts.

Run the prompts in order, one per task. Paste the shared instructions with each prompt, or ask the assistant to read this file and execute the indicated number. Prompt 01 records the current baseline. Prompts 02–16 get a new shop selling, 17–30 cover commerce and fulfillment, 31–35 polish daily use, and 36–38 verify launch readiness.

The current code already includes Google sign-in, merchant catalog writes, camera capture, store scheduling, bargaining responses, and the main order fulfillment actions. Use those paths as the starting point. The customer design guide, signed-contract source, and earlier incoming-order evidence give the baseline for the work. [Sequo UI patterns](../../../Sequo/UI_PATTERNS.md) · [MVP contract](contrat_mvp_sequo.tex) · [Order alert verification](../verification/vendor-incoming-orders-60s-15m-2026-11-09.md)

## Shared instructions for every prompt

```text
Work from /Users/muhirwagabooreste/AndroidStudioProjects/SequoService.
SequoVendor is the Android/iOS merchant app. Sequo is the customer app and
design reference. sequo-api owns commerce truth. Use sequo-admin, SequoRider
and SequoHub when the selected prompt touches their operations.

Execute only the selected numbered prompt. Read the repo instructions and
check each affected worktree first. Preserve existing changes and use
current controllers, DTOs, migrations, tests and app entry points as
evidence. Read the audit from prompt 01 when available. Reproduce working
behavior and extend it only where there is a gap. For a required missing
API, implement and test the merchant-scoped backend contract before wiring
the app. Keep app changes compatible with older persisted records.

Use the Sequo brand and components, French-first and complete English
resources, whole CFA amounts from the API, localized recoverable errors,
and server-confirmed state. Authorize and scope every merchant operation
on the server. Use synthetic data and existing local or staging fixtures
for development. Keep credentials, token values, customer PII and signing
material out of output and commits. Keep fixtures and production isolated.

Verify the real screen or API path, including the failure most likely to
break it. Report what you changed, what passed, what remains, and any
external setup needed. Scope the diff to this prompt. Keep production
data, live funds, private signing keys, and live deployment out of these tasks.
```

For app checks, use the relevant tasks from `SequoVendor/gradlew`, typically `:shared:testAndroidHostTest`, `:androidApp:compileDebugKotlin`, and `:shared:compileKotlinIosSimulatorArm64`. Use the real Vendor iOS Xcode scheme for changes involving Swift, entitlements, signing, camera, or push. Run targeted `sequo-api` Gradle tests for controller and cross-domain changes. Treat simulator runs, physical-device runs, and staging provider checks as separate evidence.

## Customer app → vendor work

| What the customer sees or does in Sequo | Vendor work to verify | Prompts |
| --- | --- | --- |
| Finds a shop through Market, search, or a product page | Publish the correct storefront name, area, imagery, visibility, and open status | 05–08, 16 |
| Browses product detail, gallery, saved items, search, or price filters | Keep merchant offers, approved photos, categories, price, stock, and shared references consistent | 09–16 |
| Chooses a size, measured unit, food option, or add-on | Configure selections and show the exact paid selections on the packing list | 13–15, 20, 24 |
| Negotiates an eligible price and checks out with it | Manage eligibility and offers, and honor the accepted amount and expiry | 17–18, 20 |
| Pays for a basket with one or several sellers | Receive only the paid lines belonging to the active shop | 19–21 |
| Tracks home delivery, consolidation, or relay pickup | Prepare packages, confirm the vendor handoff, and reflect the final delivery events | 24–28 |
| Sees an order refused, cancelled, or under review | Reconcile the affected merchant part, parent order, and payment outcome | 21–23, 28 |
| Requests a return and follows the refund | Give the vendor scoped return and financial visibility under Sequo’s operations policy | 29–30 |
| Receives status updates or sees an ETA | Keep notifications, availability, and timing consistent with backend state | 08, 26–28 |

Favorites, delivery discounts, referrals, and loyalty stay in Sequo. Verify their effects when they change checkout or the vendor’s order totals. Confirm active contracts before adding seller controls for ratings, promotions, or Click & Collect.

## 01 · Audit the actual customer-to-vendor flows

Read Sequo’s `CATALOG_AND_ORDERING.md`, `PRODUCT_VARIANTS_AND_UNITS.md`, `BARGAINING_FLOW.md`, `TEST_ORDER_FLOW.md`, `RETURNS_POLICY.md`, and the active screens and API clients. Trace Market and shop discovery, product detail, options, price negotiation, cart and payment, grouped orders, delivery, tracking, and returns to their Vendor and API counterparts.

Create one vendor readiness matrix with real screen names, source files, route verbs and paths, actor roles, and observable acceptance checks. Mark each path verified, implemented but unverified, incomplete, or awaiting policy or infrastructure. Compare with Vendor’s README and the older MVP gap report and flag stale entries. Record the current Google login, Apple integration gap, missing seller cancellation, onboarding and profile-edit gaps, and push status. Limit edits to the readiness matrix.

## 02 · Bring Vendor into the Sequo design system

Compare Sequo’s `UI_PATTERNS.md`, `SequoBrand.kt`, `SequoDesignSystem.kt`, `SequoTheme.kt`, and `ui/chrome` and `ui/components` with Vendor’s existing counterparts and `SequoVendorShell.kt`. Reuse the canonical shared source and align its palette, typography, spacing, surfaces, icons, app bars, sheets, forms, and status styles through Vendor’s integrations. Keep operational destinations easy to reach and preserve navigation back stacks and in-progress work.

Verify the primary navigation, screen headers, and standard loading, empty, offline, and error states in light and dark themes on Android and iOS. Use the existing brand assets and copy actual components where that fits Vendor’s code.

## 03 · Verify Google sign-in and real merchant sessions

Keep the current Google flow and login source working. Review Vendor’s `AuthApiClient.kt`, `AuthRepository.kt`, `VendorWorkspaceClient.kt`, secure stores, and session handling. Resolve vendor access through `/api/auth/me`, current merchant memberships, and server roles. Treat a signed-in user without a shop as an onboarding state. Keep demo mode explicit, with its own data and UI state.

Exercise successful Google login, provider cancellation, expired access with refresh, relaunch, revoked membership, sign-out, and account change. Confirm the app clears previous workspace data and that a live API failure shows a recoverable error.

## 04 · Port Sequo’s native Sign in with Apple

Use Sequo’s working `iosApp/iosApp/ContentView.swift` Apple presenter, its Apple entitlement, `AppleSignInResult.kt`, and auth client and session path. Port that pattern through Vendor’s `MainViewController.kt` into its shared auth UI. Use `POST /api/auth/apple/challenge` followed by the existing Apple social login route with the same device identity and supported auth source. Keep the notification app family separate from the login source. Use the resolved Vendor bundle ID and the existing Apple verifier audience allowlist, including Sequo’s current audience. Document the Vendor App ID, entitlement, provisioning, and environment values a maintainer needs to configure.

Verify nonce binding and replay handling, cancellation, missing email on later sign-ins, provider-link-required behavior, secure session restore, vendor role gating, and the unchanged Google path. Keep account linking explicit where the API supports it. Verify on a signed iPhone build when that configuration is available and record any remaining signing or provider dependency.

## 05 · Give a newly opened shop a real onboarding path

Trace `openMerchantWorkspace()`, `PartnerOnboarding.kt`, and `AdminEnrollment.kt`. Build a signed-in path for a person with zero shop memberships. Let them submit or resume the existing vendor application process, see review status and next steps, and enter the shop once an authorized operator provisions it. Support a distinct path for a person whose shop was already provisioned. If applicant status needs a new endpoint, bind it to the authenticated applicant and reuse existing application and enrollment records.

Keep approval and role grants in the audited admin workflow. Verify new, pending, approved, rejected, and already-provisioned states, duplicate submission, application privacy, and membership refresh after approval. Continue an approved owner into shop setup with their existing profile data.

## 06 · Make shop switching and permissions safe

Use `MerchantMembership.kt` and Vendor’s workspace models to display authorized shop names and roles in the workspace picker. Add or complete in-app switching and scope loading, drafts, notification links, finance, and in-flight requests to the signed-in user and shop. Map owner and staff capabilities to the API and existing operator-managed membership workflows. Offer staff management only for supported permissions and actions.

Verify one user with two shops, two users with different roles at one shop, and a removed staff member. Prove an old request, restored session, or deep link cannot show or modify a previous workspace.

## 07 · Let the owner edit the shop’s public details

Compare `MerchantStorefrontDto`, the merchant-party model and admin edits with Sequo’s shop cards and directory. Build a scoped profile editor and customer preview for supported public business fields such as name, description, area and contact information. Add merchant-owned logo and cover photo management where the storefront can display it. Keep legal, verification, commission, and private logistics fields in their existing authorization paths. Add a scoped API and migration for required missing public fields.

Verify that an owner’s save survives relaunch and appears on the correct shop in Sequo. Check field validation, interrupted image replacement, stale edits, and access by staff or another shop according to the agreed permissions.

## 08 · Set shop hours and stop or resume new orders

Finish Vendor’s existing `StoreContent.kt` and `VendorStoreApiClient.kt` flow using `GET/PUT /api/merchant/store`. Cover open status, accepting-orders control, weekly hours, dated exceptions, temporary closure, effective status, and reopening where the API supplies it. Preserve backend validation, update-version checks, audited reasons, and idempotent retry. Use the shop timezone for edits and previews.

Verify Sequo’s storefront and checkout reflect a real pause and reopening. A changed availability state must invalidate a stale checkout quote where applicable while leaving paid orders available for fulfillment. Verify legacy unconfigured stores and two staff members editing at once.

## 09 · Make the product list usable for a working shop

Use Vendor’s `CatalogContent.kt`, `CatalogApiClient.kt`, and `VendorCatalogRepository.kt`. Make active products, inactive products, missing photos, out-of-stock items, and drafts easy to find. Support useful search, filters, empty states, refresh, a visible new-product action, and a clear return to the list after editing. Check that the shop can see its own unpublished items using a safe scoped read if the public catalog source is insufficient.

Verify a new shop with zero products, a populated shop, and two merchants with similar listings. Check that a failed refresh preserves useful content and makes its age apparent.

## 10 · Complete product creation, editing, and draft recovery

Build on live create and patch under `/api/merchant/catalog/products`. Finish the editor for title, description, category, price in CFA, and server-supported selling and delivery fields. Reuse shared product suggestions and essential-product selection where available. Make a merchant’s offer distinct from its shared product master record. Save drafts with clear local/server status, recovery after relaunch, and scope isolation.

Verify that a retry after an interrupted create resumes the same product instead of creating duplicates. Test edit-and-reopen, French input, invalid fields, route permissions, and a stale editor on two devices. Keep an existing active offer usable while an edit is incomplete.

## 11 · Make product photo capture and upload reliable

Finish the existing native `CatalogCamera.android.kt` and `CatalogCamera.ios.kt` capture flow and multipart `/photos/camera` upload. Read `ProductMediaPolicy.kt` and `CatalogCameraMedia.kt`. Handle permission denial, cancellation, orientation, size limits, preview, progress, retry, and cleanup. Use server policy and readback for photo verification and freshness. Preserve a valid previous image if replacement fails.

Verify two real camera captures on Android and iPhone and an interrupted upload. Confirm the customer product card and detail render the persisted result. Cover storage unavailable, stale capture, and unauthorized product access.

## 12 · Manage product galleries and approved reference images

Trace Vendor’s `/photos` handling, API `CatalogGallery.kt`, and Sequo’s `ProductGallery.kt`. Let a merchant manage available images, cover selection, order, and removal where the backend supports them. Add any required scoped gallery operations first. Keep seller-specific photos on the approved camera path. For eligible generic sealed goods, let the merchant select an approved reference from the catalog.

Verify that the primary photo and gallery survive relaunch and appear in the intended order in Sequo. Test removing or replacing the cover, upload rejection, and invalid or restricted media. Preserve image-trust labels and references from the API.

## 13 · Configure general goods, units, and delivery attributes

Read `PRODUCT_VARIANTS_AND_UNITS.md`, the customer `ProductOptionsPanel.kt`, and Vendor’s selling-options code. Finish the supported size, color, pack, and measured-unit editor, including labels, price differences, availability, and the product’s weight and bulky-item fields where supported. Preserve stable selection IDs and use server quantity, quote and relay eligibility rules.

Verify representative apparel, packaged goods, and a measured item from the editor through customer product detail, cart, checkout quote, and the immutable paid order. Exercise invalid increments, disabled selections, and a relay-ineligible item where the active policy applies.

## 14 · Complete food options, extras, and preparation details

Use `FoodOptionsEditor.kt`, the existing merchant customizations endpoint, and the customer food ordering UI. Support required or optional groups, single or multiple choices, quantities and limits where supported, price deltas, sold-out options, and allowed preparation information. Keep supported customer notes and selected extras visible on the paid order. Retain compatibility with saved selections and prior orders when options change.

Verify a food order with a required choice and a paid extra, an unavailable extra, the correct CFA total, and the kitchen’s exact paid selections. Keep food editing consistent with preparation workflows and preserve general-goods variant behavior.

## 15 · Control product availability, stock, and lifecycle

Inspect the existing activate and deactivate calls, variant availability, fulfillment reservations, and any stock model. Provide reliable per-product and per-variant availability and stock counts only where the server can enforce them, with an explicit out-of-stock state. If quantitative inventory is missing and required, add a scoped server model and reconcile reservations, release, and concurrent checkout before surfacing counts. Provide reversible archive or deactivate and reactivate actions under the real API semantics.

Verify that inactivation and stock changes reach Sequo and that a stale cart gets an actionable update. Test two buyers taking the last unit if quantity limits exist, retries, and access to a paid order after its product is deactivated.

## 16 · Publish the first product and verify the customer storefront

Build a first-shop checklist using server-backed profile, availability, product, media, and approval state. Show exactly what a merchant can fix and link to that editor. Preview the real public representation. Give saved drafts, published offers, and temporarily paused shops distinct labels and actions. Verify the existing camera requirement and explicit activation for seller-specific products. Wire the preview and publishing outcome to stable shop and product references.

Use a new approved shop to create one listing and find it in Sequo’s Market directory, storefront, search, and product detail. Verify category, French and English display, gallery, price and orderability. Confirm an unpublished or unauthorized listing stays out of the public views and that reopening an eligible shop restores ordering.

## 17 · Give the seller control over which products can be negotiated

Trace `CommerceApi.kt`, `PersistedBargaining.kt`, Vendor’s product editor, and Sequo’s `ProductBargainingPanel.kt`. Finish the server-backed per-product bargaining switch and any supported private floor or policy controls. Explain eligibility in the editor and map the public hint to the API. Apply existing server rules to open threads and locked prices when settings change.

Verify that Sequo shows the action only for eligible products, that the buyer cannot read the private floor, and that toggling the setting leaves existing agreements governed by the server’s policy.

## 18 · Let the seller respond to a price proposal

Finish Vendor’s `core/negotiation` inbox and thread using the live `/api/bargaining/threads` reads and offers operations. Show the latest offer, whose turn it is, attempts, expiry, and server-allowed accept, decline, or counter actions. Use the existing expected-offer and idempotency contract, including stale-thread recovery. Refresh after operations and on resume. Add realtime notification delivery only through a supported event path with actual shop-member recipients.

Verify from a buyer and seller device that propose → counter → accept locks the expected price, preserves it into cart checkout for the allowed window, and expires safely. Cover simultaneous responses, duplicate retries, another shop, and thread history.

## 19 · Deliver verified-paid orders to the right shop

Trace Sequo’s `CartApiClient.kt` and checkout review through `CustomerCartCheckout.kt`, verified payment, and `MerchantFulfillmentController.kt`. Verify and repair the pipeline that creates one merchant part per relevant seller and delivers the correct snapshot into Vendor’s `MerchantFulfillmentRepository`. Reconcile state on resume, reconnect, refresh, and payment callback replay.

Verify that pending, failed, and expired payments stay out of the live merchant queue. From a mixed-shop basket, prove each shop sees its own part exactly once after payment verification, with the correct amounts, references, and server deadlines.

## 20 · Make the orders queue and order detail ready to work from

Improve Vendor’s `OrdersContent.kt` and fulfillment DTOs. Show incoming orders first, then in-progress, ready, handed-off, and closed history. Provide search by order reference and useful filters. Use stable human-readable references, visible deadlines, and clear next actions. Add a scoped read projection where needed for the immutable paid line titles, quantities and units, variants, food extras, allowed notes, package count, and seller-relevant fulfillment mode.

Verify that a seller can identify and prepare an order after a product was renamed, repriced, or removed. Check long order contents, absent legacy fields, separate shops, and the minimum customer information required for fulfillment.

## 21 · Let the vendor confirm or reject incoming orders

Complete and test the existing merchant accept and reject routes. Use clear confirm and reject actions, collect the required rejection reason, and present the server’s response in the queue and detail. Enforce valid pending state, membership, and deadline on the server. Handle duplicate taps, concurrent workers, timeouts, and refresh after a state conflict. Route grouped outcomes through the existing order and operations policy.

Verify expected behavior for accept, reject, acceptance near the deadline, and a request that completed after the client timed out. Check the customer history and notification, and retain the distinction between refusal, expiry, and manual cancellation.

## 22 · Implement a safe merchant cancellation contract

Read `MerchantFulfillmentService.kt`, `MerchantSubOrder.kt`, `MerchantResponseDeadline.kt`, and the checkout, dispatch, refund, and settlement services. Define the allowed merchant states and roles for cancelling an already accepted part. Use the established cancellation and operations policy. Where the product policy is undecided, document the decision needed and use a scoped operations-review request for cases whose downstream effects are uncertain. Keep pending-order rejection as its own transition.

Implement a server-authorized operation with a reason, actor, timestamp, stable retry key, conflict handling and audit history. Reconcile grouped siblings, active dispatch, stock reservations, sales, and notifications through the existing services. Preserve verified payment records and distinguish cancellation from provider-confirmed refund. Test solo, grouped, active-dispatch, after-handoff, duplicate, concurrent, and unauthorized requests.

## 23 · Add the vendor cancellation and review screens

After prompt 22, expose the permitted Cancel action in order detail and a Request review action where the server requires intervention. Explain the effect in concise French and English, collect the reason, confirm the applicable action, and show the actual result or pending review state. Handle network uncertainty by re-reading the server with the same operation identity. Keep actionable order history and the reference for later support.

Verify an accepted order cancelled from Vendor, a grouped or dispatched order routed to review, a stale screen, and a second staff member performing an incompatible action. Confirm Sequo shows the published result and an accurate refund state.

## 24 · Start preparation, pack items, and mark the order ready

Use the existing `start-preparation` and `mark-packed` actions. Make the paid item and options list practical for kitchen or shop use, make missing instructions clear, and support the server’s package-count contract. Where the existing logistics contract supplies package labels or references, expose them for the next handoff. Show preparation and ready-time information only when it is supported by authoritative snapshots.

Verify a one-package food order and a multi-package goods order. Include missing or invalid package counts, repeat submission, interrupted network, and accurate customer tracking after ready. Leave delivery and customer collection to their existing actors.

## 25 · Hand packages to the correct logistics or pickup flow

Trace `DeliveryReadinessDispatch.kt`, the existing merchant `handoff` action, and customer pickup confirmation through SequoRider and SequoHub where relevant. Show the merchant’s handoff next step, package count, safe reference, and route-specific information their role needs. Gate courier, grouped consolidation, relay, and Click & Collect UI on supported server states. If handoff requires logistics proof, reuse the existing authorized proof and reconciliation process.

Verify home courier and relay handoffs through the corresponding downstream actor. For supported pickup, keep the customer’s separate confirmation flow. Exercise late or duplicate handoff, grouped parts reaching ready at different times, and cancellation or review before the transfer.

## 26 · Make the incoming-order alert and deadline dependable

Build on `VendorIncomingOrderCoordinator.kt`, its native alert and receipt stores, and the existing server response policy. Use stored server deadlines. Current defaults are up to 60 seconds of ringing and 15 minutes total to respond, measured from verified-paid merchant-part creation. Preserve legacy snapshots. Make the alert accessible, offer an immediate route to the order, and keep it in the waiting queue after the sound ends.

Verify resume, simultaneous orders, dismissal, muted audio, sign-out, shop switch, and server expiry. Preserve the difference between silencing an alert and declining an order. Use the existing clock-controlled tests and installed-device harnesses.

## 27 · Deliver background notifications and secure deep links

Use Vendor’s notifications repository, device registration API, and `SEQUO_MERCHANT` notification family. Complete the Android FCM and iOS APNs/FCM device integration according to this project’s configured transport. Register and rotate tokens, revoke them on logout as appropriate, and scope inbox and push data to authorized recipients. Support tapped-notification routing after session restore, deduplication, preferences, and the existing polling fallback.

Verify foreground, background, and cold-open behavior on actual Android and iPhone devices with staging provider setup. Exercise permission denied, expired membership, stale notifications, and the wrong workspace. Record unprovisioned environments and keep lock-screen messages safe.

## 28 · Keep customer tracking and merchant state in agreement

Review `Sequo`’s `OrdersContent.kt`, `OrderTrackingProgress.kt`, and any equivalent checkout timeline alongside Vendor’s queue. Check that the parent order, merchant parts, and delivery legs represent the same progress without exposing internal notes or other merchants’ private information. Verify messages for accepted, preparing, ready, handed off, rejected, cancelled, and operations review. Represent refunds using the provider-confirmed state.

Test a single-shop order and a multi-shop order with one unfulfilled part. Include a grouped shipment whose consolidation leg finishes before final delivery. Fix proven mapping gaps where they originate and validate both apps after refresh.

## 29 · Give the vendor a scoped returns inbox

Start from Vendor’s `MerchantActivityApiClient.kt`, `GET /api/returns/merchant`, Sequo’s `CustomerReturnContent.kt`, and the API’s customer return policy. Show affected items, status, timestamps, required seller action if authorized, and the current effect on payout. Display server-computed return eligibility and custody. If the editor shows a return field the merchant cannot change under policy, surface it as read-only eligibility. Add scoped detail only if the existing merchant projection lacks information required to act.

Verify an eligible customer return through relay or the supported receipt path, Sequo inspection, and refund status. Verify restricted, expired, and mixed-shop returns. Keep physical receipt, inspection, and refund execution in their authorized operational flows.

## 30 · Show sales, fees, payment status, and payouts

Extend the existing merchant activity view using verified sub-order snapshots and `GET /api/settlements/merchant-payouts`. Explain gross sales, commission, seller net, adjustments, and payout stages using available values and permissions. Show the applicable period or reference and distinguish payment verified, payout pending or held, and payout confirmed. Include refunds and returns only once in the appropriate totals.

Verify a delivered sale, a merchant cancellation, a return under review, and a confirmed payout against API values. Check shop and role isolation, empty periods, and readable CFA totals. Keep payout initiation in its existing authorized workflow.

## 31 · Build the daily dashboard around seller priorities

Refine `DashboardContent.kt`, `MerchantActivityPanel.kt`, and store status summaries. Put incoming orders, response deadlines, preparation and handoff tasks first. Give a new operator one obvious path to opening the shop or adding a product. Offer useful shortcuts for stock, hours and negotiations, and relevant return or payout status. Show only counts the API or loaded order snapshot can justify.

Verify that a new seller knows the next step, a busy shop can immediately open an urgent order, and stale or partial data remains understandable during a poor connection.

## 32 · Finish account settings, help, and operational recovery

Complete Vendor’s account and settings paths for profile identity, active shop, language, light/dark/system appearance, device or notification preferences, and sign-out. Integrate approved seller help and support routes, with a way to share the shop or order reference when reporting an operational problem. Use the platform’s existing privacy and audited account lifecycle flows and protect shared shop ownership and access.

Verify persisted preferences, session loss, a denied permission, an unavailable service, and sign-out across accounts. Keep dev diagnostics and test controls in their intended builds.

## 33 · Harden retries, state changes, and merchant access

Audit actual write operations for catalog, shop settings, bargaining, fulfillment, and cancellation after the feature prompts. Use existing idempotency and expected-version mechanisms or add them where a partially completed operation would cause a duplicate or lost change. Reconcile interrupted saves and process death with a server read. Isolate cached data, previews, messages, and retries by workspace. Verify API permissions for owner, staff, and unrelated accounts.

Test lost responses, 401 refresh, 403, 429, partial media upload, slow connectivity, and concurrent devices. Verify that errors are actionable, money and lifecycle states stay authoritative, and logs keep sensitive material out.

## 34 · Make every important action accessible in French and English

Audit auth, onboarding, product editing, photo capture, orders, handoff, cancellation, returns, and settings. Fix untranslated or clipped copy, ambiguous button labels, screen-reader semantics, focus order, keyboard behavior, touch targets, contrast, status interpretation without color, and larger text layouts. Read deadlines, units, dates and CFA consistently. Make validation messages easy to find and maintain the platform’s back and sheet behavior.

Walk the critical flows with TalkBack and VoiceOver, large text, narrow screens, and both languages. Include the incoming alert, photo permission denial, and a long order with multiple options.

## 35 · Polish Vendor until it feels like Sequo

Compare current Sequo and Vendor screens side by side. Use the family brand and the existing canonical design system. Align typography hierarchy, surface colors, corners, separators, icons, image crops, and motion. Apply consistent primary buttons, save outcomes, error states, order chips, product rows, and empty states. Use merchant-focused layout density and remove filler that obscures work.

Capture comparable screenshots of onboarding, dashboard, order detail, shop editor, and product editor on both platforms. Review light and dark themes, keyboard-safe layouts, and compact screens. Run the existing shared design verification script, `sequo-api/scripts/mobile-design.py`.

## 36 · Prove the new-shop journey against the real apps

Use a fresh staging account and the reviewed onboarding workflow. Sign in, get the shop approved, edit the profile and hours, add a product, capture a real device photo, publish, and find the listing in Sequo. Place a synthetic paid order through Sequo, confirm it in Vendor, prepare, pack, and hand off through the supported logistics route. Check the customer timeline and merchant sales at the end.

Verify the journey on representative Android and iOS clients and record sanitized screenshots, server results, app builds, and verification commands. Reuse the repository’s guarded seed and payment fixtures. Fix scoped gaps found in the journey and repeat the affected path.

## 37 · Prove the difficult branches before launch

Extend the acceptance run with multiple shops, seller rejection, manual cancellation, deadline expiry, operations review, refund pending and confirmed, relay eligibility, grouped orders, bargaining, custom options, camera retry, returns, and payout isolation. Include a staff member who loses access mid-session and an interrupted or repeated mutation. Use the existing Android and iOS installed-device harnesses where applicable, plus API time controls for deadline boundaries.

Verify native Apple sign-in and background push with signed builds on physical devices and staging configuration. Reuse Vendor’s `scripts/build-acceptance.py` for supported acceptance targets. Record automatable cases, manual evidence, and genuine environment blockers separately. Re-run checks after each scoped fix.

## 38 · Prepare the release and its handoff

Audit the readiness matrix against the final implementation and refresh stale Vendor docs, API contract notes, and operational instructions. Validate release builds for Android and iOS, API compatibility, migrations and rollback, support and review handling, localization, and privacy declarations as applicable. Document the required staging or release configuration for Google, Apple, push, media, checkout, and observability using configuration names and safe placeholders.

Produce a compact release checklist with clear pass or fail evidence, owners of any external setup, and the remaining work before rollout. Confirm the new-shop flow, order confirm/reject/cancel, customer tracking, role isolation, returns, and payout visibility from a clean install. Build and verify release candidates in the authorized environment and leave distribution to the release owner.
