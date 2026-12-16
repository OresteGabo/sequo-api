package dev.orestegabo.sequo_api.domain.feedback

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

internal enum class FeedbackKind { MERCHANT, COURIER }

internal data class FeedbackRequest(
    val orderId: String,
    val kind: FeedbackKind,
    val targetId: String,
    val rating: JsonNode?,
    val comment: String? = null,
)

internal data class FeedbackRow(
    val orderId: String,
    val orderReference: String,
    val kind: FeedbackKind,
    val targetId: String,
    val targetLabel: String,
    val rating: Int? = null,
    val comment: String? = null,
    val submittedAt: Instant? = null,
)

internal data class FeedbackTarget(val orderId: String, val targetId: String, val targetLabel: String?)

@Entity
@Table(
    name = "customer_order_feedback",
    uniqueConstraints = [UniqueConstraint(name = "uk_customer_order_feedback_target", columnNames = ["order_id", "target_kind", "target_id"])],
)
internal class CustomerOrderFeedback(
    @Id @GeneratedValue(strategy = GenerationType.UUID) val id: String? = null,
    @Column(name = "order_id", nullable = false, updatable = false) val orderId: String,
    @Enumerated(EnumType.STRING)
    @Column(name = "target_kind", length = 16, nullable = false, updatable = false) val kind: FeedbackKind,
    @Column(name = "target_id", nullable = false, updatable = false) val targetId: String,
    @Column(name = "target_label", nullable = false, updatable = false) val targetLabel: String,
    @Column(nullable = false, updatable = false) val rating: Int,
    @Column(length = 1000, updatable = false) val comment: String?,
    @Column(name = "submitted_at", nullable = false, updatable = false) val submittedAt: Instant,
) {
    fun toRow(orderReference: String) = FeedbackRow(orderId, orderReference, kind, targetId, targetLabel, rating, comment, submittedAt)
}

internal interface CustomerOrderFeedbackRepository : JpaRepository<CustomerOrderFeedback, String> {
    @Query("""
        select f from CustomerOrderFeedback f, CustomerOrderRecord o
        where o.id = f.orderId and o.customerId = :customerId
        order by f.submittedAt desc, f.id
    """)
    fun submittedBy(customerId: String): List<CustomerOrderFeedback>

    @Query("select count(o) > 0 from CustomerOrderRecord o where o.id = :orderId and o.customerId = :customerId")
    fun ownsOrder(orderId: String, customerId: String): Boolean

    fun findByOrderIdAndKindAndTargetId(orderId: String, kind: FeedbackKind, targetId: String): CustomerOrderFeedback?

    @Query("""
        select distinct new dev.orestegabo.sequo_api.domain.feedback.FeedbackTarget(o.id, p.merchantId, m.name)
        from MerchantSubOrder p join p.order o join p.merchant m
        where o.id in :orderIds and (
            (p.status = HANDED_TO_COURIER and p.handedToCourierAt is not null)
            or (o.route = Pickup and p.status = PACKED_READY and p.packedReadyAt is not null
                and exists (select confirmation.orderId from CustomerPickupConfirmationRecord confirmation
                    where confirmation.orderId = o.id and confirmation.customerId = o.customerId))
        )
    """)
    fun merchantTargets(orderIds: Collection<String>): List<FeedbackTarget>

    @Query("""
        select distinct new dev.orestegabo.sequo_api.domain.feedback.FeedbackTarget(m.orderId, c.id, u.name)
        from DeliveryMission m join m.courier c join c.user u
        where m.orderId in :orderIds and m.deliveredAt is not null and (
            (m.destinationType = CUSTOMER_ADDRESS and m.status = DELIVERED_TO_CUSTOMER and m.dropoffProofActorId = u.id)
            or (m.destinationType = RELAY_POINT and m.status = RELEASED_BY_RELAY and m.relayDepositedAt is not null
                and m.relayDepositProofActorId = u.id)
        )
    """)
    fun courierTargets(orderIds: Collection<String>): List<FeedbackTarget>
}

