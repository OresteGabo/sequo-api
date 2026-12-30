package dev.orestegabo.sequo_api.domain.commerce

import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.testaccess.TestOrderPolicy
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Service
import java.time.Instant

// Shared by the database-paged public offer queries in CommerceProductRepository.
internal const val PublicCatalogOfferShopEligibility = """
    exists (
        select shop.id from MerchantRecord shop where shop.id = offer.merchantId and shop.status = 'ACTIVE'
          and (shop.moderationSuspendedUntil is null or shop.moderationSuspendedUntil <= :now)
          and (:includeTestListings = true or (
              lower(shop.id) not like 'demo-v1-%'
              and upper(trim(shop.name)) not like '[TEST]%'
              and upper(trim(shop.name)) not like '[DEMO]%'
          ))
          and not exists (
              select storefront.merchantId from MerchantStorefrontRecord storefront
              where storefront.merchantId = shop.id and storefront.active = false
          )
    )
"""

internal const val PublicCatalogOfferTestEligibility = """
    (:includeTestListings = true or (
        lower(offer.id) not like 'demo-v1-%'
        and upper(trim(offer.name)) not like '[TEST]%'
        and upper(trim(offer.name)) not like '[DEMO]%'
    ))
"""

internal data class PublicCatalogShop(val merchant: MerchantRecord, val storefront: MerchantStorefrontRecord?)

@Service
class CatalogPublication(
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    environment: Environment,
    testOrders: TestOrderPolicy,
) {
    internal val includeTestListings =
        !environment.acceptsProfiles(Profiles.of("prod", "production")) &&
            (environment.acceptsProfiles(Profiles.of("demo")) || testOrders.enabled)

    internal fun visibleShops(merchantIds: Collection<String>, now: Instant = Instant.now()): Map<String, PublicCatalogShop> {
        if (merchantIds.isEmpty()) return emptyMap()
        val profiles = storefronts.findByMerchantIdIn(merchantIds).associateBy { it.merchantId }
        return merchants.findAllById(merchantIds)
            .filter { visibleShop(it, profiles[it.id], now) }
            .associate { it.id to PublicCatalogShop(it, profiles[it.id]) }
    }

    internal fun visibleShop(merchant: MerchantRecord, storefront: MerchantStorefrontRecord?, now: Instant): Boolean =
        merchant.canTradeAt(now) && storefront?.active != false && isListingAllowed(merchant.id, merchant.name)

    internal fun activeListing(product: ProductRecord): Boolean =
        product.status == CatalogProductStatus.ACTIVE && isListingAllowed(product.id, product.name)

    internal fun visible(product: ProductRecord): Boolean = activeListing(product) &&
        (product.merchantId?.let { visibleShops(listOf(it)).containsKey(it) } ?: true)

    private fun isListingAllowed(id: String, name: String): Boolean {
        val label = name.trimStart(' ')
        val testListing = id.startsWith("demo-v1-", ignoreCase = true) ||
            label.startsWith("[TEST]", ignoreCase = true) ||
            label.startsWith("[DEMO]", ignoreCase = true)
        return includeTestListings || !testListing
    }
}

data class FirstShopReadinessDto(
    val merchantId: String,
    val publicReference: String?,
    val approvalStatus: String,
    val storefrontProfileConfigured: Boolean,
    val canEditStorefrontProfile: Boolean,
    val storefrontVisible: Boolean,
    val storeConfigured: Boolean,
    val storeStatus: String,
    val canAcceptOrders: Boolean,
    val requirements: List<String>,
    val storefront: MerchantStorefrontDto?,
    val products: List<FirstShopProductReadinessDto>,
)

data class FirstShopProductReadinessDto(
    val productId: String,
    val publicReference: String?,
    val name: String,
    val revision: Long,
    val status: CatalogProductStatus,
    val photoRequired: Boolean,
    val photoReady: Boolean,
    val canActivate: Boolean,
    val published: Boolean,
    val orderable: Boolean,
    val requirements: List<String>,
)
