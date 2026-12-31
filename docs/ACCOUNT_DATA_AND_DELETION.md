# Customer account data and deletion requests

Normal Sequo Settings exposes **About Sequo**, **Download my data**, and **Delete my account**. About shows the native version/build and the existing policy links. Guests see About, but not private account actions.

## Export format

Authenticated `POST /api/account/data-export` takes optional `devicePreferences` (language, theme, largerText, tapFeedback, pinnedCategories, categoryUsage). User ownership always comes from the authenticated principal; client-supplied user IDs cannot select another account. The response is an attachment with `application/zip` and `Cache-Control: no-store`; no public export URL or bearer token is written into the archive.

The ZIP includes:

- `START_HERE.html`: readable, escaped, offline report; browser Print can produce a PDF.
- `data.json`: reusable structured records, format version, timestamp and customer-app scope.
- `data.txt`: a UTF-8 text copy.
- `attachments/`: original stored product photos referenced by the customer's own cart/order items.
- `README.txt`: scope, exclusions and interpretation of attachment availability.

Explicit ownership predicates and field allowlists cover profile, all saved addresses (including inactive), account/provider/device metadata, cart/options, pending checkouts and saved destination snapshots, orders/items/prices, seller preparation, deliveries/parcels/events/storage charges/pickup confirmations, returns, negotiations/messages, notifications/preferences/delivery status, subscriptions/benefits/referral credits and deletion requests. Device-local shopping preferences are included separately, labelled as device supplied.

Authentication credentials, refresh/push token material, PIN/pickup secrets, internal security/fraud records, other users' private data and merchant/hub/rider business workspaces are excluded. Photos are current catalog bytes, not historical proof of purchase or physical handoff. External/static image references without DB bytes are listed as reference-only; the server never fetches client-controlled URLs. Customer attachment uploads are not currently a supported product feature.

Interactive archives are capped at 10,000 records per section and 48 MiB of expanded content. Limits fail explicitly with 413 rather than silently producing an incomplete ZIP. Large accounts need an assisted, ownership-checked export; the app does not claim that an assisted-export request has been submitted. Downloads are limited to three per user per hour per API instance. The snapshot uses a read-only repeatable-read transaction. No export blob is retained by the server. iOS uses the Files document exporter and Android uses the existing system document saver; success is shown after native save completion, not merely after opening a chooser. Temporary iOS files are removed on completion/cancellation.

## Requesting deletion

Sequo, Sequo Hub and Sequo Vendor ask for one explicit confirmation. Customers can download a copy of their data first. The authenticated request is `POST /api/account/deletion-requests` with confirmation `DELETE_MY_ACCOUNT`. The user ID comes from the authenticated session.

The API records or reuses the active request. When access removal can proceed immediately, it disables the account and revokes Sequo sessions and notification-device tokens in the same transaction. Existing blocking requests in `REQUESTED`, `UNDER_REVIEW`, `APPROVED` or `COMPLETED` also block access without a batch update of user records. The API accepts a request from the last active Owner, a sole merchant owner, an assigned hub operator, or a rider with a current mission, and defers revocation while the required handover is pending. The receipt exposes this as `accessRevocationDeferred`. The submitting app clears its local session and shows a receipt. Before confirming, people can cancel and continue using their account.

The receipt confirms submission. Permanent erasure requires separate processing, including review of open orders, disputes and any records that must be kept.

For Vendor Apple revocation, set its native bundle ID in both `APPLE_CLIENT_ID` (preserving the other allowed audiences) and `APPLE_REVOCATION_CLIENT_ID`. Provide the Apple team and Sign in with Apple key IDs, the scoped private key and the independent token-encryption key through the deployment secret store. Keep the encryption key available until all stored grants encrypted with it are processed. Verify exchange and revocation with a disposable Apple test account before relying on the provider flow.

## Processing after sign-out