@Service
internal class CustomerOrderFeedbackService(
    private val feedback: CustomerOrderFeedbackRepository,
    private val orders: CustomerOrderRecordRepository,
    private val references: PublicReferenceRegistry,
) {
    @Transactional(readOnly = true)
    fun list(customerId: String): List<FeedbackRow> {
        val referencesByOrder = mutableMapOf<String, String>()
        fun orderReference(orderId: String) = referencesByOrder.getOrPut(orderId) { orderReferenceFor(orderId) }
        val submitted = feedback.submittedBy(customerId).map { it.toRow(orderReference(it.orderId)) }
        val reviewed = submitted.mapTo(hashSetOf()) { Triple(it.orderId, it.kind, it.targetId) }
        val delivered = orders.findByCustomerIdOrderByCreatedAtDesc(customerId).filter(CustomerOrderRecord::canReview)
        if (delivered.isEmpty()) return submitted

        val orderIds = delivered.map(CustomerOrderRecord::id)
        val deliveredAt = delivered.associate { it.id to it.deliveredAt }
        val pending = FeedbackKind.entries.flatMap { kind ->
            targets(orderIds, kind).filter { Triple(it.orderId, kind, it.targetId) !in reviewed }.map {
                FeedbackRow(it.orderId, orderReference(it.orderId), kind, it.targetId, it.targetLabel.orEmpty())
            }
        }.sortedWith(compareByDescending<FeedbackRow> { deliveredAt[it.orderId] }.thenBy { it.orderId }.thenBy { it.kind }.thenBy { it.targetId })
        return submitted + pending
    }

    @Transactional
    fun submit(customerId: String, request: FeedbackRequest): FeedbackRow {
        val orderId = ApiInputPolicy.requiredIdentifier(request.orderId, "orderId")
        val targetId = ApiInputPolicy.requiredIdentifier(request.targetId, "targetId")
        val rating = request.rating?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
        requireApiInput(rating != null && rating in 1..5) { "Choose a rating from 1 to 5." }
        val score = checkNotNull(rating)
        val plainComment = request.comment?.replace("\r\n", " ")?.replace('\r', ' ')?.replace('\n', ' ')?.replace('\t', ' ')
        val comment = ApiInputPolicy.optionalLongText(plainComment, "comment", 1000)

        if (!feedback.ownsOrder(orderId, customerId)) throw targetUnavailable()
        // Serialize competing reviews for this order, including a retry arriving before the first write commits.
        val order = orders.lockForCompletion(orderId)?.takeIf { it.customerId == customerId } ?: throw targetUnavailable()
        val previous = feedback.findByOrderIdAndKindAndTargetId(orderId, request.kind, targetId)
        if (previous != null) {
            if (previous.rating == score && previous.comment == comment) return previous.toRow(orderReferenceFor(orderId))
            throw ApiStatusException(HttpStatus.CONFLICT, "Feedback has already been submitted for this order.")
        }
        if (!order.canReview()) throw targetUnavailable()
        val target = targets(listOf(orderId), request.kind).singleOrNull { it.targetId == targetId } ?: throw targetUnavailable()
        val submitted = feedback.save(CustomerOrderFeedback(
            orderId = orderId, kind = request.kind, targetId = targetId, targetLabel = target.targetLabel.orEmpty(),
            rating = score, comment = comment, submittedAt = Instant.now().truncatedTo(ChronoUnit.MICROS),
        ))
        return submitted.toRow(orderReferenceFor(orderId))
    }

    private fun targets(orderIds: Collection<String>, kind: FeedbackKind) = when (kind) {
        FeedbackKind.MERCHANT -> feedback.merchantTargets(orderIds)
        FeedbackKind.COURIER -> feedback.courierTargets(orderIds)
    }

    private fun orderReferenceFor(orderId: String) = references.findReference(PublicReferenceKind.ORDER, orderId) ?: orderId

    private fun targetUnavailable() = ApiStatusException(HttpStatus.NOT_FOUND, "This order feedback option is unavailable.")
}

private fun CustomerOrderRecord.canReview() = deliveredAt != null && paymentStatus == PaymentValidationStatus.Validated &&
    orderStatus in setOf(CustomerOrderStatus.DELIVERED, CustomerOrderStatus.RETURN_REQUESTED, CustomerOrderStatus.REFUNDED)

@RestController
@RequestMapping("/api/customer/order-feedback")
internal class CustomerOrderFeedbackController(private val feedback: CustomerOrderFeedbackService) {
    @GetMapping
    fun list(authentication: Authentication?): ResponseEntity<Any> = customer(authentication) { feedback.list(it) }

    @PutMapping
    fun submit(authentication: Authentication?, @RequestBody request: FeedbackRequest): ResponseEntity<Any> =
        customer(authentication) { feedback.submit(it, request) }

    private fun customer(authentication: Authentication?, operation: (String) -> Any): ResponseEntity<Any> = when {
        authentication == null -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        !authentication.hasRole(RoleCode.CUSTOMER) -> ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        else -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(operation(authentication.name))
    }
}
