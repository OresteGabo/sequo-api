# Sequo Product Library · Togo research and suggestion prompts

Each block is a separate Codex prompt. Run 1–3 first. Repeat 4 in parallel for different categories or sources, then run 5. Prompts 6–8 can use synthetic fixtures while research continues. Finish with 9 and 10. Keep research files in a dedicated `sequo-togo-product-research/` directory, separate from application source. Use `README.fr.md` as the entry point for Sequo staff.

Target **10,000 distinct, evidence-backed retail packs** and broad brand coverage in Togo. Start with **100 everyday packs** so staff can try the workflow early. A carton of 12 bottles, a single 500 mL bottle, and a 500 mL glass bottle are separate packs when supported by evidence. Count a product once across shops, languages and listings. Keep unknown fields visible for staff to complete.

## 1. Map the existing form and define the reference files

```text
Inspect Sequo Admin’s packaged-item editor, the API Product Library write and publication rules, and the active category, subcategory and family taxonomy. Create `sequo-togo-product-research/field-map.md`, `schema/` and `README.fr.md`. Document each form field in French with its English label, accepted code or format, whether it is needed for a draft or for publication, and one example showing how staff should fill it. Keep current category codes, units and API rules authoritative. If the taxonomy is unavailable, state which version you inspected and mark mappings pending validation.

Define UTF-8 `product-suggestions.jsonl`, `brands.jsonl` and `sources.jsonl`, plus a searchable human-readable reference file to generate later. Include stable research IDs and explicit links between files. Map product name and optional French/English names, brand and aliases, explicit unbranded status, family, category and subcategory where supported, formulation or model, packaging type and material when relevant, net quantity per unit, unit, count per selling pack, delivery gross weight in grams for the full selling pack, exact retail barcode when verified, descriptions, search aliases, and photo/source evidence. Treat unknown and confirmed unbranded as different states. Record manufacturer or distributor when useful as research context. Only map it into the form if supported. Keep merchant price and stock outside the reference data.

Give every factual field a way to reference supporting evidence, with original value and unit, source date, and where a staff member can see the value on the packaging. Preserve barcode text including leading zeros and identify its package level. A valid checksum only validates the number’s format. Verify the barcode belongs to the exact pack before promoting it to a confirmed field. Keep measured gross weight separate from declared net contents. For missing values, use null and record how to check the label, weigh the complete pack, or ask the supplier. Use synthetic examples to validate the schema. Keep CSV import retired and do not write to the live Sequo catalog.
```

## 2. Research brands available in the Togolese market

```text
Build the brand and source inventory for Sequo’s packaged-product suggestions. Start from the schema in prompt 1. Search publicly accessible manufacturer and distributor catalogs, Togolese retailer catalogs and leaflets, trade directories, and supply lists that a partner has explicitly permitted Sequo to use. Research Lomé and reach beyond it with sources serving other Togolese regions. Include local, regional and imported brands when there is dated evidence of sale or distribution in Togo. Respect source access and reuse rules. Record gaps and permission requests where catalog data are unavailable to reuse.

For each brand record canonical spelling, spelling variants and accents, manufacturer or brand owner where confirmed, Togolese distributor where confirmed, categories seen, source and observation dates, and evidence status. Preserve retailer house brands and similarly named brands as separate entries when supported. Distinguish a brand from its manufacturer, product line, importer and shop. Mark brands found only in foreign catalogs as leads, and show what would establish Togolese availability. Record source links and enough context for staff to find the evidence again. Keep personal contact data out of the files.

Deliver `brands.jsonl`, `sources.jsonl` and `brand-coverage.md` with counts by category, source type, region and evidence status, plus unresolved duplicates and underrepresented areas. Describe coverage as observed, and identify offline market or distributor checks that staff can do. Treat every brand as research data. Sequo staff create or match one brand at a time through the existing Admin workflow later.
```

## 3. Assemble the first 100 everyday packs for staff testing