1. Assign an authorized person to monitor the restricted admin deletion queue. Record when a request was received and provide a way to follow up through verified support after sign-out.
2. Review obligations for open orders, payouts, disputes, audit and financial records. Erase or anonymize personal data with no remaining retention basis. Keep only the necessary fields for a documented purpose and period. Account status changes alone leave the data in place.
3. Include linked identity providers in the review. Vendor sends Apple’s one-time authorization code with its nonce-bound sign-in. When enabled for its verified client ID, the API exchanges the code and stores the Apple refresh token encrypted. Sequo queues revocation when it removes account access, including after any approved handover. The worker retries until Apple confirms revocation, then removes the stored token. Older accounts without an Apple grant still follow the Sequo deletion process. Explain Apple’s manual revocation option for those accounts. [Apple token revocation guidance](https://developer.apple.com/documentation/technotes/tn3194-handling-account-deletions-and-revoking-tokens-for-sign-in-with-apple)
4. Track the applicable response deadline, verify erasure and send completion confirmation through the verified contact channel. Publish the approved processing time before production rollout. Apple permits manual processing and asks for an estimated time and a confirmation on completion. Togo’s Law 2019-014 sets out the rights and timing obligations in Articles 46–49. [Apple account deletion guidance](https://developer.apple.com/support/offering-account-deletion-in-your-app/) · [Togo’s official text](https://numerique.gouv.tg/wp-content/uploads/2020/01/Loi-n-2019-014-du-29-octobre-2019-relative-a-la-protection-des-donnees-a-caractere-personnel-in-JO29102019.pdf#page=11)
5. Publish the SEQUO website's `/confidentialite#account-deletion` and `/en/privacy#account-deletion` sections and use the public URL in Play Console. Verify that the monitored contact accepts requests without requiring the app or a signed-in session. [Google Play account deletion requirements](https://support.google.com/googleplay/android-developer/answer/13327111)

All Admin tiers can view queue metadata. The queue API supports filtering by status and paging through older requests. An Owner can open a review, approve or decline a submitted request, cancel a request, or record completion after actual processing. Each decision records the reviewer, previous and new statuses, reason and timestamp. A different Owner reviews requests submitted by an Owner. Approval applies any deferred access revocation once the relevant handover has been completed. After rejection or cancellation, an Owner can separately restore an account that was already locked. Recording completion requires a reference to the verified processing. The review action does not erase account data or contact the requester.

## Verification

- Isolated HTTP tests exercise ownership, export redaction and limits, and account lockout after confirmation. The account regressions cover concurrent requests, other devices, old credentials, sign-in, queued push and existing realtime subscriptions.
- The full test relay journey additionally exports a delivered order, its item and mission, without creating money movements.
- Client contract tests exercise authenticated ZIP download, preferences, request status and exact deletion confirmation serialization.
- Runtime translation coverage checks every declared string in both selectable languages. This also repairs six cart labels missing from the earlier manual lookup maps.

### Deployed verification, 2026-11-10

Backend source `e6d06f86648049e5d94164c1149d172f50d14e52` is deployed as `sequo-api:account-data-20261110`; JAR SHA-256 `b0858860d1c71672e9d1c8e87f493d6351f71e47f29e04d72f524a3e046e66d8`. The previous configuration and a database backup were retained privately before activation. No schema migration was needed; existing auth/payment configuration was preserved. Public health, readiness and deployed artifact identity passed.

The live fictional customer successfully downloaded a valid owner-scoped archive containing completed orders, with no-store and no forbidden secret columns. Status retrieval passed; the temporary verification session was logged out. [Non-secret verification receipt](verification/account-data-export-2026-11-10.json). No live deletion request was submitted. Backend checks passed 5 isolation/privacy/contract tests plus the completed-order journey/export test; client download/confirmation and full translation coverage tests passed. Android and iOS compilation passed; the signed normal iPhone app was built and installed. Native Files interaction still needs a human save/cancel exercise; compilation/installation is not a claim that a user saved an archive.
