package dev.orestegabo.sequo_api.domain.platform

import dev.orestegabo.sequo_api.domain.notification.AdminOperationsArea.COOPERATIVES
import dev.orestegabo.sequo_api.domain.notification.AdminWorkspaceDataChanged
import org.springframework.context.ApplicationEventPublisher
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CatalogPublication
import dev.orestegabo.sequo_api.domain.commerce.CatalogRevisionDeserializer
import dev.orestegabo.sequo_api.domain.commerce.CatalogWholeNumberDeserializer
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantCatalogStaleProduct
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
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import jakarta.persistence.Version
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.core.Authentication
import tools.jackson.databind.annotation.JsonDeserialize
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.catalog.CatalogGallery
import dev.orestegabo.sequo_api.domain.catalog.CatalogGalleryView
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.CatalogPurchaseUnavailable
import dev.orestegabo.sequo_api.domain.catalog.CatalogUnavailabilityCode
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationGroup
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationGroupType
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationMenu
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationOption
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationResult
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationSelection
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationService
import dev.orestegabo.sequo_api.domain.catalog.MAX_CUSTOMIZATION_GROUPS
import dev.orestegabo.sequo_api.domain.catalog.MAX_CUSTOMIZATION_OPTIONS_PER_GROUP
import dev.orestegabo.sequo_api.domain.catalog.effectiveDeliveryWeightGrams
import dev.orestegabo.sequo_api.domain.catalog.reviewedLibraryOptionConflicts
import dev.orestegabo.sequo_api.domain.catalog.usesLibraryManagedListing
import dev.orestegabo.sequo_api.domain.catalog.validateSellingMeasure
import dev.orestegabo.sequo_api.domain.catalog.validatedCustomizationSelections
import dev.orestegabo.sequo_api.domain.referral.customerSignupReferralId
import dev.orestegabo.sequo_api.domain.delivery.DeliveryModeChoice
import dev.orestegabo.sequo_api.domain.delivery.DeliveryOptionsService
import dev.orestegabo.sequo_api.domain.delivery.requiresExpressDelivery
import dev.orestegabo.sequo_api.domain.pricing.ScheduledDeliveryPricingService
import dev.orestegabo.sequo_api.domain.store.MerchantNotAcceptingOrders
import dev.orestegabo.sequo_api.domain.store.MerchantStoreService
import dev.orestegabo.sequo_api.domain.store.StoreOrderingAvailability
import org.springframework.transaction.annotation.Isolation
import org.springframework.stereotype.Service
import dev.orestegabo.sequo_api.domain.payment.PaymentConfigurationStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentConfigurationIssue
import dev.orestegabo.sequo_api.domain.payment.PaymentIntegrationStatus
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.security.SecureRandom
import java.text.Normalizer
import java.time.Instant
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class CustomerAddressKind { HOME, WORK, RELAY, OTHER }
enum class CustomerSubscriptionStatus { ACTIVE, PAUSED, CANCELLED, EXPIRED }
enum class ReferralCreditStatus { RESERVED, AVAILABLE, APPLIED, EXPIRED, CANCELLED }
enum class PaymentProviderReadiness { PLANNED, SANDBOX_READY, LIVE_READY, DISABLED }
enum class CooperativeApprovalStatus { DRAFT, PENDING_REVIEW, APPROVED, REJECTED, SUSPENDED }
enum class CooperativeMemberRole { OWNER, MEMBER }

@Entity
@Table(name = "customer_profiles")
class CustomerProfileRecord(
    @Id @Column(name = "user_id", nullable = false) val userId: String,
    @Column(name = "display_name", nullable = false) var displayName: String,
    @Column(name = "phone_number", length = 64) var phoneNumber: String? = null,
    @Column(name = "receipt_email", length = 254) var receiptEmail: String? = null,
    @Column(name = "default_address_id") var defaultAddressId: String? = null,
    @Column(name = "marketing_opt_in", nullable = false) var marketingOptIn: Boolean = false,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
    @Version @Column(nullable = false) var version: Long = 0,
)

@Entity
@Table(name = "customer_addresses")
class CustomerAddressRecord(
    @Id val id: String,
    @Column(name = "user_id", nullable = false) val userId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 64) var kind: CustomerAddressKind,
    @Column(nullable = false, length = 180) var label: String,
    @Column(name = "recipient_name", nullable = false, length = 180) var recipientName: String,
    @Column(name = "phone_number", nullable = false, length = 64) var phoneNumber: String,
    @Column(nullable = false, length = 120) var city: String,
    @Column(length = 160) var area: String? = null,
    @Column(name = "street_hint", length = 240) var streetHint: String? = null,
    @Column(name = "latitude") var latitude: Double? = null,
    @Column(name = "longitude") var longitude: Double? = null,
    @Column(nullable = false) var active: Boolean = true,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
    @Version @Column(nullable = false) var version: Long = 0,
)

@Entity
@Table(name = "subscription_plans")
class SubscriptionPlanRecord(
    @Id val id: String,
    @Column(nullable = false, length = 120) var name: String,
    @Column(name = "monthly_price_cfa", nullable = false) var monthlyPriceCfa: Int,
    @Column(name = "delivery_discount_percent", nullable = false) var deliveryDiscountPercent: Int,
    @Column(name = "monthly_discount_cap_cfa") var monthlyDiscountCapCfa: Int? = null,
    @Column(name = "loyalty_months_threshold", nullable = false) var loyaltyMonthsThreshold: Int = 0,
    @Column(name = "loyalty_discount_percent", nullable = false) var loyaltyDiscountPercent: Int = 0,
    @Column(nullable = false) var active: Boolean = true,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "approval_reference") var approvalReference: String? = null,
)

@Entity
@Table(name = "customer_subscriptions")
class CustomerSubscriptionRecord(
    @Id val id: String,
    @Column(name = "user_id", nullable = false) val userId: String,
    @Column(name = "plan_id", nullable = false) val planId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "plan_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_subscriptions_plan"))
    val plan: SubscriptionPlanRecord? = null,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 64) var status: CustomerSubscriptionStatus,
    @Column(name = "started_at", nullable = false) val startedAt: Instant = Instant.now(),
    @Column(name = "current_period_ends_at", nullable = false) var currentPeriodEndsAt: Instant,
    @Column(name = "cancel_at_period_end", nullable = false) var cancelAtPeriodEnd: Boolean = false,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
    @Version @Column(nullable = false) var version: Long = 0,
    @Column(name = "current_period_starts_at") var currentPeriodStartsAt: Instant? = null,
    @Column(name = "activation_reference") var activationReference: String? = null,
    @Column(name = "loyalty_tenure_verified", nullable = false) var loyaltyTenureVerified: Boolean = false,
)

@Entity
@Table(name = "referral_delivery_credits")
class ReferralDeliveryCreditRecord(
    @Id val id: String,
    @Column(name = "referrer_user_id", nullable = false) val referrerUserId: String,
    @Column(name = "referred_user_id", nullable = false) val referredUserId: String,
    @Column(name = "credit_cfa", nullable = false) val creditCfa: Int,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 64) var status: ReferralCreditStatus,
    @Column(name = "source_code", length = 64) val sourceCode: String? = null,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "expires_at") val expiresAt: Instant? = null,
    @Column(name = "remaining_cfa", nullable = false) var remainingCfa: Int = creditCfa,
    @Column(name = "approval_reference") var approvalReference: String? = null,
    @Column(name = "qualifying_order_id") var qualifyingOrderId: String? = null,
)

@Entity
@Table(name = "payment_provider_configurations")
class PaymentProviderConfigurationRecord(
    @Id @Column(name = "provider_id") val providerId: String,
    @Column(name = "display_name", nullable = false, length = 120) var displayName: String,
    @Column(name = "country_code", nullable = false, length = 8) var countryCode: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 64) var readiness: PaymentProviderReadiness,
    @Column(name = "customer_checkout_enabled", nullable = false) var customerCheckoutEnabled: Boolean = false,
    @Column(name = "refund_enabled", nullable = false) var refundEnabled: Boolean = false,
    @Column(name = "courier_payout_enabled", nullable = false) var courierPayoutEnabled: Boolean = false,
    @Column(length = 500) var notes: String? = null,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now(),
    @Version @Column(nullable = false) var version: Long = 0,
)

