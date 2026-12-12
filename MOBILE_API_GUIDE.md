# Sequo API Guide For Mobile Apps

This file is a compact integration guide for Sequo mobile applications and AI coding assistants.
It describes the API that is implemented in this repository today. Read this file before proposing
mobile networking code.

## Important Notices

1. The current API base path is `/api`, not `/api/v1`. Do not invent `/api/v1` routes unless versioning
   is added later.
2. The backend accepts JSON request bodies only. Send `Content-Type: application/json` and UTF-8 JSON.
   `application/*+json` is also accepted. Multipart upload is not currently exposed.
3. Protected routes require `Authorization: Bearer <accessToken>`.
4. Money is an integer number of CFA francs. Never use floating-point values for money.
5. Dates and times are ISO-8601 values, preferably UTC, for example `2026-09-09T10:00:00Z`.
6. The backend does not use a universal `{ data, meta }` response envelope. Follow the response shape
   of each endpoint and do not unwrap responses automatically.
7. Some operational routes are intended for Sequo Hub/Admin applications, not customer applications.
8. A `401` means the access token is absent or invalid. A `403` means the role or ownership is wrong.
9. A `429` means rate limiting. Read `Retry-After` and wait before retrying.
10. Mutating operations that contain an idempotency field must reuse the same key when a mobile request
    is retried. Do not generate a new key for the same user action.

## Common HTTP Rules

| Situation | Expected behavior |
| --- | --- |
| Successful JSON request | Usually `200 OK`; some accepted asynchronous work returns `202 Accepted`. |
| No response body | `204 No Content`. |
| Invalid JSON or invalid fields | Usually `400 Bad Request`. |
| Missing/invalid authentication | `401 Unauthorized`. |
| Wrong role or resource owner | `403 Forbidden`. |
| Resource not found | `404 Not Found`. |
| Conflict such as duplicate account | `409 Conflict`. |
| Unsupported body type | `415 Unsupported Media Type`. |
| Too many requests | `429 Too Many Requests` plus `Retry-After`. |

Use an HTTP client that does not silently convert non-2xx responses into successful values.

## Authentication

All authentication routes are public, but still require JSON bodies.

| Method | Path | Body | Purpose |
| --- | --- | --- | --- |
| POST | `/api/auth/signup` | `email`, `password`, `name?` | Create an email account. |
| POST | `/api/auth/login` | `email`, `password` | Login with email and password. |
| POST | `/api/auth/login/social` | `provider`, `token` | Login with a social provider. Provider enum: `GOOGLE`, `FACEBOOK`, `APPLE`. |
| POST | `/api/auth/refresh` | `refreshToken` | Obtain a new access token. The refresh token is opaque, must be stored in secure mobile storage, and is rotated on every successful refresh. |
| POST | `/api/auth/logout` | `refreshToken` | Revoke the supplied refresh session; safe to call repeatedly. |
| POST | `/api/auth/logout-all` | Bearer access token | Revoke every refresh session for the authenticated account. |
| GET | `/api/auth/me` | Bearer access token | Read the authenticated user's safe profile fields. |
| GET | `/api/auth/sessions` | Bearer access token | List the account's refresh sessions without exposing tokens or hashes. |
| DELETE | `/api/auth/sessions/{sessionId}` | Bearer access token | Revoke one session belonging to the authenticated account. |
| POST | `/api/auth/forgot-password` | `email` | Start password recovery. The response is intentionally generic. |
| POST | `/api/auth/reset-password` | `token`, `newPassword` | Complete password recovery. |

Successful login/signup responses contain:

```json
{
  "accessToken": "...",
  "refreshToken": "...",
  "expiresIn": 3600
}
```

Store tokens in the mobile platform's secure storage. Never log access tokens, refresh tokens,
passwords, PINs, FCM tokens, or webhook signatures.

Authentication abuse protection is applied per IP and per safe hashed subject. Auth routes are limited
with a leaky-bucket policy and return a safe `rate_limited` response when exhausted.

## Admin Phone-Approved Login

These routes are for the Sequo Admin web application plus already-authenticated mobile apps. They are
not customer shopping flows. Mobile apps should surface pending requests only to users whose account can
approve admin access.

