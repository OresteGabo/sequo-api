# Product Library acceptance

Run the acceptance suite from the API repository with JDK 21, the repository’s cached Gradle dependencies, and a local PostgreSQL installation. The runner starts and cleans up its own database. Use a different unused port if one is already taken.

```sh
SEQUO_ACCEPTANCE_PG_BIN="$(pg_config --bindir)" scripts/run-product-library-acceptance.sh
```

The acceptance test uses the real Spring HTTP stack with Flyway and Hibernate schema validation. It creates synthetic users, shops, an address, and JPEGs. An in-process payment fixture holds the checkout in a pending state. The suite verifies the saved checkout and the absence of an order or payment event.

| Scenario | Automated evidence |
| --- | --- |
| Operator creates the branded French and English pack, reviews its image, and publishes it | PostgreSQL `ProductLibraryPostgresAcceptanceTest` verifies category compatibility, draft visibility, image access, and publication |
| Two shops sell the same pack at different prices and stock states | PostgreSQL acceptance verifies scoped selection, approved shared cover bytes, seller price and stock, and protected library fields |
| Same-name case, other brand, legacy family-only offer, and hidden shop | PostgreSQL acceptance checks exact comparison membership and separate offer IDs |
| Unknown barcode, drafts, retired entries, and equivalent leading zeros | PostgreSQL acceptance plus `ProductLibraryHttpTest` verify barcode results and private media boundaries |
| Retry, stale writes, and concurrent duplicate offer attempts | PostgreSQL acceptance verifies one winning create and an idempotent retry, then rejects stale owner and checkout revisions |
| Separate net contents and gross delivery weight | PostgreSQL acceptance verifies canonical 0.5 L and a scheduled quote using 670 g per selected item |
| Customer checkout stays with the selected shop | PostgreSQL acceptance verifies product, seller, price, quantity, shared photo evidence, and price and stock revalidation before the pending checkout |
| Seller-specific photo and verification | PostgreSQL acceptance verifies the seller camera upload and gallery source. `ProductLibraryHttpTest` covers the shared-photo publication lifecycle |
| Existing order snapshots after approved link correction | PostgreSQL `ReviewedPackagedOfferLinkHttpTest` verifies a seeded historical order and seller media through linking, repricing, and reversing the exact association |
| Manual Product Library entry and retired import routes | `ProductLibraryHttpTest` verifies that the former import requests cannot write records even for a super admin. `EndpointMappingAuditTest` checks authorization on active routes. |

The runner supplies a disposable loopback database for the acceptance and review-link suites. Other regression classes use their existing test configuration. The runner uses a clean process environment for Gradle. Results are in [the Gradle test report](../build/reports/tests/test/index.html). Mobile and Admin interaction evidence is captured separately from the API report.
