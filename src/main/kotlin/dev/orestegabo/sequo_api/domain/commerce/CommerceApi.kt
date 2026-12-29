package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.api.ApiErrorResponse
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.api.safeRequestMessage
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.merchantScopeIds
import dev.orestegabo.sequo_api.domain.catalog.CatalogCameraConflict
import dev.orestegabo.sequo_api.domain.catalog.CatalogCameraMedia
import dev.orestegabo.sequo_api.domain.catalog.CatalogCameraRejected
import dev.orestegabo.sequo_api.domain.catalog.CatalogGallery
import dev.orestegabo.sequo_api.domain.catalog.CatalogGalleryError
import dev.orestegabo.sequo_api.domain.catalog.MerchantCatalogGalleryDto
import dev.orestegabo.sequo_api.domain.catalog.SaveCatalogGalleryRequest
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductAvailability
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductPauseReason
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.CatalogPurchaseUnavailable
import dev.orestegabo.sequo_api.domain.catalog.CatalogUnavailabilityCode
import dev.orestegabo.sequo_api.domain.catalog.ProductMediaModerationStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductMediaSource
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationSelection
import dev.orestegabo.sequo_api.domain.catalog.validatedCustomizationSelections
import dev.orestegabo.sequo_api.domain.catalog.MAX_CATALOG_CAPTURE_AGE_SECONDS
import dev.orestegabo.sequo_api.domain.catalog.MAX_PUBLIC_JPEG_BYTES
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.catalog.PackagedItemOfferDto
import dev.orestegabo.sequo_api.domain.catalog.PackagedItemOffersDto
import dev.orestegabo.sequo_api.domain.catalog.ProductLibraryItemDto
import dev.orestegabo.sequo_api.domain.catalog.ProductLibraryProblem
import dev.orestegabo.sequo_api.domain.catalog.ProductLibraryService
import dev.orestegabo.sequo_api.domain.catalog.StoredProductMedia
import dev.orestegabo.sequo_api.domain.catalog.catalogGalleryImagePath
import dev.orestegabo.sequo_api.domain.catalog.catalogProductImagePath
import dev.orestegabo.sequo_api.domain.catalog.requireShopManagedPhotos
import dev.orestegabo.sequo_api.domain.catalog.usesLibraryManagedListing
import dev.orestegabo.sequo_api.domain.catalog.libraryConflict
import dev.orestegabo.sequo_api.domain.catalog.libraryMissing
import dev.orestegabo.sequo_api.domain.catalog.libraryPage
import dev.orestegabo.sequo_api.domain.catalog.categoryFor
import dev.orestegabo.sequo_api.domain.catalog.effectiveDeliveryWeightGrams
import dev.orestegabo.sequo_api.domain.catalog.validatePackageVolume
import dev.orestegabo.sequo_api.domain.catalog.validateSellingMeasure
import dev.orestegabo.sequo_api.domain.delivery.DeliveryModeChoice
import dev.orestegabo.sequo_api.domain.delivery.DeliveryOptionsService
import dev.orestegabo.sequo_api.domain.delivery.requiresExpressDelivery
import dev.orestegabo.sequo_api.domain.platform.PlatformCommerceService
import dev.orestegabo.sequo_api.domain.platform.ProductMeasureUnit
import dev.orestegabo.sequo_api.domain.platform.ProductOptionType
import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationGroupDto
import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationGroupRequest
import dev.orestegabo.sequo_api.domain.platform.QuoteProductCustomizationsRequest
import dev.orestegabo.sequo_api.domain.platform.ReplaceProductCustomizationsRequest
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.pricing.ScheduledDeliveryPricingService
import dev.orestegabo.sequo_api.domain.store.MerchantStorePolicy
import dev.orestegabo.sequo_api.domain.store.MerchantStorefrontProfileService
import dev.orestegabo.sequo_api.domain.store.StoreOrderingAvailability
import dev.orestegabo.sequo_api.domain.store.merchantStorefrontImageUrl
import dev.orestegabo.sequo_api.domain.relay.RelayParcelPolicy
import dev.orestegabo.sequo_api.domain.relay.catalogRelayCategory
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.ForeignKey
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.LockModeType
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToOne
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import tools.jackson.databind.annotation.JsonDeserialize
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.UUID

private const val MaxCartLines = 100
private const val MaxCatalogPageSize = 100
private const val HomePreviewProductsPerCategory = 4
private const val HomePreviewPromotions = 5

@Entity
@Table(name = "catalog_categories")
class CatalogCategoryRecord(
    @Id @Column(name = "category_key") val key: String,
    @Column(nullable = false) val title: String,
    @Column(name = "support_label", nullable = false) val supportLabel: String,
    @Column(name = "accent_hex", nullable = false) val accentHex: String,
    @Column(name = "sort_order", nullable = false) val sortOrder: Int,
    @Column(nullable = false) val active: Boolean = true,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "merchant_storefronts")
class MerchantStorefrontRecord(
    @Id @Column(name = "merchant_id") val merchantId: String,
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "merchant_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_merchant_storefronts_merchant"))
    val merchant: MerchantRecord? = null,
    @Column(length = 160) var area: String? = null,
    @Column val kind: String? = null,
    @Column(name = "distance_km") val distanceKm: Double? = null,
    @Column val eta: String? = null,
    @Column(name = "photo_status") val photoStatus: String? = null,
    @Column(name = "open_status") val openStatus: String? = null,
    @Column val rating: String? = null,
    @Column val consolidation: String? = null,
    @Column(nullable = false) val active: Boolean = true,
    @Column(name = "sort_order", nullable = false) val sortOrder: Int = 0,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
    @Version @Column(nullable = false) var version: Long = 0,
    @Column(length = 1000) var description: String? = null,
    @Column(name = "contact_email", length = 254) var contactEmail: String? = null,
    @Column(name = "contact_phone", length = 16) var contactPhone: String? = null,
    @Column(name = "logo_asset_id", length = 36) var logoAssetId: String? = null,
    @Column(name = "cover_asset_id", length = 36) var coverAssetId: String? = null,
)

@Entity
@Table(name = "catalog_promotions")
class CatalogPromotionRecord(
    @Id val id: String,
    @Column(nullable = false) val headline: String,
    @Column(nullable = false) val title: String,
    @Column(nullable = false) val subtitle: String,
    @Column(name = "product_id", nullable = false) val productId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_catalog_promotions_product"))
    val product: ProductRecord? = null,
    @Column(name = "starts_at") val startsAt: Instant? = null,
    @Column(name = "ends_at") val endsAt: Instant? = null,
    @Column(name = "sort_order", nullable = false) val sortOrder: Int,
    @Column(nullable = false) val active: Boolean = true,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "customer_cart_items")
class CustomerCartItemRecord(
    @Id val id: String,
    @Column(name = "user_id", nullable = false) val userId: String,
    @Column(name = "product_id", nullable = false) val productId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_cart_items_product"))
    val product: ProductRecord? = null,
    @Column(nullable = false) var quantity: Int,
    @Column(name = "configuration_key", nullable = false, length = 64) val configurationKey: String = "",
    @Column(name = "selections_json", nullable = false, columnDefinition = "text") val selectionsJson: String = "[]",
    @Column(name = "bargaining_thread_id") var bargainingThreadId: String? = null,
    @Column(name = "saved_for_later", nullable = false) var savedForLater: Boolean = false,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now(),
    @Column(nullable = false) var version: Long = 0,
    @Column(name = "preparation_note", length = MAX_FOOD_PREPARATION_NOTE_LENGTH) val preparationNote: String? = null,
)

enum class BargainingThreadStatus { OPEN, ACCEPTED, REJECTED, EXPIRED, CANCELLED, LOCKED_ATTEMPTS_EXHAUSTED }
enum class BargainingActorType { CUSTOMER, MERCHANT, SUPPORT }
enum class BargainingOfferType { OFFER, COUNTER_OFFER, ACCEPT, REJECT, MESSAGE }

@Entity
@Table(name = "bargaining_threads")
class BargainingThreadRecord(
    @Id val id: String,
    @Column(name = "customer_id", nullable = false) val customerId: String,
    @Column(name = "merchant_id", nullable = false) val merchantId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "merchant_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_bargaining_threads_merchant"))
    val merchant: MerchantRecord? = null,
    @Column(name = "product_id", nullable = false) val productId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_bargaining_threads_product"))
    val product: ProductRecord? = null,
    @Enumerated(EnumType.STRING) @Column(nullable = false) var status: BargainingThreadStatus = BargainingThreadStatus.OPEN,
    @Column(name = "opened_at", nullable = false) val openedAt: Instant = Instant.now(),
    @Column(name = "closed_at") var closedAt: Instant? = null,
    @Column(name = "expires_at") var expiresAt: Instant? = null,
    @Column(name = "last_offer_cfa") var lastOfferCfa: Int? = null,
    @Column(name = "accepted_price_cfa") var acceptedPriceCfa: Int? = null,
    @Version @Column(nullable = false) var version: Long = 0,
)

@Entity
@Table(name = "bargaining_offers", uniqueConstraints = [jakarta.persistence.UniqueConstraint(
    name = "ux_bargaining_offer_actor_retry", columnNames = ["actor_user_id", "idempotency_key"],
)])
class BargainingOfferRecord(
    @Id val id: String,
    @Column(name = "thread_id", nullable = false) val threadId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "thread_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_bargaining_offers_thread"))
    val thread: BargainingThreadRecord? = null,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @Enumerated(EnumType.STRING) @Column(name = "actor_type", nullable = false) val actorType: BargainingActorType,
    @Enumerated(EnumType.STRING) @Column(name = "offer_type", nullable = false) val offerType: BargainingOfferType,
    @Column(name = "amount_cfa") val amountCfa: Int? = null,
    @Column(length = 500) val message: String? = null,
    @Column(name = "idempotency_key", length = 128) val idempotencyKey: String? = null,
    @Column(name = "request_fingerprint", length = 64) val requestFingerprint: String? = null,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
)

interface CatalogCategoryRepository : JpaRepository<CatalogCategoryRecord, String> {
    fun findByActiveTrueOrderBySortOrderAsc(): List<CatalogCategoryRecord>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from CatalogCategoryRecord c where c.key = :category")
    fun lockProductLibraryCategory(category: String): CatalogCategoryRecord?
}

interface CommerceProductRepository : JpaRepository<ProductRecord, String>, JpaSpecificationExecutor<ProductRecord> {
    fun findByStatusOrderBySortOrderAscCreatedAtDesc(status: CatalogProductStatus): List<ProductRecord>
    fun findByIdAndStatus(id: String, status: CatalogProductStatus): ProductRecord?
    fun findByIdAndMerchantId(id: String, merchantId: String): ProductRecord?
    fun findByMerchantIdOrderBySortOrderAscCreatedAtDescIdAsc(merchantId: String): List<ProductRecord>
    fun existsByMerchantIdAndProductLibraryItemIdAndStatusNot(
        merchantId: String, productLibraryItemId: String, status: CatalogProductStatus,
    ): Boolean

    @Query(
        """
        select p from ProductRecord p
        where p.status = dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus.ACTIVE
          and (:category is null or p.category = :category)
          and (:subcategory is null or p.subcategory = :subcategory)
          and (:merchantId is null or p.merchantId = :merchantId)
        """,
    )
    fun findHomeCandidates(category: String?, subcategory: String?, merchantId: String?): List<ProductRecord>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ProductRecord p where p.id = :id")
    fun lockForCustomization(id: String): ProductRecord?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ProductRecord p where p.id = :id and p.merchantId = :merchantId")
    fun lockMerchantProduct(id: String, merchantId: String): ProductRecord?

    @Query("select distinct p.merchantId from ProductRecord p where p.id in :ids and p.merchantId is not null")
    fun merchantIdsForProducts(ids: Collection<String>): List<String>

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select p from ProductRecord p where p.id in :ids order by p.id")
    fun lockCheckoutProducts(ids: Collection<String>): List<ProductRecord>

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select p from ProductRecord p where p.id = :id and p.status = dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus.ACTIVE")
    fun findActiveForBargaining(id: String): ProductRecord?

    @Query(
        """
        select offer
        from ProductRecord offer, ProductRecord target
        where target.id = :targetId
          and offer.id <> target.id
          and offer.status = dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus.ACTIVE
          and (offer.merchantId is null or $PublicCatalogOfferShopEligibility)
          and ((target.productReferenceId is not null and offer.productReferenceId = target.productReferenceId)
               or (offer.category is not null and offer.category = target.category))
        order by
          case when target.productReferenceId is not null and offer.productReferenceId = target.productReferenceId then 0 else 1 end,
          case
              when target.subcategory is not null and offer.subcategory = target.subcategory then 0
              else 1
          end,
          case
              when target.basePriceCfa is not null and offer.basePriceCfa is not null
                  then abs(offer.basePriceCfa - target.basePriceCfa)
              else 2147483647
          end,
          offer.createdAt desc
        """
    )
    fun findRelatedActiveProductsByCategory(targetId: String, now: Instant, pageable: Pageable): List<ProductRecord>

    @Query(
        """
        select offer from ProductRecord offer
        where offer.productLibraryItemId = :itemId
          and offer.status = dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus.ACTIVE
          and $PublicCatalogOfferShopEligibility
        order by
          case when offer.outOfStock then 1 else 0 end,
          case when offer.basePriceCfa > 0 then 0 else 1 end,
          offer.basePriceCfa, offer.merchantId, offer.id
        """,
    )
    fun findPublicPackagedItemOffers(itemId: String, now: Instant, pageable: Pageable): Slice<ProductRecord>

}

interface CommerceMerchantRepository : JpaRepository<MerchantRecord, String>,
    org.springframework.data.jpa.repository.JpaSpecificationExecutor<MerchantRecord> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from MerchantRecord m where m.id = :merchantId")
    fun lockForCatalogCreate(merchantId: String): MerchantRecord?
}

interface MerchantStorefrontRepository : JpaRepository<MerchantStorefrontRecord, String> {
    fun findByActiveTrueOrderBySortOrderAsc(): List<MerchantStorefrontRecord>
    fun findByMerchantIdIn(merchantIds: Collection<String>): List<MerchantStorefrontRecord>
}

interface CatalogPromotionRepository : JpaRepository<CatalogPromotionRecord, String> {
    fun findByActiveTrueOrderBySortOrderAsc(): List<CatalogPromotionRecord>
}