| Method | Path | Auth | Body/query | Purpose |
| --- | --- | --- | --- | --- |
| POST | `/api/admin-auth/login-requests` | No | `email`, optional `deviceLabel`, `browserInfo` | Admin web starts a phone-approved login request and receives a short display code. |
| GET | `/api/admin-auth/login-requests/{requestId}` | No | none | Admin web polls safe status: `PENDING`, `APPROVED`, `REJECTED`, `EXPIRED`, or `CONSUMED`. |
| POST | `/api/admin-auth/login-requests/{requestId}/exchange` | No | `code`, optional `deviceId` | Admin web exchanges an approved request and matching code for normal auth tokens. |
| GET | `/api/admin-auth/mobile/login-requests` | Bearer access token | none | Mobile app lists pending login requests for the authenticated eligible admin account. |
| POST | `/api/admin-auth/mobile/login-requests/{requestId}/approve` | Bearer access token | empty JSON body | Mobile app approves a pending request. |
| POST | `/api/admin-auth/mobile/login-requests/{requestId}/reject` | Bearer access token | optional `reason` | Mobile app rejects a pending request. |

Start response:

```json
{
  "requestId": "018f4b2a-6c55-7e2d-9f40-7a9f82c17411",
  "code": "ZXH-NVB",
  "expiresAt": "2026-10-12T09:15:00Z",
  "pollingIntervalSeconds": 2
}
```

Mobile pending request response:

```json
[
  {
    "requestId": "018f4b2a-6c55-7e2d-9f40-7a9f82c17411",
    "code": "ZXH-NVB",
    "deviceLabel": "Chrome on MacBook Pro",
    "browserInfo": "Chrome 141, macOS",
    "requestedAt": "2026-10-12T09:12:00Z",
    "expiresAt": "2026-10-12T09:15:00Z"
  }
]
```

Exchange response has the same token shape as normal auth plus the safe current-user profile. The
admin web session is registered with app source `SEQUO_ADMIN`.

Security rules:

- Display codes are short-lived, one-time use, stored as a verifier/hash, and encrypted for pending
  mobile display.
- The mobile approver must be an active eligible admin account matching the requested email.
- Approval/rejection endpoints never return tokens.
- Admin web UI must not show endpoint names, API base URLs, token values, debug errors, or stack traces.
- Clients must not log display codes, access tokens, refresh tokens, OAuth tokens, or device tokens.

## Customer Orders

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| POST | `/api/orders/process` | `OrderProcessingRequest` | Validate payment. Returns fulfillment records immediately when payment is validated, or records a pending checkout while waiting for provider confirmation. |
| GET | `/api/orders` | none | List orders belonging to the authenticated customer, newest first. |
| GET | `/api/orders/{orderId}` | none | Read one order, its lines, merchant sub-orders, and a safe timeline. Other customers receive `404`. |
| POST | `/api/orders/{orderId}/pickup-confirmations` | `idempotencyKey`, `proofMetadata?` | Confirm customer pickup/click-and-collect. |
| GET | `/api/orders/{orderId}/pickup-confirmations` | none | Read pickup confirmations for the authenticated customer. |

`OrderProcessingRequest` fields:

```json
{
  "checkoutId": "checkout-123",
  "customerId": "ignored-by-server",
  "serviceLevel": "Regular",
  "route": "FastDelivery",
  "lines": [
    {
      "productId": "product-1",
      "sellerId": "merchant-1",
      "sellerName": "Seller",
      "productName": "Rice",
      "category": "GeneralGoods",
      "quantity": 2,
      "unitPriceCfa": 1500,
      "negotiatedUnitPriceCfa": null,
      "photoEvidence": { "type": "GenericCatalogImage" }
    }
  ],
  "deliveryDistanceKm": 4.5,
  "referralCreditCfa": 0,
  "paymentProvider": { "value": "yas_togo" },
  "paymentReference": "provider-reference",
  "countryCode": "TG"
}
```

Important order enums:

- `serviceLevel`: `Regular`, `PrimeMonthly`, `PrimeMultiYear`.
- `route`: `FastDelivery`, `GroupedSequo`, `Pickup`, `PointDeRelai`.
- `category`: `Food`, `Perishable`, `GeneralGoods`, `GenericSealedItem`.
- `photoEvidence`: live camera evidence, `GenericCatalogImage`, `Missing`, or `GalleryUpload`.
  Seller-specific products require live camera evidence; gallery uploads are rejected.
- `paymentProvider.value`: `yas_togo` or `moov_africa`.

Related products:

- `GET /api/catalog/products/{productId}/related?limit=6` returns active products dynamically linked by the same catalog category.
- The target product is never included in the response. There is no manual related-products join table to sync.

The server replaces `customerId` with the authenticated user ID. A successful payment can return `200`;
a provider-pending payment can return `202`; a rejected order returns `400`.

`200 OK` means the payment is already validated and the response body is an `OrderFulfillmentResponse`.
The order, order lines, pricing snapshot, and merchant sub-orders are already persisted.

`202 Accepted` means the wallet provider has not validated the payment yet. The backend stores the pending
checkout request and pricing snapshot, then waits for the provider webhook. The mobile app should show a
waiting/payment-processing state for the same `checkoutId`; do not create a new checkout or mutate the cart
for the same user action. Until the webhook arrives, `GET /api/orders/{orderId}` may return `404` because
the customer order is not created yet. The order id is `SQ-<checkoutId>` unless `checkoutId` already starts
with `SQ-`.

When a signed Yas Togo or Moov Africa webhook later confirms the payment with matching provider,
`paymentReference`, and amount, the server creates the same fulfillment records that a `200 OK` checkout
would have created. If the webhook amount or payment reference does not match, the pending checkout remains
unfulfilled for operator/provider investigation.

## Delivery Tracking

| Method | Path | Query | Purpose |
| --- | --- | --- | --- |
| GET | `/api/delivery/tracking/{deliveryCode}` | required `orderId` | Read proof-redacted tracking for a delivery mission. |
| GET | `/api/consolidations/{manifestId}/tracking` | none | Read tracking for a dispatched final consolidation package. |
| GET | `/api/consolidations/{manifestId}` | none | Read the consolidation manifest when the caller is the customer owner or an operator. |
| GET | `/api/consolidations/order/{orderId}` | none | Read the customer's consolidation manifest by order. |

Customer `GET /api/orders` and `GET /api/orders/{orderId}` return buyer-visible merchant parts, timeline events, and delivery legs. `merchantSubOrders` includes the shop, package count, response state, and recorded acceptance, preparation, packing and handoff times. The part view excludes seller fees, net amounts, and internal refusal notes. The buyer endpoints also omit the pricing audit, private assignment details, raw PINs, and delivery proof.

`orderUnderReview` reflects a recorded operations review on an active paid order. It appears on both the buyer order and scoped merchant sub-order responses. `refundStatus` is `NOT_RECORDED`, `INSTRUCTION_RECORDED`, or `UNCONFIRMED`. Recording an instruction does not confirm a provider refund. A legacy `REFUNDED` order flag is insufficient to display a confirmed refund.

A delivery leg with `destinationType=SEQUO_CONSOLIDATION` and `status=HANDED_TO_SEQUO` has reached SEQUO custody. The grouped buyer order reaches `DELIVERED` after its final leg completes. The delivery list associates seller collection legs with the corresponding `merchantId` when available. The final consolidation delivery has no seller association.

## Merchant Fulfillment

These routes are for merchant owner/staff applications and authorized operators. A non-admin merchant
must send its own merchant ID and must be authenticated as that merchant.

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| GET | `/api/merchant/sub-orders` | `merchantId`, `status?` | List merchant sub-orders. |
| GET | `/api/merchant/sub-orders/{subOrderId}` | `merchantId?` | Read one sub-order. |
| GET | `/api/merchant/sub-orders/{subOrderId}/sla` | `merchantId?` | Read response and packing deadlines. |
| GET | `/api/merchant/sub-orders/{subOrderId}/escalations` | none | Read support escalations. |
| POST | `/api/merchant/sub-orders` | sub-order command | Create a sub-order; normally an admin/internal operation. |
| POST | `/api/merchant/sub-orders/{subOrderId}/accept` | `merchantId` | Accept the order. |
| POST | `/api/merchant/sub-orders/{subOrderId}/start-preparation` | `merchantId` | Start preparation. |
| POST | `/api/merchant/sub-orders/{subOrderId}/mark-packed` | `merchantId`, `packageCount` | Mark packages ready for pickup. `packageCount` must be positive. |
| GET | `/api/merchant/sub-orders/{subOrderId}/handoff` | `merchantId` | Read the scoped handoff state, package count, and safe references. A ready rider state requires an accepted linked mission. |
| POST | `/api/merchant/sub-orders/{subOrderId}/handoff` | `merchantId` | Read back an already recorded rider handoff for a legacy client. Before custody is recorded, the route returns a conflict. |
| POST | `/api/merchant/sub-orders/{subOrderId}/reject` | `merchantId`, `reason` | Reject the sub-order. |
| POST | `/api/merchant/sub-orders/{subOrderId}/escalations` | `reason`, `note` | Create an operator escalation. |
| POST | `/api/merchant/catalog/products` | product fields, optional `merchantId` | Create a product for the authenticated merchant. |
| PATCH | `/api/merchant/catalog/products/{productId}` | product patch fields | Update a product owned by the authenticated merchant. |
| POST | `/api/merchant/catalog/products/{productId}/deactivate` | none | Pause/deactivate a product owned by the authenticated merchant. |
| POST | `/api/merchant/catalog/products/{productId}/activate` | none | Reactivate a product owned by the authenticated merchant. |
| POST | `/api/merchant/catalog/products/{productId}/photos` | `source`, metadata | Prepare product photo metadata and return safe verification status. |

