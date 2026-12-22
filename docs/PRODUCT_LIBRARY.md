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

1. Open Product Library in the Catalog workspace. Find or create the brand, choose an existing category, and select or create a product family within it.
2. Enter the product name, variant, package type, per-unit amount, unit, and pack count. Add the barcode and localized description when verified.
3. Upload a JPEG of the exact pack. Review it and select an approved cover. Draft images may be previewed by authorized Admin staff.
4. Save the draft and resolve the publication requirements. Publish to make the pack available to shops.
5. Review missing-item requests. Respond to the submitting shop and point it to the relevant published item when resolved.

A published pack can receive ordinary copy and image corrections. A change to brand, formulation, packaging, amount, or selling unit calls for a new packaged item. Retirement stops selection for new offers. Existing linked offers retain access to their metadata and approved media and follow the normal offer and shop visibility rules.

Admin mutations follow server-side role checks, record a change reason, and use revisions and retry keys. Product-library publication and shop-offer publication are separate actions.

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

## Review a legacy shop offer

Open **Review existing offers** in the Admin Product Library and select the owning shop and its offer. Look at the recorded family and packaging facts before checking candidates. Add evidence only after verifying the actual selling unit. A barcode copied from the candidate or a generic offer title does not establish an exact match.

The preview is read-only. Staff managers can approve one exact candidate with a reason after reviewing both the offer and package versions. The server checks the current evidence and shop scope again before attaching the link. Active required options or choices that could change the selling unit require manual review. There is no bulk mutation endpoint.

Reviewed links add a customer comparison association to an existing offer. They retain the seller's gallery and verification evidence, original offer identity and terms, and existing compatible options. Changing package identity or introducing conflicting choices requires reversing the reviewed link first. Existing orders continue to read their original snapshots. The reversal removes the recorded association from that offer and leaves any later commercial changes intact.

The Admin route is `/api/admin/web/catalog/packaged-offer-links`. Use the shop-scoped directory and `/preview` before `/approve`; reverse a workflow link by its exact audit ID through `/reverse`. Each approved mutation stores the actor, reason, before and after mapping, and affected offer revision in the Product Library audit. Keep the same idempotency key and payload when retrying an uncertain response. V114 adds a nullable reference to that approval record.

## Import a CSV of packaged items

Open **Import CSV** in the Admin Product Library and download the header template. Export the sheet as UTF-8 CSV using commas or semicolons between columns. A UTF-8 BOM is accepted. `0.5` and `0,5` are valid decimal values. Quote a value such as `"0,5"` when commas separate the columns. Quoted descriptions can contain commas or line breaks. Format the barcode column as text in the spreadsheet so the original leading zeros survive export.

| Column | Required | Valid content |
| --- | --- | --- |
| `name` | Yes | Exact product name |
| `name_fr` | Optional | French product name |
| `category` | Yes | An active catalog category key |
| `subcategory` | Yes | The packaged item's subcategory within that category |
| `family_id` | Yes | An existing Product Library family ID in that category |
| `brand` | Brand or unbranded | An existing brand name, alias, or ID |
| `unbranded` | Brand or unbranded | `true` for a verified unbranded item |
| `variant` | Optional | Formulation or variant, such as Original or Zero sugar |
| `pack_type` | Yes | `BOTTLE`, `CAN`, `BAG`, `BOX`, `JAR`, `POUCH`, `CARTON`, `TUB`, `SACHET`, `PACK`, `TIN`, `TUBE`, or `OTHER` |
| `net_quantity` | Yes | Positive net content **per inner unit**, such as `500` |
| `net_unit` | Yes | `ML`, `L`, `G`, `KG`, or `UNIT` |
| `pack_count` | Yes | Whole number of inner units in the selling pack. Use `1` for one bottle. |
| `barcode` | Optional | The verified 8-, 12-, 13-, or 14-digit GTIN of the selling pack as text |
| `description`, `description_fr` | Optional | Product descriptions |
| `gross_weight_grams` | Optional | Measured gross weight of the selling pack for delivery |

Review the parsed rows before selecting any actions. Rows can propose a new draft, propose an explicit update to an exact existing draft, show an existing published item, or require correction. The preview shows the CSV line and a fix for each error. Correct the file and upload a new preview to resolve duplicates, inconsistent identifiers, or missing taxonomy. Staff managers and super admins can apply the selected drafts with an audit reason. Standard gallery review and publication follow the import. Shops enter their own prices.

Each file is limited to 100 data rows and 256 KiB. Previews are scoped to the reviewing account and expire after 24 hours. An account can retain up to 24 active previews. Once an operator starts applying a selection, retry the same selection and reason to confirm its outcome or resume any failed rows. Successful rows preserve their original item IDs on replay. A stale or published draft update requires a new preview. V115 adds storage for the bounded previews.