interface CustomerCartItemRepository : JpaRepository<CustomerCartItemRecord, String> {
    fun countByUserId(userId: String): Long
    fun findByUserIdOrderByUpdatedAtDesc(userId: String): List<CustomerCartItemRecord>
    fun findByUserIdOrderByCreatedAtDescIdAsc(userId: String): List<CustomerCartItemRecord>
    fun findByUserIdAndSavedForLaterFalseOrderByCreatedAtDescIdAsc(userId: String): List<CustomerCartItemRecord>
    fun findByIdAndUserId(id: String, userId: String): CustomerCartItemRecord?
    fun findByUserIdAndIdIn(userId: String, itemIds: Collection<String>): List<CustomerCartItemRecord>
    fun findByUserIdAndProductIdAndConfigurationKey(
        userId: String, productId: String, configurationKey: String,
    ): CustomerCartItemRecord?
    fun deleteByUserIdAndSavedForLaterFalse(userId: String): Long
    fun deleteByUserIdAndIdInAndSavedForLaterFalse(userId: String, itemIds: Collection<String>): Long
}

interface BargainingThreadRepository : JpaRepository<BargainingThreadRecord, String> {
    fun findByMerchantId(merchantId: String, pageable: Pageable): org.springframework.data.domain.Page<BargainingThreadRecord>
    fun findByCustomerIdOrderByOpenedAtDesc(customerId: String): List<BargainingThreadRecord>
    fun findByIdAndCustomerId(id: String, customerId: String): BargainingThreadRecord?
    fun findByMerchantIdOrderByOpenedAtDesc(merchantId: String): List<BargainingThreadRecord>
    fun findByCustomerIdAndMerchantIdAndProductIdOrderByOpenedAtDesc(customerId: String, merchantId: String, productId: String): List<BargainingThreadRecord>
    @Query("select t.customerId from BargainingThreadRecord t where t.id = :id")
    fun customerReference(id: String): String?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from BargainingThreadRecord t where t.id = :id")
    fun lockForAction(id: String): BargainingThreadRecord?
}

interface BargainingOfferRepository : JpaRepository<BargainingOfferRecord, String> {
    fun findByThreadIdOrderByCreatedAtAscIdAsc(threadId: String): List<BargainingOfferRecord>
    fun findByActorUserIdAndIdempotencyKey(actorUserId: String, idempotencyKey: String): BargainingOfferRecord?
    fun findByThreadIdInOrderByCreatedAtAsc(threadIds: Collection<String>): List<BargainingOfferRecord>
}

data class CommerceHomeDto(
    val categories: List<CatalogCategoryDto>,
    val merchants: List<MerchantStorefrontDto>,
    val products: List<CatalogProductDto>,
    val promotions: List<CatalogPromotionDto>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val productPage: CatalogProductPageDto? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val preview: Boolean? = null,
)

data class CatalogProductPageDto(val total: Int, val nextOffset: Int?)

data class CatalogCategoryDto(val key: String, val title: String, val supportLabel: String, val accentHex: String)

data class MerchantStorefrontDto(
    val id: String,
    val name: String,
    val status: String,
    val area: String?,
    val kind: String?,
    val distanceKm: Double?,
    val eta: String?,
    val photoStatus: String?,
    val openStatus: String?,
    val rating: String?,
    val consolidation: String?,
    val products: List<CatalogProductDto> = emptyList(),
    val publicReference: String? = null,
    val description: String? = null,
    val contactEmail: String? = null,
    val contactPhone: String? = null,
    val logoUrl: String? = null,
    val coverUrl: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val canAcceptOrders: Boolean? = null,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val scheduledDeliveryOnly: Boolean = false,
)

enum class ProductOrderingMode { SCHEDULED_ONLY, EXPRESS_ONLY, REQUIRES_OPEN_STORE }

data class CatalogProductDto(
    val id: String,
    val merchantId: String?,
    val name: String,
    val kind: CatalogProductKind,
    val status: CatalogProductStatus,
    val category: String?,
    val subcategory: String?,
    val detail: String?,
    val priceCfa: Int?,
    val optionHint: String?,
    val originalPriceCfa: Int?,
    val hasDiscount: Boolean,
    val bargainingEnabled: Boolean,
    val bargainFloorCfa: Int?,
    val cameraVerified: Boolean,
    val capturedAtLabel: String?,
    val photoRequired: Boolean = false,
    val imageUrl: String? = null,
    val customizations: List<ProductCustomizationGroupDto> = emptyList(),
    val publicReference: String? = null,
    val merchantReference: String? = null,
    val productReference: dev.orestegabo.sequo_api.domain.catalog.ProductReferenceDto? = null,
    val unitDeliveryWeightGrams: Int? = null,
    val bulky: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val imageUrls: List<String> = emptyList(),
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val revision: Long? = null,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val preparationNotesAllowed: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val outOfStock: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val canAcceptOrders: Boolean? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val orderingMode: ProductOrderingMode? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val packageVolumeMl: Int? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val productLibraryItemId: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val productLibraryItem: ProductLibraryItemDto? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val estimatedRestockDate: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val availability: CatalogProductAvailability? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val pauseReason: CatalogProductPauseReason? = null,
)

data class CatalogPromotionDto(
    val id: String,
    val headline: String,
    val title: String,
    val subtitle: String,
    val productId: String,
)

data class CommerceCartDto(
    val items: List<CommerceCartItemDto>,
    val totalItems: Int,
    val subtotalCfa: Int,
    val savedItems: List<CommerceCartItemDto> = emptyList(),
)
data class CommerceCartItemDto(
    val id: String,
    val product: CatalogProductDto,
    val quantity: Int,
    val lineTotalCfa: Int?,
    val selections: List<FoodCustomizationSelection>,
    val productTotalCfa: Int?,
    val optionTotalCfa: Int?,
    val available: Boolean,
    val bargainingThreadId: String? = null,
    val negotiatedUnitPriceCfa: Int? = null,
    val negotiatedPriceExpiresAt: Instant? = null,
    val unavailableReason: String? = null,
    val unitDeliveryWeightGrams: Int? = product.unitDeliveryWeightGrams,
    val relayRestriction: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val preparationNote: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val unavailabilityCode: CatalogUnavailabilityCode? = null,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val unavailableOptionIds: List<String> = emptyList(),
)
data class UpsertCartItemRequest(
    val productId: String,
    val quantity: Int,
    val selections: List<FoodCustomizationSelection>? = null,
    val bargainingThreadId: String? = null,
    val preparationNote: String? = null,
)

data class ManageCatalogProductRequest(
    val merchantId: String? = null,
    val name: String,
    val kind: CatalogProductKind? = null,
    val status: CatalogProductStatus? = null,
    val category: String? = null,
    val subcategory: String? = null,
    val detail: String? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val basePriceCfa: Int? = null,
    val optionHint: String? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val originalPriceCfa: Int? = null,
    val bargainingEnabled: Boolean? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val bargainFloorCfa: Int? = null,
    val cameraVerified: Boolean? = null,
    val capturedAtLabel: String? = null,
    val sortOrder: Int? = null,
    val idempotencyKey: String? = null,
    val productReferenceId: String? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val unitDeliveryWeightGrams: Int? = null,
    val bulky: Boolean? = null,
    val outOfStock: Boolean? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val packageVolumeMl: Int? = null,
    val options: List<ProductCustomizationGroupRequest>? = null,
    val productLibraryItemId: String? = null,
)

data class PatchCatalogProductRequest(
    val name: String? = null,
    val status: CatalogProductStatus? = null,
    val category: String? = null,
    val subcategory: String? = null,
    val detail: String? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val basePriceCfa: Int? = null,
    val optionHint: String? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val originalPriceCfa: Int? = null,
    val bargainingEnabled: Boolean? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val bargainFloorCfa: Int? = null,
    val cameraVerified: Boolean? = null,
    val capturedAtLabel: String? = null,
    val sortOrder: Int? = null,
    val productReferenceId: String? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val unitDeliveryWeightGrams: Int? = null,
    val bulky: Boolean? = null,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedRevision: Long? = null,
    val clearFields: Set<String>? = null,
    val outOfStock: Boolean? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val packageVolumeMl: Int? = null,
    val productLibraryItemId: String? = null,
)

data class MerchantProductAvailabilityRequest(
    val availability: CatalogProductAvailability,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedRevision: Long? = null,
    val estimatedRestockDate: String? = null,
    val pauseReason: CatalogProductPauseReason? = null,
)

private data class MerchantAvailabilityDetails(
    val paused: Boolean,
    val estimatedRestockDate: LocalDate?,
    val pauseReason: CatalogProductPauseReason?,
) {
    fun matches(product: ProductRecord) =
        paused == product.merchantPaused && estimatedRestockDate == product.estimatedRestockDate && pauseReason == product.pauseReason
}

data class MerchantProductPhotoRequest(
    val merchantId: String? = null,
    val source: ProductMediaSource,
    val capturedAt: Instant? = null,
    val deviceId: String? = null,
    val contentHash: String? = null,
    val catalogImageId: String? = null,
    val sourceUrl: String? = null,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedRevision: Long? = null,
)

data class MerchantProductPhotoStatusDto(
    val productId: String,
    val productKind: CatalogProductKind,
    val source: ProductMediaSource,
    val cameraVerified: Boolean,
    val moderationStatus: ProductMediaModerationStatus,
    val capturedAt: Instant?,
    val catalogImageId: String?,
    val publicUrl: String?,
    val storageReady: Boolean,
    val uploadRequired: Boolean,
    val status: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val revision: Long? = null,
)

data class CreateBargainingThreadRequest(
    val productId: String,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val amountCfa: Int,
    val message: String? = null,
    val idempotencyKey: String? = null,
)
data class CreateBargainingOfferRequest(
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val amountCfa: Int? = null,
    val message: String? = null,
    val offerType: BargainingOfferType? = null,
    val expectedOfferId: String? = null,
    val idempotencyKey: String? = null,
)
data class BargainingThreadDto(
    val id: String,
    val customerId: String,
    val merchantId: String,
    val productId: String,
    val status: BargainingThreadStatus,
    val lastOfferCfa: Int?,
    val acceptedPriceCfa: Int?,
    val openedAt: Instant,
    val offers: List<BargainingOfferDto>,
    val productName: String? = null,
    val catalogPriceCfa: Int? = null,
    val bargainingEnabled: Boolean = false,
    val customerAttemptsUsed: Int = 0,
    val merchantAttemptsUsed: Int = 0,
    val maxCustomerAttempts: Int = 3,
    val maxMerchantAttempts: Int = 3,
    val acceptedAt: Instant? = null,
    val expiresAt: Instant? = null,
    val nextActor: BargainingActorType? = null,
    val publicReference: String? = null,
    val customerReference: String? = null,
    val merchantReference: String? = null,
    val productReference: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val merchantActions: MerchantBargainingActionsDto? = null,
)

data class MerchantBargainingActionsDto(
    val pendingOfferId: String?,
    val allowedActions: List<BargainingOfferType>,
)

data class BargainingOfferDto(
    val id: String,
    val actorUserId: String,
    val actorType: BargainingActorType,
    val offerType: BargainingOfferType,
    val amountCfa: Int?,
    val message: String?,
    val createdAt: Instant,
)