For home, relay, and grouped legs, the assigned rider records merchant pickup using the existing pickup proof route. Relay deposit and grouped receipts continue through their logistics workflows. For an existing paid `Pickup` order, the buyer confirms collection using the customer pickup endpoint. A review hold stops the affected transfer according to the order’s operations state.

Product photo metadata currently supports `LiveCamera` and `GenericCatalogReference`.
`GalleryUpload` and `WebImage` are rejected. Live camera submissions are metadata-only until binary
object storage is wired; the response marks them `PENDING_UPLOAD_STORAGE` with `storageReady=false`.
Generic catalog references are allowed only for `GenericSealedItem` products and require HTTPS URLs when
a URL is supplied.

## Courier And Operations Missions

These routes are used by Sequo Rider, Sequo Hub, and admin applications.

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| GET | `/api/delivery/missions` | `courierId?`, `status?` | List assigned courier missions or operational missions. |
| GET | `/api/delivery/missions/{missionId}` | none | Read a mission with ownership checks. |
| GET | `/api/delivery/missions/couriers/{courierId}/availability` | none | Read courier pause/availability; admin only. |
| POST | `/api/delivery/missions` | mission command | Create a mission; admin only. |
| POST | `/api/delivery/missions/dispatch-ready?limit=50` | none | Create missions from packed merchant sub-orders; admin only. |
| POST | `/api/delivery/missions/expire-stale` | expiry request | Expire stale offers/pickups; admin only. |
| POST | `/api/delivery/missions/couriers/pause` | `courierId`, `reason`, `pausedUntil?` | Pause courier; admin only. |
| POST | `/api/delivery/missions/couriers/unpause` | `courierId` | Unpause courier; admin only. |
| POST | `/api/delivery/missions/{missionId}/assign` | `courierId` | Assign courier; admin only. |
| POST | `/api/delivery/missions/{missionId}/reassign` | `courierId` | Reassign before pickup; admin only. |
| POST | `/api/delivery/missions/{missionId}/offer` | none | Offer mission to courier; admin only. |
| POST | `/api/delivery/missions/{missionId}/accept` | none | Courier accepts its offered mission. |
| POST | `/api/delivery/missions/{missionId}/pickup` | `proofMetadata?`, `idempotencyKey?` | Courier picks up from seller. Proof is required by workflow policy. |
| POST | `/api/delivery/missions/{missionId}/deliver` | `proofMetadata?`, `deliveryPin?`, `idempotencyKey?` | Complete direct delivery with proof and PIN validation. |
| POST | `/api/delivery/missions/{missionId}/delivery-pin` | `rawPin`, `expiresAt` | Create direct delivery PIN; admin only. Raw PIN is never returned later. |
| POST | `/api/delivery/missions/{missionId}/relay-deposit` | `proofMetadata?`, `idempotencyKey?` | Deposit parcel at a relay point. |
| POST | `/api/delivery/missions/{missionId}/relay-release` | `pickupCodeValidated`, `identityValidated`, `proofMetadata?`, `idempotencyKey?` | Complete relay release workflow. |
| POST | `/api/delivery/missions/{missionId}/problem` | `reason`, `idempotencyKey?` | Report a courier/mission problem. |
| POST | `/api/delivery/missions/{missionId}/cancel` | `reason` | Cancel mission; operator/admin. |
| POST | `/api/delivery/missions/{missionId}/force-problem` | `reason` | Force problem state; operator/admin. |
| POST | `/api/delivery/missions/{missionId}/resolve-problem` | `action`, `reason`, `replacementCourierId?` | Requeue or cancel a problem mission. |
| GET | `/api/delivery/missions/{missionId}/problem-resolutions` | none | Read resolution history; operator/admin. |