```text
Use the research schema and brand/source inventory to build an initial 100-pack corpus for Sequo. Prioritize everyday packaged goods for which reliable Togolese-market evidence is available. Look across bottled water and drinks, grain and flour, packaged oils, canned and shelf-stable goods, snacks, packaged household supplies, and personal care within Sequo’s active taxonomy. Use retailer assortment and repeated presence across independent sources as transparent priority signals. Treat sales rank as unknown unless a source actually supports it.

Capture the exact branded pack, formulation, packaging and material where relevant, net quantity per inner item, number of units sold together, and exact barcode only if the physical package or a reliable source verifies the association. Record gross delivery weight only from a documented measurement or trustworthy specification for that sellable pack. In French, add short, field-specific notes when the employee must confirm something, such as `Comptez les bouteilles du carton complet` or `Pesez le carton fermé`. Translate short product descriptions using supported facts, and preserve the wording on labels for variants and brands.

Use the Inyange formats mentioned by the product owner as research leads. Check the 500 mL bottle, 1 L bottle, carton of 12, 500 mL glass bottle, and 18 L container. Verify each pack and local availability independently. In particular, keep the carton’s per-bottle size unresolved until it is evidenced. Report any format that cannot be confirmed in Togo and keep leads outside the verified count. Deliver `batches/pilot-100.jsonl`, a staff preview with exact selling-unit summaries and next checks, and a prioritized list of missing evidence. Report the verified total even if it falls short of 100. Use the files as references and leave live records untouched.
```

## 4. Collect a research batch toward 10,000 exact packs

```text
Run one repeatable research batch for the following scope. CATEGORY OR SOURCE = [fill in]. REGION OR SHOP CHANNEL = [fill in]. BATCH KEY = [unique slug]. TARGET = [250–500 distinct packs]. Reuse the schema, source register and brand inventory from prompts 1–3. Read existing batches before proposing overlapping collection. If this prompt runs in parallel, write only your batch files and propose additions to the shared brand/source registries in batch-local files.

Research citable items through permitted sources and record evidence of availability in Togo separately from evidence of exact pack attributes. Use supplier or manufacturer feeds only where Sequo has the rights to process them. Work within source terms and permitted request rates. Ask for the missing partner feed or staff shelf check when the source runs out. Capture pack, formulation and level precisely, normalizing equivalent measurements for comparison while retaining label text. For barcode capture, separate inner product and outer selling unit. Use field-level evidence, flag unresolved conflicts, and track which shelf checks could resolve them. Leave unknown facts blank. Save possible source images as evidence references until image reuse rights and exact-pack fit have been verified through the normal media process.

Deliver `batches/[batch-key].jsonl`, batch-local brand/source additions and a batch report listing checked sources, verified distinct packs, incomplete candidates, overlaps, rejections and remaining gaps. Suggest the next source or category with the highest expected contribution. Repeat across disjoint sources, categories and regions. Reconcile at 500, 2,000 and 10,000 evidenced exact packs, and record a measurable shortfall if sources are exhausted. Avoid creating packs by expanding theoretical combinations of sizes, materials and pack counts.
```

## 5. Reconcile all batches and generate the searchable staff file

