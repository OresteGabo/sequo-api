# Sequo Product Library

## Product identity

The catalog has three levels.

| Record | Example | Owner |
| --- | --- | --- |
| Product family | Eau | Existing shared catalog taxonomy |
| Packaged item | One 500 mL bottle of a particular brand and formulation | Sequo Admin |
| Shop offer | Shop A sells that bottle for 300 CFA | The shop |

A case of twelve bottles has a different packaged item ID from a single bottle. Package form, per-unit content, inner pack count, brand, and variant distinguish packs. The optional barcode supports lookup at the applicable packaging level. Family names and aliases support broader search.

The nullable association on a shop offer is additive. Existing families and offers continue to support discovery and checkout. Customer carts, orders, receipts, and returns retain their shop offer identity. Net contents are stored on the packaged item, and the offer can carry the gross weight used for delivery.

## Operator workflow

Sequo staff enter packaged items, brands, and product families individually using the Admin forms.

1. Open Product Library in the Catalog workspace. Find or create the brand, choose an existing category, and select or create a product family within it.
2. Enter the product name, variant, package type, per-unit amount, unit, and pack count. Add the barcode and localized description when verified.
3. Save the draft, then upload a JPEG of the exact pack. Authorized Admin staff can preview draft photos and review the cover.
4. Approve the cover and resolve the remaining publication requirements. Publish to make the pack available to shops.
5. Review missing-item requests. Respond to the submitting shop and point it to the relevant published item when resolved.

A published pack can receive ordinary copy and image corrections. A change to brand, formulation, packaging, amount, or selling unit calls for a new packaged item. Retirement stops selection for new offers. Existing linked offers retain access to their metadata and approved media and follow the normal offer and shop visibility rules.

Admin mutations follow server-side role checks and use revisions and retry keys. The API records a standard audit reason automatically for new brands and first packaged-item drafts. Staff enter a reason when correcting an existing draft, editing a published item, publishing, or retiring an item. Brand edits also require a reason. Product-library publication and shop-offer publication are separate actions.

## Seller workflow

Open Add product and choose a pack from the Sequo catalog. Confirm the exact size, variant, and unit count. Enter the shop price, stock state, and any allowed commercial or delivery fields, then save an offer. The catalog supplies the approved photos and locked pack details. A linked offer uses one fixed selling unit. Shops can request a missing pack or create a custom offer when the product belongs in the shop-specific catalog flow.

Each shop can have one current offer for a particular packaged item. Archiving an offer preserves it for history and allows the shop to list the pack again. A retry of the original create request returns its original offer. Pack approval, stock state, and shop eligibility are evaluated through their respective workflows.

The offer image URLs use the existing scoped catalog gallery routes, including public visibility checks and private seller preview authorization. Inherited library photos have their own source and carry no camera-verification evidence.

## Main API surfaces

- Published packaged items are listed at GET /api/catalog/packaged-items. Exact item details and approved image reads are under the same namespace.
- GET /api/catalog/packaged-items/barcode?code= resolves a full 8-, 12-, 13-, or 14-digit GTIN as text. It returns MATCHED with one published item and its approved cover, NOT_FOUND, or CONFLICT. Equivalent leading-zero forms find the same pack. A case code and its single-unit code can resolve to different packs. Unsupported or incomplete codes receive HTTP 400 with `catalog_library_barcode_unsupported`.
- GET /api/catalog/packaged-items/{id}/offers returns the published package and a zero-based page of public offers linked to its exact ID. Active shops with visible storefronts can appear even when ordering is paused or stock is depleted. Available stock appears first, followed by item price and stable shop and product identifiers. Each result carries the existing sellable product ID for the cart. Fees and delivery times still use the existing location-aware checkout calculation.
- Admin item, brand, family, and missing-request actions are under /api/admin/web/catalog/packaged-items, /packaged-brands, /packaged-families, and /packaged-item-requests.
- Scoped merchant requests use /api/merchant/catalog/packaged-item-requests with the active merchant ID.
- The existing merchant product create route accepts a published productLibraryItemId. Catalog responses include that association and the item display fields.