Rider mobile apps should prefer the scoped `/api/rider/missions` routes. They require the `COURIER`
role and automatically scope list/detail/action calls to the authenticated rider. Available pool offers
with no assigned courier are visible and can be claimed by `accept`.

| Method | Path | Body | Purpose |
| --- | --- | --- | --- |
| GET | `/api/rider/missions` | none | List assigned rider missions plus available unassigned offers. |
| GET | `/api/rider/missions/{missionId}` | none | Read one assigned mission or unassigned available offer. |
| POST | `/api/rider/missions/{missionId}/accept` | none | Claim/accept an offered mission. |
| POST | `/api/rider/missions/{missionId}/pickup/start` | none | Validate that pickup can start; no state change. |
| POST | `/api/rider/missions/{missionId}/pickup/complete` | `proofMetadata?`, `idempotencyKey?` | Complete seller pickup with proof. |
| POST | `/api/rider/missions/{missionId}/delivery/start` | none | Validate that final delivery can start; no state change. |
| POST | `/api/rider/missions/{missionId}/delivery/complete` | `proofMetadata?`, `deliveryPin?`, `idempotencyKey?` | Complete direct customer delivery with proof or PIN. |
| POST | `/api/rider/missions/{missionId}/relay-deposit` | `proofMetadata?`, `idempotencyKey?` | Deposit a relay-bound parcel. |
| POST | `/api/rider/missions/{missionId}/problem` | `reason`, `idempotencyKey?` | Report a rider-visible mission problem. |

Mission enums include `STANDARD`, `EXPRESS`, `PROGRAMMED`, `CLICK_COLLECT`, `RELAY` for mode and
`CUSTOMER_ADDRESS`, `RELAY_POINT`, `SEQUO_CONSOLIDATION` for destination. Mission states include
`CREATED`, `OFFERED_TO_COURIER`, `ACCEPTED_BY_COURIER`, `PICKED_UP_FROM_SELLER`, `DEPOSITED_AT_RELAY`,
`DELIVERED_TO_CUSTOMER`, `RELEASED_BY_RELAY`, `PROBLEM_REPORTED`, and `CANCELLED`.

## Consolidation

| Method | Path | Body | Purpose |
| --- | --- | --- | --- |
| POST | `/api/consolidations` | `manifestId`, `orderId`, `customerId`, `sellerPackages[]` | Create a manifest; admin/operator only. |
| POST | `/api/consolidations/{manifestId}/seller-packages/{subOrderId}/ready` | `merchantId`, `at?` | Merchant confirms its package is ready. |
| POST | `/api/consolidations/{manifestId}/seller-packages/{subOrderId}/collected` | `at?` | Operator records collection. |
| POST | `/api/consolidations/{manifestId}/transitions` | `event`, `at?`, `finalPackageId?` | Apply an admin consolidation transition. |
| POST | `/api/consolidations/{manifestId}/dispatch-final-package` | `customerDeliveryFeeCfa`, `courierFeeCfa`, `at?` | Create one idempotent final customer mission. |

Seller package fields are `subOrderId`, `merchantId`, `packageCount`, `ready`, and `collected`.
The final dispatch is only valid after all packages are collected and a final package ID exists.

## Relay Parcels

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| GET | `/api/relay/parcels` | `relayPointId`, `status?` | List parcels for a relay point. |
| GET | `/api/relay/parcels/{parcelId}` | `relayPointId?` | Read parcel; relay partners are scoped to their point. |
| POST | `/api/relay/parcels` | parcel creation command | Create eligible non-food parcel and reserve a free locker. |
| POST | `/api/relay/parcels/{parcelId}/pickup-code` | `codeId`, `rawNumericCode`, `rawQrNonce?`, `identityCheckRequired`, `expiresAt` | Create hashed pickup credentials. Numeric code must be six digits. |
| POST | `/api/relay/parcels/{parcelId}/release` | relay point, credential, identity, event/idempotency fields | Release parcel after code/QR and identity validation. |
| POST | `/api/relay/parcels/{parcelId}/problem` | `eventId`, `idempotencyKey`, `metadata` | Report a relay problem. |
| POST | `/api/relay/parcels/{parcelId}/return-to-seller` | `eventId`, `idempotencyKey`, `metadata`, `returnedAt?` | Admin closes an approved return-to-seller review. |
| POST | `/api/relay/parcels/storage-fees/assess` | `relayPointId`, `dailyFeeCfa`, `evaluatedAt?` | Assess delayed storage fees; admin only. |
| GET | `/api/relay/parcels/storage-fees` | `relayPointId` | Read fee assessments; admin only. |