```text
Build a reproducible offline validator and reconciler for Sequo’s Togo research batches. Produce versioned `product-suggestions.jsonl`, `brands.jsonl`, `sources.jsonl`, a manifest with counts and source rights, and `guide-produits-togo.html`, a standalone searchable reference for a Sequo employee. The guide should work when opened from disk. Add filters for brand, category, pack and evidence status, and search supporting product names, French aliases and exact barcode. For each pack, show what to enter in each editor step, where evidence comes from, and what the employee must still check. Escape external text and make evidence links safe. Keep all generated reference records read-only and free of customer, merchant-offer or price data.

Deduplicate by confirmed full GTIN at the exact selling level when available and by a normalized candidate key that considers brand, family, variant, material, per-unit amount, pack type and count. Normalize 0.5 L and 500 mL for comparison. Keep 1 L, a 12-pack, a glass version or a different formulation separate. Flag cases where a barcode, partial match or equivalent identity conflicts and surface the evidence required to resolve the conflict. Keep retailer mentions, translated names and aliases attached to the same exact pack where justified. The presence of a barcode alone should never silently merge two contradictory records. Detect equivalent GTIN representations for review and preserve the original printed code as text. Use stable IDs across repeated builds.

Report verified unique exact packs, verified packs with fields still to confirm, incomplete identity leads, unresolved conflicts, and likely matches in Sequo’s existing library if an authorized read-only export is available. Count only distinct exact identities with evidence of Togolese availability toward the 10,000 goal. Report a precise remaining gap by category or source if needed. Add tests for two shops listing the same pack, 500 mL versus 0.5 L, a leading-zero GTIN, bottle versus case and glass versus plastic, and contradictory barcode evidence. Keep this validator separate from application write paths and keep the former CSV import retired.
```

## 6. Add a read-only Suggestions search to the API

```text
Design and implement an additive, read-only suggestions query for authorized Product Library staff. Use a reviewed, versioned dataset produced by prompt 5, with a small synthetic fixture when the research dataset is pending. Store or index suggestions separately from live Product Library entities, merchant offers and orders. Only a reviewed software or data release may install a new snapshot. Keep the removed CSV routes retired, keep file uploads out of this feature, and expose no bulk-create or public catalog endpoint. If an offline reviewed dataset is unavailable, leave the feature empty or disabled safely. Apply existing Admin auth and permissions.

Provide bounded, paginated search by product name, alias, brand or exact verified barcode, with filters for category and completeness. Return evidence summary, dataset revision, missing and conflicting fields, and a read-only match against existing products or brands where the identity is supportable. Flag existing exact matches and show near matches separately. Prevent unapproved source content from being rendered as HTML or fetched automatically on the server. Keep search fast for 10,000+ packs, and carry the selected suggestion’s identity and revision to the UI so stale or withdrawn suggestions can be flagged before saving.

Reuse existing creation, revision checks, audit, duplicate protection and idempotency when the user explicitly saves an individually reviewed draft. If recording suggestion provenance at save, make it additive, optional and backward-compatible. Keep staff identity and timestamp authoritative, and never trust supplier text as an authorisation decision. Verify view and edit permissions, absent data, bounds, stale revisions, duplicate protection, and read compatibility for existing clients. Use synthetic data only for integration tests. Do not deploy from this prompt.
```

## 7. Prefill the four-step Admin form from one suggestion

```text
Add `Use a suggestion` / `Utiliser une suggestion` under Product Library → New packaged item, alongside the normal manual entry. Use the existing Admin colors and field-help UI. Staff can search by name, brand or barcode and compare package size, material and pack count before choosing a result. Show any likely existing library match with a direct link to inspect it. Keep search and preview read-only. Add clear loading, empty and stale result states. Use synthetic results for UI work if the live dataset is pending.

When staff choose one suggestion, reuse the existing draft prefill flow and retain the Identity, Packaging and category, Photos, and Publication steps. In each step, mark which values came from the suggestion and show brief evidence, with a link to the relevant source or field help. Show exactly what to check for unknown or conflicting fields. Leave genuinely unknown values blank and keep them editable. Present a missing confirmed brand as an explicit action using the existing brand dialog. If a family is missing, let staff choose a valid family or use the existing explicit creation workflow where permitted. Keep current form input and navigation state when staff close a guide or dialog. Require confirmation before replacing any entries the staff member has already changed.

Make `Next` / `Suivant` review and advance through each step while keeping the entered fields intact. Use a final explicit `Save draft` / `Enregistrer le brouillon` action to create one record with the existing save service and automatic creation audit reason. Allow staff to save an incomplete draft under current rules and show what is still required for publication. Keep the normal media review and publication actions separate, including cover approval and publication permission. Display evidence photos as reference links only when appropriate. Keep keyboard, touch and small-screen use accessible in French and English. Take screenshots with synthetic data of search, one prefilled step and the final review.
```