@Entity
@Table(name = "product_customization_groups")
class ProductCustomizationGroupRecord(
    @Id val id: String,
    @Column(name = "product_id", nullable = false) val productId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_product_customization_groups_product"))
    val product: ProductRecord? = null,
    @Column(nullable = false, length = 120) var name: String,
    @Column(name = "min_choices", nullable = false) var minChoices: Int = 0,
    @Column(name = "max_choices", nullable = false) var maxChoices: Int = 1,
    @Column(name = "sort_order", nullable = false) var sortOrder: Int = 0,
    @Column(nullable = false) var active: Boolean = true,
    @Enumerated(EnumType.STRING) @Column(name = "option_type", nullable = false, length = 32)
    var type: ProductOptionType = ProductOptionType.PREPARATION,
    @Enumerated(EnumType.STRING) @Column(name = "measure_unit", length = 16)
    var unit: ProductMeasureUnit? = null,
)

@Entity
@Table(name = "product_customization_options")
class ProductCustomizationOptionRecord(
    @Id val id: String,
    @Column(name = "group_id", nullable = false) val groupId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "group_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_product_customization_options_group"))
    val group: ProductCustomizationGroupRecord? = null,
    @Column(nullable = false, length = 140) var name: String,
    @Column(name = "price_delta_cfa", nullable = false) var priceDeltaCfa: Int = 0,
    @Column(name = "sort_order", nullable = false) var sortOrder: Int = 0,
    @Column(nullable = false) var active: Boolean = true,
    @Column(name = "measure_amount", precision = 12, scale = 3) var measureAmount: java.math.BigDecimal? = null,
    @Column(name = "catalog_image_id", length = 255) var catalogImageId: String? = null,
)

@Entity
@Table(name = "merchant_cooperatives", uniqueConstraints = [
    UniqueConstraint(name = "ux_merchant_cooperatives_code", columnNames = ["code"]),
])
class MerchantCooperativeRecord(
    @Id val id: String,
    @Column(nullable = false, length = 120) var code: String,
    @Column(nullable = false, length = 180) var name: String,
    @Column(nullable = false, length = 120) var city: String,
    @Column(length = 160) var area: String? = null,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 64) var status: CooperativeApprovalStatus,
    @Column(name = "reviewed_by_user_id") var reviewedByUserId: String? = null,
    @Column(name = "reviewed_at") var reviewedAt: Instant? = null,
    @Column(name = "review_reason", columnDefinition = "text") var reviewReason: String? = null,
    @Column(name = "review_history_json", columnDefinition = "text") var reviewHistoryJson: String? = null,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
    @Version @Column(nullable = false) var version: Long = 0,
)

@Entity
@Table(name = "merchant_cooperative_members")
class MerchantCooperativeMemberRecord(
    @Id val id: String,
    @Column(name = "cooperative_id", nullable = false) val cooperativeId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cooperative_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_merchant_cooperative_members_cooperative"))
    val cooperative: MerchantCooperativeRecord? = null,
    @Column(name = "merchant_id", nullable = false) val merchantId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 64) var role: CooperativeMemberRole,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
)

interface CustomerProfileRepository : JpaRepository<CustomerProfileRecord, String> {
    fun findByUserId(userId: String): CustomerProfileRecord?
}

interface CustomerAddressRepository : JpaRepository<CustomerAddressRecord, String> {
    fun findByUserIdAndActiveTrueOrderByUpdatedAtDesc(userId: String): List<CustomerAddressRecord>
    fun findByIdAndUserId(id: String, userId: String): CustomerAddressRecord?
}

interface SubscriptionPlanRepository : JpaRepository<SubscriptionPlanRecord, String> {
    fun findByActiveTrueOrderByMonthlyPriceCfaAsc(): List<SubscriptionPlanRecord>
}

interface CustomerSubscriptionRepository : JpaRepository<CustomerSubscriptionRecord, String> {
    fun findTopByUserIdOrderByCreatedAtDesc(userId: String): CustomerSubscriptionRecord?
}

interface ReferralDeliveryCreditRepository : JpaRepository<ReferralDeliveryCreditRecord, String> {
    fun findByReferrerUserIdOrReferredUserIdOrderByCreatedAtDesc(referrerUserId: String, referredUserId: String): List<ReferralDeliveryCreditRecord>
    fun findFirstByReferrerUserIdAndReferredUserIdOrderByCreatedAtAsc(referrerUserId: String, referredUserId: String): ReferralDeliveryCreditRecord?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ReferralDeliveryCreditRecord c where c.referredUserId = :referredUserId and c.status not in :inactiveStatuses order by c.id")
    fun lockCurrentForReferredCustomer(
        referredUserId: String,
        inactiveStatuses: Collection<ReferralCreditStatus>,
    ): List<ReferralDeliveryCreditRecord>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ReferralDeliveryCreditRecord c where c.id = :id")
    fun lockForUpdate(id: String): ReferralDeliveryCreditRecord?
}

interface PaymentProviderConfigurationRepository : JpaRepository<PaymentProviderConfigurationRecord, String> {
    fun findAllByOrderByDisplayNameAsc(): List<PaymentProviderConfigurationRecord>
}

interface ProductCustomizationGroupRepository : JpaRepository<ProductCustomizationGroupRecord, String> {
    fun findByProductIdInOrderBySortOrderAscIdAsc(productIds: Collection<String>): List<ProductCustomizationGroupRecord>
    fun deleteByProductId(productId: String): Long
}

interface ProductCustomizationOptionRepository : JpaRepository<ProductCustomizationOptionRecord, String> {
    fun findByGroupIdInOrderBySortOrderAscIdAsc(groupIds: Collection<String>): List<ProductCustomizationOptionRecord>
    fun deleteByGroupIdIn(groupIds: Collection<String>): Long
}

interface MerchantCooperativeRepository : JpaRepository<MerchantCooperativeRecord, String> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select c from MerchantCooperativeRecord c where c.id = :id")
    fun lockForReview(id: String): MerchantCooperativeRecord?

    fun findAllByOrderByCreatedAtDesc(): List<MerchantCooperativeRecord>
}

interface MerchantCooperativeMemberRepository : JpaRepository<MerchantCooperativeMemberRecord, String> {
    fun findByCooperativeIdOrderByCreatedAtAsc(cooperativeId: String): List<MerchantCooperativeMemberRecord>
}

data class UpsertCustomerProfileRequest(
    val displayName: String,
    val phoneNumber: String? = null,
    val receiptEmail: String? = null,
    val defaultAddressId: String? = null,
    val marketingOptIn: Boolean = false,
)

data class UpsertCustomerAddressRequest(
    val kind: CustomerAddressKind = CustomerAddressKind.HOME,
    val label: String,
    val recipientName: String,
    val phoneNumber: String,
    val city: String,
    val area: String? = null,
    val streetHint: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
)

data class StartSubscriptionRequest(val planId: String)
data class CreateReferralCreditRequest(val referredUserId: String, val sourceCode: String? = null)
data class ProductCustomizationOptionRequest(
    val name: String,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val priceDeltaCfa: Int? = null,
    val sortOrder: Int? = null,
    val active: Boolean? = null,
    val id: String? = null,
    val measureAmount: String? = null,
)

data class ProductCustomizationGroupRequest(
    val name: String,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val minChoices: Int? = null,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val maxChoices: Int? = null,
    val sortOrder: Int? = null,
    val active: Boolean? = null,
    val options: List<ProductCustomizationOptionRequest> = emptyList(),
    val id: String? = null,
    val type: ProductOptionType? = null,
    val unit: ProductMeasureUnit? = null,
)

data class ReplaceProductCustomizationsRequest(
    val groups: List<ProductCustomizationGroupRequest>,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedRevision: Long? = null,
)

internal data class SavedProductCustomizations(val groups: List<ProductCustomizationGroupDto>, val revision: Long)
data class QuoteProductCustomizationsRequest(val selections: List<FoodCustomizationSelection> = emptyList())
data class ProductCustomizationQuote(val productId: String, val basePriceCfa: Int, val optionPriceCfa: Int, val unitPriceCfa: Int,
    val measurementAmount: String? = null, val measurementUnit: ProductMeasureUnit? = null)