Food and perishable parcels are rejected for relay pickup. Raw pickup codes and QR secrets are stored
only as hashes; mobile apps must never log them.

## SequoHub Counter API

These routes are for the SequoHub partner-shop application and operational admin tools. Relay partners are
scoped to their own hub id; admin and super-admin users can operate across hubs.

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| POST | `/api/hub/scan/resolve` | `hubId`, `credential`, `credentialType`, `idempotencyKey?` | Resolve a QR token, pickup code, package/deposit code, return id, or collection batch code to the next safe hub workflow action. |
| GET | `/api/hub/summary` | query `hubId` | Read lightweight counter state for the hub home screen. |
| POST | `/api/hub/lockers/{lockerId}/availability` | `relayPointId`, `status`, `reason?`, `expectedAvailableAt?`, `idempotencyKey?` | Mark a locker available, occupied, or temporarily unavailable. |
| GET | `/api/hub/opening-hours` | query `relayPointId` | Read weekly opening hours and temporary closure/opening exceptions. |
| PUT | `/api/hub/opening-hours` | `relayPointId`, `timezone`, `weeklyHours[]`, `exceptions[]`, `idempotencyKey?` | Replace the hub timetable and exception set. |
| GET | `/api/hub/control-state` | query `relayPointId` | Read the effective hub/service availability state for this authenticated hub. |
| POST | `/api/hub/control-state` | `relayPointId`, `target`, `status`, `reasonCode`, `staffMessage`, `customerMessage?`, `effectiveUntil?`, `actorType`, `source?`, `incidentReferenceId?`, `idempotencyKey` | Append an operations or approved automation control decision. Admin operations only. |
| GET | `/api/hub/control-state/history` | query `relayPointId`, optional `target`, optional `limit` | Read recent immutable control decisions for audit and staff support. |

`credentialType` values are `QR_TOKEN`, `PICKUP_CODE`, `PACKAGE_CODE`, `RETURN_ID`,
`COLLECTION_BATCH_CODE`, and `AUTO`.

Scan resolution responses include only safe operational fields: `workflowType`, `displayReference`,
`parcelId`, `returnId`, `collectionBatchId`, `lockerId`, `identityVerificationRequired`, `feeDueCfa`,
and `blockingReason`. They do not expose raw pickup PINs, QR secrets, phone numbers, full customer identity
data, or identity document details.

Locker `status` values are `AVAILABLE`, `OCCUPIED`, and `MAINTENANCE`. Maintenance requests must include
a reason such as `BROKEN_DOOR`, `JAMMED_LOCK`, `DIRTY`, `WRONG_CONTENTS`, or `OTHER`.

Opening-hour weekly entries use `dayOfWeek`, `isOpen`, `opensAt`, and `closesAt`. Closed days must omit
times. Temporary exceptions use `date`, `isClosed`, optional times, `reason?`, and `effectiveUntil?`.

Hub control `target` values are `HUB`, `LOCKER_INTAKE`, `CUSTOMER_PICKUP`, `CUSTOMER_RETURNS`,
`SEQUO_COLLECTION`, and `PLAN_B_DROP_OFF`. Control `status` values are `ACTIVE`, `PAUSED`, and
`DISABLED`. Reason codes are `RISK_REVIEW`, `PARTNER_SUSPENSION`, `CAPACITY_LOCK`, `FRAUD_SIGNAL`,
`MAINTENANCE`, `COMPLIANCE_REVIEW`, `EMERGENCY`, and `OTHER`.

