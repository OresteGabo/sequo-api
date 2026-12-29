package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserStatus
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:merchant_catalog_http;DB_CLOSE_DELAY=-1",
        "sequo.catalog.approved-generic-image-url=https://cdn.sequo.example/catalog/standard.jpg",
        "spring.servlet.multipart.max-file-size=8MB",
        "sequo.cart.straight-line-dispatch-origin=0,0",
        "spring.servlet.multipart.max-request-size=9MB",
    ],
)
class MerchantCatalogHttpTest @Autowired constructor(
    private val merchants: CommerceMerchantRepository,
    private val jwt: JwtService,
    private val storefronts: MerchantStorefrontRepository,
    private val products: CommerceProductRepository,
    private val addresses: CustomerAddressRepository,
    private val users: UserRepository,
    private val jdbc: JdbcTemplate,
    private val sharedReferences: dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRepository,
) {
    @LocalServerPort
    private var port = 0
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = ObjectMapper()
    private val endpoint = "/api/merchant/catalog/products"

    @Test
    fun adminsFindDistinctShopListingsAndOpenTheExactProduct() {
        val firstShop = "admin-listings-first"
        val secondShop = "admin-listings-second"
        merchants.saveAll(listOf(
            MerchantRecord(id = firstShop, name = "North Market", status = "INACTIVE"),
            MerchantRecord(id = secondShop, name = "South Market"),
        ))
        val firstId = "admin-listings-coffee-a"
        val secondId = "admin-listings-coffee-b"
        val archivedId = "admin-listings-coffee-c"
        val unassignedId = "admin-listings-coffee-d"
        val name = "Admin Café_20%"
        products.saveAll(listOf(
            ProductRecord(id = firstId, merchantId = firstShop, name = name, basePriceCfa = 1500, outOfStock = true),
            ProductRecord(id = secondId, merchantId = secondShop, name = name, basePriceCfa = 2100),
            ProductRecord(id = archivedId, merchantId = secondShop, name = name, status = CatalogProductStatus.ARCHIVED),
            ProductRecord(id = unassignedId, name = name),
            ProductRecord(id = "admin-listings-decoy", merchantId = firstShop, name = "Admin CaféA20Z"),
        ))
        val admin = fixtureToken("admin-listings-operations", RoleCode.ADMIN)
        val customer = fixtureToken("admin-listings-customer", RoleCode.CUSTOMER)
        val merchantOwner = token(firstShop)
        val search = "/api/admin/web/catalog/listings"
        val detail = "/api/catalog/products"
        fun query(term: String) = URLEncoder.encode(term, Charsets.UTF_8)
        fun listings(filters: String): JsonNode {
            val response = request("GET", "$search?$filters", admin)
            assertEquals(200, response.statusCode(), response.body())
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow())
            return json.readTree(response.body())
        }

        assertEquals(400, request("GET", search, admin).statusCode())
        assertEquals(400, request("GET", "$search?merchantId=$firstShop&unassigned=true", admin).statusCode())
        assertEquals(400, request("GET", "$search?merchantId=$firstShop&limit=101", admin).statusCode())
        assertEquals(400, request("GET", "$search?merchantId=$firstShop&page=1001", admin).statusCode())
        assertEquals(403, request("GET", "$search?merchantId=$firstShop").statusCode())
        assertEquals(403, request("GET", "$search?merchantId=$firstShop", customer).statusCode())
        assertEquals(403, request("GET", "$search?merchantId=$firstShop", merchantOwner).statusCode())

        val term = "q=${query(name.uppercase())}"
        val matching = listings(term).path("items")
        assertEquals(listOf(firstId, secondId, unassignedId), matching.map { it.path("id").asText() })
        assertEquals(listOf("North Market", "South Market"), matching.take(2).map { it.path("merchantName").asText() })
        assertEquals(listOf(1500, 2100), matching.take(2).map { it.path("priceCfa").asInt() })
        assertTrue(matching.first().path("outOfStock").asBoolean())
        assertTrue(matching.last().path("merchantId").isNull)
        assertTrue(listings("$term&limit=1").path("hasNext").asBoolean())
        val next = listings("$term&limit=1&page=1")
        assertEquals(1, next.path("page").asInt())
        assertEquals(secondId, next.path("items").single().path("id").asText())
        assertEquals(unassignedId, listings("$term&unassigned=true").path("items").single().path("id").asText())

        val scoped = listings("merchantId=$secondShop&includeArchived=true").path("items")
        assertEquals(listOf(secondId, archivedId), scoped.map { it.path("id").asText() })
        val archivedReference = scoped.last().path("publicReference").asText()
        assertTrue(archivedReference.isNotBlank())
        assertEquals(archivedId, listings("q=$archivedReference&includeArchived=true").path("items").single().path("id").asText())
        assertEquals(archivedId, listings("q=$archivedId&includeArchived=true").path("items").single().path("id").asText())
        assertTrue(listings("q=$archivedReference&merchantId=$firstShop&includeArchived=true").path("items").isEmpty)

        val exact = "$detail?productId=$archivedReference&includeArchived=true"
        assertEquals(401, request("GET", exact).statusCode())
        assertEquals(403, request("GET", exact, merchantOwner).statusCode())
        val loaded = request("GET", exact, admin)
        assertEquals(200, loaded.statusCode(), loaded.body())
        val opened = json.readTree(loaded.body()).single()
        assertEquals(archivedId, opened.path("id").asText())
        assertEquals("ARCHIVED", opened.path("status").asText())
        assertEquals(secondShop, opened.path("merchantId").asText())
        assertTrue(json.readTree(request("GET", "$exact&merchantId=$firstShop", admin).body()).isEmpty)
    }

    @Test
    fun merchantListingReturnsOwnActiveAndUnpublishedOffersAndAnEmptyNewShop() {
        val firstShop = "catalog-list-first"
        val secondShop = "catalog-list-second"
        val newShop = "catalog-list-new"
        merchants.saveAll(listOf(firstShop, secondShop, newShop).map {
            MerchantRecord(id = it, name = "Fixture coffee shop")
        })
        val activeId = "catalog-list-first-active"
        val inactiveId = "catalog-list-first-inactive"
        val archivedId = "catalog-list-first-archived"
        val otherId = "catalog-list-second-active"
        val cover = "https://cdn.sequo.example/catalog/coffee.jpg"
        fun listing(id: String, shop: String, status: CatalogProductStatus, order: Int, imageUrl: String? = null) =
            ProductRecord(id = id, merchantId = shop, name = "Café fixture", status = status, photoRequired = true,
                imageUrl = imageUrl, basePriceCfa = 1500, sortOrder = order)
        products.saveAll(listOf(
            listing(activeId, firstShop, CatalogProductStatus.ACTIVE, 1, cover),
            listing(inactiveId, firstShop, CatalogProductStatus.INACTIVE, 2),
            listing(archivedId, firstShop, CatalogProductStatus.ARCHIVED, 3),
            listing(otherId, secondShop, CatalogProductStatus.ACTIVE, 1, cover),
        ))

        val ownerToken = token(firstShop)
        val menu = request("PUT", "$endpoint/$activeId/customizations?merchantId=$firstShop", ownerToken,
            """{"groups":[{"name":"Size","type":"SIZE","minChoices":1,"maxChoices":1,"options":[{"name":"M","active":false}]}]}""")
        assertEquals(200, menu.statusCode(), menu.body())
        val path = "$endpoint?merchantId=$firstShop"
        val owner = request("GET", path, ownerToken)
        assertEquals(200, owner.statusCode())
        assertEquals("no-store", owner.headers().firstValue("Cache-Control").orElseThrow())
        val items = json.readTree(owner.body())
        assertEquals(listOf(activeId, inactiveId, archivedId), items.map { it["id"].asText() })
        assertTrue(items.all { it["merchantId"].asText() == firstShop })
        assertEquals(listOf("ACTIVE", "INACTIVE", "ARCHIVED"), items.map { it["status"].asText() })
        assertEquals(cover, items[0]["imageUrl"].asText())
        assertEquals(1500, items[0]["priceCfa"].asInt())
        val size = items[0]["customizations"].single()
        val option = size["options"].single()
        assertTrue(size["active"].asBoolean())
        assertEquals(1, size["minChoices"].asInt())
        assertEquals(false, option["active"].asBoolean())
        val selection = """{"selections":[{"groupId":"${size["id"].asText()}","optionIds":["${option["id"].asText()}"]}]}"""
        assertEquals(400, request("POST", "/api/catalog/products/$activeId/customizations/quote", body = selection).statusCode())
        assertTrue(items[1]["photoRequired"].asBoolean())
        assertTrue(items[1].path("imageUrl").isNull)
        val staff = request("GET", path, token(firstShop, RoleCode.MERCHANT_STAFF))
        assertEquals(200, staff.statusCode())
        assertEquals(items, json.readTree(staff.body()))

        val second = request("GET", "$endpoint?merchantId=$secondShop", token(secondShop))
        assertEquals(200, second.statusCode())
        assertEquals(otherId, json.readTree(second.body()).single()["id"].asText())
        val empty = request("GET", "$endpoint?merchantId=$newShop", token(newShop))
        assertEquals(200, empty.statusCode())
        assertTrue(json.readTree(empty.body()).isEmpty)

        assertEquals(401, request("GET", path).statusCode())
        assertEquals(403, request("GET", path, token(secondShop)).statusCode())
        assertEquals(403, request("GET", path, token(firstShop, RoleCode.CUSTOMER)).statusCode())
        assertEquals(400, request("GET", endpoint, token(firstShop)).statusCode())
        val public = request("GET", "/api/catalog/products?merchantId=$firstShop&includeArchived=true")
        assertEquals(200, public.statusCode())
        assertEquals(activeId, json.readTree(public.body()).single()["id"].asText())
    }

    @Test
    fun legacySharedIdsAndNamesResolveToOneCanonicalEssential() {
        val canonical = "ref-canonical-legacy-milk"
        val legacy = "ref-legacy-milk-name"
        sharedReferences.save(dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord(canonical, "Canonical milk", "grocery", "legacy fresh milk 1l", essential = true))
        sharedReferences.save(dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord(legacy, "Legacy fresh milk 1L", "grocery", "", canonicalReferenceId = canonical))
        val merchant = "legacy-reference-owner"
        merchants.save(MerchantRecord(merchant, name = "Legacy reference shop"))
        val body = """{"merchantId":"$merchant","name":"Brand milk 1 L","kind":"GenericSealedItem","basePriceCfa":900,"productReferenceId":"$legacy"}"""
        val created = request("POST", endpoint, token(merchant), body)
        assertEquals(200, created.statusCode(), created.body())
        val product = json.readTree(created.body())
        assertEquals(canonical, product.path("productReference").path("id").asText())
        assertEquals(canonical, products.findById(product.path("id").asText()).orElseThrow().productReferenceId)
        val found = json.readTree(request("GET", "/api/catalog/product-references?q=legacy").body())
        assertEquals(listOf(canonical), found.map { it.path("id").asText() })
        val implicit = request("POST", endpoint, token(merchant), """{"merchantId":"$merchant","name":"Legacy fresh milk 1L","kind":"GenericSealedItem","basePriceCfa":1200}""")
        assertEquals(200, implicit.statusCode(), implicit.body())
        assertEquals(canonical, json.readTree(implicit.body()).path("productReference").path("id").asText())
    }

    @Test
    fun reviewedReferenceSuppliesTheSubtypeWhenAMerchantChoosesIt() {
        val shop = "reference-subtype-shop"
        merchants.save(MerchantRecord(id = shop, name = "Reference subtype fixture"))
        sharedReferences.saveAll(listOf(
            ProductReferenceRecord("ref-shirt", "Chemise", "fashion", "shirt|chemises", suggestedSubcategory = "Clothing"),
            ProductReferenceRecord("ref-phone", "Téléphone", "electronics", "smartphone", suggestedSubcategory = "Phones"),
            ProductReferenceRecord("ref-coffee", "Café", "grocery", "coffee"),
        ))
        val owner = token(shop)
        val referencesPath = "/api/catalog/product-references"
        fun suggestion(query: String, referenceId: String): JsonNode {
            val response = request("GET", "$referencesPath?q=$query")
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body()).single { it.path("id").asText() == referenceId }
        }
        val shirt = suggestion("chemises", "ref-shirt")
        assertEquals("fashion", shirt.path("category").asText())
        assertEquals("Clothing", shirt.path("suggestedSubcategory").asText())
        assertEquals("Phones", suggestion("smartphone", "ref-phone").path("suggestedSubcategory").asText())
        val unknownSubtype = suggestion("coffee", "ref-coffee").path("suggestedSubcategory")
        assertTrue(unknownSubtype.isNull || unknownSubtype.isMissingNode)

        val created = request("POST", endpoint, owner, """
            {"merchantId":"$shop","name":"Chemise de bureau","basePriceCfa":3000,"productReferenceId":"ref-shirt"}
        """.trimIndent())
        assertEquals(200, created.statusCode(), created.body())
        val listing = json.readTree(created.body())
        assertEquals("Chemise de bureau", listing.path("name").asText())
        assertEquals("fashion", listing.path("category").asText())
        assertEquals("Clothing", listing.path("subcategory").asText())
        assertEquals("Clothing", products.findById(listing.path("id").asText()).orElseThrow().subcategory)

        val legacy = products.saveAndFlush(ProductRecord(
            id = "unlinked-reference-subtype", merchantId = shop, name = "Démonstration",
            category = "electronics", subcategory = "Audio", basePriceCfa = 3000,
            status = CatalogProductStatus.INACTIVE,
        ))
        val relinked = request("PATCH", "$endpoint/${legacy.id}?merchantId=$shop", owner, """
            {"productReferenceId":"ref-shirt","expectedRevision":${legacy.version}}
        """.trimIndent())
        assertEquals(200, relinked.statusCode(), relinked.body())
        assertEquals("Clothing", products.findById(legacy.id).orElseThrow().subcategory)

        val legacyKey = "reference-subtype-legacy-create"
        val legacyId = UUID.nameUUIDFromBytes("merchant-catalog:$shop\u0000$legacyKey".toByteArray()).toString()
        products.saveAndFlush(ProductRecord(
            id = legacyId, merchantId = shop, name = "Chemise existante", category = "fashion",
            productReferenceId = "ref-shirt", basePriceCfa = 3000, status = CatalogProductStatus.INACTIVE,
            kind = CatalogProductKind.GenericSealedItem,
        ))
        val retried = request("POST", endpoint, owner, """
            {"merchantId":"$shop","name":"Chemise existante","basePriceCfa":3000,"productReferenceId":"ref-shirt",
             "kind":"GenericSealedItem","status":"INACTIVE","idempotencyKey":"$legacyKey"}
        """.trimIndent())
        assertEquals(200, retried.statusCode(), retried.body())
        assertNull(products.findById(legacyId).orElseThrow().subcategory)
    }

    @Test
    fun waterReferenceKeepsItsCategoryAndStoresVolumeSeparatelyFromShippingWeight() {
        val shop = "water-product-classification-shop"
        merchants.save(MerchantRecord(id = shop, name = "Water product classification fixture"))
        sharedReferences.save(ProductReferenceRecord("ref-water", "Eau", "grocery", "water", essential = true))
        val owner = token(shop)
        val base = """{"merchantId":"$shop","name":"Spring water","kind":"GenericSealedItem","basePriceCfa":350,
            "productReferenceId":"ref-water","packageVolumeMl":1500,"unitDeliveryWeightGrams":1640,"optionHint":"Bottle"}"""
        val conflict = request("POST", endpoint, owner, base.replace("{", """{"category":"fashion","""))
        assertEquals(400, conflict.statusCode(), conflict.body())
        assertEquals("invalid_request", json.readTree(conflict.body()).path("code").asText())
        assertTrue("grocery" in json.readTree(conflict.body()).path("message").asText())
        assertEquals(400, request("POST", endpoint, owner, base.replace("1500", "1.5")).statusCode())
        assertEquals(400, request("POST", endpoint, owner, base.replace("1500", "0")).statusCode())
        assertTrue(products.findByMerchantIdOrderBySortOrderAscCreatedAtDescIdAsc(shop).isEmpty())

        val created = request("POST", endpoint, owner, base)
        assertEquals(200, created.statusCode(), created.body())
        val water = json.readTree(created.body())
        val id = water.path("id").asText()
        assertEquals("grocery", water.path("category").asText())
        assertEquals("grocery", water.path("productReference").path("category").asText())
        assertEquals(1500, water.path("packageVolumeMl").asInt())
        assertEquals(1640, water.path("unitDeliveryWeightGrams").asInt())
        assertEquals("Bottle", water.path("optionHint").asText())
        val public = request("GET", "/api/catalog/products/$id")
        assertEquals(200, public.statusCode(), public.body())
        assertEquals("1500 mL · Bottle", json.readTree(public.body()).path("optionHint").asText())

        val patch = "$endpoint/$id?merchantId=$shop"
        val expected = water.path("revision").asLong()
        val mismatch = request("PATCH", patch, owner, """{"category":"fashion","expectedRevision":$expected}""")
        assertEquals(400, mismatch.statusCode(), mismatch.body())
        val removeVolume = request("PATCH", patch, owner, """{"clearFields":["packageVolumeMl"],"expectedRevision":$expected}""")
        assertEquals(200, removeVolume.statusCode(), removeVolume.body())
        assertTrue(json.readTree(removeVolume.body()).path("packageVolumeMl").isMissingNode)
        assertEquals(1640, json.readTree(removeVolume.body()).path("unitDeliveryWeightGrams").asInt())

        val legacyId = "legacy-misclassified-water"
        val legacy = products.saveAndFlush(ProductRecord(
            id = legacyId, merchantId = shop, name = "Legacy bottled water", kind = CatalogProductKind.GenericSealedItem,
            category = "fashion", productReferenceId = "ref-water", basePriceCfa = 350,
            status = CatalogProductStatus.INACTIVE,
        ))
        val legacyEdit = request("PATCH", "$endpoint/$legacyId?merchantId=$shop", owner,
            """{"basePriceCfa":400,"category":"fashion","productReferenceId":"ref-water","expectedRevision":${legacy.version}}""")
        assertEquals(200, legacyEdit.statusCode(), legacyEdit.body())
        val activate = "$endpoint/$legacyId/activate?merchantId=$shop"
        val blocked = request("POST", activate, owner)
        assertEquals(400, blocked.statusCode(), blocked.body())
        assertTrue("grocery" in json.readTree(blocked.body()).path("message").asText())

        val admin = fixtureToken("water-classification-admin", RoleCode.ADMIN)
        val correction = request("PATCH", "/api/catalog/products/$legacyId", admin, """{"category":"grocery"}""")
        assertEquals(200, correction.statusCode(), correction.body())
        val activated = request("POST", activate, owner)
        assertEquals(200, activated.statusCode(), activated.body())
        assertEquals("ACTIVE", json.readTree(activated.body()).path("status").asText())
        assertEquals(400, json.readTree(activated.body()).path("priceCfa").asInt())
    }

    @Test
    fun shoeDraftCreationSavesItsSizeAndColorOptionsAtomicallyAndRejectsSellingByVolume() {
        val shop = "shoe-product-classification-shop"
        merchants.save(MerchantRecord(id = shop, name = "Shoe product classification fixture"))
        val owner = token(shop)
        val draft = """{"merchantId":"$shop","name":"Walking shoes","kind":"SellerSpecific","basePriceCfa":18000,
            "category":"fashion","subcategory":"Shoes","idempotencyKey":"shoe-variant-draft","status":"INACTIVE"}"""
        fun withFields(fields: String) = draft.dropLast(1) + ",$fields}"
        val liquidGroup = """[{"name":"Volume","type":"MEASURE","unit":"L","minChoices":1,"maxChoices":1,
            "options":[{"name":"1 L","measureAmount":"1"}]}]"""
        val invalidCapacity = request("POST", endpoint, owner, withFields(""""packageVolumeMl":500"""))
        assertEquals(400, invalidCapacity.statusCode(), invalidCapacity.body())
        val invalidDraft = request("POST", endpoint, owner, withFields(""""options":$liquidGroup"""))
        assertEquals(400, invalidDraft.statusCode(), invalidDraft.body())
        assertTrue("shoe size" in json.readTree(invalidDraft.body()).path("message").asText())
        assertTrue(products.findByMerchantIdOrderBySortOrderAscCreatedAtDescIdAsc(shop).isEmpty())

        val sizesAndColors = """[{"name":"Shoe size","type":"SIZE","minChoices":1,"maxChoices":1,
            "options":[{"name":"EU 41","priceDeltaCfa":500},{"name":"EU 42","active":false}]},
            {"name":"Color","type":"COLOR","minChoices":1,"maxChoices":1,"options":[{"name":"Indigo"}]}]"""
        val body = withFields(""""options":$sizesAndColors""")
        val response = request("POST", endpoint, owner, body)
        assertEquals(200, response.statusCode(), response.body())
        val offer = json.readTree(response.body())
        val id = offer.path("id").asText()
        assertEquals("INACTIVE", offer.path("status").asText())
        val groups = offer.path("customizations").associateBy { it.path("type").asText() }
        assertEquals(setOf("SIZE", "COLOR"), groups.keys)
        val sizes = groups.getValue("SIZE").path("options").associateBy { it.path("name").asText() }
        assertEquals(500, sizes.getValue("EU 41").path("priceDeltaCfa").asInt())
        assertEquals(false, sizes.getValue("EU 42").path("active").asBoolean())
        assertEquals("Indigo", groups.getValue("COLOR").path("options").single().path("name").asText())
        assertEquals(404, request("GET", "/api/catalog/products/$id").statusCode())
        assertEquals(offer, json.readTree(request("POST", endpoint, owner, body).body()))
        val conflict = request("POST", endpoint, owner, body.replace("Indigo", "Coral"))
        assertEquals(409, conflict.statusCode(), conflict.body())
        assertEquals("catalog_create_conflict", json.readTree(conflict.body()).path("code").asText())

        val optionPath = "$endpoint/$id/customizations?merchantId=$shop"
        val invalidReplacement = request("PUT", optionPath, owner, """{"groups":$liquidGroup}""")
        assertEquals(400, invalidReplacement.statusCode(), invalidReplacement.body())
        val listing = json.readTree(request("GET", "$endpoint?merchantId=$shop", owner).body()).single()
        assertEquals(offer, listing)

        val admin = fixtureToken("shoe-classification-admin", RoleCode.ADMIN)
        val legacyGroups = """{"groups":$liquidGroup}"""
        val legacyOptions = request("PUT", "/api/catalog/products/$id/customizations", admin, legacyGroups)
        assertEquals(200, legacyOptions.statusCode(), legacyOptions.body())
        val reordered = request("PUT", optionPath, owner, legacyGroups.replace("\"type\":", "\"sortOrder\":5,\"type\":"))
        assertEquals(200, reordered.statusCode(), reordered.body())
        val changedMeasure = request("PUT", optionPath, owner, legacyGroups.replace("\"measureAmount\":\"1\"", "\"measureAmount\":\"2\""))
        assertEquals(400, changedMeasure.statusCode(), changedMeasure.body())
    }

    @Test
    fun sharedProductSuggestionsLinkShopOffersAndKeepSellerPricesIndependent() {
        sharedReferences.save(dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord("ref-fixture-milk", "Lait", "grocery", "milk", essential = true))
        val a = "reference-owner-a"; val b = "reference-owner-b"
        merchants.saveAll(listOf(MerchantRecord(a, name = "Milk shop A"), MerchantRecord(b, name = "Milk shop B")))
        val suggestions = request("GET", "/api/catalog/product-references?q=MILK")
        assertEquals(200, suggestions.statusCode(), suggestions.body())
        assertEquals("ref-fixture-milk", json.readTree(suggestions.body()).first().path("id").asText())
        assertEquals(400, request("GET", "/api/catalog/product-references?q=milk&limit=99").statusCode())
        assertEquals(400, request("GET", "/api/catalog/product-references?q=mi%0Alk").statusCode())
        assertEquals(0, json.readTree(request("GET", "/api/catalog/product-references?q=m").body()).size())
        fun create(merchant: String, name: String, price: Int, reference: String? = "ref-fixture-milk"): JsonNode {
            val body = json.writeValueAsString(mapOf("merchantId" to merchant, "name" to name, "kind" to "GenericSealedItem",
                "category" to "grocery", "basePriceCfa" to price, "productReferenceId" to reference))
            val response = request("POST", endpoint, token(merchant), body)
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())
        }
        val presaved = request("GET", "/api/catalog/product-references/essentials")
        assertEquals(200, presaved.statusCode(), presaved.body())
        kotlin.test.assertTrue(json.readTree(presaved.body()).any { it.path("id").asText() == "ref-fixture-milk" })
        val sharedCount = sharedReferences.count()
        val first = create(a, "Brand A demi-écrémé 1 L", 1200)
        val second = create(b, "Brand B milk 500 mL", 800)
        assertEquals(first.path("productReference"), second.path("productReference"))
        assertEquals(sharedCount, sharedReferences.count(), "Two shop offers must reuse the existing shared product")
        assertEquals(1200, first.path("priceCfa").asInt()); assertEquals(800, second.path("priceCfa").asInt())
        kotlin.test.assertNotEquals(first.path("id"), second.path("id"))
        val id = first.path("id").asText()
        val invalid = request("PATCH", "$endpoint/$id", token(a), """{"productReferenceId":"missing-reference","basePriceCfa":99}""")
        assertEquals(400, invalid.statusCode(), invalid.body())
        assertEquals(1200, products.findById(id).orElseThrow().basePriceCfa)
        assertEquals(400, request("PATCH", "$endpoint/$id", token(b), """{"productReferenceId":""}""").statusCode())
        val related = json.readTree(request("GET", "/api/catalog/products/$id/related").body())
        assertEquals(second.path("id").asText(), related.first().path("id").asText())
        val unlinked = request("PATCH", "$endpoint/$id", token(a), """{"productReferenceId":""}""")
        assertEquals(200, unlinked.statusCode(), unlinked.body())
        kotlin.test.assertTrue(json.readTree(unlinked.body()).path("productReference").isNull)
        val customA = create(a, "Custom café fixture", 300, null)
        val customB = create(b, "  CUSTOM CAFE FIXTURE  ", 500, null)
        assertEquals(customA.path("productReference").path("id"), customB.path("productReference").path("id"))
        kotlin.test.assertFalse(customA.path("productReference").path("id").asText().isBlank())
        kotlin.test.assertTrue(json.readTree(request("GET", "/api/catalog/product-references/essentials").body()).none {
            it.path("id") == customA.path("productReference").path("id")
        })
        // A substring must not silently relink a different whole product name.
        val renamed = request("PATCH", "$endpoint/${customA.path("id").asText()}", token(a), """{"name":"Custom cafe fixture decaf"}""")
        assertEquals(200, renamed.statusCode(), renamed.body())
        kotlin.test.assertNotEquals(customA.path("productReference").path("id"), json.readTree(renamed.body()).path("productReference").path("id"))
    }

    @Test
    fun adminEditorReadsFullInactiveMenuWithoutChangingPublicOrMerchantScope() {
        val merchant = "admin-inactive-menu-merchant"
        val product = "admin-inactive-menu-product"
        merchants.save(MerchantRecord(id = merchant, name = "Inactive menu fixture"))
        products.save(ProductRecord(id = product, merchantId = merchant, name = "Food fixture", category = "food",
            basePriceCfa = 2000, status = CatalogProductStatus.INACTIVE))
        val admin = fixtureToken("fixture-menu-admin", RoleCode.ADMIN)
        val customer = fixtureToken("fixture-menu-customer", RoleCode.CUSTOMER)
        val path = "/api/catalog/products/$product/customizations"
        val setup = """{"groups":[{"name":"Visible group","minChoices":0,"maxChoices":1,"options":[{"name":"Active option","priceDeltaCfa":100},{"name":"Inactive option","priceDeltaCfa":200,"active":false}]},{"name":"Inactive group","active":false,"minChoices":0,"maxChoices":1,"options":[{"name":"Hidden choice","priceDeltaCfa":300,"active":false}]}]}"""
        val saved = request("PUT", path, admin, setup)
        assertEquals(200, saved.statusCode(), saved.body())
        val privateRead = request("GET", "$path?includeInactive=true", admin)
        assertEquals(200, privateRead.statusCode(), privateRead.body())
        assertEquals(json.readTree(saved.body()), json.readTree(privateRead.body()))
        assertEquals("no-store", privateRead.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals(2, json.readTree(privateRead.body()).size())
        assertEquals(0, json.readTree(request("GET", path).body()).size())
        listOf<String?>(null, customer, token("foreign-menu-merchant")).forEach {
            assertEquals(403, request("GET", "$path?includeInactive=true", it).statusCode())
        }
        assertEquals(200, request("PUT", path, admin, privateRead.body().let { "{\"groups\":$it}" }).statusCode())
        assertEquals(json.readTree(privateRead.body()), json.readTree(request("GET", "$path?includeInactive=true", admin).body()))
    }

    @Test
    fun merchantPublishesEditsAndTogglesCustomerVisibility() {
        val merchant = "catalog-http-owner"
        merchants.save(MerchantRecord(id = merchant, name = "Catalog HTTP owner", status = "ACTIVE"))
        // Supported newly registered/legacy merchants need not have an optional curated storefront row.
        val owner = token(merchant)
        val other = token("catalog-http-other")
        val customer = token("catalog-http-customer", RoleCode.CUSTOMER)
        val payload = """{"merchantId":"$merchant","name":"Mango","kind":"GenericSealedItem","detail":"Fresh mango","basePriceCfa":750,"idempotencyKey":"catalog-test-create"}"""
        val created = request("POST", endpoint, owner, payload)
        assertEquals(200, created.statusCode(), created.body())
        val id = json.readTree(created.body()).path("id").asText()

        val replay = request("POST", endpoint, owner, payload)
        assertEquals(200, replay.statusCode(), replay.body())
        assertEquals(id, json.readTree(replay.body()).path("id").asText())
        assertEquals(409, request("POST", endpoint, owner, payload.replace("750", "999")).statusCode())

        fun readProduct() = json.readTree(request("GET", "/api/catalog/home").body()).let { home ->
            val listing = home.path("products").singleOrNull { it.path("id").asText() == id }
            val shopListing = home.path("merchants").firstOrNull { it.path("id").asText() == merchant }
                ?.path("products")?.singleOrNull { it.path("id").asText() == id }
            assertEquals(listing, shopListing)
            listing
        }

        assertEquals(750, readProduct()?.path("priceCfa")?.asInt())
        assertEquals("Fresh mango", readProduct()?.path("detail")?.asText())
        assertEquals(403, request("POST", endpoint, other, payload).statusCode())
        assertEquals(400, request("POST", "$endpoint/$id/deactivate", other).statusCode())
        assertEquals(403, request("PATCH", "/api/catalog/products/$id", other, """{"status":"INACTIVE"}""").statusCode())
        assertEquals(403, request("POST", endpoint, customer, payload).statusCode())
        val unscoped = fixtureToken(merchant, RoleCode.MERCHANT_OWNER)
        assertEquals(403, request("POST", endpoint, unscoped, payload).statusCode())
        val invalidEdit = request("PATCH", "$endpoint/$id", owner, """{"status":"INACTIVE","basePriceCfa":-1}""")
        assertEquals(400, invalidEdit.statusCode())
        assertEquals("basePriceCfa must be non-negative.", json.readTree(invalidEdit.body()).path("message").asText())
        assertEquals(750, readProduct()?.path("priceCfa")?.asInt())

        val edit = """{"name":"Mango box","detail":"Two ripe mangoes","basePriceCfa":1250}"""
        val updated = request("PATCH", "$endpoint/$id?merchantId=$merchant", owner, edit)
        assertEquals(200, updated.statusCode(), updated.body())
        assertEquals(1250, readProduct()?.path("priceCfa")?.asInt())
        assertEquals("Two ripe mangoes", readProduct()?.path("detail")?.asText())
        assertEquals(200, request("POST", "$endpoint/$id/deactivate", owner).statusCode())
        assertNull(readProduct())
        val inventory = "/api/catalog/products?merchantId=$merchant&includeArchived=true"
        fun readInventory(token: String) = json.readTree(request("GET", inventory, token).body())
        assertEquals("INACTIVE", readInventory(owner).single().path("status").asText())
        assertEquals(0, readInventory(other).size())
        assertEquals(0, readInventory(customer).size())
        assertEquals(200, request("POST", "$endpoint/$id/activate", owner).statusCode())
        assertEquals("Mango box", readProduct()?.path("name")?.asText())
        assertEquals(1250, readProduct()?.path("priceCfa")?.asInt())
    }

    @Test
    fun interruptedCreateRecoversSameOfferAfterAnotherEditorChangesIt() {
        val merchant = "interrupted-catalog-create"
        merchants.save(MerchantRecord(merchant, name = "Fixture retry shop"))
        val owner = token(merchant)
        val payload = """{"merchantId":"$merchant","name":"Café glacé","kind":"GenericSealedItem","basePriceCfa":850,"category":"grocery","idempotencyKey":"interrupted-cafe-create"}"""
        val accepted = request("POST", endpoint, owner, payload)
        assertEquals(200, accepted.statusCode())
        // The sender lost the body. A second device learns the product from the authenticated list.
        val inventory = "$endpoint?merchantId=$merchant"
        val firstRead = json.readTree(request("GET", inventory, owner).body()).single()
        assertEquals("Café glacé", firstRead["name"].asText())
        val id = firstRead["id"].asText()
        val changed = request("PATCH", "$endpoint/$id?merchantId=$merchant", owner,
            """{"basePriceCfa":1000,"expectedRevision":${firstRead["revision"].asLong()}}""")
        assertEquals(200, changed.statusCode(), changed.body())

        val replay = request("POST", endpoint, owner, payload)
        assertEquals(200, replay.statusCode(), replay.body())
        assertEquals(json.readTree(changed.body()), json.readTree(replay.body()))
        assertEquals(listOf(id), json.readTree(request("GET", inventory, owner).body()).map { it["id"].asText() })
        val differentIntent = request("POST", endpoint, owner, payload.replace("850", "950"))
        assertEquals(409, differentIntent.statusCode(), differentIntent.body())
        assertEquals("catalog_create_conflict", json.readTree(differentIntent.body())["code"].asText())

        val legacyKey = "previous-client-create"
        val legacyId = UUID.nameUUIDFromBytes("merchant-catalog:$merchant\u0000$legacyKey".toByteArray()).toString()
        products.save(ProductRecord(id = legacyId, merchantId = merchant, name = "Legacy offer",
            kind = dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind.GenericSealedItem, basePriceCfa = 600))
        val legacy = request("POST", endpoint, owner,
            """{"merchantId":"$merchant","name":"Legacy offer","kind":"GenericSealedItem","basePriceCfa":600,"productReferenceId":"","idempotencyKey":"$legacyKey"}""")
        assertEquals(200, legacy.statusCode(), legacy.body())
        assertEquals(legacyId, json.readTree(legacy.body())["id"].asText())
    }

    @Test
    fun concurrentEditorsUseOneRevisionAndKeepALegacyActiveOfferPublic() {
        val merchant = "catalog-revision-shop"
        val id = "catalog-revision-offer"
        val reference = "ref-catalog-revision-coffee"
        merchants.save(MerchantRecord(merchant, name = "Revision shop"))
        sharedReferences.save(dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord(reference, "Café", "grocery", "coffee"))
        products.save(ProductRecord(id = id, merchantId = merchant, name = "Café maison", productReferenceId = reference,
            category = "grocery", photoRequired = true, basePriceCfa = 2000, unitDeliveryWeightGrams = 750,
            originalPriceCfa = 2300, bargainFloorCfa = 1800, optionHint = "Torréfaction artisanale"))
        val owner = token(merchant)
        val staff = fixtureToken("revision-staff", RoleCode.MERCHANT_STAFF, merchant)
        val inventory = "$endpoint?merchantId=$merchant"
        val editorA = json.readTree(request("GET", inventory, owner).body()).single()
        val editorB = json.readTree(request("GET", inventory, staff).body()).single()
        val revision = editorA["revision"].asLong()
        assertEquals(revision, editorB["revision"].asLong())
        val path = "$endpoint/$id?merchantId=$merchant"
        val waiting = CountDownLatch(2)
        val edits = listOf(owner to "Édition d’Adjoa", staff to "Quantité emballée")
        Executors.newFixedThreadPool(2).use { pool ->
            val responses = edits.map { (actor, name) ->
                pool.submit<HttpResponse<String>> {
                    waiting.countDown()
                    check(waiting.await(5, TimeUnit.SECONDS))
                    request("PATCH", path, actor, """{"name":"$name","status":"ACTIVE","expectedRevision":$revision}""")
                }
            }.map { it.get(15, TimeUnit.SECONDS) }
            assertEquals(listOf(200, 409), responses.map { it.statusCode() }.sorted(), responses.map { it.body() }.toString())
            val rejected = json.readTree(responses.single { it.statusCode() == 409 }.body())
            assertEquals("catalog_product_stale", rejected["code"].asText())
            val saved = json.readTree(responses.single { it.statusCode() == 200 }.body())
            assertEquals(revision + 1, saved["revision"].asLong())
            assertEquals(reference, saved["productReference"]["id"].asText())
            val read = json.readTree(request("GET", inventory, staff).body()).single()
            assertEquals(saved, read)
            val public = json.readTree(request("GET", "/api/catalog/products?merchantId=$merchant").body()).single()
            assertEquals(saved["name"], public["name"])
            assertEquals("ACTIVE", public["status"].asText())
            assertTrue(!public.has("revision"))
            assertEquals("Café", sharedReferences.findById(reference).orElseThrow().name)
        }

        val cleared = request("PATCH", path, owner, """{
            "expectedRevision":${revision + 1},"optionHint":"","detail":"Épicerie de Lomé","category":"grocery",
            "clearFields":["originalPriceCfa","bargainFloorCfa","unitDeliveryWeightGrams"],"bulky":true
        }""")
        assertEquals(200, cleared.statusCode(), cleared.body())
        val reopened = json.readTree(request("GET", inventory, owner).body()).single()
        assertEquals(json.readTree(cleared.body()), reopened)
        for (field in listOf("optionHint", "originalPriceCfa", "bargainFloorCfa", "unitDeliveryWeightGrams")) {
            assertTrue(reopened.path(field).isNull, field)
        }
        assertEquals("Épicerie de Lomé", reopened["detail"].asText())
        assertTrue(reopened["bulky"].asBoolean())
        assertEquals(403, request("PATCH", path, token("catalog-foreign-shop"), """{"name":"Foreign"}""").statusCode())
        assertEquals(401, request("PATCH", path, body = """{"name":"Anonymous"}""").statusCode())
    }

    @Test
    fun nonWholePricesAndInvalidFieldsLeaveExistingOfferUnchanged() {
        val merchant = "catalog-validation-shop"
        val id = "catalog-validation-offer"
        merchants.save(MerchantRecord(merchant, name = "Validation shop"))
        products.save(ProductRecord(id = id, merchantId = merchant, name = "Mangue séchée", basePriceCfa = 1600))
        val owner = token(merchant)
        val path = "$endpoint/$id?merchantId=$merchant"
        assertEquals(401, request("POST", endpoint, body = """{"merchantId":"$merchant","name":"Fixture"}""").statusCode())
        assertEquals(400, request("POST", endpoint, owner,
            """{"merchantId":"$merchant","name":"Fixture","basePriceCfa":199.75}""").statusCode())
        for (invalid in listOf(
            """{"basePriceCfa":100.5}""",
            """{"basePriceCfa":-1}""",
            """{"basePriceCfa":2147483648}""",
            """{"name":"    "}""",
            """{"category":"invalid category"}""",
            """{"unitDeliveryWeightGrams":0}""",
            """{"clearFields":["status"]}""",
            """{"originalPriceCfa":1800,"clearFields":["originalPriceCfa"]}""",
            """{"name":"No delta","expectedRevision":0.5}""",
        )) {
            assertEquals(400, request("PATCH", path, owner, invalid).statusCode(), invalid)
        }
        val read = json.readTree(request("GET", "$endpoint?merchantId=$merchant", owner).body()).single()
        assertEquals("Mangue séchée", read["name"].asText())
        assertEquals(1600, read["priceCfa"].asInt())
        assertEquals(0, read["revision"].asInt())
        assertEquals("ACTIVE", read["status"].asText())
    }

    @Test
    fun vendorToggleControlsNewAndExistingThreadOffers() {
        val merchant = "bargaining-http-owner"
        val product = "existing-bargaining-product"
        merchants.save(MerchantRecord(id = merchant, name = "Bargaining merchant"))
        storefronts.save(MerchantStorefrontRecord(merchantId = merchant))
        products.save(
            ProductRecord(id = product, merchantId = merchant, name = "Rice", basePriceCfa = 2000, bargainingEnabled = true)
        )
        val owner = token(merchant)
        val customerUser = users.save(User(email = "bargaining-http-customer@fixture.invalid", provider = AuthProvider.EMAIL))
        val customer = jwt.generateAccessToken(UserSession(requireNotNull(customerUser.id), customerUser.email, AuthProvider.EMAIL, setOf(RoleCode.CUSTOMER)))
        val other = token("bargaining-http-other")
        val threads = "/api/bargaining/threads"
        val newThread = """{"productId":"$product","amountCfa":1500}"""
        val initial = request("POST", threads, customer, newThread)
        assertEquals(200, initial.statusCode(), initial.body())
        val threadId = json.readTree(initial.body()).path("id").asText()
        val offers = "$threads/$threadId/offers"

        fun updateEligibility(enabled: Boolean, token: String) =
            request("PATCH", "$endpoint/$product?merchantId=$merchant", token, """{"bargainingEnabled":$enabled}""")

        fun assertEligibility(expected: Boolean) {
            val inventory = request("GET", "/api/catalog/products?merchantId=$merchant&includeArchived=true", owner)
            assertEquals(200, inventory.statusCode())
            assertEquals(expected, json.readTree(inventory.body()).single().get("bargainingEnabled").booleanValue())
            val home = json.readTree(request("GET", "/api/catalog/home").body())
            val listing = home.path("products").single { it.path("id").asText() == product }
            val shop = home.path("merchants").single { it.path("id").asText() == merchant }
            assertEquals(expected, listing.get("bargainingEnabled").booleanValue())
            assertEquals(listing, shop.path("products").single())
        }

        assertEquals(200, updateEligibility(false, owner).statusCode())
        assertEligibility(false)
        for (rejected in listOf(
            request("POST", threads, customer, newThread),
            request("POST", offers, customer, """{"amountCfa":1600}"""),
        )) {
            assertEquals(400, rejected.statusCode(), rejected.body())
            assertEquals("This product does not accept bargaining.", json.readTree(rejected.body()).path("message").asText())
        }
        val history = json.readTree(request("GET", threads, customer).body()).single()
        assertEquals(1, history.path("offers").size())
        assertEquals(1500, history.path("lastOfferCfa").asInt())
        assertEquals(403, updateEligibility(true, other).statusCode())
        assertEquals(400, request("PATCH", "$endpoint/$product", other, """{"bargainingEnabled":true}""").statusCode())
        assertEligibility(false)

        assertEquals(200, updateEligibility(true, owner).statusCode())
        assertEquals(200, request("PATCH", "$endpoint/$product", owner, """{"detail":"Legacy edit"}""").statusCode())
        assertEligibility(true)
        val firstOffer = json.readTree(initial.body()).path("offers").single().path("id").asText()
        val counter = request("POST", offers, owner,
            """{"offerType":"COUNTER_OFFER","amountCfa":1600,"expectedOfferId":"$firstOffer","idempotencyKey":"toggle-counter"}""")
        assertEquals(200, counter.statusCode(), counter.body())
        val counterId = json.readTree(counter.body()).path("offers").last().path("id").asText()
        assertEquals(200, request("POST", offers, customer,
            """{"offerType":"REJECT","expectedOfferId":"$counterId","idempotencyKey":"toggle-reject"}""").statusCode())
        val resumed = request("POST", threads, customer, newThread)
        assertEquals(200, resumed.statusCode(), resumed.body())
        assertEquals(threadId, json.readTree(resumed.body()).path("id").asText())
    }

    @Test
    fun sellerCameraPhotoAndApprovedGenericReferenceReachTheCustomerCatalog() {
        val merchant = "photo-http-owner"
        merchants.save(MerchantRecord(id = merchant, name = "Photo merchant"))
        storefronts.save(MerchantStorefrontRecord(merchantId = merchant))
        val owner = token(merchant)
        val other = token("photo-http-other")
        val camera = request("POST", endpoint, owner,
            """{"merchantId":"$merchant","name":"Prepared meal","basePriceCfa":1200,"cameraVerified":true}""")
        assertEquals(200, camera.statusCode(), camera.body())
        val initial = json.readTree(camera.body())
        val id = initial.get("id").asText()
        assertEquals("INACTIVE", initial.get("status").asText())
        assertEquals(false, initial.get("cameraVerified").asBoolean())
        assertEquals(400, request("POST", "$endpoint/$id/activate", owner).statusCode())
        assertEquals(400, request("PATCH", "$endpoint/$id", owner,
            """{"status":"ACTIVE","cameraVerified":true}""").statusCode())

        val jpg = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(12, 12, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        val image = "/api/catalog/products/$id/image"
        assertEquals(400, upload(id, merchant, owner, "wrong".toByteArray(), "image/jpeg").statusCode())
        assertEquals(400, upload(id, merchant, owner, jpg, "image/png").statusCode())
        assertEquals(413, upload(id, merchant, owner, ByteArray(8 * 1024 * 1024 + 1), "image/jpeg").statusCode())
        assertEquals(403, upload(id, merchant, other, jpg, "image/jpeg").statusCode())
        assertEquals(404, request("GET", image).statusCode())

        val attached = upload(id, merchant, owner, jpg, "image/jpeg")
        assertEquals(200, attached.statusCode(), attached.body())
        val attachedPhoto = json.readTree(attached.body())
        assertEquals(image, attachedPhoto.get("imageUrl").asText())
        assertEquals(initial["revision"].asLong() + 1, attachedPhoto["revision"].asLong())
        assertEquals(404, request("GET", image).statusCode())
        assertEquals(200, request("POST", "$endpoint/$id/activate", owner).statusCode())
        val binary = client.send(HttpRequest.newBuilder(URI.create("http://localhost:$port$image")).build(),
            HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200, binary.statusCode())
        assertEquals(12, javax.imageio.ImageIO.read(binary.body().inputStream()).width)

        val standard = request("POST", endpoint, owner,
            """{"merchantId":"$merchant","name":"Sealed item","kind":"GenericSealedItem","basePriceCfa":500,"status":"INACTIVE"}""")
        assertEquals(200, standard.statusCode(), standard.body())
        val standardId = json.readTree(standard.body()).get("id").asText()
        val photo = "$endpoint/$standardId/photos"
        assertEquals(400, request("POST", photo, owner,
            """{"source":"GenericCatalogReference","catalogImageId":"standard","sourceUrl":"https://unapproved.example/image.jpg"}""").statusCode())
        val generic = request("POST", photo, owner, """{"source":"GenericCatalogReference","catalogImageId":"standard"}""")
        assertEquals(200, generic.statusCode(), generic.body())
        assertEquals(json.readTree(standard.body())["revision"].asLong() + 1, json.readTree(generic.body())["revision"].asLong())
        assertEquals(200, request("POST", "$endpoint/$standardId/activate", owner).statusCode())
        val visible = json.readTree(request("GET", "/api/catalog/products?merchantId=$merchant").body())
        val images = visible.associate { it.get("id").asText() to it.get("imageUrl").asText() }
        assertEquals(mapOf(id to image, standardId to "https://cdn.sequo.example/catalog/standard.jpg"), images)
        val home = json.readTree(request("GET", "/api/catalog/home").body())
        val shop = home.get("merchants").single { it.get("id").asText() == merchant }
        assertEquals(images, shop.get("products").associate { it.get("id").asText() to it.get("imageUrl").asText() })
        assertEquals(200, request("POST", "$endpoint/$id/deactivate", owner).statusCode())
        assertEquals(404, request("GET", image).statusCode())
    }

    @Test
    fun merchantOptionsKeepIdsAndCustomerQuoteUsesPersistedRules() {
        val merchant = "options-http-owner"
        val id = "options-http-food"
        merchants.save(MerchantRecord(id = merchant, name = "Options merchant"))
        storefronts.save(MerchantStorefrontRecord(merchantId = merchant))
        products.save(ProductRecord(id = id, merchantId = merchant, name = "Rice", category = "food", basePriceCfa = 2000))
        val owner = token(merchant)
        val other = token("other-options-merchant")
        val merchantPath = "$endpoint/$id/customizations"
        val publicPath = "/api/catalog/products/$id/customizations"
        val setup = """{"groups":[{"name":"Side","minChoices":1,"maxChoices":1,"options":[{"name":"Plantain","priceDeltaCfa":500},{"name":"Salad","priceDeltaCfa":200,"active":false}]}]}"""
        val response = request("PUT", "$merchantPath?merchantId=$merchant", owner, setup)
        assertEquals(200, response.statusCode(), response.body())
        val group = json.readTree(response.body()).single()
        val groupId = group.get("id").asText()
        val plantain = group.get("options").first { it.get("name").asText() == "Plantain" }.get("id").asText()
        val salad = group.get("options").first { it.get("name").asText() == "Salad" }.get("id").asText()
        val retried = request("PUT", "$merchantPath?merchantId=$merchant", owner, setup)
        assertEquals(200, retried.statusCode(), retried.body())
        assertEquals(groupId, json.readTree(retried.body()).single().get("id").asText())
        assertEquals(403, request("PUT", "$merchantPath?merchantId=$merchant", other, setup).statusCode())
        assertEquals(400, request("PUT", "$merchantPath?merchantId=other-options-merchant", other, setup).statusCode())
        assertEquals(403, request("PUT", publicPath, other, setup).statusCode())
        val shop = json.readTree(request("GET", "/api/catalog/home").body()).get("merchants")
            .single { it.get("id").asText() == merchant }
        assertEquals(group, shop.get("products").single().get("customizations").single())

        fun quote(options: String) = request("POST", "$publicPath/quote", body =
            """{"selections":[{"groupId":"$groupId","optionIds":$options}]}""")
        val valid = quote("""["$plantain"]""")
        assertEquals(200, valid.statusCode(), valid.body())
        assertEquals(2500, json.readTree(valid.body()).get("unitPriceCfa").asInt())
        for ((selection, message) in listOf(
            "[]" to "requires at least",
            """["unknown"]""" to "does not exist",
            """["$salad"]""" to "not currently available",
            """["$plantain","$salad"]""" to "allows at most",
        )) {
            val rejected = quote(selection)
            assertEquals(400, rejected.statusCode(), rejected.body())
            kotlin.test.assertTrue(rejected.body().contains(message), rejected.body())
        }

        val user = users.save(User(email = "options-cart@sequo.test", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val customer = jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, AuthProvider.EMAIL))
        fun saveCart(selections: String) = request("PUT", "/api/cart/items", customer,
            """{"productId":"$id","quantity":2,"selections":$selections,"unitPriceCfa":1}""")
        fun side(optionId: String) = """[{"groupId":"$groupId","optionIds":["$optionId"]}]"""
        for (selection in listOf("[]", side("unknown"), side(salad))) {
            val rejected = saveCart(selection)
            assertEquals(400, rejected.statusCode(), rejected.body())
        }
        val emptyCart = request("GET", "/api/cart", customer)
        assertEquals(0, json.readTree(emptyCart.body()).path("totalItems").asInt())
        val added = saveCart(side(plantain))
        assertEquals(200, added.statusCode(), added.body())
        val line = json.readTree(added.body()).path("items").single()
        assertEquals(5000, line.path("lineTotalCfa").asInt())
        assertEquals(json.readTree(side(plantain)), line.path("selections"))
        assertEquals(line.path("id"), json.readTree(saveCart(side(plantain)).body()).path("items").single().path("id"))

        val edit = """{"groups":[{"id":"$groupId","name":"Side","minChoices":1,"maxChoices":1,"options":[{"id":"$plantain","name":"Plantain","priceDeltaCfa":650},{"id":"$salad","name":"Salad","priceDeltaCfa":200,"active":false}]}]}"""
        val saved = request("PUT", "$merchantPath?merchantId=$merchant", owner, edit)
        assertEquals(200, saved.statusCode(), saved.body())
        assertEquals(groupId, json.readTree(saved.body()).single().get("id").asText())
        assertEquals(2650, json.readTree(quote("""["$plantain"]""").body()).get("unitPriceCfa").asInt())
        val restored = request("GET", "/api/cart", customer)
        assertEquals(200, restored.statusCode(), restored.body())
        assertEquals(5300, json.readTree(restored.body()).path("items").single().path("lineTotalCfa").asInt())
    }

    @Test
    fun cartQuoteUsesSavedDestinationAndCurrentPricesDespiteClientOverrides() {
        val user = users.save(User(email = "cart-http@sequo.test", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val userId = requireNotNull(user.id)
        val customer = jwt.generateAccessToken(UserSession(userId, user.email, AuthProvider.EMAIL, setOf(RoleCode.CUSTOMER)))
        val address = addresses.save(CustomerAddressRecord(
            "cart-http-home", userId, CustomerAddressKind.HOME, "Home", "Fixture", "+22890000000",
            "Lomé", latitude = 0.0, longitude = Math.toDegrees(5_001.0 / 6_371_000.0),
        ))
        products.save(ProductRecord(id = "cart-http-product", name = "Basket item", basePriceCfa = 2000))
        val put = request("PUT", "/api/cart/items", customer,
            """{"productId":"cart-http-product","quantity":2,"unitPriceCfa":1,"subtotalCfa":2}""")
        assertEquals(200, put.statusCode(), put.body())
        val path = "/api/cart/quote?addressId=${address.id}&distanceKm=0&totalCfa=1"
        assertEquals(403, request("GET", path).statusCode())
        assertEquals(400, request("GET", path, token("other-cart-http", RoleCode.CUSTOMER)).statusCode())
        val quote = request("GET", path, customer)
        assertEquals(200, quote.statusCode(), quote.body())
        val quoteJson = json.readTree(quote.body())
        assertEquals(5001, quoteJson.path("distanceMeters").asInt())
        assertEquals("straight-line-estimator", quoteJson.path("distanceSource").asText())
        assertEquals(6, quoteJson.path("billableKm").asInt())
        assertEquals(4000, quoteJson.path("productTotalCfa").asInt())
        assertEquals(500, quoteJson.path("deliveryFeeCfa").asInt())
        assertEquals(4500, quoteJson.path("totalCfa").asInt())
    }

    @Test
    fun customerEditsAndRestoresTwoPlainCartLinesAcrossHttpRequests() {
        val user = users.save(User(email = "plain-cart-http@sequo.test", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val userId = requireNotNull(user.id)
        val customer = jwt.generateAccessToken(UserSession(userId, user.email, AuthProvider.EMAIL))
        val first = products.save(ProductRecord(id = "plain-cart-rice", name = "Rice", basePriceCfa = 800))
        val second = products.save(ProductRecord(id = "plain-cart-water", name = "Water", basePriceCfa = 300))
        fun put(id: String, quantity: Int): JsonNode {
            val response = request("PUT", "/api/cart/items", customer, """{"productId":"$id","quantity":$quantity}""")
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())
        }
        fun readCart(): JsonNode {
            val response = request("GET", "/api/cart", customer)
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())
        }

        val riceLine = put(first.id, 1).path("items").single().path("id").asText()
        put(second.id, 2)
        put(first.id, 3)
        val restored = readCart()
        assertEquals(2, restored.path("items").size())
        assertEquals(5, restored.path("totalItems").asInt())
        assertEquals(3000, restored.path("subtotalCfa").asInt())
        assertEquals(riceLine, restored.path("items").single {
            it.path("product").path("id").asText() == first.id
        }.path("id").asText())

        products.save(first.apply { basePriceCfa = 900 })
        assertEquals(3300, readCart().path("subtotalCfa").asInt())
        products.save(second.apply { status = CatalogProductStatus.INACTIVE })
        val unavailable = readCart().path("items").single { !it.path("available").asBoolean() }
        assertEquals(second.id, unavailable.path("product").path("id").asText())
        assertEquals(true, unavailable.path("lineTotalCfa").isNull)

        val removal = request("DELETE", "/api/cart/items/${unavailable.path("id").asText()}", customer)
        assertEquals(200, removal.statusCode(), removal.body())
        val remaining = readCart()
        assertEquals(riceLine, remaining.path("items").single().path("id").asText())
        assertEquals(2700, remaining.path("subtotalCfa").asInt())
    }

    @Test
    fun nonFoodSizesAreRequiredAndMeasuredAmountsArePricedByTheServer() {
        val merchant = "selling-options-owner"
        merchants.save(MerchantRecord(id = merchant, name = "Selling options merchant"))
        storefronts.save(MerchantStorefrontRecord(merchantId = merchant))
        val owner = token(merchant)
        val shirt = "selling-options-shirt"
        val beans = "selling-options-beans"
        products.save(ProductRecord(id = shirt, merchantId = merchant, name = "Shirt", category = "fashion", basePriceCfa = 5000))
        products.save(ProductRecord(id = beans, merchantId = merchant, name = "Beans", category = "grocery", basePriceCfa = 1000))
        val sizes = request("PUT", "$endpoint/$shirt/customizations?merchantId=$merchant", owner,
            """{"groups":[{"name":"Size","type":"SIZE","minChoices":1,"maxChoices":1,"options":[{"name":"M"},{"name":"L","active":false}]}]}""")
        assertEquals(200, sizes.statusCode(), sizes.body())
        val sizeGroup = json.readTree(sizes.body()).single()
        fun selected(group: JsonNode, name: String) = """[{"groupId":"${group["id"].asText()}","optionIds":["${group["options"].single { it["name"].asText() == name }["id"].asText()}"]}]"""
        fun quote(id: String, selections: String) = request("POST", "/api/catalog/products/$id/customizations/quote", body = """{"selections":$selections,"unitPriceCfa":1}""")
        assertEquals(400, quote(shirt, "[]").statusCode())
        assertEquals(400, quote(shirt, selected(sizeGroup, "L")).statusCode())
        assertEquals(5000, json.readTree(quote(shirt, selected(sizeGroup, "M")).body())["unitPriceCfa"].asInt())
        val path = "$endpoint/$beans/customizations?merchantId=$merchant"
        val measuredBody = """{"groups":[{"name":"Weight","type":"MEASURE","unit":"KG","minChoices":1,"maxChoices":1,"options":[{"name":"0.5 kg","measureAmount":"0.5"},{"name":"2 kg","measureAmount":"2"}]}]}"""
        val measured = request("PUT", path, owner, measuredBody)
        assertEquals(200, measured.statusCode(), measured.body())
        val weight = json.readTree(measured.body()).single()
        assertEquals("MEASURE", weight["type"].asText())
        assertEquals(500, json.readTree(quote(beans, selected(weight, "0.5 kg")).body())["unitPriceCfa"].asInt())
        assertEquals(2000, json.readTree(quote(beans, selected(weight, "2 kg")).body())["unitPriceCfa"].asInt())
        for (invalid in listOf(
            measuredBody.replace("\"0.5\"", "\"0\""),
            measuredBody.replace("\"0.5\"", "\"0.0001\""),
            measuredBody.replace("\"KG\"", "\"UNKNOWN\""),
            measuredBody.replace("\"minChoices\":1", "\"minChoices\":0"),
        )) assertEquals(400, request("PUT", path, owner, invalid).statusCode())
        val user = users.save(User(email = "measured-cart@sequo.test", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val customer = jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, AuthProvider.EMAIL))
        val saved = request("PUT", "/api/cart/items", customer,
            """{"productId":"$beans","quantity":3,"selections":${selected(weight, "0.5 kg")},"unitPriceCfa":1}""")
        assertEquals(200, saved.statusCode(), saved.body())
        val line = json.readTree(saved.body())["items"].single()
        assertEquals(1500, line["lineTotalCfa"].asInt())
        assertEquals(1500, line["productTotalCfa"].asInt())
        assertEquals(0, line["optionTotalCfa"].asInt())
        // Old editors can round-trip choices without erasing newly added typed metadata.
        val legacy = measuredBody.replace("\"type\":\"MEASURE\",", "").replace("\"unit\":\"KG\",", "")
            .replace(",\"measureAmount\":\"0.5\"", "").replace(",\"measureAmount\":\"2\"", "")
        assertEquals(200, request("PUT", path, owner, legacy).statusCode())
        assertEquals(500, json.readTree(quote(beans, selected(weight, "0.5 kg")).body())["unitPriceCfa"].asInt())
    }

    @Test
    fun merchantStockAndPublicationAreSeparateScopedAndRetrySafe() {
        val shop = "stock-lifecycle-owner"
        val owner = token(shop)
        val staff = token(shop, RoleCode.MERCHANT_STAFF)
        val other = token("another-stock-shop")
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "Stock lifecycle fixture shop"))
        val create = """{"merchantId":"$shop","name":"Fixture sealed goods","kind":"GenericSealedItem","basePriceCfa":1200,"idempotencyKey":"stock-lifecycle-create","outOfStock":true}"""
        val created = request("POST", endpoint, owner, create)
        assertEquals(200, created.statusCode(), created.body())
        val first = json.readTree(created.body())
        val id = first.path("id").asText()
        val version = first.path("revision").asLong()
        val public = "/api/catalog/products/$id"
        val edit = "$endpoint/$id?merchantId=$shop"
        val activate = "$endpoint/$id/activate?merchantId=$shop"
        val deactivate = "$endpoint/$id/deactivate?merchantId=$shop"
        fun publicDetail() = request("GET", public)
        fun lifecycle(path: String, revision: Long, actor: String) = request("POST", "$path&expectedRevision=$revision", actor)
        fun stock(value: Boolean, revision: Long, actor: String? = owner) = request("PATCH", edit, actor,
            """{"outOfStock":$value,"expectedRevision":$revision}""")
        fun statusBody(response: HttpResponse<String>, status: String, outOfStock: Boolean): JsonNode {
            assertEquals(200, response.statusCode(), response.body())
            val state = json.readTree(response.body())
            assertEquals(status, state.path("status").asText())
            assertEquals(outOfStock, state.path("outOfStock").asBoolean())
            return state
        }
        fun error(response: HttpResponse<String>, status: Int, code: String) {
            assertEquals(status, response.statusCode(), response.body())
            assertEquals(code, json.readTree(response.body()).path("code").asText())
        }
        assertEquals(id, statusBody(request("POST", endpoint, owner, create), "ACTIVE", true).path("id").asText())
        error(request("POST", endpoint, owner, create.replace("true", "false")), 409, "catalog_create_conflict")
        val detail = publicDetail()
        statusBody(detail, "ACTIVE", true)
        assertEquals("no-store", detail.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals(401, stock(false, version, null).statusCode())
        assertEquals(403, stock(false, version, other).statusCode())
        assertEquals(403, stock(false, version, token(shop, RoleCode.CUSTOMER)).statusCode())
        assertEquals(403, lifecycle(deactivate, version, other).statusCode())
        assertEquals(401, request("POST", "$deactivate&expectedRevision=$version").statusCode())
        assertEquals(version, statusBody(stock(true, version, staff), "ACTIVE", true).path("revision").asLong())
        val restocked = statusBody(stock(false, version, staff), "ACTIVE", false).path("revision").asLong()
        assertEquals(version + 1, restocked)
        assertEquals(restocked, statusBody(stock(false, version, staff), "ACTIVE", false).path("revision").asLong())
        error(stock(true, version), 409, "catalog_product_stale")
        error(request("PATCH", edit, owner, """{"expectedRevision":$version,"outOfStock":false,"name":"Stale change"}"""), 409, "catalog_product_stale")
        val soldOut = statusBody(stock(true, restocked), "ACTIVE", true).path("revision").asLong()
        val hidden = statusBody(lifecycle(deactivate, soldOut, owner), "INACTIVE", true).path("revision").asLong()
        assertEquals(soldOut + 1, hidden)
        assertEquals(hidden, statusBody(lifecycle(deactivate, soldOut, staff), "INACTIVE", true).path("revision").asLong())
        assertEquals(404, publicDetail().statusCode())
        assertEquals(404, request("GET", "$public-unknown").statusCode())
        assertTrue(json.readTree(request("GET", "/api/catalog/products?merchantId=$shop").body()).isEmpty)
        error(lifecycle(activate, soldOut, owner), 409, "catalog_product_stale")
        val unpublishedRestock = statusBody(stock(false, hidden), "INACTIVE", false).path("revision").asLong()
        assertEquals(404, publicDetail().statusCode())
        val archived = request("PATCH", edit, staff, """{"status":"ARCHIVED","expectedRevision":$unpublishedRestock}""")
        val archiveRevision = statusBody(archived, "ARCHIVED", false).path("revision").asLong()
        assertEquals(404, publicDetail().statusCode())
        val visible = statusBody(lifecycle(activate, archiveRevision, staff), "ACTIVE", false).path("revision").asLong()
        assertEquals(archiveRevision + 1, visible)
        assertEquals(visible, statusBody(lifecycle(activate, archiveRevision, owner), "ACTIVE", false).path("revision").asLong())
        statusBody(publicDetail(), "ACTIVE", false)
    }

    @Test
    fun sellingOptionsKeepStableIdsAndUseProductRevisionForScopedEdits() {
        val shop = "selling-cas-fixture"
        val id = "selling-cas-product"
        val owner = token(shop)
        val staff = token(shop, RoleCode.MERCHANT_STAFF)
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "Selling options fixture"))
        val product = products.saveAndFlush(ProductRecord(id = id, merchantId = shop, name = "Packaged product", basePriceCfa = 1500))
        val optionPath = "$endpoint/$id/customizations?merchantId=$shop"
        val productPath = "$endpoint/$id?merchantId=$shop"
        val initial = """{"expectedRevision":${product.version},"groups":[{"name":"Pack","type":"SIZE","options":[{"name":"Six units","priceDeltaCfa":300,"active":false}]}]}"""
        assertEquals(401, request("PUT", optionPath, body = initial).statusCode())
        assertEquals(403, request("PUT", optionPath, token(shop, RoleCode.CUSTOMER), initial).statusCode())
        assertEquals(403, request("PUT", optionPath, token("another-selling-fixture"), initial).statusCode())
        assertEquals(400, request("PUT", "$endpoint/$id/customizations?merchantId=another-selling-fixture", token("another-selling-fixture"), initial).statusCode())
        assertEquals(400, request("PUT", optionPath, owner, initial.replace("300", "3.25")).statusCode())
        val created = request("PUT", optionPath, owner, initial)
        assertEquals(200, created.statusCode(), created.body())
        val firstRevision = created.headers().firstValue("X-Catalog-Revision").orElseThrow().toLong()
        assertEquals(product.version + 1, firstRevision)
        val group = json.readTree(created.body()).single()
        val groupId = group.path("id").asText()
        val optionId = group.path("options").single().path("id").asText()
        val readback = json.readTree(request("GET", "$endpoint?merchantId=$shop", staff).body()).single()
        assertEquals(firstRevision, readback.path("revision").asLong())
        assertEquals(group, readback.path("customizations").single())
        val retry = request("PUT", optionPath, owner, initial)
        assertEquals(200, retry.statusCode(), retry.body())
        assertEquals(created.body(), retry.body())
        assertEquals(firstRevision.toString(), retry.headers().firstValue("X-Catalog-Revision").orElseThrow())

        fun edit(revision: Long, name: String) = """{"expectedRevision":$revision,"groups":[{"id":"$groupId","name":"Pack","type":"SIZE","options":[{"id":"$optionId","name":"$name"}]}]}"""
        val reset = request("PUT", optionPath, staff, edit(firstRevision, "Six bottles"))
        assertEquals(200, reset.statusCode(), reset.body())
        val secondRevision = reset.headers().firstValue("X-Catalog-Revision").orElseThrow().toLong()
        assertEquals(firstRevision + 1, secondRevision)
        val saved = json.readTree(reset.body()).single()
        assertEquals(groupId, saved.path("id").asText())
        val savedOption = saved.path("options").single()
        assertEquals(optionId, savedOption.path("id").asText())
        assertEquals("Six bottles", savedOption.path("name").asText())
        assertEquals(0, savedOption.path("priceDeltaCfa").asInt())
        assertTrue(savedOption.path("active").asBoolean())
        val stale = request("PUT", optionPath, owner, edit(firstRevision, "Stale label"))
        assertEquals(409, stale.statusCode(), stale.body())
        assertEquals("catalog_product_stale", json.readTree(stale.body()).path("code").asText())
        assertEquals(409, request("PATCH", productPath, owner, """{"expectedRevision":$firstRevision,"bulky":true}""").statusCode())
        val delivery = request("PATCH", productPath, owner, """{"expectedRevision":$secondRevision,"unitDeliveryWeightGrams":3500,"bulky":true}""")
        assertEquals(200, delivery.statusCode(), delivery.body())
        val deliveryRecord = json.readTree(delivery.body())
        assertEquals(3500, deliveryRecord.path("unitDeliveryWeightGrams").asInt())
        assertTrue(deliveryRecord.path("bulky").asBoolean())
        assertEquals(409, request("PUT", optionPath, staff, edit(secondRevision, "Stale after delivery edit")).statusCode())
        val selected = """{"selections":[{"groupId":"$groupId","optionIds":["$optionId"]}]}"""
        val publicQuote = "/api/catalog/products/$id/customizations/quote"
        assertEquals(1500, json.readTree(request("POST", publicQuote, body = selected).body()).path("unitPriceCfa").asInt())
        val disabled = edit(deliveryRecord.path("revision").asLong(), "Six bottles").replace("\"type\":\"SIZE\"", "\"type\":\"SIZE\",\"active\":false")
        val disableResult = request("PUT", optionPath, staff, disabled)
        assertEquals(200, disableResult.statusCode(), disableResult.body())
        assertTrue(json.readTree(request("GET", "/api/catalog/products/$id/customizations").body()).isEmpty)
        assertEquals(400, request("POST", publicQuote, body = selected).statusCode())
        assertEquals(1500, json.readTree(request("POST", publicQuote, body = """{"selections":[]}""").body()).path("unitPriceCfa").asInt())
        val revisionWithDisabledGroup = disableResult.headers().firstValue("X-Catalog-Revision").orElseThrow().toLong()
        assertEquals(200, request("PUT", optionPath, owner, """{"expectedRevision":$revisionWithDisabledGroup,"groups":[]}""").statusCode())
        assertEquals(409, request("PUT", optionPath, staff, edit(revisionWithDisabledGroup, "Deleted selection")).statusCode())
    }

    @Test
    fun colorChoicesExposeOnlyTheirOwnVisibleApprovedPhotoAndKeepItThroughLegacyEdits() {
        val shop = "color-photo-shop"
        val id = "color-photo-shirt"
        val other = "color-photo-other-shirt"
        val owner = token(shop)
        val mediaBase = "https://api.sequoservice.com/test-catalog/"
        val blueUrl = "${mediaBase}color-option-blue.jpg"
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "Color photo shop"))
        storefronts.saveAndFlush(MerchantStorefrontRecord(merchantId = shop))
        val product = products.saveAndFlush(ProductRecord(
            id = id, merchantId = shop, name = "Shirt", kind = CatalogProductKind.GenericSealedItem,
            imageUrl = "${mediaBase}color-option-cover.jpg", basePriceCfa = 1500,
        ))
        products.saveAndFlush(ProductRecord(id = other, merchantId = shop, name = "Other shirt"))
        insertGalleryImage(id, "color-photo-blue", blueUrl, "SequoManaged")
        insertGalleryImage(id, "color-photo-hidden", "${mediaBase}color-option-hidden.jpg", "SequoManaged")
        insertGalleryImage(id, "color-photo-review", "${mediaBase}color-option-review.jpg", "SequoManaged", "NeedsReview")
        insertGalleryImage(other, "color-photo-other", "${mediaBase}color-option-other.jpg", "SequoManaged")

        val merchantOptions = "$endpoint/$id/customizations?merchantId=$shop"
        val create = request("PUT", merchantOptions, owner, """{
            "expectedRevision":${product.version},"groups":[
                {"name":"Color","type":"COLOR","options":[
                    {"name":"Blue"},{"name":"Red"},{"name":"Orange"},{"name":"Green"},{"name":"Black","active":false}
                ]},
                {"name":"Size","type":"SIZE","options":[{"name":"M"}]}
            ]
        }""")
        assertEquals(200, create.statusCode(), create.body())
        val initialGroups = json.readTree(create.body())
        val revision = create.headers().firstValue("X-Catalog-Revision").orElseThrow().toLong()
        val gallery = request("PUT", "$endpoint/$id/gallery?merchantId=$shop", owner,
            galleryOrder(revision, listOf("primary", "catalog:color-photo-blue"), "primary"))
        assertEquals(200, gallery.statusCode(), gallery.body())

        fun choices(groups: JsonNode) = groups.flatMap { it.path("options") }.associateBy { it.path("name").asText() }
        val initialChoices = choices(initialGroups)
        val fixturePhotos = mapOf(
            "Blue" to "color-photo-blue",
            "Red" to "color-photo-hidden",
            "Orange" to "color-photo-review",
            "Green" to "color-photo-other",
            "Black" to "color-photo-blue",
            "M" to "color-photo-blue",
        )
        for ((name, imageId) in fixturePhotos) {
            assertEquals(1, jdbc.update("update product_customization_options set catalog_image_id = ? where id = ?",
                imageId, initialChoices.getValue(name).path("id").asText()))
        }

        val publicProduct = "/api/catalog/products/$id"
        fun read(path: String): JsonNode = request("GET", path).let {
            assertEquals(200, it.statusCode(), it.body())
            json.readTree(it.body())
        }
        fun checkImages(groups: JsonNode) {
            val current = choices(groups)
            assertEquals(blueUrl, current.getValue("Blue").path("imageUrl").asText())
            for (name in listOf("Red", "Orange", "Green", "Black", "M")) {
                assertTrue(current.getValue(name).path("imageUrl").isMissingNode, "Unexpected photo for $name")
            }
        }
        checkImages(read("$publicProduct/customizations"))
        checkImages(read(publicProduct).path("customizations"))
        checkImages(read("/api/catalog/products?merchantId=$shop").single { it.path("id").asText() == id }.path("customizations"))

        fun legacyEdit(currentRevision: Long, blueName: String): JsonNode {
            val groups = initialGroups.map { group ->
                mapOf(
                    "id" to group.path("id").asText(), "name" to group.path("name").asText(),
                    "type" to group.path("type").asText(), "options" to group.path("options").map { option ->
                        val name = option.path("name").asText()
                        mapOf(
                            "id" to option.path("id").asText(), "name" to (if (name == "Blue") blueName else name),
                            "active" to option.path("active").asBoolean(),
                        )
                    },
                )
            }
            val saved = request("PUT", merchantOptions, owner,
                json.writeValueAsString(mapOf("expectedRevision" to currentRevision, "groups" to groups)))
            assertEquals(200, saved.statusCode(), saved.body())
            return json.readTree(saved.body())
        }
        val galleryRevision = json.readTree(gallery.body()).path("revision").asLong()
        assertEquals(blueUrl, choices(legacyEdit(galleryRevision, "BLUE")).getValue("BLUE").path("imageUrl").asText())
        val renamed = choices(legacyEdit(galleryRevision + 1, "Sand")).getValue("Sand")
        assertEquals(initialChoices.getValue("Blue").path("id").asText(), renamed.path("id").asText())
        assertTrue(renamed.path("imageUrl").isMissingNode)
        assertTrue(choices(read("$publicProduct/customizations")).getValue("Sand").path("imageUrl").isMissingNode)
    }

    @Test
    fun approvedLegacyGalleryCanBeReorderedAndRemovedWithoutExposingForeignOrRejectedMedia() {
        val shop = "gallery-http-owner"
        val otherShop = "gallery-http-other"
        val product = "gallery-http-generic"
        val foreign = "gallery-http-foreign"
        val owner = token(shop)
        val staff = token(shop, RoleCode.MERCHANT_STAFF)
        merchants.saveAll(listOf(shop, otherShop).map { MerchantRecord(id = it, name = "Gallery fixture shop") })
        storefronts.save(MerchantStorefrontRecord(merchantId = shop))
        val first = "https://api.sequoservice.com/test-catalog/first.jpg"
        val second = "https://api.sequoservice.com/test-catalog/second.jpg"
        val oldCover = "https://api.sequoservice.com/test-catalog/initial.jpg"
        products.saveAllAndFlush(listOf(
            ProductRecord(id = product, merchantId = shop, name = "Sealed product", kind = CatalogProductKind.GenericSealedItem, imageUrl = oldCover),
            ProductRecord(id = foreign, merchantId = otherShop, name = "Other sealed product", kind = CatalogProductKind.GenericSealedItem),
        ))
        insertGalleryImage(product, "gallery-first", first, "SupplierReference", ageMillis = 1)
        insertGalleryImage(product, "gallery-second", second, "SequoManaged", ageMillis = 2)
        insertGalleryImage(product, "gallery-duplicate", first, "SequoManaged", ageMillis = 3)
        insertGalleryImage(product, "gallery-pending", "https://api.sequoservice.com/test-catalog/pending.jpg", "SequoManaged", "NeedsReview")
        insertGalleryImage(product, "gallery-foreign-host", "https://external.example/photo.jpg", "SequoManaged")
        insertGalleryImage(foreign, "gallery-foreign-photo", "https://api.sequoservice.com/test-catalog/foreign.jpg", "SequoManaged")
        val path = "$endpoint/$product/gallery?merchantId=$shop"

        fun ids(body: JsonNode) = body.path("images").map { it.path("id").asText() }
        fun read() = request("GET", path, staff).also {
            assertEquals(200, it.statusCode(), it.body())
            assertEquals("no-store", it.headers().firstValue("Cache-Control").orElseThrow())
        }.let { json.readTree(it.body()) }

        val initial = read()
        val revision = initial.path("revision").asLong()
        val one = "catalog:gallery-first"
        val two = "catalog:gallery-second"
        assertEquals("primary", initial.path("coverId").asText())
        assertEquals(listOf("primary", one, two), ids(initial))
        assertEquals("GenericCatalogReference", initial.path("images")[1].path("source").asText())
        assertEquals("Approved", initial.path("images")[1].path("moderationStatus").asText())
        assertEquals("standard", initial.path("approvedReferences").single().path("id").asText())
        assertEquals(401, request("GET", path).statusCode())
        assertEquals(403, request("GET", path, token(otherShop)).statusCode())
        assertEquals(403, request("GET", path, token(shop, RoleCode.CUSTOMER)).statusCode())
        val foreignGallery = "$endpoint/$foreign/gallery?merchantId=$shop"
        assertEquals(404, request("GET", foreignGallery, owner).statusCode())
        assertEquals(404, request("PUT", foreignGallery, owner, galleryOrder(0, emptyList(), null)).statusCode())
        for (invalid in listOf("catalog:gallery-pending", "catalog:gallery-foreign-photo", "catalog:gallery-foreign-host")) {
            assertGalleryError(400, "catalog_gallery_media_ineligible", request("PUT", path, owner, galleryOrder(revision, listOf(invalid), invalid)))
        }
        assertGalleryError(400, "catalog_gallery_invalid", request("PUT", path, staff, galleryOrder(revision, listOf(one, one), one)))
        assertGalleryError(400, "catalog_gallery_invalid", request("PUT", path, staff, galleryOrder(revision, listOf(one, two), two)))
        assertGalleryError(400, "catalog_gallery_invalid", request("PUT", path, staff, """{"imageIds":["$one"],"coverId":"$one"}"""))
        assertEquals(initial, read())

        val reorder = galleryOrder(revision, listOf(two, one, "primary"), two)
        val saved = request("PUT", path, staff, reorder)
        assertEquals(200, saved.statusCode(), saved.body())
        val reordered = json.readTree(saved.body())
        assertEquals(listOf(two, one, "primary"), ids(reordered))
        assertEquals(revision + 1, reordered.path("revision").asLong())
        assertEquals(reordered, read())
        assertEquals(reordered, json.readTree(request("PUT", path, staff, reorder).body()))
        assertGalleryError(409, "catalog_gallery_stale", request("PUT", path, staff, galleryOrder(revision, listOf(one, two), one)))

        val publicList = json.readTree(request("GET", "/api/catalog/products?merchantId=$shop").body()).single()
        val publicShop = json.readTree(request("GET", "/api/catalog/home").body()).path("merchants")
            .single { it.path("id").asText() == shop }.path("products").single()
        for (item in listOf(publicList, publicShop)) {
            assertEquals(second, item.path("imageUrl").asText())
            assertEquals(listOf(second, first, oldCover), item.path("imageUrls").map(JsonNode::asText))
            assertTrue(!item.path("cameraVerified").asBoolean())
        }
        val removal = request("PUT", path, owner, galleryOrder(revision + 1, listOf(one), one))
        assertEquals(200, removal.statusCode(), removal.body())
        assertEquals(listOf(one), ids(read()))
        val solePhoto = json.readTree(request("GET", "/api/catalog/products?merchantId=$shop").body()).single()
        assertEquals(first, solePhoto.path("imageUrl").asText())
        assertTrue(solePhoto.path("imageUrls").isMissingNode)
        val empty = request("PUT", path, owner, galleryOrder(revision + 2, emptyList(), null))
        assertEquals(200, empty.statusCode(), empty.body())
        assertTrue(read().path("images").isEmpty)
        assertTrue(json.readTree(request("GET", "/api/catalog/products?merchantId=$shop").body()).single().path("imageUrl").isNull)
    }

    @Test
    fun sellerGalleryKeepsCameraTrustAndPreservesLegacyRowsWithoutPromotingRestrictedMedia() {
        val shop = "gallery-http-seller"
        val id = "gallery-http-seller-item"
        val legacy = "gallery-http-legacy-item"
        val owner = token(shop)
        val path = "$endpoint/$id/gallery?merchantId=$shop"
        val imagePath = "/api/catalog/products/$id/image"
        val managedCamera = "https://api.sequoservice.com/test-catalog/approved-capture.jpg"
        val restricted = "https://api.sequoservice.com/test-catalog/supplier.jpg"
        val cameraId = "catalog:gallery-curated-capture"
        val restrictedId = "catalog:gallery-supplier"
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "Seller gallery fixture"))
        products.saveAllAndFlush(listOf(
            ProductRecord(id = id, merchantId = shop, name = "Live item", status = CatalogProductStatus.INACTIVE, photoRequired = true),
            ProductRecord(id = legacy, merchantId = shop, name = "Legacy item", photoRequired = true),
        ))
        insertGalleryImage(id, "gallery-curated-capture", managedCamera, "SellerLiveCapture", ageMillis = 1)
        insertGalleryImage(id, "gallery-supplier", restricted, "SupplierReference", ageMillis = 2)
        insertGalleryImage(legacy, "gallery-legacy-one", managedCamera, "SequoManaged", ageMillis = 1)
        insertGalleryImage(legacy, "gallery-legacy-two", restricted, "SupplierReference", ageMillis = 2)
        val oldPath = "$endpoint/$legacy/gallery?merchantId=$shop"
        val old = json.readTree(request("GET", oldPath, owner).body())
        assertTrue(old.path("coverId").isNull)
        assertTrue(old.path("images").none { it.path("coverEligible").asBoolean() })
        val legacyReorder = request("PUT", oldPath, owner, galleryOrder(old.path("revision").asLong(),
            listOf("catalog:gallery-legacy-two", "catalog:gallery-legacy-one"), null))
        assertEquals(200, legacyReorder.statusCode(), legacyReorder.body())
        assertTrue(json.readTree(legacyReorder.body()).path("coverId").isNull)

        val jpg = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(12, 12, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        assertEquals(200, upload(id, shop, owner, jpg, "image/jpeg").statusCode())
        assertEquals(200, request("POST", "$endpoint/$id/activate?merchantId=$shop", owner).statusCode())
        val scopedImage = "$endpoint/$id/image?merchantId=$shop"
        val first = json.readTree(request("GET", path, owner).body())
        val revision = first.path("revision").asLong()
        assertTrue(first.path("approvedReferences").isEmpty)
        assertTrue(first.path("images").first().path("cameraVerified").asBoolean())
        assertTrue(first.path("images").single { it.path("id").asText() == cameraId }.path("coverEligible").asBoolean())
        assertGalleryError(400, "catalog_gallery_media_ineligible", request("PUT", path, owner, galleryOrder(revision, listOf(restrictedId), restrictedId)))
        assertGalleryError(400, "catalog_gallery_photo_required", request("PUT", path, owner, galleryOrder(revision, emptyList(), null)))
        assertGalleryError(400, "catalog_gallery_reference_unavailable", request("POST", "$endpoint/$id/photos", owner,
            """{"source":"GenericCatalogReference","catalogImageId":"standard"}"""))
        for (source in listOf("GalleryUpload", "WebImage")) {
            assertEquals(400, request("POST", "$endpoint/$id/photos", owner, """{"source":"$source"}""").statusCode())
        }
        assertEquals(400, upload(id, shop, owner, "invalid".toByteArray(), "image/jpeg").statusCode())
        assertEquals(first, json.readTree(request("GET", path, owner).body()))
        val promoted = request("PUT", path, owner, galleryOrder(revision, listOf(cameraId, "primary", restrictedId), cameraId))
        assertEquals(200, promoted.statusCode(), promoted.body())
        assertEquals(200, request("GET", scopedImage, owner).statusCode())
        assertEquals(200, request("GET", imagePath).statusCode())
        val public = json.readTree(request("GET", "/api/catalog/products?merchantId=$shop").body()).single { it.path("id").asText() == id }
        assertEquals(managedCamera, public.path("imageUrl").asText())
        assertEquals(listOf(managedCamera, imagePath, restricted), public.path("imageUrls").map(JsonNode::asText))
        assertTrue(!public.path("cameraVerified").asBoolean())
        assertTrue(public.path("capturedAtLabel").isNull)
        val removed = request("PUT", path, owner, galleryOrder(revision + 1, listOf(cameraId, restrictedId), cameraId))
        assertEquals(200, removed.statusCode(), removed.body())
        assertEquals(404, request("GET", scopedImage, owner).statusCode())
        assertEquals(404, request("GET", imagePath).statusCode())
        val replacement = upload(id, shop, owner, jpg, "image/jpeg")
        assertEquals(200, replacement.statusCode(), replacement.body())
        val latest = json.readTree(request("GET", path, owner).body())
        assertEquals("primary", latest.path("coverId").asText())
        assertEquals(listOf("primary", cameraId, restrictedId), latest.path("images").map { it.path("id").asText() })
        assertTrue(latest.path("images").first().path("cameraVerified").asBoolean())
        assertEquals(200, request("GET", imagePath).statusCode())
        val deactivated = request("POST", "$endpoint/$id/deactivate?merchantId=$shop", owner)
        assertEquals(200, deactivated.statusCode(), deactivated.body())
        val inactiveRevision = json.readTree(deactivated.body()).path("revision").asLong()
        assertEquals(200, request("PUT", path, owner, galleryOrder(inactiveRevision, emptyList(), null)).statusCode())
        assertEquals(400, request("POST", "$endpoint/$id/activate?merchantId=$shop", owner).statusCode())
        assertEquals(404, request("GET", imagePath).statusCode())
    }

    @Test
    fun genericReferenceSelectionUsesConfiguredMediaAndRevisionWithAnExactNoOpRetry() {
        val shop = "gallery-http-reference"
        val id = "gallery-http-reference-item"
        val owner = token(shop)
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "Reference fixture shop"))
        products.saveAndFlush(ProductRecord(id = id, merchantId = shop, name = "Sealed fixture", kind = CatalogProductKind.GenericSealedItem))
        val gallery = "$endpoint/$id/gallery?merchantId=$shop"
        val photos = "$endpoint/$id/photos"
        val approved = "https://cdn.sequo.example/catalog/standard.jpg"
        fun read() = json.readTree(request("GET", gallery, owner).body())
        fun select(id: String, revision: Long, extra: String = "") = request("POST", photos, owner,
            """{"source":"GenericCatalogReference","catalogImageId":"$id","expectedRevision":$revision$extra}""")

        val before = read()
        val revision = before.path("revision").asLong()
        assertEquals(approved, before.path("approvedReferences").single().path("publicUrl").asText())
        assertGalleryError(400, "catalog_gallery_reference_unavailable", select("unapproved", revision))
        assertGalleryError(400, "catalog_gallery_reference_unavailable", select("standard", revision, ",\"sourceUrl\":\"https://unapproved.example/image.jpg\""))
        assertGalleryError(409, "catalog_gallery_stale", select("standard", revision + 1))
        assertEquals(before, read())
        val chosen = select("standard", revision)
        assertEquals(200, chosen.statusCode(), chosen.body())
        val saved = read()
        val image = saved.path("images").single()
        assertEquals("primary", saved.path("coverId").asText())
        assertEquals("standard", image.path("catalogImageId").asText())
        assertEquals("GenericCatalogReference", image.path("source").asText())
        assertTrue(!image.path("cameraVerified").asBoolean())
        assertEquals(approved, image.path("publicUrl").asText())
        assertEquals(revision + 1, saved.path("revision").asLong())
        assertEquals(200, select("standard", revision).statusCode())
        assertEquals(saved, read())
        val removed = request("PUT", gallery, owner, galleryOrder(revision + 1, emptyList(), null))
        assertEquals(200, removed.statusCode(), removed.body())
        assertGalleryError(409, "catalog_gallery_stale", select("standard", revision + 1))
        assertTrue(read().path("images").isEmpty)
        assertEquals(200, select("standard", revision + 2).statusCode())
        assertEquals("primary", read().path("coverId").asText())
    }

    private fun galleryOrder(revision: Long, ids: List<String>, coverId: String?): String = json.writeValueAsString(
        mapOf("expectedRevision" to revision, "imageIds" to ids, "coverId" to coverId),
    )

    private fun insertGalleryImage(product: String, id: String, url: String, source: String, status: String = "Approved", ageMillis: Long = 0) {
        val at = java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T10:00:00Z").plusMillis(ageMillis))
        jdbc.update(
            """insert into catalog_images (id, product_id, storage_key, public_url, source, moderation_status,
                created_at, updated_at, version) values (?, ?, ?, ?, ?, ?, ?, ?, 0)""".trimIndent(),
            id, product, id, url, source, status, at, at,
        )
    }

    private fun assertGalleryError(status: Int, code: String, response: HttpResponse<String>) {
        assertEquals(status, response.statusCode(), response.body())
        assertEquals(code, json.readTree(response.body()).path("code").asText())
    }

    private fun upload(id: String, merchant: String, token: String, bytes: ByteArray, mime: String): HttpResponse<String> {
        val boundary = "sequo-photo-fixture"
        val body = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"camera.jpg\"\r\nContent-Type: $mime\r\n\r\n".toByteArray() +
            bytes + "\r\n--$boundary--\r\n".toByteArray()
        val path = "$endpoint/$id/photos/camera?merchantId=$merchant&deviceId=fixture-camera&capturedAt=${java.time.Instant.now()}"
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun token(merchant: String, role: RoleCode = RoleCode.MERCHANT_OWNER): String =
        fixtureToken("user-$merchant-${role.name}", role, merchant)

    private fun fixtureToken(id: String, role: RoleCode, merchantId: String? = null): String {
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchantId)))
    }

    private fun request(method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.header("Content-Type", "application/json") }
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