data class CreateCooperativeRequest(
    val code: String? = null,
    val name: String,
    val city: String,
    val area: String? = null,
    val ownerMerchantId: String,
    val memberMerchantIds: List<String?>? = null,
    val idempotencyKey: String? = null,
)
data class AddCooperativeMemberRequest(
    val merchantId: String? = null,
    val role: CooperativeMemberRole? = null,
    val merchantIds: List<String?>? = null,
)
data class ReviewCooperativeRequest(val status: CooperativeApprovalStatus, val reason: String? = null)

data class CustomerProfileDto(
    val userId: String,
    val displayName: String,
    val phoneNumber: String?,
    val receiptEmail: String?,
    val defaultAddressId: String?,
    val marketingOptIn: Boolean,
)
data class CustomerAddressDto(
    val id: String,
    val kind: CustomerAddressKind,
    val label: String,
    val recipientName: String,
    val phoneNumber: String,
    val city: String,
    val area: String?,
    val streetHint: String?,
    val latitude: Double?,
    val longitude: Double?,
)
data class SubscriptionPlanDto(
    val id: String,
    val name: String,
    val monthlyPriceCfa: Int,
    val deliveryDiscountPercent: Int,
    val monthlyDiscountCapCfa: Int?,
    val loyaltyMonthsThreshold: Int,
    val loyaltyDiscountPercent: Int,
)
data class CustomerSubscriptionDto(
    val id: String,
    val userId: String,
    val planId: String,
    val status: CustomerSubscriptionStatus,
    val startedAt: Instant,
    val currentPeriodEndsAt: Instant,
    val cancelAtPeriodEnd: Boolean,
)
data class ReferralCreditDto(
    val id: String,
    val referrerUserId: String,
    val referredUserId: String,
    val creditCfa: Int,
    val status: ReferralCreditStatus,
    val sourceCode: String?,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val remainingCfa: Int? = creditCfa,
)
data class PaymentProviderConfigurationDto(
    val providerId: String,
    val displayName: String,
    val countryCode: String,
    val readiness: PaymentProviderReadiness,
    val customerCheckoutEnabled: Boolean,
    val refundEnabled: Boolean,
    val courierPayoutEnabled: Boolean,
    val notes: String?,
    val apiConfigured: Boolean = false,
    val checkoutConnected: Boolean = false,
    val sandbox: Boolean = false,
    val configuredReadiness: PaymentProviderReadiness? = null,
    val integrationStatus: PaymentIntegrationStatus = PaymentIntegrationStatus.NOT_CONNECTED,
    val configurationIssues: List<PaymentConfigurationIssue> = emptyList(),
)
data class ProductCustomizationGroupDto(
    val id: String,
    val productId: String,
    val name: String,
    val minChoices: Int,
    val maxChoices: Int,
    val sortOrder: Int,
    val active: Boolean,
    val options: List<ProductCustomizationOptionDto>,
    val type: ProductOptionType = ProductOptionType.PREPARATION,
    val unit: ProductMeasureUnit? = null,
)
data class ProductCustomizationOptionDto(
    val id: String,
    val name: String,
    val priceDeltaCfa: Int,
    val sortOrder: Int,
    val active: Boolean,
    val measureAmount: String? = null,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val imageUrl: String? = null,
)
data class CooperativeDto(
    val id: String,
    val code: String,
    val name: String,
    val city: String,
    val area: String?,
    val status: CooperativeApprovalStatus,
    val members: List<CooperativeMemberDto>,
    val reviewedByUserId: String? = null,
    val reviewedAt: Instant? = null,
    val reviewReason: String? = null,
    val history: List<dev.orestegabo.sequo_api.domain.delivery.OperatorHistoryEntry> = emptyList(),
    val publicReference: String? = null,
    val reviewerReference: String? = null,
)
data class CooperativeMemberDto(
    val id: String,
    val merchantId: String,
    val role: CooperativeMemberRole,
    val merchantReference: String? = null,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val merchantName: String? = null,
)

private const val MAX_COOPERATIVE_SELECTION = 50