Control-state reads return `effectiveMode`, the current hub state, service states, and `generatedAt`.
`effectiveMode` is one of `NORMAL`, `HUB_PAUSED`, `HUB_DISABLED`, `INTAKE_PAUSED_PICKUP_ALLOWED`, or
`SERVICE_RESTRICTED`. Mobile clients should keep enforcing the last known restrictive state while offline
until a fresh successful sync returns a less restrictive state. Partner staff can read state and history for
their own hub, but only Sequo operations can create decisions. `SEQUO_AI` and `SYSTEM_POLICY` actor types
must be backed by privileged server-side credentials; client apps must never send internal risk details in
staff or customer messages.

## Returns

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| POST | `/api/returns` | return request | Customer creates a return request. |
| GET | `/api/returns` | customer `customerId?`, operator `status?` | List own returns or operational returns. |
| GET | `/api/returns/{returnId}` | none | Read return with ownership checks. |
| GET | `/api/returns/orders/{orderId}` | none | Read returns for an owned order or an authorized operations order. |
| GET | `/api/returns/orders/{orderId}/eligibility` | none | Read owned-order eligibility and routing from the server. |
| GET | `/api/returns/merchant` | query `merchantId?` | Read returns for an authorized shop. Scope defaults to the sole shop in a merchant session. |
| POST | `/api/returns/{returnId}/relay-dropoff` | `relayPointId`, `rawReturnPin`, `idempotencyKey?`, `metadata?` | Relay records return drop-off. |
| POST | `/api/returns/{returnId}/collection` | `idempotencyKey`, `metadata?` | Sequo records collection. |
| POST | `/api/returns/{returnId}/physical-receipt` | `conditionAssessment`, `responsibility`, `idempotencyKey` | Sequo confirms physical receipt. |
| POST | `/api/returns/{returnId}/inspection` | `decision`, `conditionAssessment`, `responsibility`, `idempotencyKey` | Sequo records the inspection decision. |
| POST | `/api/returns/{returnId}/refund` | `amountCfa`, `idempotencyKey` | Finance admin records one refund instruction after accepted inspection. |

Customers submit `returnId`, `orderId`, and `reason`. The server validates the policy, calculates
the default 72-hour request window, and assigns the return credential for an eligible relay route.

The merchant inbox returns whole-order cases with each shop’s own paid product names, quantities,
and options. The fields `custodyState`, `sellerAction`, and the milestone timestamps reflect recorded
custody and current return routing. `eligibility` describes a new request for the order. The
`return_already_requested` code identifies an existing case. The inbox carries no customer
credentials, reason, refund amount, or operational notes.

`payoutEffect` summarizes the shop’s recorded settlement holds for this order. A refund instruction
records a finance decision. Provider submission and confirmation remain separate.

## Notifications

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| POST | `/api/notifications/devices/fcm` | `deviceId`, `fcmToken`, `appFamily`, `platform`, optional app metadata | Register or rotate an FCM device token. |
| DELETE | `/api/notifications/devices/{appFamily}/{deviceId}` | none | Revoke the current user's device token. |
| GET | `/api/notifications/inbox` | `includeArchived?`, `limit?` | Read the user's in-app inbox. |
| PATCH | `/api/notifications/inbox/{messageId}/read` | none | Mark notification as read. |
| POST | `/api/notifications/inbox/{messageId}/archive` | none | Archive notification. |
| DELETE | `/api/notifications/inbox/{messageId}/archive` | none | Unarchive notification. |
| GET | `/api/notifications/preferences/{appFamily}/effective` | query `eventType` | Read the effective channel preference for one notification event type. |
| PUT | `/api/notifications/preferences/{appFamily}` | `eventType`, `pushEnabled`, `inAppEnabled`, `smsEnabled`, `quietHoursStart?`, `quietHoursEnd?` | Save one notification preference for the authenticated user and app family. |

`appFamily` values: `SEQUO_CUSTOMER`, `SEQUO_MERCHANT`, `SEQUO_HUB`, `SEQUO_RIDER`, `SEQUO_ADMIN`.
`platform` values: `ANDROID`, `IOS`, `WEB`. FCM delivery is server-controlled; never send directly
from a mobile app with server credentials.

For SequoHub, relevant event types include `RELAY_PARCEL_DEPOSITED`, `RELAY_PICKUP_CODE_CREATED`,
`RELAY_PARCEL_DELAYED`, `RETURN_PIN_CREATED`, and `DELIVERY_PROBLEM_REPORTED`.

## Account And App Preferences