## 8. Help staff match or create missing brands individually

```text
Extend the existing inline brand picker and Create a brand dialog for staff reviewing a product suggestion. Read the suggestion’s brand, source and observed aliases. Compare against existing brands with accent and punctuation normalization. Show close matches and verified canonical spelling for review. Keep an ambiguous brand unresolved until staff choose. Handle a product that is explicitly unbranded separately from a product whose brand is unknown.

Offer `Use existing brand` for a confirmed match and `Create a brand` when staff confirm it is new. Prefill the supported canonical name and aliases and show the evidence for staff review. Reuse the existing permissions, single-brand API, automatic initial audit reason, duplicate handling, and idempotency. When another employee creates a matching brand first, help the operator review and select that existing brand without losing product form state. Keep brand creation explicit and confirm one brand at a time. Verify French and English, near matches, brand variants, concurrency, missing permission, canceled creation and persistence of product edits. Use fixtures and capture one screenshot of the missing-brand review.
```

## 9. Verify the end-to-end staff flow on isolated data

```text
Run an isolated acceptance suite for Sequo Admin’s suggestion workflow and the packaged-item API. Use a disposable PostgreSQL instance and synthetic source records that represent a single 500 mL bottle, a 1 L bottle, a glass bottle, a carton of 12, a missing brand, a leading-zero GTIN, an unresolved barcode conflict and a known existing item. Include a generated 10,000+ record synthetic dataset for performance testing. Exclude synthetic fixtures from research totals.

Verify French and English search, one-result selection and prefill, edits surviving Next and Back, clear unknown fields, existing brand selection and explicit new brand creation. Verify that search, dataset activation, and Next create zero Product Library entities. Confirm final Save draft creates exactly one item across a retry, handles a stale suggestion or concurrent duplicate safely, records the expected audit, and leaves incomplete drafts under normal publication rules. Verify that approved images, permissions and exact-pack uniqueness gates still operate and that browser-facing routes do not restore CSV import. Confirm compatibility with existing catalog and merchant offer reads. Keep production credentials and data out of the acceptance run.

Record scenario, expected result, actual result and evidence. Capture French screenshots of search, source-backed values, a field requiring manual validation, missing-brand review and final draft confirmation. Report dataset search timings, distinguish automated checks from verified browser interactions, and list open issues with actionable reproduction steps.
```

## 10. Prepare the staff pilot and recurring data updates

```text
Write a short French guide for Sequo staff. Walk through opening the reference file or Admin suggestions, finding the pack, reading its evidence, comparing the physical label, checking the outer barcode for multipacks, weighing the entire sellable pack for delivery, matching or creating a brand, attaching an appropriate cover through the normal approval process, and saving one draft. Include how to flag a wrong suggestion, an unresolved conflict, an unavailable brand or an unsupported category. Give one realistic example using a synthetic bottle and carton so staff can rehearse without touching live data.

Plan a small pilot with the best-supported 100 everyday packs. Define a feedback routine for staff in Lomé and participating suppliers. Give ownership for evidence review, taxonomy, brand aliases, media permissions and dataset releases. Report the time to create a correct draft, the percentage of useful suggestions, missing-field frequency, duplicate/conflict rates, verified pack count, documented source coverage and staff corrections. State criteria for expanding to new categories and additional sources, and how to withdraw a wrong suggestion while preserving any saved drafts and orders. Show an update procedure with version review and rollback. Keep the 10,000 research target separate from the number of staff-reviewed drafts and published packs. Stop after the guide and rehearsal. Ask for separate authorisation before activating any production feature or data snapshot.
```
