package dev.orestegabo.sequo_api.domain.commerce

import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.springframework.stereotype.Service
import java.time.Instant

// Shared by the database-paged public offer queries in CommerceProductRepository.
internal const val PublicCatalogOfferShopEligibility = """
    exists (
        select shop.id from MerchantRecord shop where shop.id = offer.merchantId and shop.status = 'ACTIVE'
          and (shop.moderationSuspendedUntil is null or shop.moderationSuspendedUntil <= :now)
          and not exists (
              select storefront.merchantId from MerchantStorefrontRecord storefront
              where storefront.merchantId = shop.id and storefront.active = false
          )
    )
"""

internal data class PublicCatalogShop(val merchant: MerchantRecord, val storefront: MerchantStorefrontRecord?)

@Service
class CatalogPublication(
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
) {
    internal fun visibleShops(merchantIds: Collection<String>, now: Instant = Instant.now()): Map<String, PublicCatalogShop> {
        if (merchantIds.isEmpty()) return emptyMap()
        val profiles = storefronts.findByMerchantIdIn(merchantIds).associateBy { it.merchantId }
        return merchants.findAllById(merchantIds).filter { it.canTradeAt(now) && profiles[it.id]?.active != false }
            .associate { it.id to PublicCatalogShop(it, profiles[it.id]) }
    }

    internal fun visible(product: ProductRecord): Boolean = product.status == CatalogProductStatus.ACTIVE &&
        (product.merchantId?.let { visibleShops(listOf(it)).containsKey(it) } ?: true)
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