@Service
class PlatformCommerceService(
    private val profiles: CustomerProfileRepository,
    private val addresses: CustomerAddressRepository,
    private val plans: SubscriptionPlanRepository,
    private val subscriptions: CustomerSubscriptionRepository,
    private val referralCredits: ReferralDeliveryCreditRepository,
    private val paymentProviders: PaymentProviderConfigurationRepository,
    private val paymentConfiguration: PaymentConfigurationStatus,
    private val products: CommerceProductRepository,
    private val publication: CatalogPublication,
    private val catalogGallery: CatalogGallery,
    private val merchantStores: MerchantStoreService,
    private val deliveryOptions: DeliveryOptionsService,
    private val scheduledPricing: ScheduledDeliveryPricingService,
    private val customizationGroups: ProductCustomizationGroupRepository,
    private val customizationOptions: ProductCustomizationOptionRepository,
    private val cooperatives: MerchantCooperativeRepository,
    private val cooperativeMembers: MerchantCooperativeMemberRepository,
    private val merchants: CommerceMerchantRepository,
    private val users: UserRepository,
    private val referralAwardPolicy: dev.orestegabo.sequo_api.domain.subscription.ReferralAwardPolicy,
    @org.springframework.beans.factory.annotation.Qualifier("benefitsClock") private val benefitsClock: Clock,
    private val publicReferences: PublicReferenceRegistry? = null,
    private val jdbc: JdbcTemplate,
    private val membershipEmails: CooperativeMembershipEmailOutbox,
    private val events: ApplicationEventPublisher,
) {
    private val cooperativeCodeRandom = SecureRandom()
    private val postgres by lazy {
        jdbc.execute(ConnectionCallback { it.metaData.databaseProductName == "PostgreSQL" }) == true
    }

    private fun MerchantCooperativeRecord.toDto(
        members: List<MerchantCooperativeMemberRecord>,
        merchantNames: Map<String, String> = emptyMap(),
    ): CooperativeDto =
        toCooperativeDto(members).let { dto -> dto.copy(
            publicReference = publicReferences.referenceOrNull(PublicReferenceKind.COOPERATIVE, id),
            reviewerReference = publicReferences.referenceOrNull(PublicReferenceKind.USER, reviewedByUserId),
            members = dto.members.map { it.copy(
                merchantReference = publicReferences.referenceOrNull(PublicReferenceKind.MERCHANT, it.merchantId),
                merchantName = merchantNames[it.merchantId],
            ) },
            history = dto.history.map { it.copy(actorReference = publicReferences.referenceOrNull(PublicReferenceKind.USER, it.actorUserId)) },
        ) }

    @Transactional(readOnly = true)
    fun profile(userId: String): CustomerProfileDto? = profiles.findByUserId(userId)?.toDto()

    @Transactional
    fun upsertProfile(userId: String, request: UpsertCustomerProfileRequest): CustomerProfileDto {
        val now = Instant.now()
        val receiptEmail = request.receiptEmail?.let { ApiInputPolicy.normalizedEmail(it, "receiptEmail") }
        val defaultAddressId = ApiInputPolicy.optionalIdentifier(request.defaultAddressId, "defaultAddressId")?.also {
            require(addresses.findByIdAndUserId(it, userId)?.active == true) {
                "defaultAddressId does not reference a saved address."
            }
        }
        val profile = profiles.findByUserId(userId)?.also {
            it.displayName = ApiInputPolicy.requiredShortText(request.displayName, "displayName", 180)
            it.phoneNumber = ApiInputPolicy.optionalShortText(request.phoneNumber, "phoneNumber", 64)
            it.receiptEmail = receiptEmail
            it.defaultAddressId = defaultAddressId
            it.marketingOptIn = request.marketingOptIn
            it.updatedAt = now
        } ?: CustomerProfileRecord(
            userId = userId,
            displayName = ApiInputPolicy.requiredShortText(request.displayName, "displayName", 180),
            phoneNumber = ApiInputPolicy.optionalShortText(request.phoneNumber, "phoneNumber", 64),
            receiptEmail = receiptEmail,
            defaultAddressId = defaultAddressId,
            marketingOptIn = request.marketingOptIn,
            createdAt = now,
            updatedAt = now,
        )
        return profiles.save(profile).toDto()
    }

    @Transactional(readOnly = true)
    fun addresses(userId: String): List<CustomerAddressDto> =
        addresses.findByUserIdAndActiveTrueOrderByUpdatedAtDesc(userId).map { it.toDto() }

    @Transactional
    fun upsertAddress(userId: String, addressId: String?, request: UpsertCustomerAddressRequest): CustomerAddressDto {
        request.latitude?.let { require(it in -90.0..90.0) { "latitude must be between -90 and 90." } }
        request.longitude?.let { require(it in -180.0..180.0) { "longitude must be between -180 and 180." } }
        val now = Instant.now()
        val existing = addressId?.let {
            requireNotNull(addresses.findByIdAndUserId(ApiInputPolicy.requiredIdentifier(it, "addressId"), userId)) {
                "addressId does not reference a saved address."
            }
        }
        val record = existing?.also { applyAddress(it, request, now) } ?: CustomerAddressRecord(
            id = UUID.randomUUID().toString(),
            userId = userId,
            kind = request.kind,
            label = ApiInputPolicy.requiredShortText(request.label, "label", 180),
            recipientName = ApiInputPolicy.requiredShortText(request.recipientName, "recipientName", 180),
            phoneNumber = ApiInputPolicy.requiredShortText(request.phoneNumber, "phoneNumber", 64),
            city = ApiInputPolicy.requiredShortText(request.city, "city", 120),
            area = ApiInputPolicy.optionalShortText(request.area, "area", 160),
            streetHint = ApiInputPolicy.optionalShortText(request.streetHint, "streetHint", 240),
            latitude = request.latitude,
            longitude = request.longitude,
            createdAt = now,
            updatedAt = now,
        )
        return addresses.save(record).toDto()
    }

    @Transactional(readOnly = true)
    fun subscriptionPlans(): List<SubscriptionPlanDto> =
        plans.findByActiveTrueOrderByMonthlyPriceCfaAsc().filter { !it.approvalReference.isNullOrBlank() }.map { it.toDto() }

    @Transactional(readOnly = true)
    fun currentSubscription(userId: String): CustomerSubscriptionDto? =
        subscriptions.findTopByUserIdOrderByCreatedAtDesc(userId)?.toDto()

    @Transactional
    fun startSubscription(userId: String, request: StartSubscriptionRequest): CustomerSubscriptionDto {
        requireCustomerAccount(userId)
        val planId = ApiInputPolicy.requiredIdentifier(request.planId, "planId")
        val plan = plans.findById(planId).orElse(null)
        require(plan?.active == true && !plan.approvalReference.isNullOrBlank()) { "Subscription plan is unavailable or awaiting SEQUO approval." }
        subscriptions.findTopByUserIdOrderByCreatedAtDesc(userId)?.let { existing ->
            if (existing.planId == planId) return existing.toDto()
            require(existing.status != CustomerSubscriptionStatus.ACTIVE) { "Changing an active subscription requires SEQUO review." }
        }
        val now = benefitsClock.instant()
        return subscriptions.save(
            CustomerSubscriptionRecord(
                id = UUID.randomUUID().toString(),
                userId = userId,
                planId = planId,
                status = CustomerSubscriptionStatus.PAUSED,
                startedAt = now,
                currentPeriodEndsAt = now,
                createdAt = now,
                updatedAt = now,
            )
        ).toDto()
    }

    @Transactional(readOnly = true)
    fun referralCredits(userId: String): List<ReferralCreditDto> =
        referralCredits.findByReferrerUserIdOrReferredUserIdOrderByCreatedAtDesc(userId, userId).map {
            it.toDto().let { dto -> if (it.referrerUserId == userId) dto else dto.copy(remainingCfa = null) }
        }

    @Transactional
    fun createReferralCredit(userId: String, request: CreateReferralCreditRequest): ReferralCreditDto {
        val referredUserId = ApiInputPolicy.requiredIdentifier(request.referredUserId, "referredUserId")
        require(referredUserId != userId) { "A user cannot refer themselves." }
        val accounts = listOf(userId, referredUserId).sorted().associateWith(users::lockCheckoutOwner)
        val referrer = accounts[userId]
        require(referrer?.active == true && RoleCode.CUSTOMER in referrer.roles) { "An active customer account is required." }
        require(accounts[referredUserId]?.active == true) { "Referred account is unavailable." }
        referralCredits.findFirstByReferrerUserIdAndReferredUserIdOrderByCreatedAtAsc(userId, referredUserId)?.let { return it.toDto() }
        require(!referralCredits.existsById(customerSignupReferralId(referredUserId))) { "The referred account already has an attributed referral." }
        require(referralAwardPolicy.enabled) { "Referral awards are awaiting an approved SEQUO policy." }
        val now = benefitsClock.instant()
        return referralCredits.save(
            ReferralDeliveryCreditRecord(
                id = UUID.randomUUID().toString(),
                referrerUserId = userId,
                referredUserId = referredUserId,
                creditCfa = referralAwardPolicy.creditCfa,
                status = ReferralCreditStatus.RESERVED,
                sourceCode = ApiInputPolicy.optionalShortText(request.sourceCode, "sourceCode", 64),
                createdAt = now,
                expiresAt = referralAwardPolicy.expiryDays.takeIf { it > 0 }?.let { now.plusSeconds(Math.multiplyExact(it, 86400L)) },
            )
        ).toDto()
    }

    private fun requireCustomerAccount(userId: String) {
        val user = users.lockCheckoutOwner(userId)
        require(user?.active == true && RoleCode.CUSTOMER in user.roles) { "An active customer account is required." }
    }

    @Transactional(readOnly = true)
    fun paymentProviders(): List<PaymentProviderConfigurationDto> =
        paymentProviders.findAllByOrderByDisplayNameAsc().map { provider ->
            // Stored preparation flags cannot enable the current, unimplemented provider transports.
            provider.toDto().copy(
                readiness = if (provider.readiness == PaymentProviderReadiness.DISABLED) PaymentProviderReadiness.DISABLED else if (paymentConfiguration.connected(provider.providerId)) {
                    if (paymentConfiguration.sandbox(provider.providerId)) PaymentProviderReadiness.SANDBOX_READY else PaymentProviderReadiness.LIVE_READY
                } else if (provider.readiness == PaymentProviderReadiness.DISABLED) PaymentProviderReadiness.DISABLED else PaymentProviderReadiness.PLANNED,
                customerCheckoutEnabled = provider.readiness != PaymentProviderReadiness.DISABLED && paymentConfiguration.connected(provider.providerId),
                refundEnabled = false,
                courierPayoutEnabled = false,
                apiConfigured = paymentConfiguration.apiConfigured(provider.providerId),
                checkoutConnected = provider.readiness != PaymentProviderReadiness.DISABLED && paymentConfiguration.connected(provider.providerId),
                sandbox = paymentConfiguration.sandbox(provider.providerId),
                configuredReadiness = provider.readiness,
                integrationStatus = paymentConfiguration.integrationStatus(provider.providerId),
                configurationIssues = paymentConfiguration.configurationIssues(provider.providerId),
            )
        }

    @Transactional(readOnly = true)
    fun customizations(productId: String, includeColorPhotos: Boolean = false): List<ProductCustomizationGroupDto> {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val galleries = if (includeColorPhotos) {
            catalogGallery.galleries(products.findAllById(listOf(id)))
        } else emptyMap()
        return customizationsByProduct(listOf(id), galleries)[id].orEmpty()
    }

    @Transactional(readOnly = true)
    fun publicCustomizations(productId: String): List<ProductCustomizationGroupDto> {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = products.findByIdAndStatus(id, CatalogProductStatus.ACTIVE) ?: return emptyList()
        if (!publication.visible(product)) return emptyList()
        val galleries = catalogGallery.galleries(listOf(product))
        return customizationsByProduct(listOf(id), galleries)[id].orEmpty().filter { it.active }
    }

    @Transactional(readOnly = true)
    internal fun customizationsByProduct(
        productIds: Collection<String>,
        galleries: Map<String, CatalogGalleryView> = emptyMap(),
    ): Map<String, List<ProductCustomizationGroupDto>> {
        if (productIds.isEmpty()) return emptyMap()
        val groups = customizationGroups.findByProductIdInOrderBySortOrderAscIdAsc(productIds)
        if (groups.isEmpty()) return emptyMap()
        val options = customizationOptions.findByGroupIdInOrderBySortOrderAscIdAsc(groups.map { it.id }).groupBy { it.groupId }
        return groups.groupBy({ it.productId }, { it.toDto(options[it.id].orEmpty(), galleries[it.productId]) })
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, noRollbackFor = [IllegalArgumentException::class])
    fun quoteCustomizations(
        productId: String,
        request: QuoteProductCustomizationsRequest,
        checkStoreAvailability: Boolean = true,
    ): ProductCustomizationQuote {
        val id = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = products.findByIdAndStatus(id, CatalogProductStatus.ACTIVE)
            ?: throw CatalogPurchaseUnavailable(CatalogUnavailabilityCode.OFFER_UNAVAILABLE, id)
        if (!publication.visible(product)) throw CatalogPurchaseUnavailable(CatalogUnavailabilityCode.OFFER_UNAVAILABLE, id)
        if (product.outOfStock) throw CatalogPurchaseUnavailable(CatalogUnavailabilityCode.OUT_OF_STOCK, product.id)
        val storeAvailability = if (checkStoreAvailability) product.merchantId?.let { merchantId ->
            merchantStores.publicOrderingAvailability(listOf(merchantId))[merchantId]
        } else null
        if (storeAvailability == StoreOrderingAvailability.CLOSED) throw MerchantNotAcceptingOrders()
        val base = requireNotNull(product.basePriceCfa) { "Product has no listed price." }
        val configuredGroups = customizations(product.id).filter { it.active }
        val groups = configuredGroups.mapNotNull { group ->
            if (group.minChoices > group.options.size) {
                throw CatalogPurchaseUnavailable(CatalogUnavailabilityCode.SELECTION_UNAVAILABLE, product.id)
            }
            if (group.options.isEmpty()) return@mapNotNull null
            FoodCustomizationGroup(
                group.id, group.name, FoodCustomizationGroupType.OptionalMultiChoice,
                group.options.map { FoodCustomizationOption(it.id, it.name, it.priceDeltaCfa, it.active) },
                group.minChoices, minOf(group.maxChoices, group.options.size),
            )
        }
        val result = FoodCustomizationService().validateAndSnapshot(FoodCustomizationMenu(product.id, groups), request.selections)
        val snapshot = when (result) {
            is FoodCustomizationResult.Accepted -> result.snapshot
            is FoodCustomizationResult.Rejected -> {
                val activeOptionIds = configuredGroups.associate { group ->
                    group.id to group.options.filter { it.active }.map { it.id }.toSet()
                }
                val unavailableIds = request.selections.flatMap { selection ->
                    selection.optionIds - activeOptionIds[selection.groupId].orEmpty()
                }.distinct().sorted()
                throw CatalogPurchaseUnavailable(
                    CatalogUnavailabilityCode.SELECTION_UNAVAILABLE, product.id, unavailableIds,
                    result.errors.joinToString(" ") { it.message },
                )
            }
        }
        val options = snapshot.groups.sumOf { group -> group.selectedOptions.sumOf { it.priceDeltaCfa.toLong() } }
        val measurement = selectedProductMeasurement(configuredGroups, request.selections)
        val measuredBase = priceForProductMeasure(base, measurement?.first)
        require(measuredBase.toLong() + options <= Int.MAX_VALUE) { "Customized product price is too large." }
        val quote = ProductCustomizationQuote(product.id, measuredBase, options.toInt(), (measuredBase + options).toInt(),
            measurement?.first, measurement?.second)
        if (storeAvailability == StoreOrderingAvailability.OUTSIDE_HOURS) {
            val weight = product.effectiveDeliveryWeightGrams(quote)
            if (requiresExpressDelivery(product.category, product.subcategory) ||
                !deliveryOptions.configured(DeliveryModeChoice.DEFERRED) || !scheduledPricing.hasRequiredItemWeight(weight, product.bulky)
            ) throw MerchantNotAcceptingOrders()
        }
        return quote
    }

    @Transactional
    fun replaceCustomizations(
        productId: String,
        request: ReplaceProductCustomizationsRequest,
        merchantId: String? = null,
    ): List<ProductCustomizationGroupDto> = saveCustomizations(productId, request, merchantId).groups

    @Transactional
    internal fun replaceMerchantCustomizations(
        productId: String,
        request: ReplaceProductCustomizationsRequest,
        merchantId: String,
    ): SavedProductCustomizations = saveCustomizations(productId, request, merchantId)

    private fun saveCustomizations(
        productId: String,
        request: ReplaceProductCustomizationsRequest,
        merchantId: String?,
    ): SavedProductCustomizations {
        val safeId = ApiInputPolicy.requiredIdentifier(productId, "productId")
        val product = if (merchantId == null) {
            requireNotNull(products.lockForCustomization(safeId)) { "Product does not exist." }
        } else {
            requireNotNull(products.lockMerchantProduct(safeId, merchantId)) { "Product does not belong to the authenticated merchant." }
        }
        require(request.expectedRevision == null || request.expectedRevision >= 0) { "expectedRevision must be non-negative." }
        require(request.groups.size <= MAX_CUSTOMIZATION_GROUPS) { "Too many option groups." }
        requireApiInput(!product.usesLibraryManagedListing || request.groups.isEmpty()) {
            "This offer sells the exact package from the Sequo Product Library."
        }
        val existing = customizationGroups.findByProductIdInOrderBySortOrderAscIdAsc(listOf(safeId))
        val existingOptions = if (existing.isEmpty()) emptyMap() else customizationOptions
            .findByGroupIdInOrderBySortOrderAscIdAsc(existing.map { it.id }).groupBy { it.groupId }
        val stale = request.expectedRevision != null && request.expectedRevision != product.version
        val requestedGroups = try {
            requestedCustomizations(safeId, request.groups, existing, existingOptions)
        } catch (error: IllegalArgumentException) {
            if (stale) throw MerchantCatalogStaleProduct()
            throw error
        }
        val gallery = if (existingOptions.values.any { options -> options.any { it.catalogImageId != null } }) {
            catalogGallery.galleries(listOf(product))[safeId]
        } else null
        val before = existing.map { it.toDto(existingOptions[it.id].orEmpty(), gallery) }
        val after = requestedGroups.map { (group, options) -> group.toDto(options, gallery) }
        if (before == after) return SavedProductCustomizations(before, product.version)
        if (stale) throw MerchantCatalogStaleProduct()
        requireApiInput(product.reviewedProductLibraryLinkId == null || reviewedLibraryOptionConflicts(after).isEmpty()) {
            "Reverse the reviewed link in Sequo Admin before adding package choices or required options."
        }
        if (merchantId != null || product.packageVolumeMl != null) {
            val beforeById = before.associateBy { it.id }
            after.filter { it.active && it.type == ProductOptionType.MEASURE }.forEach { group ->
                val previous = beforeById[group.id]
                val previousAmounts = previous?.options.orEmpty().filter { it.active }.associate { it.id to it.measureAmount }
                val expandsSellingMeasure = group.options.any { it.active && previousAmounts[it.id] != it.measureAmount }
                if (previous?.active != true || previous.unit != group.unit || expandsSellingMeasure) {
                    group.unit?.let { product.validateSellingMeasure(it) }
                }
            }
        }

        val retainedGroupIds = requestedGroups.mapTo(mutableSetOf()) { it.first.id }
        val nextOptions = requestedGroups.flatMap { it.second }
        val retainedOptionIds = nextOptions.mapTo(mutableSetOf()) { it.id }
        customizationGroups.saveAll(requestedGroups.map { it.first })
        customizationOptions.saveAll(nextOptions)
        customizationOptions.deleteAll(existingOptions.values.flatten().filterNot { it.id in retainedOptionIds })
        customizationOptions.flush()
        customizationGroups.deleteAll(existing.filterNot { it.id in retainedGroupIds })
        product.updatedAt = Instant.now()
        products.flush()
        return SavedProductCustomizations(after, product.version)
    }

    private fun requestedCustomizations(
        productId: String,
        offered: List<ProductCustomizationGroupRequest>,
        existing: List<ProductCustomizationGroupRecord>,
        existingOptions: Map<String, List<ProductCustomizationOptionRecord>>,
    ): List<Pair<ProductCustomizationGroupRecord, List<ProductCustomizationOptionRecord>>> {
        val retainedGroups = mutableSetOf<String>()
        val newGroupNames = mutableSetOf<String>()
        var activeMeasurements = 0
        return offered.map { input ->
            val name = ApiInputPolicy.requiredShortText(input.name, "group.name", 120)
            require(input.id != null || newGroupNames.add(name)) { "Duplicate new option group name." }
            val previous = if (input.id != null) {
                requireNotNull(existing.find { it.id == input.id }) { "Unknown option group." }
            } else existing.singleOrNull { it.name == name }
            val id = previous?.id ?: UUID.randomUUID().toString()
            require(retainedGroups.add(id)) { "Duplicate option group." }
            val type = input.type ?: previous?.type ?: ProductOptionType.PREPARATION
            val singleVariant = type in setOf(ProductOptionType.SIZE, ProductOptionType.COLOR, ProductOptionType.MEASURE)
            val min = input.minChoices ?: if (singleVariant) 1 else 0
            val max = input.maxChoices ?: 1
            require(input.options.size in 1..MAX_CUSTOMIZATION_OPTIONS_PER_GROUP && min in 0..minOf(max, input.options.size) && max <= MAX_CUSTOMIZATION_OPTIONS_PER_GROUP) {
                "Invalid option group constraints."
            }
            if (singleVariant) require(min == 1 && max == 1) { "Choose exactly one size, color or measurement." }
            val active = input.active ?: true
            val unit = if (type == ProductOptionType.MEASURE) input.unit ?: previous?.unit else null
            require(type != ProductOptionType.MEASURE || unit != null) { "Measured products require a pricing unit." }
            if (type == ProductOptionType.MEASURE && active) {
                activeMeasurements++
                require(activeMeasurements <= 1) { "A product can have only one active measurement group." }
            }
            val group = ProductCustomizationGroupRecord(id, productId, name = name, minChoices = min, maxChoices = max,
                sortOrder = input.sortOrder ?: 0, active = active, type = type, unit = unit)
            group to requestedOptions(group, input.options, existingOptions[id].orEmpty())
        }.sortedWith(compareBy({ it.first.sortOrder }, { it.first.id }))
    }

    private fun requestedOptions(
        group: ProductCustomizationGroupRecord,
        offered: List<ProductCustomizationOptionRequest>,
        existing: List<ProductCustomizationOptionRecord>,
    ): List<ProductCustomizationOptionRecord> {
        val retainedIds = mutableSetOf<String>()
        val newNames = mutableSetOf<String>()
        return offered.map { input ->
            val name = ApiInputPolicy.requiredShortText(input.name, "option.name", 140)
            require(input.id != null || newNames.add(name)) { "Duplicate new option name." }
            val previous = if (input.id != null) {
                requireNotNull(existing.find { it.id == input.id }) { "Unknown option." }
            } else existing.singleOrNull { it.name == name }
            val id = previous?.id ?: UUID.randomUUID().toString()
            require(retainedIds.add(id)) { "Duplicate option." }
            val delta = input.priceDeltaCfa ?: 0
            require(delta >= 0) { "Option price must be non-negative." }
            val amount = if (group.type == ProductOptionType.MEASURE) {
                require(delta == 0) { "Measured amounts use the product price per unit, not a price supplement." }
                parseProductMeasureAmount(input.measureAmount ?: previous?.measureAmount?.toPlainString())
            } else {
                require(input.measureAmount == null) { "Only measurement options can specify an amount." }
                null
            }
            // Older editors do not send photo associations. Preserve the photo only for the same color.
            val catalogImageId = previous?.takeIf {
                group.type == ProductOptionType.COLOR && it.name.equals(name, ignoreCase = true)
            }?.catalogImageId
            ProductCustomizationOptionRecord(id, group.id, name = name, priceDeltaCfa = delta,
                sortOrder = input.sortOrder ?: 0, active = input.active ?: true, measureAmount = amount,
                catalogImageId = catalogImageId)
        }.sortedWith(compareBy(ProductCustomizationOptionRecord::sortOrder, ProductCustomizationOptionRecord::id))
    }

    @Transactional(readOnly = true)
    fun cooperatives(includeMerchantNames: Boolean = false): List<CooperativeDto> {
        val groups = cooperatives.findAllByOrderByCreatedAtDesc().associateWith {
            cooperativeMembers.findByCooperativeIdOrderByCreatedAtAsc(it.id)
        }
        val names = if (includeMerchantNames) merchantNames(groups.values.flatten()) else emptyMap()
        return groups.map { (cooperative, members) -> cooperative.toDto(members, names) }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun createCooperative(request: CreateCooperativeRequest, actorUserId: String? = null): CooperativeDto {
        val owner = ApiInputPolicy.requiredIdentifier(request.ownerMerchantId, "ownerMerchantId")
        val selected = request.memberMerchantIds.orEmpty()
        requireApiInput(selected.size < MAX_COOPERATIVE_SELECTION) { "Choose up to 49 additional merchants." }
        val memberIds = selected.map { ApiInputPolicy.requiredIdentifier(it.orEmpty(), "memberMerchantId") }
        requireApiInput(owner !in memberIds && memberIds.distinct().size == memberIds.size) { "Choose each merchant once." }
        val roles = mapOf(owner to CooperativeMemberRole.OWNER) + memberIds.associateWith { CooperativeMemberRole.MEMBER }
        requireCooperativeMerchants(roles.keys)

        val name = ApiInputPolicy.requiredShortText(request.name, "name", 180)
        val city = ApiInputPolicy.requiredShortText(request.city, "city", 120)
        val area = ApiInputPolicy.optionalShortText(request.area, "area", 160)
        val code = request.code?.let { ApiInputPolicy.requiredIdentifier(it, "code") }
        requireApiInput(code == null || code.length <= 120) { "code cannot exceed 120 characters." }
        val retryKey = request.idempotencyKey?.let { ApiInputPolicy.requiredIdempotencyKey(it) }
        val id = if (retryKey == null) UUID.randomUUID().toString()
        else UUID.nameUUIDFromBytes("cooperative-create:${requireNotNull(actorUserId)}\u0000$retryKey".toByteArray()).toString()
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val prefix = Normalizer.normalize(name, Normalizer.Form.NFKD).uppercase()
            .firstOrNull(Char::isLetter)?.takeIf { it in 'A'..'Z' } ?: 'C'

        repeat(16) {
            val candidate = code ?: "$prefix-${cooperativeCodeRandom.nextInt(1_000_000).toString().padStart(6, '0')}"
            val cooperative = MerchantCooperativeRecord(
                id = id, code = candidate, name = name, city = city, area = area,
                status = CooperativeApprovalStatus.PENDING_REVIEW, createdAt = now,
            )
            if (insertCooperative(cooperative)) {
                events.publishEvent(AdminWorkspaceDataChanged(COOPERATIVES))
                val added = roles.map { (merchant, role) -> cooperativeMember(id, merchant, role, now) }
                saveCooperativeMembers(added)
                return cooperative.toDto(added, merchantNames(added))
            }
            if (retryKey != null) cooperatives.findById(id).orElse(null)?.let { existing ->
                val members = cooperativeMembers.findByCooperativeIdOrderByCreatedAtAsc(id)
                // Creation writes every initial membership at the same instant as its parent.
                // Later additions use a newer timestamp, so they cannot change the original intent.
                val originalRoles = members.filter { it.createdAt == existing.createdAt }.associate { it.merchantId to it.role }
                if (existing.name != name || existing.city != city || existing.area != area ||
                    (code != null && existing.code != code) || originalRoles != roles
                ) throw ApiStatusException(HttpStatus.CONFLICT, "This request already created a cooperative with different details.")
                return existing.toDto(members, merchantNames(members))
            }
            if (code != null) throw ApiStatusException(HttpStatus.CONFLICT, "This cooperative code is already in use.")
        }
        throw ApiStatusException(HttpStatus.CONFLICT, "Could not assign a cooperative code. Try saving again.")
    }

    private fun insertCooperative(record: MerchantCooperativeRecord): Boolean {
        val insert = "insert into merchant_cooperatives (id, code, name, city, area, status, created_at, updated_at, version) values (?, ?, ?, ?, ?, ?, ?, ?, 0)"
        // PostgreSQL invalidates a transaction after a constraint violation. The unique indexes
        // arbitrate both ID and code collisions without aborting the current write instead.
        val sql = if (postgres) "$insert on conflict do nothing" else insert
        val timestamp = java.sql.Timestamp.from(record.createdAt)
        return try {
            jdbc.update(sql, record.id, record.code, record.name, record.city, record.area, record.status.name, timestamp, timestamp) == 1
        } catch (failure: DuplicateKeyException) {
            // Embedded H2 keeps the transaction usable on a duplicate statement.
            if (postgres) throw failure else false
        }
    }

    @Transactional
    fun addCooperativeMember(cooperativeId: String, request: AddCooperativeMemberRequest): CooperativeDto {
        val safeCooperativeId = ApiInputPolicy.requiredIdentifier(cooperativeId, "cooperativeId")
        val batch = request.merchantIds
        requireApiInput(batch == null || request.merchantId == null) { "Choose either one merchant or a list of merchants." }
        val selection = batch ?: listOf(request.merchantId)
        requireApiInput(selection.size in 1..MAX_COOPERATIVE_SELECTION) { "Choose between 1 and 50 merchants." }
        val memberIds = selection.map { ApiInputPolicy.requiredIdentifier(it.orEmpty(), "merchantId") }
        requireApiInput(memberIds.distinct().size == memberIds.size) { "Choose each merchant once." }
        val cooperative = requireNotNull(cooperatives.lockForReview(safeCooperativeId)) { "cooperativeId does not reference an existing cooperative." }
        requireCooperativeMerchants(memberIds)
        val role = request.role ?: CooperativeMemberRole.MEMBER
        val current = cooperativeMembers.findByCooperativeIdOrderByCreatedAtAsc(safeCooperativeId)
        val existing = current.associateBy { it.merchantId }
        val newMembers = memberIds.filter { merchantId ->
            val recorded = existing[merchantId]
            requireApiInput(recorded == null || batch != null && recorded.role == role) {
                "A selected merchant already belongs to this cooperative with a conflicting membership."
            }
            recorded == null
        }
        if (newMembers.isEmpty()) return cooperative.toDto(current, merchantNames(current))
        val now = maxOf(Instant.now().truncatedTo(ChronoUnit.MICROS), cooperative.updatedAt.plus(1, ChronoUnit.MICROS))
        val added = newMembers.map { cooperativeMember(safeCooperativeId, it, role, now) }
        saveCooperativeMembers(added)
        cooperative.status = CooperativeApprovalStatus.PENDING_REVIEW
        cooperative.reviewedByUserId = null
        cooperative.reviewedAt = null
        cooperative.reviewReason = null
        cooperative.updatedAt = now
        val members = current + added
        return cooperative.toDto(members, merchantNames(members))
    }

    private fun saveCooperativeMembers(added: List<MerchantCooperativeMemberRecord>) {
        cooperativeMembers.saveAllAndFlush(added)
        membershipEmails.enqueue(added)
    }

    private fun cooperativeMember(id: String, merchantId: String, role: CooperativeMemberRole, createdAt: Instant) =
        MerchantCooperativeMemberRecord(UUID.randomUUID().toString(), id, merchantId = merchantId, role = role, createdAt = createdAt)

    private fun merchantNames(members: List<MerchantCooperativeMemberRecord>): Map<String, String> =
        merchants.findAllById(members.map { it.merchantId }.toSet()).associate { it.id to it.name }

    private fun requireCooperativeMerchants(ids: Collection<String>) =
        requireApiInput(merchants.findAllById(ids).size == ids.size) { "A selected merchant does not exist." }

    @Transactional
    fun reviewCooperative(cooperativeId: String, reviewerUserId: String, request: ReviewCooperativeRequest): CooperativeDto {
        val safeCooperativeId = ApiInputPolicy.requiredIdentifier(cooperativeId, "cooperativeId")
        require(request.status in setOf(CooperativeApprovalStatus.APPROVED, CooperativeApprovalStatus.REJECTED, CooperativeApprovalStatus.SUSPENDED)) { "Choose an explicit review outcome." }
        val cooperative = requireNotNull(cooperatives.lockForReview(safeCooperativeId)) { "cooperativeId does not reference an existing cooperative." }
        val reason = ApiInputPolicy.requiredLongText(request.reason.orEmpty(), "reason")
        val members = cooperativeMembers.findByCooperativeIdOrderByCreatedAtAsc(safeCooperativeId)
        if (cooperative.status == request.status && cooperative.reviewedByUserId == reviewerUserId && cooperative.reviewReason == reason)
            return cooperative.toDto(members, merchantNames(members))
        cooperative.status = request.status
        cooperative.reviewReason = reason
        cooperative.reviewHistoryJson = dev.orestegabo.sequo_api.domain.delivery.writeHistory(
            dev.orestegabo.sequo_api.domain.delivery.readHistory(cooperative.reviewHistoryJson) +
                dev.orestegabo.sequo_api.domain.delivery.OperatorHistoryEntry(request.status.name, reviewerUserId, reason, Instant.now()))
        cooperative.reviewedByUserId = reviewerUserId
        cooperative.reviewedAt = Instant.now()
        cooperative.updatedAt = cooperative.reviewedAt!!
        return cooperative.toDto(members, merchantNames(members))
    }

    private fun applyAddress(record: CustomerAddressRecord, request: UpsertCustomerAddressRequest, now: Instant) {
        record.kind = request.kind
        record.label = ApiInputPolicy.requiredShortText(request.label, "label", 180)
        record.recipientName = ApiInputPolicy.requiredShortText(request.recipientName, "recipientName", 180)
        record.phoneNumber = ApiInputPolicy.requiredShortText(request.phoneNumber, "phoneNumber", 64)
        record.city = ApiInputPolicy.requiredShortText(request.city, "city", 120)
        record.area = ApiInputPolicy.optionalShortText(request.area, "area", 160)
        record.streetHint = ApiInputPolicy.optionalShortText(request.streetHint, "streetHint", 240)
        record.latitude = request.latitude
        record.longitude = request.longitude
        record.updatedAt = now
    }
}

@RestController
@RequestMapping("/api/customer/profile")
class CustomerProfileController(private val service: PlatformCommerceService) {
    @GetMapping
    fun profile(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()
        return service.profile(userId)?.let { ResponseEntity.ok(it) } ?: ResponseEntity.notFound().build()
    }

    @PutMapping
    fun upsertProfile(@AuthenticationPrincipal userId: String?, @RequestBody request: UpsertCustomerProfileRequest): ResponseEntity<Any> =
        platformAuthenticated(userId) { service.upsertProfile(it, request) }
}

@RestController
@RequestMapping("/api/customer/addresses")
class CustomerAddressController(private val service: PlatformCommerceService) {
    @GetMapping
    fun addresses(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        platformAuthenticated(userId) { service.addresses(it) }

    @PostMapping
    fun create(@AuthenticationPrincipal userId: String?, @RequestBody request: UpsertCustomerAddressRequest): ResponseEntity<Any> =
        platformAuthenticated(userId) { service.upsertAddress(it, null, request) }

    @PutMapping("/{addressId}")
    fun update(
        @AuthenticationPrincipal userId: String?,
        @PathVariable addressId: String,
        @RequestBody request: UpsertCustomerAddressRequest,
    ): ResponseEntity<Any> =
        platformAuthenticated(userId) { service.upsertAddress(it, addressId, request) }
}

@RestController
@RequestMapping("/api/subscriptions")
class SubscriptionController(private val service: PlatformCommerceService) {
    @GetMapping("/plans")
    fun plans(): ResponseEntity<Any> = platformSafe { service.subscriptionPlans() }

    @GetMapping("/me")
    fun current(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        platformAuthenticated(userId) { service.currentSubscription(it) ?: emptyMap<String, String>() }

    @PostMapping
    fun start(authentication: Authentication?, @RequestBody request: StartSubscriptionRequest): ResponseEntity<Any> =
        platformCustomer(authentication) { service.startSubscription(it, request) }
}

@RestController
@RequestMapping("/api/referrals")
class ReferralController(private val service: PlatformCommerceService) {
    @GetMapping("/credits")
    fun credits(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        platformAuthenticated(userId) { service.referralCredits(it) }

    @PostMapping
    fun create(authentication: Authentication?, @RequestBody request: CreateReferralCreditRequest): ResponseEntity<Any> =
        platformCustomer(authentication) { service.createReferralCredit(it, request) }
}

@RestController
@RequestMapping("/api/payments/providers")
class PaymentProviderReadinessController(private val service: PlatformCommerceService) {
    @GetMapping
    fun providers(): ResponseEntity<Any> = platformSafe { service.paymentProviders() }
}

@RestController
@RequestMapping("/api/catalog/products/{productId}/customizations")
class ProductCustomizationController(private val service: PlatformCommerceService) {
    @GetMapping
    fun list(
        @PathVariable productId: String,
        authentication: Authentication? = null,
        @RequestParam(defaultValue = "false") includeInactive: Boolean = false,
    ): ResponseEntity<Any> =
        if (!includeInactive) platformSafe { service.publicCustomizations(productId) }
        else if (authentication?.isAuthenticated != true || !authentication.hasAnyRole(RoleGroups.AdminOnly)) {
            ResponseEntity.status(403).cacheControl(org.springframework.http.CacheControl.noStore()).build()
        } else ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
            .body(service.customizations(productId, includeColorPhotos = true))

    @PostMapping("/quote")
    fun quote(@PathVariable productId: String, @RequestBody request: QuoteProductCustomizationsRequest): ResponseEntity<Any> =
        platformSafe { service.quoteCustomizations(productId, request.copy(selections = request.selections.validatedCustomizationSelections())) }

    @PutMapping
    fun replace(authentication: Authentication?, @PathVariable productId: String, @RequestBody request: ReplaceProductCustomizationsRequest): ResponseEntity<Any> =
        if (authentication?.hasAnyRole(RoleGroups.AdminOnly) == true) {
            platformSafe { service.replaceCustomizations(productId, request) }
        } else ResponseEntity.status(403).build()
}

@RestController
@RequestMapping("/api/cooperatives", "/api/admin/cooperatives")
class CooperativeController(private val service: PlatformCommerceService) {
    @GetMapping
    fun list(authentication: Authentication?, request: jakarta.servlet.http.HttpServletRequest): ResponseEntity<Any> =
        if (authentication == null) ResponseEntity.status(401).build()
        else if (request.requestURI.startsWith("/api/admin/")) staff(authentication) { service.cooperatives(includeMerchantNames = true) }
        else if (authentication.hasAnyRole(RoleGroups.AdminOnly)) platformSafe { service.cooperatives(includeMerchantNames = true) }
        else platformSafe { service.cooperatives().filter { it.status == CooperativeApprovalStatus.APPROVED }.map { it.copy(reviewedByUserId = null, reviewerReference = null, reviewedAt = null, reviewReason = null, history = emptyList()) } }
    @PostMapping
    fun create(authentication: Authentication?, @RequestBody request: CreateCooperativeRequest): ResponseEntity<Any> =
        staff(authentication) { service.createCooperative(request, requireNotNull(authentication).name) }
    @PostMapping("/{cooperativeId}/members")
    fun addMember(authentication: Authentication?, @PathVariable cooperativeId: String, @RequestBody request: AddCooperativeMemberRequest): ResponseEntity<Any> = staff(authentication) { service.addCooperativeMember(cooperativeId, request) }
    @PostMapping("/{cooperativeId}/review")
    fun review(authentication: Authentication?, @PathVariable cooperativeId: String, @RequestBody request: ReviewCooperativeRequest): ResponseEntity<Any> =
        staff(authentication) { service.reviewCooperative(cooperativeId, requireNotNull(authentication).name, request) }
    private fun staff(auth: Authentication?, block: () -> Any): ResponseEntity<Any> =
        if (auth == null) ResponseEntity.status(401).build()
        else if (!auth.hasAnyRole(RoleGroups.AdminOnly)) ResponseEntity.status(403).build()
        else platformSafe(block)
}

private fun platformSafe(block: () -> Any): ResponseEntity<Any> = ResponseEntity.ok(block())

private fun platformCustomer(authentication: Authentication?, block: (String) -> Any): ResponseEntity<Any> =
    if (authentication == null || !authentication.isAuthenticated) ResponseEntity.status(401).build()
    else if (!authentication.hasAnyRole(setOf(RoleCode.CUSTOMER))) ResponseEntity.status(403).build()
    else platformSafe { block(authentication.name) }

private fun platformAuthenticated(userId: String?, block: (String) -> Any): ResponseEntity<Any> {
    if (userId == null) return ResponseEntity.status(401).build()
    return platformSafe { block(userId) }
}

private fun CustomerProfileRecord.toDto(): CustomerProfileDto =
    CustomerProfileDto(userId, displayName, phoneNumber, receiptEmail, defaultAddressId, marketingOptIn)

private fun CustomerAddressRecord.toDto(): CustomerAddressDto =
    CustomerAddressDto(id, kind, label, recipientName, phoneNumber, city, area, streetHint, latitude, longitude)

private fun SubscriptionPlanRecord.toDto(): SubscriptionPlanDto =
    SubscriptionPlanDto(id, name, monthlyPriceCfa, deliveryDiscountPercent, monthlyDiscountCapCfa, loyaltyMonthsThreshold, loyaltyDiscountPercent)

private fun CustomerSubscriptionRecord.toDto(): CustomerSubscriptionDto =
    CustomerSubscriptionDto(id, userId, planId, status, startedAt, currentPeriodEndsAt, cancelAtPeriodEnd)

private fun ReferralDeliveryCreditRecord.toDto(): ReferralCreditDto =
    ReferralCreditDto(id, referrerUserId, referredUserId, creditCfa, status, sourceCode, createdAt, expiresAt, remainingCfa)

private fun PaymentProviderConfigurationRecord.toDto(): PaymentProviderConfigurationDto =
    PaymentProviderConfigurationDto(
        providerId,
        displayName,
        countryCode,
        readiness,
        customerCheckoutEnabled,
        refundEnabled,
        courierPayoutEnabled,
        notes,
    )

private fun ProductCustomizationGroupRecord.toDto(
    options: List<ProductCustomizationOptionRecord>,
    gallery: CatalogGalleryView?,
): ProductCustomizationGroupDto {
    val colorGallery = gallery?.takeIf { active && type == ProductOptionType.COLOR }
    return ProductCustomizationGroupDto(
        id,
        productId,
        name,
        minChoices,
        maxChoices,
        sortOrder,
        active,
        options.map { option ->
            val imageUrl = option.catalogImageId?.takeIf { option.active }?.let { colorGallery?.approvedPhotoUrl(it) }
            ProductCustomizationOptionDto(
                option.id, option.name, option.priceDeltaCfa, option.sortOrder, option.active,
                option.measureAmount?.stripTrailingZeros()?.toPlainString(), imageUrl,
            )
        },
        type,
        unit,
    )
}

private fun MerchantCooperativeRecord.toCooperativeDto(members: List<MerchantCooperativeMemberRecord>): CooperativeDto =
    CooperativeDto(id, code, name, city, area, status, members.map { it.toDto() }, reviewedByUserId, reviewedAt, reviewReason, dev.orestegabo.sequo_api.domain.delivery.readHistory(reviewHistoryJson))

private fun MerchantCooperativeMemberRecord.toDto(): CooperativeMemberDto =
    CooperativeMemberDto(id, merchantId, role)