V113 creates the library tables and the nullable offer association. Existing offer identities and photos require no data backfill. The customer comparison and reviewed links use the same exact packaged-item IDs.

## Find a research suggestion

The Admin Product Library shares a read-only research snapshot with active administrators, staff managers and super admins. Pass the item ID and dataset revision back when staff selects a suggestion.

- `GET /api/admin/web/catalog/packaged-items/suggestions` accepts `q` for name, alias, brand or a full GTIN, and an optional `barcode` for exact verified code lookup. Filters are `category` and `completeness` (`COMPLETE`, `INCOMPLETE`, `NEEDS_REVIEW`). Pass a zero-based `page` from 0 to 10,000 and a `limit` from 1 to 50. The default limit is 24. Restart paging if the dataset revision changes.
- `GET /api/admin/web/catalog/packaged-items/suggestions/{id}?datasetRevision=…` returns the selected suggestion and its current catalog comparisons. A changed snapshot returns HTTP 409 with `product_library_suggestion_stale`. An unknown ID in the current revision returns HTTP 404.

The page returns `datasetRevision`, `items`, `page`, `limit` and `hasMore`. Each item carries the `suggestion` and `matches`, which separates the live brand, exact item and up to four near items. Evidence identifies confirmed, missing and conflicting fields. `COMPLETE` refers to pack identity evidence. Publication still needs the required editor fields and an approved cover. Display names and aliases as text and use the live brand ID for form submission.

When staff explicitly creates an individual draft, use the existing create route and send the reviewed editor values. Clients can include `"suggestion": {"id": "tgo-pack-example", "datasetRevision": "<revision returned by search>"}`. The selection is validated before a new write. A missing ID in the current revision returns HTTP 409 with `product_library_suggestion_withdrawn`. The server uses the ordinary draft validation, audit, revision and retry rules. Existing clients can omit the selection.

Install a snapshot with a reviewed software release. The bundled snapshot contains the 100 approved pilot suggestions. The [pilot scope](../scripts/product-library-pilot-v1.json) records the exact IDs from the staff shortlist and the SHA-256 of the reviewed research v1 manifest. The projection verifies all release inputs against the manifest and includes a pilot ID only when the release supports its exact packaging and availability in Togo without a conflict. An expansion requires a newly approved scope and a software release.

The service builds an in-memory index from the bundled snapshot. The pilot has its own dataset revision. Disable Suggestions with `sequo.product-library.suggestions.enabled=false`. A disabled, absent or invalid snapshot produces an empty page with a null revision.

```sh
python3 scripts/prepare-product-library-suggestions.py /path/to/research/releases/v1
python3 scripts/prepare-product-library-suggestions.py /path/to/research/releases/v1 --check
```

## Review a legacy shop offer

Open **Review existing offers** in the Admin Product Library and select the owning shop and its offer. Look at the recorded family and packaging facts before checking candidates. Add evidence only after verifying the actual selling unit. A barcode copied from the candidate or a generic offer title does not establish an exact match.

The preview is read-only. Staff managers can approve one exact candidate with a reason after reviewing both the offer and package versions. The server checks the current evidence and shop scope again before attaching the link. Active required options or choices that could change the selling unit require manual review. There is no bulk mutation endpoint.

Reviewed links add a customer comparison association to an existing offer. They retain the seller's gallery and verification evidence, original offer identity and terms, and existing compatible options. Changing package identity or introducing conflicting choices requires reversing the reviewed link first. Existing orders continue to read their original snapshots. The reversal removes the recorded association from that offer and leaves any later commercial changes intact.

The Admin route is `/api/admin/web/catalog/packaged-offer-links`. Use the shop-scoped directory and `/preview` before `/approve`; reverse a workflow link by its exact audit ID through `/reverse`. Each approved mutation stores the actor, reason, before and after mapping, and affected offer revision in the Product Library audit. Keep the same idempotency key and payload when retrying an uncertain response. V114 adds a nullable reference to that approval record.