@Service
class CommerceService(
    private val categories: CatalogCategoryRepository,
    private val products: CommerceProductRepository,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val promotions: CatalogPromotionRepository,
    private val cartItems: CustomerCartItemRepository,
    private val users: UserRepository,
    private val bargainingThreads: BargainingThreadRepository,
    private val bargainingOffers: BargainingOfferRepository,
    private val bargaining: PersistedBargainingService,
    private val cameraMedia: CatalogCameraMedia,
    private val catalogGallery: CatalogGallery,
    private val productLibrary: ProductLibraryService,
    private val platformCommerce: PlatformCommerceService,
    private val merchantStores: dev.orestegabo.sequo_api.domain.store.MerchantStoreService,
    private val publication: CatalogPublication,
    private val merchantProfiles: MerchantStorefrontProfileService,
    private val deliveryOptions: DeliveryOptionsService,
    private val scheduledPricing: ScheduledDeliveryPricingService,
    private val merchantCatalogNotifications: dev.orestegabo.sequo_api.domain.notification.MerchantCatalogNotifications,
    private val publicReferences: PublicReferenceRegistry? = null,
    private val productReferences: dev.orestegabo.sequo_api.domain.catalog.ProductReferenceService? = null,
    private val testOrders: dev.orestegabo.sequo_api.domain.testaccess.TestOrderPolicy? = null,
) {
    private fun ProductRecord.toDto(
        showConfiguredBargaining: Boolean = true,
        reference: dev.orestegabo.sequo_api.domain.catalog.ProductReferenceDto? = productReferences?.get(productReferenceId),
        issueReferences: Boolean = true,
    ): CatalogProductDto = toCatalogDto(showConfiguredBargaining).copy(
        publicReference = catalogReference(PublicReferenceKind.PRODUCT, id, issueReferences),
        merchantReference = merchantId?.let { catalogReference(PublicReferenceKind.MERCHANT, it, issueReferences) },
        productReference = reference,
    )

    private fun catalogReference(kind: PublicReferenceKind, id: String, issue: Boolean): String? =
        if (issue) publicReferences?.reference(kind, id) else publicReferences?.findReference(kind, id)

    private fun storefrontDto(
        shop: PublicCatalogShop,
        storeProducts: List<CatalogProductDto>,
        availability: StoreOrderingAvailability?,
        issueReferences: Boolean = true,
    ): MerchantStorefrontDto? {
        if (storeProducts.isEmpty()) return null
        val openStatus = availability?.let { if (it == StoreOrderingAvailability.OPEN) "Open" else "Closed" }
        val scheduledOnly = availability == StoreOrderingAvailability.OUTSIDE_HOURS &&
            storeProducts.any { it.orderingMode == ProductOrderingMode.SCHEDULED_ONLY && it.canAcceptOrders == true }
        val merchant = shop.merchant
        val profile = shop.storefront
        val dto = profile?.toStorefrontDto(merchant, storeProducts)?.copy(openStatus = openStatus ?: profile.openStatus)
            ?: merchant.toMerchantStorefrontDto(storeProducts, openStatus)
        return dto.copy(
            publicReference = catalogReference(PublicReferenceKind.MERCHANT, merchant.id, issueReferences),
            canAcceptOrders = openStatus != "Closed" || scheduledOnly,
            scheduledDeliveryOnly = scheduledOnly,
        )
    }

    private fun List<ProductRecord>.visibleOffers(shops: Map<String, PublicCatalogShop>): List<ProductRecord> =
        filter { it.status == CatalogProductStatus.ACTIVE && (it.merchantId == null || it.merchantId in shops) }

    private fun publicCatalogDtos(
        records: List<ProductRecord>,
        storeAvailability: Map<String, StoreOrderingAvailability>,
        issueReferences: Boolean = true,
    ): List<CatalogProductDto> {
        val expressConfigured = deliveryOptions.configured(DeliveryModeChoice.EXPRESS)
        val pilotEnabled = testOrders?.enabled == true && deliveryOptions.testExpressPilotEnabled()
        val expressPilotConfigured = pilotEnabled && deliveryOptions.configured(DeliveryModeChoice.EXPRESS, testExpressCart = true)
        val deferredConfigured = deliveryOptions.configured(DeliveryModeChoice.DEFERRED)
        val offers = catalogDtos(records, showConfiguredBargaining = false, issueReferences = issueReferences)
        return records.zip(offers).map { (record, dto) ->
            val expressOnly = requiresExpressDelivery(dto.category, dto.subcategory)
            val availability = storeAvailability[dto.merchantId] ?: StoreOrderingAvailability.OPEN
            val orderMode = when {
                availability == StoreOrderingAvailability.CLOSED -> null
                availability == StoreOrderingAvailability.OUTSIDE_HOURS -> {
                    val measurements = dto.customizations.filter { it.active && it.type == ProductOptionType.MEASURE }
                    val hasConfiguredMass = measurements.any { group ->
                        (group.unit == ProductMeasureUnit.KG || group.unit == ProductMeasureUnit.G) &&
                            group.options.any { it.active }
                    }
                    val weight = record.effectiveDeliveryWeightGrams(soldByMeasure = measurements.isNotEmpty())
                    val hasScheduledWeight = hasConfiguredMass || scheduledPricing.hasRequiredItemWeight(weight, dto.bulky)
                    if (!expressOnly && deferredConfigured && hasScheduledWeight) ProductOrderingMode.SCHEDULED_ONLY
                    else ProductOrderingMode.REQUIRES_OPEN_STORE
                }
                expressOnly -> ProductOrderingMode.EXPRESS_ONLY
                else -> null
            }
            val useExpressPilot = pilotEnabled && testOrders.testProduct(dto.id, dto.merchantId)
            val expressAvailable = if (useExpressPilot) expressPilotConfigured else expressConfigured
            val accepts = availability != StoreOrderingAvailability.CLOSED && orderMode != ProductOrderingMode.REQUIRES_OPEN_STORE &&
                (orderMode != ProductOrderingMode.EXPRESS_ONLY || expressAvailable)
            val packageLabel = dto.packageVolumeMl?.let { "$it mL" }
            dto.copy(
                canAcceptOrders = dto.merchantId != null && accepts && dto.canSell(),
                orderingMode = orderMode,
                optionHint = packageLabel?.let { listOfNotNull(it, dto.optionHint).joinToString(" · ") } ?: dto.optionHint,
            )
        }
    }

    private fun publicId(kind: PublicReferenceKind, raw: String, field: String): String {
        val id = ApiInputPolicy.requiredIdentifier(raw, field)
        return publicReferences?.resolve(kind, id) ?: id
    }

    @Transactional(readOnly = true)
    fun home(category: String? = null, subcategory: String? = null): CommerceHomeDto {
        val candidates = products.findByStatusOrderBySortOrderAscCreatedAtDesc(CatalogProductStatus.ACTIVE)
            .filter { (category == null || it.category == category) && (subcategory == null || it.subcategory == subcategory) }
        val merchantIds = candidates.mapNotNull { it.merchantId }.distinct()
        val shops = publication.visibleShops(merchantIds)
        val activeProducts = candidates.visibleOffers(shops)
        val storeAvailability = merchantStores.publicOrderingAvailability(shops.keys)
        val catalogProducts = publicCatalogDtos(activeProducts, storeAvailability)
        val productsByMerchant = catalogProducts.groupBy { it.merchantId }
        val storefrontDtos = merchantIds.mapNotNull(shops::get)
            .sortedBy { it.storefront?.sortOrder ?: Int.MAX_VALUE }
            .mapNotNull { shop ->
                storefrontDto(shop, productsByMerchant[shop.merchant.id].orEmpty(), storeAvailability[shop.merchant.id])
            }

        return CommerceHomeDto(
            categories = categories.findByActiveTrueOrderBySortOrderAsc().map { it.toDto() },
            merchants = storefrontDtos,
            products = catalogProducts,
            promotions = promotions.findByActiveTrueOrderBySortOrderAsc()
                .filter { promo -> activeProducts.any { it.id == promo.productId } }
                .map { it.toDto() },
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun homePage(
        category: String?,
        subcategory: String?,
        merchantId: String?,
        limit: Int,
        offset: Int,
    ): CommerceHomeDto {
        val scope = merchantId?.let { publicId(PublicReferenceKind.MERCHANT, it, "merchantId") }
        val candidates = products.findHomeCandidates(category, subcategory, scope)
        val shops = publication.visibleShops(candidates.mapNotNull { it.merchantId }.distinct())
        val offers = candidates.visibleOffers(shops)
            .filter { category == null || it.merchantId != null }
            .sortedWith(if (scope == null) featuredCatalogOrder(shops) else CatalogStorefrontOrder)
        val start = offset.coerceAtMost(offers.size)
        val end = start + minOf(limit, offers.size - start)
        val page = CatalogProductPageDto(offers.size, end.takeIf { it < offers.size })
        return compactHome(offers.subList(start, end), shops, emptyList()).copy(productPage = page)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun homePreview(category: String?, subcategory: String?): CommerceHomeDto {
        val candidates = products.findHomeCandidates(category, subcategory, null).filter { it.merchantId != null }
        val shops = publication.visibleShops(candidates.mapNotNull { it.merchantId }.distinct())
        val offers = candidates.visibleOffers(shops).sortedWith(featuredCatalogOrder(shops))
        val offersById = offers.associateBy { it.id }
        val previewPromotions = promotions.findByActiveTrueOrderBySortOrderAsc()
            .filter { it.productId in offersById }
            .take(HomePreviewPromotions)
        val featured = offers.groupBy { it.category }.values.flatMap { it.take(HomePreviewProductsPerCategory) }
        val previewOffers = (featured + previewPromotions.mapNotNull { offersById[it.productId] }).distinctBy { it.id }
        return compactHome(previewOffers, shops, previewPromotions).copy(preview = true)
    }

    private fun compactHome(
        offers: List<ProductRecord>,
        shops: Map<String, PublicCatalogShop>,
        selectedPromotions: List<CatalogPromotionRecord>,
    ): CommerceHomeDto {
        val merchantIds = offers.mapNotNull { it.merchantId }.distinct()
        val storeAvailability = merchantStores.publicOrderingAvailability(merchantIds)
        val productDtos = publicCatalogDtos(offers, storeAvailability)
        val storefrontDtos = productDtos.groupBy { it.merchantId }.mapNotNull { (merchantId, merchantProducts) ->
            val shop = shops[merchantId] ?: return@mapNotNull null
            storefrontDto(shop, merchantProducts, storeAvailability[merchantId])?.copy(products = emptyList())
        }
        return CommerceHomeDto(
            categories = categories.findByActiveTrueOrderBySortOrderAsc().map { it.toDto() },
            merchants = storefrontDtos,
            products = productDtos,
            promotions = selectedPromotions.map { it.toDto() },
        )
    }

    @Transactional(readOnly = true)
    fun listMerchants(category: String?, subcategory: String?, area: String?, sort: String?): List<MerchantStorefrontDto> {
        val sortMode = sort?.lowercase() ?: "delivery"
        requireApiInput(sortMode in setOf("delivery", "fastest", "rating")) { "sort must be delivery, fastest, or rating." }
        val filtered = home(category, subcategory).merchants.filter { merchant ->
            area == null || merchant.area?.contains(area, ignoreCase = true) == true || merchant.name.contains(area, ignoreCase = true)
        }
        return when (sortMode) {
            "fastest" -> filtered.sortedBy { it.eta?.filter(Char::isDigit)?.toIntOrNull() ?: Int.MAX_VALUE }
            "rating" -> filtered.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }
            else -> filtered.sortedBy { it.distanceKm ?: Double.MAX_VALUE }
        }
    }

    @Transactional(readOnly = true)
    fun listProducts(
        category: String?, subcategory: String?, merchantId: String?, includeArchived: Boolean, productId: String? = null,
    ): List<CatalogProductDto> {
        val allowedStatuses = if (includeArchived) {
            setOf(CatalogProductStatus.ACTIVE, CatalogProductStatus.INACTIVE, CatalogProductStatus.ARCHIVED)
        } else {
            setOf(CatalogProductStatus.ACTIVE)
        }
        val candidates = if (productId == null) products.findAll() else {
            val id = publicId(PublicReferenceKind.PRODUCT, productId, "productId")
            listOfNotNull(products.findById(id).orElse(null))
        }
        val visible = candidates
            .filter { it.status in allowedStatuses }
            .filter { category == null || it.category == category }
            .filter { subcategory == null || it.subcategory == subcategory }
            .filter { merchantId == null || it.merchantId == merchantId }
            .sortedWith(compareBy<ProductRecord> { it.sortOrder }.thenByDescending { it.createdAt })
        if (includeArchived) return catalogDtos(visible, showConfiguredBargaining = true)
        val shops = publication.visibleShops(visible.mapNotNull { it.merchantId }.distinct())
        return publicCatalogDtos(visible.visibleOffers(shops), merchantStores.publicOrderingAvailability(shops.keys))
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun packagedItemOffers(id: String, page: Int, limit: Int): PackagedItemOffersDto {
        libraryPage(page, limit)
        val item = productLibrary.publicItem(id) ?: libraryMissing()
        val now = Instant.now()
        val matches = products.findPublicPackagedItemOffers(item.id, now, PageRequest.of(page, limit))
        val merchantIds = matches.mapNotNull { it.merchantId }.toSet()
        val shops = publication.visibleShops(merchantIds, now)
        val availability = merchantStores.publicOrderingAvailability(shops.keys)
        val offers = publicCatalogDtos(matches.content.visibleOffers(shops), availability, issueReferences = false)
            .map { product ->
                val shop = shops.getValue(requireNotNull(product.merchantId))
                PackagedItemOfferDto(
                    productId = product.id,
                    productPublicReference = product.publicReference,
                    merchantId = shop.merchant.id,
                    merchantName = shop.merchant.name,
                    merchantPublicReference = product.merchantReference,
                    area = shop.storefront?.area,
                    priceCfa = product.priceCfa?.takeIf { it > 0 },
                    outOfStock = product.outOfStock,
                    canAcceptOrders = product.canAcceptOrders == true,
                    orderingMode = product.orderingMode,
                    estimatedRestockDate = product.estimatedRestockDate,
                )
            }
        return PackagedItemOffersDto(item, offers, page, limit, matches.hasNext())
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun publicProduct(productId: String): CatalogProductDto? {
        val id = publicId(PublicReferenceKind.PRODUCT, productId, "productId")
        val product = products.findByIdAndStatus(id, CatalogProductStatus.ACTIVE) ?: return null
        if (!publication.visible(product)) return null
        return publicCatalogDtos(listOf(product), merchantStores.publicOrderingAvailability(listOfNotNull(product.merchantId))).single()
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun publicStorefront(merchantId: String): MerchantStorefrontDto? {
        val id = publicId(PublicReferenceKind.MERCHANT, merchantId, "merchantId")
        val shop = publication.visibleShops(listOf(id))[id] ?: return null
        val published = products.findByMerchantIdOrderBySortOrderAscCreatedAtDescIdAsc(id)
            .filter { it.status == CatalogProductStatus.ACTIVE }
        if (published.isEmpty()) return null
        val availability = merchantStores.publicOrderingAvailability(listOf(id))
        return storefrontDto(shop, publicCatalogDtos(published, availability), availability[id])
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun firstShopReadiness(actor: String, merchantId: String): FirstShopReadinessDto? {
        val merchant = merchants.findById(merchantId).orElse(null) ?: return null
        val profile = storefronts.findById(merchantId).orElse(null)
        val store = merchantStores.readinessState(merchant)
        val approved = merchant.status == "ACTIVE"
        val visibleShop = merchant.canTradeAt(Instant.now()) && profile?.active != false
        val records = products.findByMerchantIdOrderBySortOrderAscCreatedAtDescIdAsc(merchantId)
        val publicRecords = if (visibleShop) records.filter { it.status == CatalogProductStatus.ACTIVE } else emptyList()
        val availability = if (store.configured) MerchantStorePolicy.orderingAvailability(store.openStatus) else null
        val storeAvailability = if (availability == null) emptyMap() else mapOf(merchantId to availability)
        val publicProducts = publicCatalogDtos(publicRecords, storeAvailability, issueReferences = false)
        val storefront = storefrontDto(PublicCatalogShop(merchant, profile), publicProducts, availability, issueReferences = false)
        val published = publicProducts.associateBy { it.id }
        val galleries = catalogGallery.galleries(records)
        val optionGroups = platformCommerce.customizationsByProduct(records.map { it.id })
        return FirstShopReadinessDto(
            merchantId = merchant.id,
            publicReference = catalogReference(PublicReferenceKind.MERCHANT, merchant.id, issue = false),
            approvalStatus = if (approved) "APPROVED" else "NOT_APPROVED",
            storefrontProfileConfigured = merchant.name.isNotBlank(),
            canEditStorefrontProfile = merchantProfiles.canEdit(actor, merchant),
            storefrontVisible = storefront != null,
            storeConfigured = store.configured,
            storeStatus = store.openStatus,
            canAcceptOrders = visibleShop && store.canAcceptOrders,
            requirements = buildList {
                if (!approved) add("APPROVAL_REQUIRED")
                if (profile?.active == false) add("STOREFRONT_HIDDEN")
                if (merchant.name.isBlank()) add("PROFILE_NAME_REQUIRED")
                if (!store.configured) add("STORE_SETTINGS_REVIEW")
                if (approved && !store.canAcceptOrders) add("STORE_NOT_ACCEPTING_ORDERS")
                if (records.isEmpty()) add("FIRST_PRODUCT_REQUIRED")
                else if (visibleShop && storefront == null) add("FIRST_PRODUCT_NOT_PUBLISHED")
            },
            storefront = storefront,
            products = records.map { record ->
                val gallery = galleries.getValue(record.id)
                val photoReady = if (record.photoRequired) catalogGallery.canPublish(record, gallery)
                    else gallery.cover?.moderationStatus == ProductMediaModerationStatus.Approved
                val customerProduct = published[record.id]
                FirstShopProductReadinessDto(
                    productId = record.id,
                    publicReference = catalogReference(PublicReferenceKind.PRODUCT, record.id, issue = false),
                    name = record.name,
                    revision = record.version,
                    status = record.status,
                    photoRequired = record.photoRequired,
                    photoReady = photoReady,
                    canActivate = visibleShop && record.status != CatalogProductStatus.ACTIVE && (!record.photoRequired || photoReady),
                    published = customerProduct != null,
                    orderable = customerProduct?.canAcceptOrders == true,
                    requirements = buildList {
                        if (record.photoRequired && !photoReady) add("CAMERA_PHOTO_REQUIRED")
                        if (!record.hasPurchasablePrice()) add("PRICE_REQUIRED")
                        if (record.status != CatalogProductStatus.ACTIVE) add("NOT_PUBLISHED")
                        if (record.outOfStock) add("OUT_OF_STOCK")
                        if (optionGroups[record.id].orEmpty().hasUnavailableRequiredChoices()) add("REQUIRED_CHOICES_UNAVAILABLE")
                    },
                )
            },
        )
    }

    @Transactional(readOnly = true)
    fun listMerchantProducts(merchantId: String): List<CatalogProductDto> = catalogDtos(
        products.findByMerchantIdOrderBySortOrderAscCreatedAtDescIdAsc(merchantId),
        showConfiguredBargaining = true,
        includeMerchantAvailability = true,
    )

    @Transactional(readOnly = true)
    fun relatedProducts(productId: String, limit: Int): List<CatalogProductDto> {
        val safeProductId = ApiInputPolicy.requiredIdentifier(productId, "productId")
        require(limit in 1..MAX_RELATED_PRODUCTS_LIMIT) {
            "limit must be between 1 and $MAX_RELATED_PRODUCTS_LIMIT."
        }
        val targetId = publicId(PublicReferenceKind.PRODUCT, safeProductId, "productId")
        val target = products.findByIdAndStatus(targetId, CatalogProductStatus.ACTIVE) ?: return emptyList()
        if (!publication.visible(target)) return emptyList()
        val related = products.findRelatedActiveProductsByCategory(targetId, Instant.now(), PageRequest.of(0, limit))
        return publicCatalogDtos(related, merchantStores.publicOrderingAvailability(related.mapNotNull { it.merchantId }.distinct()))
    }

    private fun catalogDtos(
        records: List<ProductRecord>,
        showConfiguredBargaining: Boolean,
        issueReferences: Boolean = true,
        includeMerchantAvailability: Boolean = false,
    ): List<CatalogProductDto> {
        val sharedReferences = productReferences?.byIds(records.mapNotNull { it.productReferenceId }).orEmpty()
        val productIds = records.map { it.id }
        val libraryItems = productLibrary.byIds(records.mapNotNull { it.productLibraryItemId })
        val galleries = catalogGallery.galleries(records, libraryItems)
        val menus = platformCommerce.customizationsByProduct(productIds, galleries)
        val today = LocalDate.now(ZoneOffset.UTC)
        return records.map { record ->
            val groups = menus[record.id].orEmpty()
            val gallery = galleries.getValue(record.id)
            val cover = gallery.cover
            val coverUrl = cover?.publicUrl
            val hasPrimaryCover = record.gallerySelection == null || (coverUrl != null && coverUrl == record.imageUrl)
            val galleryUrls = gallery.images.mapNotNull { it.publicUrl }
            val packagedItem = libraryItems[record.productLibraryItemId]
            val managed = record.usesLibraryManagedListing
            // Reviewed links add customer comparison while sellers keep their existing editor and gallery.
            val showAssociation = managed || !showConfiguredBargaining
            val availability = record.merchantAvailability().takeIf { includeMerchantAvailability }
            record.toDto(showConfiguredBargaining, sharedReferences[record.productReferenceId], issueReferences).copy(
                customizations = if (showConfiguredBargaining) groups else groups.filter { it.active },
                imageUrl = coverUrl,
                imageUrls = if (galleryUrls.size == 1 && coverUrl != null) emptyList() else galleryUrls,
                cameraVerified = !managed &&
                    (cover?.cameraVerified == true || (hasPrimaryCover && record.cameraVerified)),
                capturedAtLabel = if (!managed) {
                    cover?.capturedAt?.toString() ?: record.capturedAtLabel.takeIf { hasPrimaryCover }
                } else null,
                name = packagedItem?.takeIf { managed }?.offerTitle() ?: record.name,
                detail = if (managed && packagedItem != null) packagedItem.description else record.detail,
                productLibraryItemId = record.productLibraryItemId.takeIf { showAssociation },
                productLibraryItem = packagedItem.takeIf { showAssociation },
                estimatedRestockDate = record.estimatedRestockDate?.takeIf {
                    record.status == CatalogProductStatus.ACTIVE && record.outOfStock &&
                        (includeMerchantAvailability || !it.isBefore(today))
                }?.toString(),
                availability = availability,
                pauseReason = record.pauseReason.takeIf { availability == CatalogProductAvailability.PAUSED },
            )
        }
    }

    @Transactional
    fun createProduct(request: ManageCatalogProductRequest): CatalogProductDto =
        saveNewProduct(
            request.copy(cameraVerified = null, capturedAtLabel = null, idempotencyKey = null),
            UUID.randomUUID().toString(),
            photoRequired = (request.kind ?: CatalogProductKind.SellerSpecific) == CatalogProductKind.SellerSpecific,
        )

    private fun saveNewProduct(
        request: ManageCatalogProductRequest,
        productId: String,
        photoRequired: Boolean = false,
        merchantCanPublish: Boolean = true,
        merchantWrite: Boolean = false,
    ): CatalogProductDto {
        val merchantId = ApiInputPolicy.optionalIdentifier(request.merchantId, "merchantId")
        merchantId?.let {
            require(merchants.existsById(it)) { "merchantId does not reference an existing merchant." }
        }
        val price = request.basePriceCfa
        requireApiInput(price == null || price >= 0) { "basePriceCfa must be non-negative." }
        request.originalPriceCfa?.let { require(it >= 0) { "originalPriceCfa must be non-negative." } }
        request.bargainFloorCfa?.let { require(it >= 0) { "bargainFloorCfa must be non-negative." } }
        request.unitDeliveryWeightGrams?.let { require(it > 0) { "unitDeliveryWeightGrams must be positive." } }

        val name = ApiInputPolicy.requiredShortText(request.name, "name", 180)
        val kind = request.kind ?: CatalogProductKind.SellerSpecific
        val requestedStatus = request.status ?: CatalogProductStatus.ACTIVE
        val requestedCategory = ApiInputPolicy.optionalIdentifier(request.category, "category")
        val subcategory = ApiInputPolicy.optionalShortText(request.subcategory, "subcategory", 128)
        val detail = ApiInputPolicy.optionalLongText(request.detail, "detail", 500)
        val optionHint = ApiInputPolicy.optionalShortText(request.optionHint, "optionHint", 240)
        val referenceId = request.productReferenceId?.trim()
        val libraryItemId = ApiInputPolicy.optionalIdentifier(request.productLibraryItemId, "productLibraryItemId")
        val initialOptions = request.options.orEmpty()
        requireApiInput(merchantWrite || initialOptions.isEmpty()) { "Initial options must be saved through the merchant catalog." }
        requireApiInput(libraryItemId == null || merchantWrite) { "A shop must select the library item for its offer." }
        requireApiInput(libraryItemId == null || initialOptions.isEmpty()) {
            "This offer sells the exact package from the Sequo Product Library."
        }
        val fingerprint = request.idempotencyKey?.let {
            val fields = listOf(
                name, kind.name, requestedStatus.name, requestedCategory, subcategory, detail, price, optionHint,
                request.originalPriceCfa, request.bargainingEnabled ?: false, request.bargainFloorCfa,
                request.sortOrder ?: 0, referenceId, request.unitDeliveryWeightGrams, request.bulky ?: false,
            )
            // Legacy requests and explicit in-stock creation have the same default intent.
            val legacyFields = if (request.outOfStock == true) fields + true else fields
            val newFields = buildMap {
                request.packageVolumeMl?.let { put("packageVolumeMl", it) }
                libraryItemId?.let { put("productLibraryItemId", it) }
                if (initialOptions.isNotEmpty()) put("options", initialOptions)
            }
            merchantCatalogCreateFingerprint(if (newFields.isEmpty()) legacyFields else legacyFields + newFields)
        }
        val existing = products.findById(productId).orElse(null)
        if (existing?.merchantCreateFingerprint != null) {
            if (existing.merchantCreateFingerprint != fingerprint) throw MerchantCatalogCreateConflict()
            return catalogDtos(listOf(existing), true, includeMerchantAvailability = merchantWrite).single()
        }

        val libraryItem = libraryItemId?.let { productLibrary.requireSelectable(it) }
        if (libraryItem != null) {
            requireApiInput(merchantId != null) { "Select a shop for this catalog offer." }
            requireApiInput(requestedCategory == null || requestedCategory == libraryItem.category) {
                "The category is set by the Sequo Product Library."
            }
            requireApiInput(subcategory == null || subcategory == libraryItem.subcategory) {
                "The subcategory is set by the Sequo Product Library."
            }
            requireApiInput(referenceId == null || referenceId == libraryItem.familyId) {
                "The product family is set by the Sequo Product Library."
            }
            requireApiInput(request.packageVolumeMl == null) { "The package size is set by the Sequo Product Library." }
            verifyUniqueLibraryOffer(requireNotNull(merchantId), libraryItem.id)
        }
        val resolvedReferenceId = if (libraryItem != null) libraryItem.familyId else productReferences?.resolve(
            referenceId, name, requestedCategory, constrainInferredCategory = merchantWrite,
        )
        val selectedReference = if (libraryItem == null && merchantWrite && !referenceId.isNullOrBlank()) {
            productReferences?.get(resolvedReferenceId)
        } else null
        val category = libraryItem?.category ?: selectedReference?.categoryFor(requestedCategory) ?: requestedCategory
        val classifiedSubcategory = if (libraryItem != null) libraryItem.subcategory else {
            subcategory ?: selectedReference?.suggestedSubcategory?.takeIf { existing == null }
        }
        val needsShopPhoto = libraryItem == null && photoRequired
        val now = Instant.now()
        val candidate = ProductRecord(
            id = productId,
            merchantId = merchantId,
            name = libraryItem?.offerTitle() ?: name,
            kind = if (libraryItem != null) CatalogProductKind.GenericSealedItem else kind,
            status = if ((needsShopPhoto || !merchantCanPublish) && requestedStatus == CatalogProductStatus.ACTIVE) {
                CatalogProductStatus.INACTIVE
            } else {
                requestedStatus
            },
            photoRequired = needsShopPhoto,
            category = category,
            subcategory = classifiedSubcategory,
            detail = if (libraryItem != null) libraryItem.description?.take(500) else detail,
            basePriceCfa = price,
            optionHint = optionHint,
            originalPriceCfa = request.originalPriceCfa,
            bargainingEnabled = request.bargainingEnabled ?: false,
            bargainFloorCfa = request.bargainFloorCfa,
            cameraVerified = request.cameraVerified ?: false,
            capturedAtLabel = ApiInputPolicy.optionalShortText(request.capturedAtLabel, "capturedAtLabel", 120),
            sortOrder = request.sortOrder ?: 0,
            createdAt = now,
            updatedAt = now,
            productReferenceId = resolvedReferenceId,
            unitDeliveryWeightGrams = request.unitDeliveryWeightGrams ?: libraryItem?.grossWeightGrams,
            bulky = request.bulky ?: false,
            merchantCreateFingerprint = fingerprint,
            outOfStock = request.outOfStock ?: false,
            packageVolumeMl = request.packageVolumeMl,
            productLibraryItemId = libraryItemId,
        )
        candidate.validatePackageVolume()
        if (existing != null) {
            // Legacy keyed offers did not save the original request fingerprint.
            if (initialOptions.isNotEmpty() || existing.toDto().copy(revision = null) != candidate.toDto().copy(revision = null) ||
                existing.sortOrder != candidate.sortOrder
            ) {
                throw MerchantCatalogCreateConflict()
            }
            return catalogDtos(listOf(existing), true, includeMerchantAvailability = merchantWrite).single()
        }
        if (libraryItem != null) {
            return catalogDtos(listOf(products.saveAndFlush(candidate)), true, includeMerchantAvailability = merchantWrite).single()
        }
        if (initialOptions.isEmpty()) {
            val saved = products.save(candidate)
            return saved.toDto().copy(availability = saved.merchantAvailability().takeIf { merchantWrite })
        }

        // Creating the offer and its options in the same transaction keeps the listing private until both are valid.
        val saved = products.saveAndFlush(candidate)
        platformCommerce.replaceMerchantCustomizations(saved.id, ReplaceProductCustomizationsRequest(initialOptions), requireNotNull(merchantId))
        return catalogDtos(listOf(saved), true, includeMerchantAvailability = merchantWrite).single()
    }

    @Transactional
    fun updateProduct(productId: String, request: PatchCatalogProductRequest): CatalogProductDto {
        val product = lockProduct(productId)
        val previousCategory = product.category
        val previousSubcategory = product.subcategory
        val updated = applyProductUpdate(product, request)
        merchantCatalogNotifications.enqueueReclassification(updated, previousCategory, previousSubcategory)
        return updated
    }

    private fun applyProductUpdate(
        product: ProductRecord, request: PatchCatalogProductRequest, merchantWrite: Boolean = false,
        availabilityDetails: MerchantAvailabilityDetails? = null,
    ): CatalogProductDto {
        requireApiInput(request.productLibraryItemId == null || request.productLibraryItemId == product.productLibraryItemId) {
            "Choose the library item when creating a new offer."
        }
        val libraryItemId = product.productLibraryItemId
        if (product.reviewedProductLibraryLinkId != null) {
            verifyReviewedLibraryOfferFields(product, request)
        } else if (libraryItemId != null) {
            verifyLibraryOfferFields(product, request, productLibrary.byIds(listOf(libraryItemId))[libraryItemId])
        }
        val optionalNumericFields = mapOf(
            "originalPriceCfa" to request.originalPriceCfa,
            "bargainFloorCfa" to request.bargainFloorCfa,
            "unitDeliveryWeightGrams" to request.unitDeliveryWeightGrams,
            "packageVolumeMl" to request.packageVolumeMl,
        )
        val clearing = request.clearFields.orEmpty()
        require(clearing.all { it in optionalNumericFields }) { "clearFields contains an unsupported field." }
        require(clearing.none { optionalNumericFields[it] != null }) { "A field cannot be set and cleared together." }

        val publishing = request.status == CatalogProductStatus.ACTIVE && product.status != CatalogProductStatus.ACTIVE
        if (libraryItemId == null) {
            val previousCategory = product.category
            val previousSubcategory = product.subcategory
            val previousPackageVolume = product.packageVolumeMl
            val previousReferenceId = product.productReferenceId
            val renamed = request.name != null && request.name != product.name
            request.name?.let { product.name = ApiInputPolicy.requiredShortText(it, "name", 180) }
            request.category?.let { product.category = ApiInputPolicy.optionalIdentifier(it, "category") }
            if (request.productReferenceId != null || (request.expectedRevision == null && renamed)) {
                product.productReferenceId = productReferences?.resolve(
                    request.productReferenceId?.trim(), product.name, product.category, constrainInferredCategory = merchantWrite,
                )
            }
            request.subcategory?.let { product.subcategory = ApiInputPolicy.optionalShortText(it, "subcategory", 128) }
            request.packageVolumeMl?.let { product.packageVolumeMl = it }
            if ("packageVolumeMl" in clearing) product.packageVolumeMl = null
            val referenceChanged = previousReferenceId != product.productReferenceId &&
                productReferences?.get(previousReferenceId)?.id != product.productReferenceId
            val categoryChanged = previousCategory != product.category
            val packageVolumeChanged = previousPackageVolume != product.packageVolumeMl
            val merchantPublishing = merchantWrite && publishing
            if (referenceChanged || categoryChanged || merchantPublishing || previousSubcategory != product.subcategory ||
                packageVolumeChanged
            ) {
                val reference = productReferences?.get(product.productReferenceId)
                if (merchantWrite && reference != null && (referenceChanged || categoryChanged || merchantPublishing)) {
                    val explicitRelink = referenceChanged && !request.productReferenceId.isNullOrBlank()
                    val inferCategory = explicitRelink && request.category == null
                    product.category = reference.categoryFor(if (inferCategory) null else product.category)
                    if (explicitRelink && request.subcategory == null) {
                        reference.suggestedSubcategory?.let { product.subcategory = it }
                    }
                }
                val canonicalId = reference?.id ?: product.productReferenceId
                product.validatePackageVolume(canonicalId)
                if (merchantWrite || packageVolumeChanged) {
                    platformCommerce.customizations(product.id).filter { it.active && it.type == ProductOptionType.MEASURE }
                        .mapNotNull { it.unit }.forEach { product.validateSellingMeasure(it, canonicalId) }
                }
            }
        } else if (publishing) {
            if (product.status == CatalogProductStatus.ARCHIVED) {
                verifyUniqueLibraryOffer(requireNotNull(product.merchantId), libraryItemId)
            }
            if (product.usesLibraryManagedListing) {
                requireApiInput(catalogGallery.canPublish(product)) { "This library item has no approved cover." }
            }
        }
        request.status?.let {
            require(!publishing || !product.photoRequired || catalogGallery.canPublish(product)) {
                "Capture and upload a camera photo before publishing this product."
            }
            product.status = it
        }
        if (libraryItemId == null) request.detail?.let { product.detail = ApiInputPolicy.optionalLongText(it, "detail", 500) }
        request.basePriceCfa?.let {
            requireApiInput(it >= 0) { "basePriceCfa must be non-negative." }
            product.basePriceCfa = it
        }
        if (product.reviewedProductLibraryLinkId == null) {
            request.optionHint?.let { product.optionHint = ApiInputPolicy.optionalShortText(it, "optionHint", 240) }
        }
        request.originalPriceCfa?.let {
            require(it >= 0) { "originalPriceCfa must be non-negative." }
            product.originalPriceCfa = it
        }
        request.bargainingEnabled?.let { product.bargainingEnabled = it }
        request.bargainFloorCfa?.let {
            require(it >= 0) { "bargainFloorCfa must be non-negative." }
            product.bargainFloorCfa = it
        }
        request.unitDeliveryWeightGrams?.let {
            require(it > 0) { "unitDeliveryWeightGrams must be positive." }
            product.unitDeliveryWeightGrams = it
        }
        if ("originalPriceCfa" in clearing) product.originalPriceCfa = null
        if ("bargainFloorCfa" in clearing) product.bargainFloorCfa = null
        if ("unitDeliveryWeightGrams" in clearing) product.unitDeliveryWeightGrams = null
        request.bulky?.let { product.bulky = it }
        request.outOfStock?.let { product.outOfStock = it }
        if (availabilityDetails != null) {
            product.merchantPaused = availabilityDetails.paused
            product.estimatedRestockDate = availabilityDetails.estimatedRestockDate
            product.pauseReason = availabilityDetails.pauseReason
        } else if (request.status != null || request.outOfStock != null) {
            // Older clients still change publication and stock independently.
            if (product.status != CatalogProductStatus.INACTIVE) {
                product.merchantPaused = false
                product.pauseReason = null
            }
            if (product.status != CatalogProductStatus.ACTIVE || !product.outOfStock) {
                product.estimatedRestockDate = null
            }
        }
        // Capture verification is written only by the validated upload path, never client metadata.
        request.sortOrder?.let { product.sortOrder = it }
        product.updatedAt = Instant.now()
        products.flush()
        return catalogDtos(listOf(product), true, includeMerchantAvailability = merchantWrite).single()
    }

    private fun verifyUniqueLibraryOffer(merchantId: String, itemId: String) {
        if (products.existsByMerchantIdAndProductLibraryItemIdAndStatusNot(merchantId, itemId, CatalogProductStatus.ARCHIVED)) {
            libraryConflict("catalog_library_offer_already_linked", "Your shop already has an offer for this package.")
        }
    }

    private fun verifyLibraryOfferFields(product: ProductRecord, request: PatchCatalogProductRequest, item: ProductLibraryItemDto?) {
        requireApiInput(
            (request.name == null || request.name == product.name || request.name == item?.offerTitle()) &&
                (request.category == null || request.category == product.category) &&
                (request.subcategory == null || request.subcategory == product.subcategory) &&
                (request.productReferenceId == null || request.productReferenceId == product.productReferenceId) &&
                (request.detail == null || request.detail == product.detail || request.detail == item?.description) &&
                request.packageVolumeMl == null && "packageVolumeMl" !in request.clearFields.orEmpty(),
        ) { "Sequo manages the name, package, category, and description for this library item." }
    }

    private fun verifyReviewedLibraryOfferFields(product: ProductRecord, request: PatchCatalogProductRequest) {
        fun unchanged(input: String?, current: String?): Boolean =
            input == null || input.trim().ifBlank { null } == current?.trim()?.ifBlank { null }
        requireApiInput(
            unchanged(request.name, product.name) && unchanged(request.category, product.category) &&
                unchanged(request.subcategory, product.subcategory) && unchanged(request.productReferenceId, product.productReferenceId) &&
                unchanged(request.detail, product.detail) && unchanged(request.optionHint, product.optionHint) &&
                (request.packageVolumeMl == null || request.packageVolumeMl == product.packageVolumeMl) &&
                (product.packageVolumeMl == null || "packageVolumeMl" !in request.clearFields.orEmpty()),
        ) { "Reverse the reviewed link in Sequo Admin before changing the package details." }
    }

    @Transactional
    fun archiveProduct(productId: String): CatalogProductDto =
        updateProduct(productId, PatchCatalogProductRequest(status = CatalogProductStatus.ARCHIVED))

    @Transactional
    fun createMerchantProduct(merchantId: String, request: ManageCatalogProductRequest): CatalogProductDto =
        createScopedMerchantProduct(merchantId, request)

    @Transactional
    internal fun createAdminAssistedLibraryOffer(
        merchantId: String, itemId: String, priceCfa: Int, outOfStock: Boolean, idempotencyKey: String,
    ): CatalogProductDto = createScopedMerchantProduct(
        merchantId,
        ManageCatalogProductRequest(
            name = itemId, // The selected library item supplies the stored display name.
            kind = CatalogProductKind.GenericSealedItem,
            status = CatalogProductStatus.INACTIVE,
            basePriceCfa = priceCfa,
            productLibraryItemId = itemId,
            outOfStock = outOfStock,
            idempotencyKey = idempotencyKey,
        ),
        requiresEligibleShop = true,
    )

    private fun createScopedMerchantProduct(
        merchantId: String, request: ManageCatalogProductRequest, requiresEligibleShop: Boolean = false,
    ): CatalogProductDto {
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        require(request.merchantId == null || request.merchantId == safeMerchantId) {
            "merchantId must match the authenticated merchant scope."
        }
        val scopedRequest = request.copy(merchantId = safeMerchantId, cameraVerified = null, capturedAtLabel = null)
        val photoRequired = (request.kind ?: CatalogProductKind.SellerSpecific) == CatalogProductKind.SellerSpecific
        val key = request.idempotencyKey?.let { ApiInputPolicy.requiredIdempotencyKey(it) }
        val shop = merchants.lockForCatalogCreate(safeMerchantId)
        if (requiresEligibleShop && shop == null) {
            throw ProductLibraryProblem(HttpStatus.NOT_FOUND, "catalog_support_merchant_not_found", "This shop was not found.")
        }
        requireNotNull(shop) { "merchantId does not reference an existing merchant." }
        val eligible = publication.visibleShops(listOf(safeMerchantId)).isNotEmpty()
        if (requiresEligibleShop && !eligible) {
            libraryConflict("catalog_support_merchant_unavailable", "This shop must be active and publicly visible to create an assisted offer.")
        }
        val productId = if (key == null) UUID.randomUUID().toString()
            else UUID.nameUUIDFromBytes("merchant-catalog:$safeMerchantId\u0000$key".toByteArray()).toString()
        return saveNewProduct(
            scopedRequest, productId, photoRequired,
            merchantCanPublish = eligible,
            merchantWrite = true,
        )
    }

    @Transactional
    fun updateMerchantProduct(merchantId: String, productId: String, request: PatchCatalogProductRequest): CatalogProductDto =
        updateMerchantProductState(merchantId, productId, request)

    @Transactional
    fun updateMerchantProductAvailability(
        merchantId: String, productId: String, request: MerchantProductAvailabilityRequest,
    ): CatalogProductDto {
        val selection = request.availability
        requireApiInput(request.estimatedRestockDate == null || selection == CatalogProductAvailability.OUT_OF_STOCK) {
            "Enter a restock date only for an out-of-stock item."
        }
        requireApiInput(request.pauseReason == null || selection == CatalogProductAvailability.PAUSED) {
            "Choose a pause reason only for a paused item."
        }
        val restockDate = request.estimatedRestockDate?.let { raw ->
            val date = try { LocalDate.parse(raw) } catch (_: DateTimeParseException) { null }
            requireApiInput(date != null && date.toString() == raw && raw.length == 10) {
                "Enter a restock date in YYYY-MM-DD format."
            }
            date
        }
        val status = when (selection) {
            CatalogProductAvailability.IN_STOCK, CatalogProductAvailability.OUT_OF_STOCK -> CatalogProductStatus.ACTIVE
            CatalogProductAvailability.PAUSED -> CatalogProductStatus.INACTIVE
            CatalogProductAvailability.ARCHIVED -> CatalogProductStatus.ARCHIVED
        }
        val expected = requireNotNull(request.expectedRevision) { "expectedRevision is required." }
        val patch = PatchCatalogProductRequest(
            status = status, outOfStock = selection == CatalogProductAvailability.OUT_OF_STOCK, expectedRevision = expected,
        )
        val details = MerchantAvailabilityDetails(selection == CatalogProductAvailability.PAUSED, restockDate, request.pauseReason)
        return updateMerchantProductState(merchantId, productId, patch, details)
    }

    private fun updateMerchantProductState(
        merchantId: String, productId: String, request: PatchCatalogProductRequest,
        availabilityDetails: MerchantAvailabilityDetails? = null,
    ): CatalogProductDto {
        val shop = if (request.status == CatalogProductStatus.ACTIVE) merchants.lockForCatalogCreate(merchantId) else null
        val product = lockMerchantProduct(merchantId, productId)
        val expected = request.expectedRevision
        require(expected == null || expected >= 0) { "expectedRevision must be non-negative." }
        if (request.alreadyAppliedAvailability(product) && availabilityDetails?.matches(product) != false) {
            return catalogDtos(listOf(product), true, includeMerchantAvailability = true).single()
        }
        if (expected != null && product.version != expected) throw MerchantCatalogStaleProduct()
        requireApiInput(availabilityDetails?.paused != true || product.status != CatalogProductStatus.ARCHIVED) {
            "Restore this archived listing before placing it on pause."
        }
        requireApiInput(availabilityDetails?.estimatedRestockDate?.isBefore(LocalDate.now(ZoneOffset.UTC)) != true) {
            "The estimated restock date must be today or later."
        }
        if (request.status == CatalogProductStatus.ACTIVE && product.status != CatalogProductStatus.ACTIVE) {
            requireApiInput(shop?.hasActiveModerationSuspension(Instant.now()) != true) {
                "This shop is temporarily suspended. Review the decision in Shop notices before publishing."
            }
            require(publication.visibleShops(listOf(merchantId)).isNotEmpty()) {
                "This shop must be approved and publicly visible before publishing a product."
            }
        }
        return applyProductUpdate(product, request, merchantWrite = true, availabilityDetails = availabilityDetails)
    }

    @Transactional
    fun deactivateMerchantProduct(merchantId: String, productId: String, expectedRevision: Long? = null): CatalogProductDto =
        updateMerchantProduct(merchantId, productId, PatchCatalogProductRequest(status = CatalogProductStatus.INACTIVE, expectedRevision = expectedRevision))

    @Transactional
    fun activateMerchantProduct(merchantId: String, productId: String, expectedRevision: Long? = null): CatalogProductDto =
        updateMerchantProduct(merchantId, productId, PatchCatalogProductRequest(status = CatalogProductStatus.ACTIVE, expectedRevision = expectedRevision))

    @Transactional(readOnly = true)
    fun merchantGallery(merchantId: String, productId: String): MerchantCatalogGalleryDto {
        val product = products.findByIdAndMerchantId(ApiInputPolicy.requiredIdentifier(productId, "productId"), merchantId)
            ?: throw galleryUnavailable()
        return catalogGallery.forMerchant(product)
    }

    @Transactional
    fun saveMerchantGallery(merchantId: String, productId: String, request: SaveCatalogGalleryRequest): MerchantCatalogGalleryDto {
        val product = products.lockMerchantProduct(ApiInputPolicy.requiredIdentifier(productId, "productId"), merchantId)
            ?: throw galleryUnavailable()
        if (catalogGallery.replace(product, request)) {
            product.updatedAt = Instant.now()
            products.flush()
        }
        return catalogGallery.forMerchant(product)
    }

    private fun galleryUnavailable() = CatalogGalleryError(HttpStatus.NOT_FOUND, "catalog_gallery_unavailable", "Product gallery is unavailable.")

    @Transactional
    fun prepareMerchantProductPhoto(
        merchantId: String,
        productId: String,
        request: MerchantProductPhotoRequest,
    ): MerchantProductPhotoStatusDto {
        val product = lockMerchantProduct(merchantId, productId)
        request.merchantId?.let {
            require(ApiInputPolicy.requiredIdentifier(it, "merchantId") == product.merchantId) {
                "merchantId must match the authenticated merchant scope."
            }
        }

        return prepareProductPhoto(product, request)
    }

    @Transactional
    fun prepareAdminProductPhoto(productId: String, request: MerchantProductPhotoRequest): MerchantProductPhotoStatusDto {
        val product = lockProduct(productId)
        require(request.merchantId == null || request.merchantId == product.merchantId) { "merchantId does not own this product." }
        require(request.source != ProductMediaSource.LiveCamera || product.kind == CatalogProductKind.SellerSpecific) {
            "Live camera photos are required only for seller-specific products."
        }
        return prepareProductPhoto(product, request)
    }

    private fun prepareProductPhoto(product: ProductRecord, request: MerchantProductPhotoRequest): MerchantProductPhotoStatusDto {
        product.requireShopManagedPhotos()
        val now = Instant.now()
        return when (request.source) {
            ProductMediaSource.LiveCamera -> {
                val capturedAt = request.capturedAt ?: throw IllegalArgumentException("capturedAt is required.")
                require(!capturedAt.isAfter(now.plusSeconds(60))) {
                    "capturedAt cannot be in the future."
                }
                ApiInputPolicy.requiredShortText(request.deviceId ?: "", "deviceId", 128)
                val contentHash = ApiInputPolicy.requiredShortText(request.contentHash ?: "", "contentHash", 128)
                require(contentHash.startsWith("sha256:")) {
                    "contentHash must be a sha256 hash."
                }
                MerchantProductPhotoStatusDto(
                    productId = product.id,
                    productKind = product.kind,
                    source = ProductMediaSource.LiveCamera,
                    cameraVerified = false,
                    moderationStatus = ProductMediaModerationStatus.NeedsReview,
                    capturedAt = capturedAt,
                    catalogImageId = null,
                    publicUrl = null,
                    storageReady = false,
                    uploadRequired = true,
                    status = "PENDING_UPLOAD_STORAGE",
                )
            }

            ProductMediaSource.GenericCatalogReference -> {
                val reference = catalogGallery.references(product).firstOrNull { it.id == request.catalogImageId }
                if (reference == null || (request.sourceUrl != null && request.sourceUrl.trim() != reference.publicUrl)) {
                    throw CatalogGalleryError(HttpStatus.BAD_REQUEST, "catalog_gallery_reference_unavailable", "No approved generic image matches this product and reference.")
                }
                if (request.expectedRevision != null && request.expectedRevision < 0) {
                    throw CatalogGalleryError(HttpStatus.BAD_REQUEST, "catalog_gallery_invalid", "Use a valid gallery revision.")
                }
                if (product.imageUrl != reference.publicUrl || !catalogGallery.isPrimaryCover(product)) {
                    catalogGallery.verifyRevision(product, request.expectedRevision)
                    product.imageUrl = reference.publicUrl
                    product.cameraVerified = false
                    product.capturedAtLabel = "Approved generic catalog image"
                    catalogGallery.primaryReplaced(product)
                    product.updatedAt = now
                    products.flush()
                }
                MerchantProductPhotoStatusDto(
                    productId = product.id,
                    productKind = product.kind,
                    source = ProductMediaSource.GenericCatalogReference,
                    cameraVerified = product.cameraVerified,
                    moderationStatus = ProductMediaModerationStatus.Approved,
                    capturedAt = null,
                    catalogImageId = reference.id,
                    publicUrl = reference.publicUrl,
                    storageReady = true,
                    uploadRequired = false,
                    status = "GENERIC_REFERENCE_APPROVED",
                    revision = product.version,
                )
            }

            ProductMediaSource.GalleryUpload,
            ProductMediaSource.WebImage -> throw IllegalArgumentException("${request.source.name} is not accepted for merchant product photos.")
        }
    }

    @Transactional
    fun uploadMerchantCameraPhoto(
        merchantId: String,
        productId: String,
        file: MultipartFile,
        capturedAt: Instant,
        deviceId: String,
        expectedRevision: Long? = null,
    ): CatalogProductDto {
        return uploadProductCameraPhoto(
            lockMerchantProduct(merchantId, productId), file, capturedAt, deviceId, expectedRevision,
            includeMerchantAvailability = true,
        )
    }

    @Transactional
    fun appendMerchantGalleryCameraPhoto(
        merchantId: String,
        productId: String,
        file: MultipartFile,
        capturedAt: Instant,
        deviceId: String,
        expectedRevision: Long,
    ): CatalogProductDto {
        val product = lockMerchantProduct(merchantId, productId)
        product.requireShopManagedPhotos()
        validateCameraUpload(file, capturedAt, expectedRevision)
        val imageId = UUID.nameUUIDFromBytes("gallery-camera:${product.id}\u0000$capturedAt".toByteArray()).toString()
        var added = false
        cameraMedia.verifyAndStore(
            product, file.originalFilename.orEmpty(), file.contentType.orEmpty(), file.bytes,
            capturedAt, ApiInputPolicy.requiredIdentifier(deviceId, "deviceId"),
        ) { jpeg ->
            added = catalogGallery.appendCamera(product, imageId, capturedAt, expectedRevision, jpeg)
            StoredProductMedia("products/${product.id}/gallery/$imageId.jpg", catalogGalleryImagePath(product.id, imageId))
        }
        if (added) {
            product.updatedAt = Instant.now()
            products.flush()
        }
        return catalogDtos(listOf(product), true, includeMerchantAvailability = true).single()
    }

    @Transactional
    fun uploadAdminCameraPhoto(productId: String, file: MultipartFile, capturedAt: Instant, deviceId: String): CatalogProductDto {
        val product = lockProduct(productId)
        require(product.kind == CatalogProductKind.SellerSpecific) { "This product uses generic catalog images." }
        return uploadProductCameraPhoto(product, file, capturedAt, deviceId)
    }

    private fun uploadProductCameraPhoto(
        product: ProductRecord,
        file: MultipartFile,
        capturedAt: Instant,
        deviceId: String,
        expectedRevision: Long? = null,
        includeMerchantAvailability: Boolean = false,
    ): CatalogProductDto {
        product.requireShopManagedPhotos()
        validateCameraUpload(file, capturedAt, expectedRevision)
        val previousCapture = product.cameraCaptureInstant()
        if (previousCapture != null && capturedAt.isBefore(previousCapture)) throw CatalogCameraConflict()
        val write = cameraMedia.upload(
            product, file.originalFilename.orEmpty(), file.contentType.orEmpty(), file.bytes, capturedAt,
            ApiInputPolicy.requiredIdentifier(deviceId, "deviceId"),
            compareWithSaved = capturedAt == previousCapture,
        ) {
            if (expectedRevision != null && expectedRevision != product.version) throw CatalogCameraConflict()
        }
        if (!write.changed) return catalogDtos(listOf(product), true, includeMerchantAvailability = includeMerchantAvailability).single()
        product.imageUrl = requireNotNull(write.snapshot.publicUrl)
        product.cameraVerified = true
        product.capturedAtLabel = capturedAt.toString()
        catalogGallery.primaryReplaced(product)
        product.updatedAt = Instant.now()
        products.flush()
        return catalogDtos(listOf(product), true, includeMerchantAvailability = includeMerchantAvailability).single()
    }

    private fun validateCameraUpload(file: MultipartFile, capturedAt: Instant, expectedRevision: Long?) {
        require(file.size in 1..MAX_PUBLIC_JPEG_BYTES.toLong()) { "Camera photos must be at most 8 MiB." }
        require(expectedRevision == null || expectedRevision >= 0) { "expectedRevision must be non-negative." }
        if (capturedAt.isBefore(Instant.now().minusSeconds(MAX_CATALOG_CAPTURE_AGE_SECONDS))) {
            throw CatalogCameraRejected("camera_capture_stale", "Capture a new photo before uploading.")
        }
    }

    @Transactional(readOnly = true)
    fun cameraPhoto(productId: String): ByteArray? {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = products.findByIdAndStatus(id, CatalogProductStatus.ACTIVE) ?: return null
        return if (publication.visible(product)) storedCatalogPhoto(product) else null
    }

    @Transactional(readOnly = true)
    fun merchantCatalogPhoto(merchantId: String, productId: String): ByteArray? {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = products.findByIdAndMerchantId(id, merchantId) ?: return null
        return storedCatalogPhoto(product)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun publicGalleryCameraPhoto(productId: String, imageId: String): ByteArray? {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = products.findByIdAndStatus(id, CatalogProductStatus.ACTIVE) ?: return null
        if (!publication.visible(product)) return null
        return galleryCameraPhoto(product, imageId)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun merchantGalleryCameraPhoto(merchantId: String, productId: String, imageId: String): ByteArray? {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = products.findByIdAndMerchantId(id, merchantId) ?: return null
        return galleryCameraPhoto(product, imageId)
    }

    private fun galleryCameraPhoto(product: ProductRecord, imageId: String): ByteArray? =
        catalogGallery.offerPhoto(product, ApiInputPolicy.requiredIdentifier(imageId, "imageId"))

    private fun storedCatalogPhoto(product: ProductRecord): ByteArray? =
        if (product.imageUrl == catalogProductImagePath(product.id) && catalogGallery.primaryVisible(product)) cameraMedia.read(product.id) else null

    private fun ProductRecord.cameraCaptureInstant(): Instant? {
        if (!cameraVerified || imageUrl != catalogProductImagePath(id)) return null
        val saved = capturedAtLabel ?: return null
        return try {
            Instant.parse(saved)
        } catch (_: DateTimeParseException) {
            null // Old imported labels can be descriptive text.
        }
    }

    private fun lockProduct(productId: String): ProductRecord =
        requireNotNull(products.lockForCustomization(ApiInputPolicy.requiredIdentifier(productId, "productId"))) {
            "productId does not reference an existing product."
        }

    private fun lockMerchantProduct(merchantId: String, productId: String): ProductRecord {
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        val safeProductId = ApiInputPolicy.requiredIdentifier(productId, "productId")
        return requireNotNull(products.lockMerchantProduct(safeProductId, safeMerchantId)) {
            "productId does not belong to the authenticated merchant."
        }
    }

    private val cartSelectionsMapper = ObjectMapper()
    private val relayPolicy = RelayParcelPolicy()

    /** The caller holds the customer's checkout lock. Store and product locks stay held through submission. */
    internal fun lockCheckoutCatalog(userId: String) {
        val productIds = cartItems.findByUserIdAndSavedForLaterFalseOrderByCreatedAtDescIdAsc(userId)
            .map { it.productId }.distinct()
        if (productIds.isEmpty()) return
        merchantStores.lockForNewCheckout(products.merchantIdsForProducts(productIds))
        products.lockCheckoutProducts(productIds)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun cart(userId: String, includeSaved: Boolean = true): CommerceCartDto {
        val records = if (includeSaved) cartItems.findByUserIdOrderByCreatedAtDescIdAsc(userId)
            else cartItems.findByUserIdAndSavedForLaterFalseOrderByCreatedAtDescIdAsc(userId)
        val cartProducts = products.findAllById(records.map { it.productId }.distinct())
        val bargainingShops = publication.visibleShops(cartProducts.filter { it.acceptsNewBargaining() }.mapNotNull { it.merchantId }.distinct())
        val catalogProducts = catalogDtos(cartProducts, showConfiguredBargaining = false).associate { product ->
            product.id to product.copy(bargainingEnabled = product.bargainingEnabled && product.merchantId in bargainingShops)
        }
        val productsById = cartProducts.associateBy { it.id }

        fun describe(item: CustomerCartItemRecord): CommerceCartItemDto? {
            val product = productsById[item.productId] ?: return null
            val selections = cartSelectionsMapper.readTree(item.selectionsJson).map { selection ->
                FoodCustomizationSelection(selection["groupId"].asText(), selection["optionIds"].map { it.asText() }.toSet())
            }
            var unavailableReason: String? = null
            var availabilityIssue: CatalogPurchaseUnavailable? = null
            val price = try {
                product.requirePreparationNotesAllowed(item.preparationNote)
                platformCommerce.quoteCustomizations(product.id, QuoteProductCustomizationsRequest(selections), checkStoreAvailability = false)
                    .takeIf { it.unitPriceCfa.toLong() * item.quantity <= Int.MAX_VALUE }
            } catch (error: IllegalArgumentException) {
                availabilityIssue = error as? CatalogPurchaseUnavailable
                unavailableReason = availabilityIssue?.publicMessage
                    ?: safeRequestMessage(error, "Review the options for this product and try again.")
                null
            }
            val negotiated = item.bargainingThreadId?.takeIf { price != null }?.let { id ->
                try { bargaining.acceptedPrice(userId, product, id) }
                catch (error: IllegalArgumentException) {
                    unavailableReason = safeRequestMessage(error, "This negotiated price is unavailable. Review the offer and try again.")
                    null
                }
            }
            val available = price != null && (item.bargainingThreadId == null || negotiated != null)
            val basePrice = if (negotiated != null && price != null)
                dev.orestegabo.sequo_api.domain.platform.priceForProductMeasure(negotiated.unitPriceCfa, price.measurementAmount)
                else price?.basePriceCfa
            val unitPrice = price?.let { requireNotNull(basePrice) + it.optionPriceCfa }
            return CommerceCartItemDto(
                id = item.id,
                product = catalogProducts.getValue(product.id),
                quantity = item.quantity,
                lineTotalCfa = unitPrice?.times(item.quantity).takeIf { available },
                selections = selections,
                productTotalCfa = basePrice?.times(item.quantity).takeIf { available },
                optionTotalCfa = price?.optionPriceCfa?.times(item.quantity).takeIf { available },
                available = available,
                bargainingThreadId = item.bargainingThreadId,
                negotiatedUnitPriceCfa = unitPrice.takeIf { negotiated != null && available },
                negotiatedPriceExpiresAt = negotiated?.expiresAt,
                unavailableReason = unavailableReason ?: "Product or selected options are unavailable.".takeUnless { available },
                unitDeliveryWeightGrams = product.effectiveDeliveryWeightGrams(price),
                relayRestriction = relayPolicy.relayPickupRestriction(catalogRelayCategory(product.category)),
                preparationNote = item.preparationNote,
                unavailabilityCode = availabilityIssue?.reason,
                unavailableOptionIds = availabilityIssue?.optionIds.orEmpty(),
            )
        }
        val (savedRecords, activeRecords) = records.partition { it.savedForLater }
        val items = activeRecords.mapNotNull(::describe)
        val subtotal = items.sumOf { (it.lineTotalCfa ?: 0).toLong() }
        require(subtotal <= Int.MAX_VALUE) { "Cart subtotal is too large." }
        return CommerceCartDto(items, items.sumOf { it.quantity }, subtotal.toInt(), savedRecords.mapNotNull(::describe))
    }

    @Transactional
    fun putCartItem(userId: String, request: UpsertCartItemRequest): CommerceCartDto {
        val productId = ApiInputPolicy.requiredIdentifier(request.productId, "productId")
        requireApiInput(request.quantity in 1..99) { "quantity must be between 1 and 99." }
        val bargainingThreadId = request.bargainingThreadId?.let { ApiInputPolicy.requiredIdentifier(it, "bargainingThreadId") }
        val preparationNote = normalizeFoodPreparationNote(request.preparationNote)
        val selections = request.selections.orEmpty().validatedCustomizationSelections().sortedBy { it.groupId }
            .map { it.copy(optionIds = it.optionIds.toSortedSet()) }
        require(users.lockCheckoutOwner(userId)?.active == true) { "Customer account is unavailable." }
        val product = requireNotNull(products.lockForCustomization(productId)) { "Product is unavailable." }
        product.requirePreparationNotesAllowed(preparationNote)
        val price = platformCommerce.quoteCustomizations(productId, QuoteProductCustomizationsRequest(selections))
        bargainingThreadId?.let { bargaining.acceptedPrice(userId, product, it) }
        require(price.unitPriceCfa.toLong() * request.quantity <= Int.MAX_VALUE) { "Cart line total is too large." }
        val json = cartSelectionsMapper.writeValueAsString(selections)
        val configurationIdentity = when {
            preparationNote != null -> cartSelectionsMapper.writeValueAsString(listOf(selections, bargainingThreadId, preparationNote))
            bargainingThreadId != null -> cartSelectionsMapper.writeValueAsString(listOf(selections, bargainingThreadId))
            else -> json
        }
        val configurationKey = if (selections.isEmpty() && bargainingThreadId == null && preparationNote == null) "" else
            MessageDigest.getInstance("SHA-256").digest(configurationIdentity.toByteArray()).toHexString()

        val existing = cartItems.findByUserIdAndProductIdAndConfigurationKey(userId, productId, configurationKey)
        if (existing != null) {
            existing.quantity = request.quantity
            existing.bargainingThreadId = bargainingThreadId
            existing.savedForLater = false
            existing.updatedAt = Instant.now()
        } else {
            // The account row lock serializes new lines, including different configurations of one product.
            requireApiInput(cartItems.countByUserId(userId) < MaxCartLines) {
                "Your basket and saved items are full. Remove an item to add another."
            }
            cartItems.save(CustomerCartItemRecord(
                id = UUID.randomUUID().toString(),
                userId = userId,
                productId = productId,
                quantity = request.quantity,
                configurationKey = configurationKey,
                selectionsJson = json,
                bargainingThreadId = bargainingThreadId,
                preparationNote = preparationNote,
            ))
        }
        return cart(userId)
    }

    /** Adjust only the persisted line; never recreate or merge another size/measurement/agreement. */
    @Transactional
    fun setCartItemQuantity(userId: String, itemId: String, quantity: Int): CommerceCartDto {
        require(users.lockCheckoutOwner(userId)?.active == true) { "Customer account is unavailable." }
        val safeItemId = ApiInputPolicy.requiredIdentifier(itemId, "itemId")
        require(quantity in 1..99) { "quantity must be between 1 and 99." }
        val item = requireNotNull(cartItems.findByIdAndUserId(safeItemId, userId)) { "Cart item is unavailable." }
        val product = requireNotNull(products.lockForCustomization(item.productId)) { "Product is unavailable." }
        product.requirePreparationNotesAllowed(item.preparationNote)
        val selections = cartSelectionsMapper.readTree(item.selectionsJson).map {
            FoodCustomizationSelection(it["groupId"].asText(), it["optionIds"].map { option -> option.asText() }.toSet())
        }
        val price = platformCommerce.quoteCustomizations(item.productId, QuoteProductCustomizationsRequest(selections), checkStoreAvailability = false)
        item.bargainingThreadId?.let { bargaining.acceptedPrice(userId, product, it) }
        require(price.unitPriceCfa.toLong() * quantity <= Int.MAX_VALUE) { "Cart line total is too large." }
        item.quantity = quantity
        item.updatedAt = Instant.now()
        return cart(userId)
    }

    @Transactional
    fun setCartItemsSavedForLater(userId: String, itemIds: List<String?>, savedForLater: Boolean): CommerceCartDto {
        requireApiInput(itemIds.size in 1..MaxCartLines) { "Select between 1 and $MaxCartLines cart items." }
        val safeItemIds = itemIds.map { ApiInputPolicy.requiredIdentifier(it.orEmpty(), "itemId") }.toSet()
        require(users.lockCheckoutOwner(userId)?.active == true) { "Customer account is unavailable." }
        val items = cartItems.findByUserIdAndIdIn(userId, safeItemIds)
        require(items.size == safeItemIds.size) { "Cart item is unavailable." }

        val now = Instant.now()
        for (item in items) {
            if (item.savedForLater != savedForLater) {
                item.savedForLater = savedForLater
                item.updatedAt = now
            }
        }
        return cart(userId)
    }

    @Transactional
    fun removeCartItem(userId: String, itemId: String): CommerceCartDto {
        require(users.lockCheckoutOwner(userId)?.active == true) { "Customer account is unavailable." }
        val safeItemId = ApiInputPolicy.requiredIdentifier(itemId, "itemId")
        cartItems.findByIdAndUserId(safeItemId, userId)?.let(cartItems::delete)
        return cart(userId)
    }

    @Transactional
    fun clearCart(userId: String): CommerceCartDto {
        require(users.lockCheckoutOwner(userId)?.active == true) { "Customer account is unavailable." }
        cartItems.deleteByUserIdAndSavedForLaterFalse(userId)
        return cart(userId)
    }

    @Transactional
    fun removeCheckedOutItems(userId: String, itemIds: Collection<String>) {
        require(users.lockCheckoutOwner(userId)?.active == true) { "Customer account is unavailable." }
        cartItems.deleteByUserIdAndIdInAndSavedForLaterFalse(userId, itemIds)
    }

    @Transactional
    fun createBargainingThread(userId: String, request: CreateBargainingThreadRequest): BargainingThreadDto =
        bargaining.create(userId, request)

    @Transactional(readOnly = true)
    fun bargainingThreads(userId: String): List<BargainingThreadDto> = bargaining.customerThreads(userId)

    @Transactional
    fun addCustomerBargainingOffer(userId: String, threadId: String, request: CreateBargainingOfferRequest): BargainingThreadDto =
        bargaining.customerOffer(userId, threadId, request)

}

private const val MAX_RELATED_PRODUCTS_LIMIT = 6

private val CatalogStorefrontOrder = compareBy<ProductRecord> { it.sortOrder }
    .thenByDescending { it.createdAt }
    .thenBy { it.id }

private fun featuredCatalogOrder(shops: Map<String, PublicCatalogShop>) =
    compareByDescending<ProductRecord> { product ->
        product.basePriceCfa?.let { it > 0 && (product.originalPriceCfa ?: 0) > it } == true
    }.thenByDescending { it.acceptsNewBargaining() }
        .thenBy { product ->
            shops[product.merchantId]?.storefront?.distanceKm?.takeIf { it.isFinite() && it >= 0 }
                ?: Double.POSITIVE_INFINITY
        }
        .then(CatalogStorefrontOrder)

@RestController
@RequestMapping("/api/catalog")
class CatalogController(private val commerce: CommerceService) {
    @GetMapping("/home")
    fun home(
        @RequestParam(required = false) category: String?,
        @RequestParam(required = false) subcategory: String?,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(required = false) limit: Int?,
        @RequestParam(required = false) offset: Int?,
        @RequestParam(defaultValue = "false") preview: Boolean,
    ): ResponseEntity<Any> = ok {
        requireApiInput(limit == null || limit in 1..MaxCatalogPageSize) { "limit must be between 1 and $MaxCatalogPageSize." }
        requireApiInput(offset == null || offset >= 0 && limit != null) { "offset must be non-negative and requires limit." }
        requireApiInput(merchantId == null || limit != null) { "merchantId requires limit." }
        requireApiInput(!preview || limit == null) { "preview cannot be combined with pagination." }
        val safeCategory = ApiInputPolicy.optionalIdentifier(category, "category")
        val safeSubcategory = ApiInputPolicy.optionalShortText(subcategory, "subcategory")
        when {
            preview -> commerce.homePreview(safeCategory, safeSubcategory)
            limit != null -> commerce.homePage(
                safeCategory,
                safeSubcategory,
                ApiInputPolicy.optionalIdentifier(merchantId, "merchantId"),
                limit,
                offset ?: 0,
            )
            else -> commerce.home(safeCategory, safeSubcategory)
        }
    }

    @GetMapping("/categories")
    fun categories(): ResponseEntity<Any> = ok { commerce.home().categories }

    @GetMapping("/merchants")
    fun merchants(
        @RequestParam(required = false) category: String?,
        @RequestParam(required = false) subcategory: String?,
        @RequestParam(required = false) area: String?,
        @RequestParam(required = false) sort: String?,
    ): ResponseEntity<Any> = ok {
        commerce.listMerchants(
            ApiInputPolicy.optionalIdentifier(category, "category"),
            ApiInputPolicy.optionalShortText(subcategory, "subcategory"),
            ApiInputPolicy.optionalShortText(area, "area"),
            ApiInputPolicy.optionalShortText(sort, "sort"),
        )
    }

    @GetMapping("/products")
    fun products(
        authentication: Authentication?,
        @RequestParam(required = false) category: String?,
        @RequestParam(required = false) subcategory: String?,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(defaultValue = "false") includeArchived: Boolean,
        @RequestParam(required = false) productId: String?,
    ): ResponseEntity<Any> {
        if (productId != null) return adminCatalogAccess(authentication) {
            commerce.listProducts(
                ApiInputPolicy.optionalIdentifier(category, "category"),
                ApiInputPolicy.optionalShortText(subcategory, "subcategory"),
                ApiInputPolicy.optionalIdentifier(merchantId, "merchantId"),
                includeArchived,
                productId,
            )
        }
        return ok {
            val scope = ApiInputPolicy.optionalIdentifier(merchantId, "merchantId")
            val canReadInactive = authentication != null && authentication.isLoggedIn() && (
                authentication.hasAnyRole(RoleGroups.AdminOnly) ||
                    (scope != null && authentication.hasAnyRole(merchantCatalogRoles) && scope in authentication.merchantScopeIds())
            )
            commerce.listProducts(
                ApiInputPolicy.optionalIdentifier(category, "category"),
                ApiInputPolicy.optionalShortText(subcategory, "subcategory"),
                scope,
                includeArchived && canReadInactive,
            )
        }
    }

    @GetMapping("/merchants/{merchantId}")
    fun storefront(@PathVariable merchantId: String): ResponseEntity<MerchantStorefrontDto> =
        commerce.publicStorefront(merchantId)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()

    @GetMapping("/products/{productId}")
    fun product(@PathVariable productId: String): ResponseEntity<CatalogProductDto> =
        commerce.publicProduct(productId)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()

    @GetMapping("/products/{productId}/image", produces = [MediaType.IMAGE_JPEG_VALUE])
    fun productImage(@PathVariable productId: String): ResponseEntity<ByteArray> =
        catalogImageResponse(commerce.cameraPhoto(productId))

    @GetMapping("/products/{productId}/gallery/{imageId}/image", produces = [MediaType.IMAGE_JPEG_VALUE])
    fun galleryImage(@PathVariable productId: String, @PathVariable imageId: String): ResponseEntity<ByteArray> =
        catalogImageResponse(commerce.publicGalleryCameraPhoto(productId, imageId))

    @GetMapping("/products/{productId}/related")
    fun relatedProducts(
        @PathVariable productId: String,
        @RequestParam(defaultValue = "6") limit: Int,
    ): ResponseEntity<Any> = ok { commerce.relatedProducts(productId, limit) }

    @PostMapping("/products")
    fun createProduct(authentication: Authentication?, @RequestBody request: ManageCatalogProductRequest): ResponseEntity<Any> =
        adminCatalogAccess(authentication) { commerce.createProduct(request) }

    @PatchMapping("/products/{productId}")
    fun updateProduct(authentication: Authentication?, @PathVariable productId: String, @RequestBody request: PatchCatalogProductRequest): ResponseEntity<Any> =
        adminCatalogAccess(authentication) { commerce.updateProduct(productId, request) }

    @PostMapping("/products/{productId}/archive")
    fun archiveProduct(authentication: Authentication?, @PathVariable productId: String): ResponseEntity<Any> =
        adminCatalogAccess(authentication) { commerce.archiveProduct(productId) }
}

internal class MerchantCatalogCreateConflict : RuntimeException()

internal class MerchantCatalogStaleProduct : RuntimeException()

private val catalogCreateFingerprintMapper = ObjectMapper()

private fun merchantCatalogCreateFingerprint(values: List<Any?>): String =
    MessageDigest.getInstance("SHA-256").digest(catalogCreateFingerprintMapper.writeValueAsBytes(values)).toHexString()

@RestController
@RequestMapping("/api/merchant/catalog")
class MerchantCatalogController(private val commerce: CommerceService, private val platformCommerce: PlatformCommerceService) {
    @GetMapping("/readiness")
    fun readiness(authentication: Authentication?, @RequestParam merchantId: String): ResponseEntity<FirstShopReadinessDto> =
        scopedMerchantCatalogResponse(authentication, merchantId) {
            commerce.firstShopReadiness(requireNotNull(authentication).name, it)
                ?.let { readiness -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(readiness) }
                ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
        }

    @GetMapping("/products")
    fun products(authentication: Authentication?, @RequestParam merchantId: String): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, merchantId) { commerce.listMerchantProducts(it) }

    @GetMapping("/products/{productId}/image")
    fun productImage(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam merchantId: String,
    ): ResponseEntity<ByteArray> = scopedMerchantCatalogResponse(authentication, merchantId) {
        catalogImageResponse(commerce.merchantCatalogPhoto(it, productId))
    }

    @GetMapping("/products/{productId}/gallery")
    fun gallery(authentication: Authentication?, @PathVariable productId: String, @RequestParam merchantId: String): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, merchantId) { commerce.merchantGallery(it, productId) }

    @GetMapping("/products/{productId}/gallery/{imageId}/image")
    fun galleryImage(
        authentication: Authentication?,
        @PathVariable productId: String,
        @PathVariable imageId: String,
        @RequestParam merchantId: String,
    ): ResponseEntity<ByteArray> = scopedMerchantCatalogResponse(authentication, merchantId) {
        catalogImageResponse(commerce.merchantGalleryCameraPhoto(it, productId, imageId))
    }

    @PutMapping("/products/{productId}/gallery")
    fun saveGallery(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam merchantId: String,
        @RequestBody request: SaveCatalogGalleryRequest,
    ): ResponseEntity<Any> = merchantCatalogAccess(authentication, merchantId) { commerce.saveMerchantGallery(it, productId, request) }

    @PostMapping("/products")
    fun createProduct(authentication: Authentication?, @RequestBody request: ManageCatalogProductRequest): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, request.merchantId) { merchantId ->
            commerce.createMerchantProduct(merchantId, request)
        }

    @PatchMapping("/products/{productId}")
    fun updateProduct(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestBody request: PatchCatalogProductRequest,
        @RequestParam(required = false) merchantId: String?,
    ): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, merchantId) { merchantId ->
            commerce.updateMerchantProduct(merchantId, productId, request)
        }

    @PutMapping("/products/{productId}/availability")
    fun updateAvailability(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam(required = false) merchantId: String?,
        @RequestBody request: MerchantProductAvailabilityRequest,
    ): ResponseEntity<Any> = merchantCatalogAccess(authentication, merchantId) {
        commerce.updateMerchantProductAvailability(it, productId, request)
    }

    @PostMapping("/products/{productId}/deactivate")
    fun deactivateProduct(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(required = false) expectedRevision: Long?,
    ): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, merchantId) { merchantId ->
            commerce.deactivateMerchantProduct(merchantId, productId, expectedRevision)
        }

    @PostMapping("/products/{productId}/activate")
    fun activateProduct(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(required = false) expectedRevision: Long?,
    ): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, merchantId) { merchantId ->
            commerce.activateMerchantProduct(merchantId, productId, expectedRevision)
        }

    @PutMapping("/products/{productId}/customizations")
    fun replaceCustomizations(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam merchantId: String,
        @RequestBody request: ReplaceProductCustomizationsRequest,
    ): ResponseEntity<Any> = scopedMerchantCatalogResponse(authentication, merchantId) {
        val saved = platformCommerce.replaceMerchantCustomizations(productId, request, it)
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Catalog-Revision", saved.revision.toString()).body(saved.groups)
    }

    @PostMapping("/products/{productId}/photos/camera", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun uploadCameraPhoto(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam merchantId: String,
        @RequestParam file: MultipartFile,
        @RequestParam capturedAt: Instant,
        @RequestParam deviceId: String,
        @RequestParam(required = false) expectedRevision: Long?,
    ): ResponseEntity<Any> = merchantCatalogAccess(authentication, merchantId) {
        commerce.uploadMerchantCameraPhoto(it, productId, file, capturedAt, deviceId, expectedRevision)
    }

    @PostMapping("/products/{productId}/gallery/photos/camera", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun appendGalleryCameraPhoto(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestParam merchantId: String,
        @RequestParam file: MultipartFile,
        @RequestParam capturedAt: Instant,
        @RequestParam deviceId: String,
        @RequestParam expectedRevision: Long,
    ): ResponseEntity<Any> = merchantCatalogAccess(authentication, merchantId) {
        commerce.appendMerchantGalleryCameraPhoto(it, productId, file, capturedAt, deviceId, expectedRevision)
    }

    @PostMapping("/products/{productId}/photos")
    fun prepareProductPhoto(
        authentication: Authentication?,
        @PathVariable productId: String,
        @RequestBody request: MerchantProductPhotoRequest,
    ): ResponseEntity<Any> =
        merchantCatalogAccess(authentication, request.merchantId) { merchantId ->
            commerce.prepareMerchantProductPhoto(merchantId, productId, request)
        }
}

@RestController
@RequestMapping("/api/cart")
class CommerceCartController(private val commerce: CommerceService) {
    @GetMapping
    fun cart(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        authenticated(userId) { commerce.cart(it) }

    @PutMapping("/items")
    fun putItem(@AuthenticationPrincipal userId: String?, @RequestBody request: UpsertCartItemRequest): ResponseEntity<Any> =
        authenticated(userId) { commerce.putCartItem(it, request) }

    data class QuantityRequest(val quantity: Int)

    @PutMapping("/items/{itemId}/quantity")
    fun setQuantity(@AuthenticationPrincipal userId: String?, @PathVariable itemId: String,
        @RequestBody request: QuantityRequest): ResponseEntity<Any> =
        authenticated(userId) { commerce.setCartItemQuantity(it, itemId, request.quantity) }

    data class SavedForLaterRequest(val savedForLater: Boolean?)

    @PutMapping("/items/{itemId}/saved-for-later")
    fun setSavedForLater(@AuthenticationPrincipal userId: String?, @PathVariable itemId: String,
        @RequestBody request: SavedForLaterRequest): ResponseEntity<Any> =
        authenticated(userId) {
            commerce.setCartItemsSavedForLater(it, listOf(itemId),
                requireNotNull(request.savedForLater) { "savedForLater is required." })
        }

    data class CartItemsSavedForLaterRequest(val itemIds: List<String?>?, val savedForLater: Boolean?)

    @PutMapping("/items/saved-for-later")
    fun setItemsSavedForLater(@AuthenticationPrincipal userId: String?, @RequestBody request: CartItemsSavedForLaterRequest): ResponseEntity<Any> =
        authenticated(userId) {
            commerce.setCartItemsSavedForLater(it,
                requireNotNull(request.itemIds) { "itemIds is required." },
                requireNotNull(request.savedForLater) { "savedForLater is required." })
        }

    @DeleteMapping("/items/{itemId}")
    fun removeItem(@AuthenticationPrincipal userId: String?, @PathVariable itemId: String): ResponseEntity<Any> =
        authenticated(userId) { commerce.removeCartItem(it, itemId) }

    @DeleteMapping
    fun clear(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        authenticated(userId) { commerce.clearCart(it) }
}

@RestController
@RequestMapping("/api/bargaining")
class BargainingController(private val bargaining: PersistedBargainingService) {
    @GetMapping("/threads")
    fun threads(authentication: Authentication?, @RequestParam(required = false) merchantId: String?): ResponseEntity<Any> =
        if (!authentication.isLoggedIn()) ResponseEntity.status(401).build()
        else ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(bargaining.list(requireNotNull(authentication), merchantId))

    @GetMapping("/threads/{threadId}")
    fun thread(authentication: Authentication?, @PathVariable threadId: String): ResponseEntity<Any> =
        if (!authentication.isLoggedIn()) ResponseEntity.status(401).build()
        else ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(bargaining.get(requireNotNull(authentication), threadId))

    @PostMapping("/threads")
    fun createThread(authentication: Authentication?, @RequestBody request: CreateBargainingThreadRequest): ResponseEntity<Any> =
        if (!authentication.isLoggedIn()) ResponseEntity.status(401).build()
        else if (!requireNotNull(authentication).hasAnyRole(setOf(RoleCode.CUSTOMER))) ResponseEntity.status(403).build()
        else ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(bargaining.create(authentication.name, request))

    @PostMapping("/threads/{threadId}/offers")
    fun addOffer(authentication: Authentication?, @PathVariable threadId: String,
        @RequestBody request: CreateBargainingOfferRequest): ResponseEntity<Any> =
        if (!authentication.isLoggedIn()) ResponseEntity.status(401).build()
        else ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(bargaining.act(requireNotNull(authentication), threadId, request))
}

private val merchantCatalogRoles = setOf(RoleCode.MERCHANT_OWNER, RoleCode.MERCHANT_STAFF)

private fun adminCatalogAccess(authentication: Authentication?, block: () -> Any): ResponseEntity<Any> =
    if (!authentication.isLoggedIn()) ResponseEntity.status(401).build()
    else if (authentication?.hasAnyRole(RoleGroups.AdminOnly) != true) ResponseEntity.status(403).build()
    else ok(block)

private fun merchantCatalogAccess(
    authentication: Authentication?,
    requestedMerchantId: String?,
    block: (String) -> Any,
): ResponseEntity<Any> = scopedMerchantCatalogResponse(authentication, requestedMerchantId) {
    ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(block(it))
}

private fun <T : Any> scopedMerchantCatalogResponse(
    authentication: Authentication?,
    requestedMerchantId: String?,
    block: (String) -> ResponseEntity<T>,
): ResponseEntity<T> {
    if (authentication == null || !authentication.isAuthenticated || authentication is AnonymousAuthenticationToken) {
        return ResponseEntity.status(401).build()
    }
    if (!authentication.hasAnyRole(merchantCatalogRoles)) {
        return ResponseEntity.status(403).build()
    }
    val scopes = authentication.merchantScopeIds()
    val merchantId = requestedMerchantId?.let { ApiInputPolicy.requiredIdentifier(it, "merchantId") }
        ?: scopes.singleOrNull()
    if (merchantId == null || merchantId !in scopes) {
        return ResponseEntity.status(403).build()
    }
    return block(merchantId)
}

private fun catalogImageResponse(jpeg: ByteArray?): ResponseEntity<ByteArray> =
    if (jpeg == null) ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build()
    else ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .header("X-Content-Type-Options", "nosniff").contentType(MediaType.IMAGE_JPEG).body(jpeg)

private fun ok(block: () -> Any): ResponseEntity<Any> = ResponseEntity.ok(block())

internal fun authenticated(userId: String?, block: (String) -> Any): ResponseEntity<Any> {
    if (userId == null) return ResponseEntity.status(401).build()
    return ok { block(userId) }
}

private fun Authentication?.isLoggedIn(): Boolean =
    this != null && isAuthenticated && this !is AnonymousAuthenticationToken

private fun CatalogCategoryRecord.toDto(): CatalogCategoryDto =
    CatalogCategoryDto(key, title, supportLabel, accentHex)

private fun MerchantStorefrontRecord.toStorefrontDto(merchantRecord: MerchantRecord, storeProducts: List<CatalogProductDto>): MerchantStorefrontDto =
    MerchantStorefrontDto(
        id = merchantId,
        name = merchantRecord.name,
        status = merchantRecord.status,
        area = area,
        kind = kind,
        distanceKm = distanceKm,
        eta = eta,
        photoStatus = photoStatus,
        openStatus = openStatus,
        rating = rating,
        consolidation = consolidation,
        products = storeProducts,
        description = description,
        contactEmail = contactEmail,
        contactPhone = contactPhone,
        logoUrl = logoAssetId?.let { merchantStorefrontImageUrl(merchantId, "logo", it) },
        coverUrl = coverAssetId?.let { merchantStorefrontImageUrl(merchantId, "cover", it) },
    )

private fun MerchantRecord.toMerchantStorefrontDto(storeProducts: List<CatalogProductDto>, effectiveOpenStatus: String?): MerchantStorefrontDto =
    MerchantStorefrontDto(
        id = id, name = name, status = status,
        area = null, kind = null, distanceKm = null, eta = null, photoStatus = null,
        openStatus = effectiveOpenStatus, rating = null, consolidation = null, products = storeProducts,
    )

private fun PatchCatalogProductRequest.alreadyAppliedAvailability(product: ProductRecord): Boolean =
    (status != null || outOfStock != null) && (status == null || status == product.status) &&
        (outOfStock == null || outOfStock == product.outOfStock) && clearFields.isNullOrEmpty() &&
        copy(status = null, outOfStock = null, expectedRevision = null, clearFields = null) == PatchCatalogProductRequest()

private fun ProductRecord.merchantAvailability(): CatalogProductAvailability? = when (status) {
    CatalogProductStatus.ACTIVE -> if (outOfStock) CatalogProductAvailability.OUT_OF_STOCK else CatalogProductAvailability.IN_STOCK
    CatalogProductStatus.INACTIVE -> CatalogProductAvailability.PAUSED.takeIf { merchantPaused }
    CatalogProductStatus.ARCHIVED -> CatalogProductAvailability.ARCHIVED
}

private fun ProductRecord.hasPurchasablePrice(): Boolean = basePriceCfa?.let { it > 0 } == true

private fun List<ProductCustomizationGroupDto>.hasUnavailableRequiredChoices(): Boolean =
    any { it.active && it.options.count { option -> option.active } < it.minChoices }

private fun CatalogProductDto.canSell(): Boolean =
    !outOfStock && priceCfa?.let { it > 0 } == true && !customizations.hasUnavailableRequiredChoices()

internal const val MAX_FOOD_PREPARATION_NOTE_LENGTH = 240

private fun normalizeFoodPreparationNote(raw: String?): String? {
    require(raw?.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } != false) {
        "preparationNote must be on one line and cannot contain control characters."
    }
    return ApiInputPolicy.optionalShortText(raw, "preparationNote", MAX_FOOD_PREPARATION_NOTE_LENGTH)
}

private fun ProductRecord.preparationNotesAllowed(): Boolean = "food".equals(category, ignoreCase = true)

private fun ProductRecord.requirePreparationNotesAllowed(note: String?) {
    require(note == null || preparationNotesAllowed()) { "This item does not accept a preparation note." }
}

private fun ProductRecord.toCatalogDto(showConfiguredBargaining: Boolean = true): CatalogProductDto =
    CatalogProductDto(
        id = id,
        merchantId = merchantId,
        name = name,
        kind = kind,
        status = status,
        category = category,
        subcategory = subcategory,
        detail = detail,
        priceCfa = basePriceCfa,
        optionHint = optionHint?.takeUnless { !showConfiguredBargaining && it.contains("historical minimum", ignoreCase = true) },
        originalPriceCfa = originalPriceCfa,
        hasDiscount = originalPriceCfa?.let { original -> basePriceCfa?.let { original > it } } ?: false,
        bargainingEnabled = if (showConfiguredBargaining) bargainingEnabled else acceptsNewBargaining(),
        bargainFloorCfa = bargainFloorCfa.takeIf { showConfiguredBargaining },
        cameraVerified = cameraVerified,
        capturedAtLabel = capturedAtLabel,
        photoRequired = photoRequired,
        imageUrl = imageUrl,
        unitDeliveryWeightGrams = unitDeliveryWeightGrams,
        bulky = bulky,
        revision = version.takeIf { showConfiguredBargaining },
        preparationNotesAllowed = preparationNotesAllowed(),
        outOfStock = outOfStock,
        packageVolumeMl = packageVolumeMl,
        productLibraryItemId = productLibraryItemId,
    )

private fun ProductLibraryItemDto.offerTitle(): String {
    val title = listOfNotNull(
        brand?.takeUnless { name.contains(it, ignoreCase = true) },
        name,
        variant?.takeUnless { name.contains(it, ignoreCase = true) },
    ).joinToString(" ")
    val summary = packSummary?.takeIf(String::isNotBlank) ?: return title.take(180)
    if (title.contains(summary, ignoreCase = true)) return title.take(180)
    return "${title.take((177 - summary.length).coerceAtLeast(1)).trimEnd()} · $summary".take(180)
}

private fun CatalogPromotionRecord.toDto(): CatalogPromotionDto =
    CatalogPromotionDto(id, headline, title, subtitle, productId)

private fun BargainingThreadRecord.toDto(offers: List<BargainingOfferRecord>): BargainingThreadDto =
    BargainingThreadDto(
        id = id,
        customerId = customerId,
        merchantId = merchantId,
        productId = productId,
        status = status,
        lastOfferCfa = lastOfferCfa,
        acceptedPriceCfa = acceptedPriceCfa,
        openedAt = openedAt,
        offers = offers.map { it.toDto() },
    )

private fun BargainingOfferRecord.toDto(): BargainingOfferDto =
    BargainingOfferDto(id, actorUserId, actorType, offerType, amountCfa, message, createdAt)