| Method | Path | Body/query | Purpose |
| --- | --- | --- | --- |
| POST | `/api/account/deletion-requests` | `reason?`, `confirmation`, `idempotencyKey?` | Request authenticated account deletion. |
| GET | `/api/preferences` | optional query `appFamily` | Read authenticated user's app preferences. Defaults to `SEQUO_HUB` when omitted. |
| PATCH | `/api/preferences` | optional query `appFamily`; body `theme?`, `language?`, `quickScanOnOpen?`, `soundFeedback?`, `largeLockerLabels?` | Update safe user/app preferences. |

Account deletion is not immediate hard delete. It creates an audited request so retained operational records
can remain available where required. The confirmation string must be `DELETE_MY_ACCOUNT`.

Preference `theme` values are `SYSTEM`, `LIGHT`, and `DARK`. Preferences must not contain secrets, QR
tokens, pickup codes, or private customer data.

## Payment Webhooks

These are provider-to-server routes, not mobile-app routes.

| Method | Path | Required headers | Body |
| --- | --- | --- | --- |
| POST | `/api/payments/webhooks/yas_togo` | `X-Sequo-Webhook-Timestamp`, `X-Sequo-Webhook-Signature` | JSON provider event. |
| POST | `/api/payments/webhooks/moov_africa` | same | JSON provider event. |

Webhook JSON fields are `eventId`, `checkoutId`, `paymentReference`, `amountCfa`, `status`, and
`occurredAt`. The signature is HMAC-protected, timestamp-limited, replay-protected, and idempotent.
Mobile applications must not call these routes.

## Admin, Commission And Settlement

These routes belong to Sequo Hub/Admin applications and must not be placed in customer navigation.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/admin/monitoring/operations` | Operational counts for orders, missions, relay, returns, and settlements. |
| GET | `/api/commissions/merchant-overrides/{merchantId}` | Read merchant commission override; admin only. |
| PUT | `/api/commissions/merchant-overrides/{merchantId}` | Set `commissionRateBps` and optional `reason`; admin only. |
| DELETE | `/api/commissions/merchant-overrides/{merchantId}` | Clear commission override; admin only. |
| GET | `/api/settlements/merchant-payouts` | Query `merchantId`, optional `status`; merchant/admin scope. |
| GET | `/api/settlements/ledger` | Query `sourceType`, `sourceId`; admin only. |
| POST | `/api/settlements/merchant-payouts/evaluate-eligible` | Optional query `evaluatedAt`; admin only. |

Merchant payout reads require current membership in the requested shop. A payout includes its source paid part, package receipt, eligibility and due dates, recorded workflow stage, and active holds. The `adjustments` list contains signed-by-direction corrections linked to that shop’s merchant payable posting. Each entry supplies its own reference, amount in whole CFA, and posting time. Keep adjustments separate from the original gross, commission, and seller net.

`transferStatus` is `NOT_INTEGRATED` for current accrual workflow states. Imported `SentToProvider` and `Paid` rows read as `UNCONFIRMED` because no provider confirmation record exists. Return requests, holds, and refund instructions carry separate states and do not post a payable adjustment on their own. Merchant fulfillment snapshots flag no-funds orders with `testOrder=true`.

## Health

| Method | Path | Auth | Purpose |
| --- | --- | --- | --- |
| GET | `/actuator/health` | No | Liveness/health response. |
| GET | `/actuator/health/**` | No | Health detail endpoints when enabled by configuration. |

## Mobile Implementation Checklist

- Use one shared HTTP client and one authentication interceptor.
- Add `Content-Type: application/json` to every request with a body.
- Add `Authorization: Bearer ...` to every protected request.
- On `401`, refresh once, then retry the original request once; avoid infinite refresh loops.
- On `429`, honor `Retry-After` and apply client-side backoff.
- Persist and reuse idempotency keys for retried actions.
- Display server error codes and messages safely; do not expose stack traces.
- Treat enum values as exact strings, including capitalization.
- Never trust client-supplied customer IDs, merchant IDs, roles, fees, or ownership claims.
- Never put admin, settlement, webhook, or provider-secret operations in a customer mobile app.
- Keep this file beside the mobile project and update it when an endpoint contract changes.

## Current Limitations

The following are not mobile-ready API contracts yet: WebSocket/STOMP realtime messaging, Firebase
provider delivery configuration, real Yas/Moov payment initiation adapters, persisted merchant staff
membership, customer address management, and a complete product/catalog browsing API. Do not create
mobile calls for these features based only on the design documents; wait for implemented controllers.
