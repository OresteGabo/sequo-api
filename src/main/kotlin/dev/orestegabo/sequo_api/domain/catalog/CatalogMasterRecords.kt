package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.ForeignKey
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.time.LocalDate
import org.hibernate.annotations.ColumnDefault

enum class CatalogProductStatus {
    ACTIVE,
    INACTIVE,
    ARCHIVED,
}

enum class CatalogProductAvailability { IN_STOCK, OUT_OF_STOCK, PAUSED, ARCHIVED }

enum class CatalogProductPauseReason { SHOP_PAUSE, LOGISTICS, SUPPLIER_DELAY, SEASONAL, OTHER }

@Entity
@Table(name = "products")
class ProductRecord(
    @Id
    @Column(name = "id", nullable = false)
    val id: String,

    @Column(name = "merchant_id")
    val merchantId: String? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "merchant_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_products_merchant"))
    val merchant: MerchantRecord? = null,

    @Column(name = "name", nullable = false)
    var name: String,

    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, length = 64)
    var kind: CatalogProductKind = CatalogProductKind.SellerSpecific,

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 64)
    var status: CatalogProductStatus = CatalogProductStatus.ACTIVE,

    @Column(name = "category", length = 128)
    var category: String? = null,

    @Column(name = "subcategory", length = 128)
    var subcategory: String? = null,

    @Column(name = "detail", length = 500)
    var detail: String? = null,

    @Column(name = "base_price_cfa")
    var basePriceCfa: Int? = null,

    @Column(name = "option_hint", length = 240)
    var optionHint: String? = null,

    @Column(name = "original_price_cfa")
    var originalPriceCfa: Int? = null,

    @Column(name = "bargaining_enabled", nullable = false)
    var bargainingEnabled: Boolean = false,

    @Column(name = "bargain_floor_cfa")
    var bargainFloorCfa: Int? = null,

    @Column(name = "photo_required", nullable = false)
    val photoRequired: Boolean = false,

    @Column(name = "image_url", length = 500)
    var imageUrl: String? = null,

    @Column(name = "camera_verified", nullable = false)
    var cameraVerified: Boolean = false,

    @Column(name = "captured_at_label", length = 120)
    var capturedAtLabel: String? = null,

    @Column(name = "sort_order", nullable = false)
    var sortOrder: Int = 0,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = createdAt,

    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0,

    @Column(name = "product_reference_id", length = 128)
    var productReferenceId: String? = null,

    @Column(name = "unit_delivery_weight_grams")
    var unitDeliveryWeightGrams: Int? = null,

    @Column(name = "bulky", nullable = false)
    var bulky: Boolean = false,

    @Column(name = "merchant_create_fingerprint", updatable = false, length = 64)
    val merchantCreateFingerprint: String? = null,

    @Column(name = "gallery_selection", columnDefinition = "text")
    var gallerySelection: String? = null,

    @Column(name = "out_of_stock", nullable = false)
    var outOfStock: Boolean = false,

    @Column(name = "package_volume_ml")
    var packageVolumeMl: Int? = null,

    @Column(name = "product_library_item_id", length = 36)
    var productLibraryItemId: String? = null,

    @Column(name = "reviewed_product_library_link_id", length = 64)
    var reviewedProductLibraryLinkId: String? = null,

    @Column(name = "estimated_restock_date")
    var estimatedRestockDate: LocalDate? = null,

    @Column(name = "merchant_paused", nullable = false)
    @ColumnDefault("false")
    var merchantPaused: Boolean = false,

    @Enumerated(EnumType.STRING)
    @Column(name = "pause_reason", length = 32)
    var pauseReason: CatalogProductPauseReason? = null,
)

internal val ProductRecord.usesLibraryManagedListing: Boolean
    get() = productLibraryItemId != null && reviewedProductLibraryLinkId == null

@Entity
@Table(name = "catalog_images")
class CatalogImageRecord(
    @Id
    @Column(name = "id", nullable = false)
    val id: String,

    @Column(name = "product_id", nullable = false)
    val productId: String,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_catalog_images_product"))
    val product: ProductRecord? = null,

    @Column(name = "storage_key", nullable = false)
    var storageKey: String,

    @Column(name = "public_url", nullable = false)
    var publicUrl: String,

    // Catalog imports use the original source codes from migration V28.
    @Column(name = "source", nullable = false, length = 64)
    var source: String,

    @Enumerated(EnumType.STRING)
    @Column(name = "moderation_status", nullable = false, length = 64)
    var moderationStatus: ProductMediaModerationStatus = ProductMediaModerationStatus.NeedsReview,

    @Column(name = "created_at", nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = createdAt,

    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0,
)
