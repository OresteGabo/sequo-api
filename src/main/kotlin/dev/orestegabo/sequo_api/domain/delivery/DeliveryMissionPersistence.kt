package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.config.ApiRequestContext
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.ForeignKey
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.LockModeType
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.Version
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationWorkflowEvent
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryJourneyEventKind.*
import dev.orestegabo.sequo_api.domain.deliveryrequest.isInTogo
import dev.orestegabo.sequo_api.domain.media.RiderCameraPhoto
import dev.orestegabo.sequo_api.domain.media.readRiderCameraPhoto
import dev.orestegabo.sequo_api.domain.media.requireRiderCameraCapture
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecordRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.HomeDeliveryDestination
import dev.orestegabo.sequo_api.domain.order.readPendingRequest
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecordRepository
import dev.orestegabo.sequo_api.domain.relay.RelayParcelStatus
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import dev.orestegabo.sequo_api.domain.relay.relayDepositParcelId
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.multipart.MultipartFile
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.floor

enum class DeliveryMissionRecordMode { STANDARD, EXPRESS, PROGRAMMED, CLICK_COLLECT, RELAY }
enum class DeliveryMissionRecordDestination { CUSTOMER_ADDRESS, RELAY_POINT, SEQUO_CONSOLIDATION }
enum class DeliveryMissionRecordStatus { CREATED, OFFERED_TO_COURIER, ACCEPTED_BY_COURIER, PICKED_UP_FROM_SELLER, DEPOSITED_AT_RELAY, HANDED_TO_SEQUO, DELIVERED_TO_CUSTOMER, RELEASED_BY_RELAY, PROBLEM_REPORTED, CANCELLED }
enum class DeliveryProblemResolutionAction { REQUEUE_FOR_DISPATCH, CANCEL_MISSION }
internal enum class OperatorPickupSource { SEQUO_CONSOLIDATION, RELAY_POINT }

@Entity
@Table(name = "delivery_missions")
class DeliveryMission(
    @Id @GeneratedValue(strategy = GenerationType.UUID) val id: String? = null,
    @Column(name = "delivery_code", nullable = false, unique = true, length = 64) val deliveryCode: String,
    @Column(name = "order_id", nullable = false) val orderId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_missions_order"))
    val order: CustomerOrderRecord? = null,
    @Column(name = "merchant_sub_order_id") val merchantSubOrderId: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "merchant_sub_order_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_missions_merchant_sub_order"))
    val merchantSubOrder: MerchantSubOrder? = null,
    @Column(name = "courier_id") var courierId: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "courier_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_missions_courier"))
    val courier: CourierRecord? = null,
    @Enumerated(EnumType.STRING) @Column(name = "delivery_mode", nullable = false, length = 64) var deliveryMode: DeliveryMissionRecordMode,
    @Enumerated(EnumType.STRING) @Column(name = "destination_type", nullable = false, length = 64) var destinationType: DeliveryMissionRecordDestination,
    @Enumerated(EnumType.STRING) @Column(name = "status", nullable = false, length = 64) var status: DeliveryMissionRecordStatus = DeliveryMissionRecordStatus.CREATED,
    @Column(name = "freelancer_fee_estimate_cfa") var freelancerFeeEstimateCfa: Int? = null,
    @Column(name = "delivery_option_payload", columnDefinition = "text") var deliveryOptionPayload: String? = null,
    @Column(name = "subscriber_priority", nullable = false) var subscriberPriority: Boolean = false,
    @Enumerated(EnumType.STRING) @Column(name = "assignment_workforce_type", length = 64) var assignmentWorkforceType: DeliveryWorkforceType? = null,
    @Column(name = "assignment_reason", columnDefinition = "text") var assignmentReason: String? = null,
    @Column(name = "relay_point_id") var relayPointId: String? = null,
    @Column(name = "relay_destination_payload", columnDefinition = "text") var relayDestinationPayload: String? = null,
    @Column(name = "relay_reroute_key", length = 128) var relayRerouteKey: String? = null,
    @Column(name = "relay_reroute_actor_id") var relayRerouteActorId: String? = null,
    @Column(name = "relay_reroute_reason", columnDefinition = "text") var relayRerouteReason: String? = null,
    @Column(name = "relay_rerouted_at") var relayReroutedAt: Instant? = null,
    @Column(name = "customer_delivery_fee_cfa", nullable = false) val customerDeliveryFeeCfa: Int = 0,
    @Column(name = "courier_fee_cfa", nullable = false) var courierFeeCfa: Int = 0,
    @Column(name = "shortfall_cfa", nullable = false) var shortfallCfa: Int = 0,
    @Column(name = "assigned_at") var assignedAt: Instant? = null,
    @Column(name = "accepted_at") var acceptedAt: Instant? = null,
    @Column(name = "pickup_at") var pickupAt: Instant? = null,
    @Column(name = "relay_deposited_at") var relayDepositedAt: Instant? = null,
    @Column(name = "delivered_at") var deliveredAt: Instant? = null,
    @Column(name = "pickup_proof_metadata") var pickupProofMetadata: String? = null,
    @Column(name = "pickup_proof_actor_id") var pickupProofActorId: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "pickup_proof_actor_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_missions_pickup_proof_actor"))
    val pickupProofActor: User? = null,
    @Column(name = "dropoff_proof_metadata") var dropoffProofMetadata: String? = null,
    @Column(name = "dropoff_proof_actor_id") var dropoffProofActorId: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "dropoff_proof_actor_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_missions_dropoff_proof_actor"))
    val dropoffProofActor: User? = null,
    @Column(name = "relay_deposit_proof_metadata") var relayDepositProofMetadata: String? = null,
    @Column(name = "relay_deposit_proof_actor_id") var relayDepositProofActorId: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "relay_deposit_proof_actor_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_missions_relay_deposit_proof_actor"))
    val relayDepositProofActor: User? = null,
    @Column(name = "problem_metadata") var problemMetadata: String? = null,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
    @Version @Column(name = "version", nullable = false) var version: Long = 0,
    @Column(name = "settlement_policy_version") var settlementPolicyVersion: Int? = 1,
    @Column(name = "offer_attempt", nullable = false) var offerAttempt: Long =
        if (status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER) 1 else 0,
    @Column(name = "manual_creation_fingerprint", length = 64, updatable = false) val manualCreationFingerprint: String? = null,
) {
    init {
        require(deliveryCode.isNotBlank()) { "deliveryCode cannot be blank." }
        require(orderId.isNotBlank()) { "orderId cannot be blank." }
        require(customerDeliveryFeeCfa >= 0 && courierFeeCfa >= 0 && shortfallCfa >= 0) { "Mission amounts cannot be negative." }
    }
}

@Entity
@Table(name = "delivery_offer_declines")
class DeliveryOfferDecline(
    @Id @GeneratedValue(strategy = GenerationType.UUID) val id: String? = null,
    @Column(name = "mission_id", nullable = false) val missionId: String,
    @Column(name = "offer_attempt", nullable = false) val offerAttempt: Long,
    @Column(name = "courier_id", nullable = false) val courierId: String,
    @Column(name = "declined_at", nullable = false) val declinedAt: Instant,
)

interface DeliveryOfferDeclineRepository : JpaRepository<DeliveryOfferDecline, String> {
    fun existsByMissionIdAndOfferAttemptAndCourierId(missionId: String, offerAttempt: Long, courierId: String): Boolean
}

@Entity
@Table(name = "delivery_mission_idempotency_keys")
class DeliveryMissionIdempotencyKey(
    @Id @GeneratedValue(strategy = GenerationType.UUID) val id: String? = null,
    @Column(name = "idempotency_key", nullable = false, unique = true, length = 128) val idempotencyKey: String,
    @Column(name = "mission_id", nullable = false) val missionId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "mission_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_mission_idempotency_keys_mission"))
    val mission: DeliveryMission? = null,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "actor_user_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_mission_idempotency_keys_actor"))
    val actor: User? = null,
    @Enumerated(EnumType.STRING) @Column(name = "event_type", nullable = false, length = 64) val eventType: DeliveryMissionEvent,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "request_fingerprint", length = 64) val requestFingerprint: String? = null,
    @Enumerated(EnumType.STRING) @Column(name = "report_holder", length = 32) val reportHolder: DeliveryParcelHolder? = null,
    @Enumerated(EnumType.STRING) @Column(name = "report_reason_code", length = 40) val reportReasonCode: DeliveryIncidentReason? = null,
    @Column(name = "report_latitude") val reportLatitude: Double? = null,
    @Column(name = "report_longitude") val reportLongitude: Double? = null,
    @Column(name = "report_accuracy_meters") val reportAccuracyMeters: Double? = null,
    @Column(name = "report_parcel_transfer_requested", nullable = false) val reportParcelTransferRequested: Boolean = false,
) {
    init {
        require(idempotencyKey.isNotBlank() && idempotencyKey.length <= 128) { "Idempotency key must be 1-128 characters." }
        require(missionId.isNotBlank()) { "missionId cannot be blank." }
        require(actorUserId.isNotBlank()) { "actorUserId cannot be blank." }
    }
}

@Entity
@Table(name = "delivery_problem_resolutions")
class DeliveryProblemResolutionRecord(
    @Id @GeneratedValue(strategy = GenerationType.UUID) val id: String? = null,
    @Column(name = "mission_id", nullable = false) val missionId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "mission_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_problem_resolutions_mission"))
    val mission: DeliveryMission? = null,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "actor_user_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_problem_resolutions_actor"))
    val actor: User? = null,
    @Enumerated(EnumType.STRING) @Column(name = "action", nullable = false, length = 64) val action: DeliveryProblemResolutionAction,
    @Column(name = "replacement_courier_id") val replacementCourierId: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "replacement_courier_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_problem_resolutions_replacement_courier"))
    val replacementCourier: CourierRecord? = null,
    @Column(name = "reason", nullable = false, length = 1000) val reason: String,
    @Column(name = "resolved_at", nullable = false) val resolvedAt: Instant,
) {
    init {
        require(missionId.isNotBlank()) { "missionId cannot be blank." }
        require(actorUserId.isNotBlank()) { "actorUserId cannot be blank." }
        require(reason.isNotBlank() && reason.length <= 1000) { "Resolution reason must be 1-1000 characters." }
        require(replacementCourierId?.isNotBlank() ?: true) { "Replacement courier id cannot be blank." }
    }
}

interface CourierMissionAssignment {
    val id: String
    val courierId: String
    val orderId: String
    val status: DeliveryMissionRecordStatus
    val deliveryMode: DeliveryMissionRecordMode
    val destinationType: DeliveryMissionRecordDestination
    val updatedAt: Instant
}

interface CourierMissionCount {
    val courierId: String
    val missionCount: Long
}

interface DeliveryMissionRepository : JpaRepository<DeliveryMission, String> {
    fun existsByRelayPointIdAndStatusIn(relayPointId: String, statuses: Collection<DeliveryMissionRecordStatus>): Boolean
    @Query("select m.orderId from DeliveryMission m where m.id = :id")
    fun orderReference(id: String): String?
    fun countByCourierIdAndStatusInAndIdNot(courierId: String, status: Collection<DeliveryMissionRecordStatus>, id: String): Long
    fun countByCourierIdAndStatusIn(courierId: String, status: Collection<DeliveryMissionRecordStatus>): Long
    @Query("""
        select m.id as id, m.courierId as courierId, m.orderId as orderId, m.status as status,
               m.deliveryMode as deliveryMode, m.destinationType as destinationType, m.updatedAt as updatedAt
        from DeliveryMission m
        where m.courierId is not null and m.status in :statuses
        order by m.updatedAt desc, m.id asc
    """)
    fun findCourierAssignments(statuses: Collection<DeliveryMissionRecordStatus>): List<CourierMissionAssignment>

    @Query("""
        select m.courierId as courierId, count(m.id) as missionCount
        from DeliveryMission m
        where m.courierId is not null and m.status in :statuses
        group by m.courierId
    """)
    fun countMissionsByCourier(statuses: Collection<DeliveryMissionRecordStatus>): List<CourierMissionCount>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from DeliveryMission m where m.id = :id")
    fun lockForAction(id: String): DeliveryMission?
    fun findByOrderIdOrderByCreatedAtAsc(orderId: String): List<DeliveryMission>
    fun findByDeliveryCode(deliveryCode: String): DeliveryMission?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from DeliveryMission m where m.deliveryCode = :deliveryCode")
    fun lockByDeliveryCode(deliveryCode: String): DeliveryMission?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from DeliveryMission m where m.orderId = :orderId and m.deliveryCode = :deliveryCode")
    fun lockForRecipientPin(orderId: String, deliveryCode: String): DeliveryMission?
    fun findByMerchantSubOrderId(merchantSubOrderId: String): DeliveryMission?
    fun existsByMerchantSubOrderId(merchantSubOrderId: String): Boolean
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from DeliveryMission m where m.merchantSubOrderId = :merchantSubOrderId")
    fun lockByMerchantSubOrderId(merchantSubOrderId: String): DeliveryMission?
    fun findByDeliveryCodeAndOrderId(deliveryCode: String, orderId: String): DeliveryMission?
    fun findByCourierIdOrderByUpdatedAtDesc(courierId: String): List<DeliveryMission>

    @Query("""
        select m from DeliveryMission m
        where m.status = dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus.CANCELLED
          and m.courierId is not null
          and (m.pickupAt is not null or m.pickupProofMetadata is not null or m.pickupProofActorId is not null
               or exists (select part.id from MerchantSubOrder part
                          where part.id = m.merchantSubOrderId and part.orderId = m.orderId
                            and (part.handedToCourierAt is not null
                                 or part.status = dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus.HANDED_TO_COURIER)))
    """)
    fun findUnresolvedCancellationCandidates(): List<DeliveryMission>
    fun findByCourierIdAndStatusInOrderByUpdatedAtDesc(
        courierId: String,
        statuses: Collection<DeliveryMissionRecordStatus>,
    ): List<DeliveryMission>
    @Query("select m.id from DeliveryMission m where m.courierId = :courierId and m.status in :statuses order by m.id")
    fun findIdsByCourierAndStatuses(courierId: String, statuses: Collection<DeliveryMissionRecordStatus>): List<String>
    fun findByStatusInOrderByUpdatedAtDesc(statuses: Collection<DeliveryMissionRecordStatus>): List<DeliveryMission>
    @Query("""
        select m from DeliveryMission m
        where m.status = :status and m.courierId is null and not exists (
            select d.id from DeliveryOfferDecline d
            where d.missionId = m.id and d.offerAttempt = m.offerAttempt and d.courierId = :courierId
        )
    """)
    fun findSharedOffersForRider(status: DeliveryMissionRecordStatus, courierId: String): List<DeliveryMission>
    fun countByStatusIn(statuses: Collection<DeliveryMissionRecordStatus>): Long
    fun countByCourierIdIsNullAndStatusIn(statuses: Collection<DeliveryMissionRecordStatus>): Long
    fun countByDestinationTypeAndStatusIn(
        destinationType: DeliveryMissionRecordDestination,
        statuses: Collection<DeliveryMissionRecordStatus>,
    ): Long
    fun countByShortfallCfaGreaterThanAndStatusIn(
        shortfallCfa: Int,
        statuses: Collection<DeliveryMissionRecordStatus>,
    ): Long
    fun findTop20ByStatusInOrderByUpdatedAtDesc(statuses: Collection<DeliveryMissionRecordStatus>): List<DeliveryMission>
    @Query("""
        select m.id from DeliveryMission m
        where (m.status = :offered and m.updatedAt <= :offerCutoff)
           or (:includePickups = true and m.status = :accepted and coalesce(m.acceptedAt, m.updatedAt) <= :pickupCutoff)
        order by m.updatedAt asc, m.id asc
    """)
    fun findExpiryCandidateIds(
        offered: DeliveryMissionRecordStatus,
        offerCutoff: Instant,
        accepted: DeliveryMissionRecordStatus,
        pickupCutoff: Instant,
        includePickups: Boolean,
        page: Pageable,
    ): List<String>
}

interface DeliveryMissionIdempotencyKeyRepository : JpaRepository<DeliveryMissionIdempotencyKey, String> {
    fun findByIdempotencyKey(idempotencyKey: String): DeliveryMissionIdempotencyKey?
    fun findFirstByMissionIdAndEventTypeOrderByCreatedAtDesc(
        missionId: String,
        eventType: DeliveryMissionEvent,
    ): DeliveryMissionIdempotencyKey?
    fun findFirstByMissionIdAndActorUserIdAndEventTypeOrderByCreatedAtDesc(
        missionId: String,
        actorUserId: String,
        eventType: DeliveryMissionEvent,
    ): DeliveryMissionIdempotencyKey?
    @Query("""
        select report.createdAt from DeliveryMissionIdempotencyKey report
        where report.missionId = :missionId and report.eventType = :eventType
        order by report.createdAt
    """)
    fun findEventTimes(missionId: String, eventType: DeliveryMissionEvent): List<Instant>
    @Query("""
        select report.missionId as missionId, report.reportLatitude as latitude,
               report.reportLongitude as longitude, report.createdAt as reportedAt
        from DeliveryMissionIdempotencyKey report join report.mission mission
        where mission.id in :missionIds and mission.status = :status
          and report.eventType = :eventType and report.createdAt = mission.updatedAt
          and report.reportLatitude is not null and report.reportLongitude is not null
        order by report.id
    """)
    fun findCurrentReportPins(
        missionIds: Collection<String>,
        status: DeliveryMissionRecordStatus,
        eventType: DeliveryMissionEvent,
    ): List<CurrentDeliveryReportPin>
}

interface CurrentDeliveryReportPin {
    val missionId: String
    val latitude: Double
    val longitude: Double
    val reportedAt: Instant
}

interface DeliveryProblemResolutionRepository : JpaRepository<DeliveryProblemResolutionRecord, String> {
    fun findByMissionIdOrderByResolvedAtAsc(missionId: String): List<DeliveryProblemResolutionRecord>

    fun findByResolvedAtBetweenOrderByResolvedAtDescIdAsc(
        from: Instant, through: Instant, page: Pageable,
    ): List<DeliveryProblemResolutionRecord>

    fun countByResolvedAtBetween(from: Instant, through: Instant): Long
}

data class CreateDeliveryMissionCommand(
    val deliveryCode: String,
    val orderId: String,
    val merchantSubOrderId: String? = null,
    val deliveryMode: DeliveryMissionRecordMode,
    val destinationType: DeliveryMissionRecordDestination,
    val customerDeliveryFeeCfa: Int = 0,
    val courierFeeCfa: Int = 0,
    val shortfallCfa: Int = 0,
    val relayDestination: dev.orestegabo.sequo_api.domain.relay.RelayDestination? = null,
    val deliveryOption: DeliveryModeOffer? = null,
    val subscriberPriority: Boolean = false,
    val assignmentWorkforceType: DeliveryWorkforceType? = null,
    val assignmentReason: String? = null,
) {
    init {
        require(deliveryCode.isNotBlank() && orderId.isNotBlank()) { "Mission references cannot be blank." }
        require(customerDeliveryFeeCfa >= 0 && courierFeeCfa >= 0 && shortfallCfa >= 0) { "Mission amounts cannot be negative." }
    }
}

data class DeliveryMissionSnapshot(
    val id: String,
    val deliveryCode: String,
    val orderId: String,
    val merchantSubOrderId: String?,
    val courierId: String?,
    val deliveryMode: DeliveryMissionRecordMode,
    val status: DeliveryMissionRecordStatus,
    val destinationType: DeliveryMissionRecordDestination,
    val assignedAt: Instant?,
    val acceptedAt: Instant?,
    val pickupAt: Instant?,
    val deliveredAt: Instant?,
    val relayDepositedAt: Instant?,
    val customerDeliveryFeeCfa: Int,
    val courierFeeCfa: Int,
    val shortfallCfa: Int,
    val pickupProofMetadata: String?,
    val pickupProofActorId: String?,
    val dropoffProofMetadata: String?,
    val dropoffProofActorId: String?,
    val problemMetadata: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val packageCount: Int = 0,
    val pickupName: String? = null,
    val dropoffArea: String? = null,
    val homeDestination: HomeDeliveryDestination? = null,
    val relayDestination: dev.orestegabo.sequo_api.domain.relay.RelayDestination? = null,
    val deliveryOption: DeliveryModeOffer? = null,
    val subscriberPriority: Boolean = false,
    val assignmentWorkforceType: DeliveryWorkforceType? = null,
    val assignmentReason: String? = null,
    val pickupSource: String? = null,
    val dropoffName: String? = null,
    val publicReference: String? = null,
    val orderReference: String? = null,
    val merchantSubOrderReference: String? = null,
    val courierReference: String? = null,
    val relayReference: String? = null,
    val pickupProofActorReference: String? = null,
    val dropoffProofActorReference: String? = null,
    val pickupArea: String? = null,
    val offerAttempt: Long? = null,
    val assignmentAttempt: Long? = null,
    val pickupContactPhone: String? = null,
    val pickupReference: String? = null,
    val pickupSite: RiderPickupSiteSnapshot? = null,
    val operatorPickupRequired: Boolean = false,
    val deliveryPinRequired: Boolean? = null,
    val relayPointId: String? = null,
    val relayParcelReference: String? = null,
    val consolidationReceipt: RiderConsolidationReceiptSnapshot? = null,
    val incident: DeliveryIncidentSnapshot? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val journey: DeliveryAdminJourney? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val offerMap: RiderOfferMapSnapshot? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val offerOpenedAt: Instant? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val offerExpiresAt: Instant? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val offerServerTime: Instant? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val offerFareCfa: Int? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val operationsSupportPhone: String? = null,
)

data class RiderOfferMapSnapshot(
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val pickup: RiderOfferMapPoint?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val dropoff: RiderOfferMapPoint?,
)

data class RiderOfferMapPoint(val latitude: Double, val longitude: Double)

internal fun coarseOfferPoint(latitude: Double?, longitude: Double?): RiderOfferMapPoint? {
    if (latitude == null || longitude == null || !isInTogo(latitude, longitude)) return null
    // Each dimension spans 0.02 degrees, about 2.2 km around Lomé.
    val centerLatitude = (floor(latitude * 50) + 0.5) / 50
    val centerLongitude = (floor(longitude * 50) + 0.5) / 50
    return RiderOfferMapPoint(centerLatitude, centerLongitude).takeIf { isInTogo(it.latitude, it.longitude) }
}

data class RiderPickupSiteSnapshot(
    val city: String?,
    val neighborhood: String?,
    val landmark: String?,
    val latitude: Double?,
    val longitude: Double?,
    val streetAddress: String? = null,
)

data class DeliveryTrackingSnapshot(
    val deliveryCode: String,
    val orderId: String,
    val status: DeliveryMissionRecordStatus,
    val deliveryMode: DeliveryMissionRecordMode,
    val destinationType: DeliveryMissionRecordDestination,
    val courierAssigned: Boolean,
    val currentStep: String,
    val nextStep: String?,
    val terminal: Boolean,
    val acceptedAt: Instant?,
    val pickupAt: Instant?,
    val relayDepositedAt: Instant?,
    val deliveredAt: Instant?,
    val updatedAt: Instant,
    val relayDestination: dev.orestegabo.sequo_api.domain.relay.RelayDestination? = null,
    val deliveryOption: DeliveryModeOffer? = null,
    val subscriberPriority: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val assignmentWorkforceType: DeliveryWorkforceType? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val assignmentReason: String? = null,
    val publicReference: String? = null,
    val orderReference: String? = null,
    val relayReference: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val merchantId: String? = null,
) {
    internal fun customerView(merchantId: String? = null) = copy(
        assignmentWorkforceType = null,
        assignmentReason = null,
        merchantId = merchantId,
    )
}

data class DeliveryProblemResolutionSnapshot(
    val id: String,
    val missionId: String,
    val actorUserId: String,
    val action: DeliveryProblemResolutionAction,
    val replacementCourierId: String?,
    val reason: String,
    val resolvedAt: Instant,
    val actorReference: String? = null,
    val missionReference: String? = null,
    val replacementCourierReference: String? = null,
)

sealed class DeliveryMissionServiceResult {
    data class Success(val mission: DeliveryMissionSnapshot, val message: String) : DeliveryMissionServiceResult()
    data class Rejected(val code: String, val message: String) : DeliveryMissionServiceResult()
}

@Service
class DeliveryMissionService(
    private val repository: DeliveryMissionRepository,
    private val idempotencyKeys: DeliveryMissionIdempotencyKeyRepository,
    private val incidentPhotos: DeliveryIncidentPhotoRepository,
    private val problemResolutions: DeliveryProblemResolutionRepository,
    private val courierAvailability: CourierAvailabilityService,
    private val workflow: DeliveryMissionWorkflow,
    private val publisher: ApplicationEventPublisher,
    private val couriers: SettlementCourierRecordRepository,
    private val orders: CustomerOrderRecordRepository,
    private val lines: CustomerOrderLineRecordRepository,
    private val pendingCheckouts: PendingPaymentCheckoutRepository,
    private val merchantSubOrders: MerchantSubOrderRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val consolidationManifests: ConsolidationManifestRepository,
    private val consolidationReceivingSite: ConsolidationReceivingSite,
    private val relayParcels: RelayParcelRecordRepository,
    private val relayPoints: RelayPointRepository,
    private val administrativeUsers: dev.orestegabo.sequo_api.domain.auth.UserRepository,
    private val eligibility: CourierDispatchEligibility,
    private val pickupLookup: DeliveryMissionPickupLookup,
    private val offerDeclines: DeliveryOfferDeclineRepository,
    private val administrativeAudit: DeliveryAdminAudit,
    private val deliveryPins: DeliveryPinService,
    private val merchantCancellations: MerchantCancellationRepository,
    private val references: PublicReferenceRegistry? = null,
    @Value("\${sequo.delivery.mission-expiry-scheduler.offer-timeout-minutes:20}") offerTimeoutMinutes: Long = 20,
    @Value("\${sequo.rider.operations-support-phone:}") operationsSupportPhone: String = "",
) {
    private val objectMapper = ObjectMapper()
    private val transitionLogger = LoggerFactory.getLogger(DeliveryMissionService::class.java)
    private val riderOperationsSupportPhone = operationsSupportPhone.trim().takeIf(Regex("^\\+[1-9][0-9]{7,14}$")::matches)
    private val riderOfferTimeout = Duration.ofMinutes(offerTimeoutMinutes.also {
        require(it in 1..Duration.ofDays(30).toMinutes()) { "Rider offer timeout must be between one minute and 30 days." }
    })

    @Transactional(readOnly = true)
    fun courierIdForActor(userId: String): String? =
        couriers.findByUserId(userId)?.id ?: legacyCourierIdForActor(userId)

    private fun legacyCourierIdForActor(userId: String): String? {
        val legacy = couriers.findById(userId).orElse(null)
        return userId.takeIf { legacy?.userId == null || legacy.userId == userId }
    }


    @Transactional(readOnly = true)
    fun get(missionId: String): DeliveryMissionSnapshot? {
        require(missionId.isNotBlank()) { "missionId cannot be blank." }
        return find(missionId)?.let(::missionSnapshot)
    }

    @Transactional(readOnly = true)
    internal fun adminDetail(missionId: String, includeIncidentPhotoEvidence: Boolean = false): DeliveryMissionSnapshot? {
        require(missionId.isNotBlank()) { "missionId cannot be blank." }
        val mission = find(missionId) ?: return null
        val snapshot = missionSnapshot(mission)
        val incident = snapshot.incident?.let { activeIncident ->
            if (!includeIncidentPhotoEvidence) activeIncident
            else {
                val report = activeRiderReport(mission)
                activeIncident.copy(
                    location = report?.incidentLocation(),
                    photoEvidence = report?.id?.takeIf { activeIncident.photoAttached }?.let { id ->
                        incidentPhotos.findPhotoByteSize(id)?.let { DeliveryIncidentPhotoEvidence(id, it) }
                    },
                )
            }
        }
        return snapshot.copy(incident = incident, journey = deliveryJourney(mission, snapshot))
    }

    @Transactional(readOnly = true)
    internal fun adminIncidentPhoto(missionId: String, photoId: String): DeliveryIncidentPhotoRecord? {
        val mission = find(missionId)?.takeIf { it.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED } ?: return null
        if (activeRiderReport(mission)?.id != photoId) return null
        return incidentPhotos.findById(photoId).orElse(null)
    }

    private fun deliveryJourney(mission: DeliveryMission, snapshot: DeliveryMissionSnapshot): DeliveryAdminJourney {
        val part = merchantPart(mission)
        val order = orders.findById(mission.orderId).orElse(null)
        val consolidation = part == null && mission.merchantSubOrderId == null &&
            pickupLookup.finalConsolidationFor(mission.orderId, mission.deliveryCode) != null
        val sequoCheckpoint = deliveryJourneyPlace("SEQUO")
        val pickup = when {
            part != null -> {
                val seller = lines.findByOrderIdAndSellerIdOrderByLineIndexAsc(mission.orderId, part.merchantId).firstOrNull()
                deliveryJourneyPlace(seller?.sellerName)
            }
            consolidation -> consolidationReceivingSite.finalPickupSite()
                ?.let { deliveryJourneyPlace(it.name, it.neighborhood, it.city) } ?: sequoCheckpoint
            else -> pickupLookup.relayPickupFor(snapshot.id, mission.orderId)?.relayPoint?.journeyPlace()
        }
        val parcel = relayParcels.findByDeliveryMissionId(snapshot.id).singleOrNull()?.takeIf {
            (it.orderId == null || it.orderId == mission.orderId) &&
                (mission.relayPointId == null || it.relayPointId == mission.relayPointId)
        }
        val destination = when (mission.destinationType) {
            DeliveryMissionRecordDestination.RELAY_POINT -> snapshot.relayDestination
                ?.takeIf { mission.relayPointId == null || it.id == mission.relayPointId }
                ?.let { deliveryJourneyPlace(it.name, it.neighborhood, it.city) }
                ?: (parcel?.relayPoint ?: mission.relayPointId?.let { relayPoints.findById(it).orElse(null) })?.journeyPlace()
            DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> consolidationReceivingSite.receivingSite()
                ?.let { deliveryJourneyPlace(it.name, it.neighborhood, it.city) } ?: sequoCheckpoint
            DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> order?.let {
                pendingCheckouts.findByCheckoutIdAndCustomerId(it.checkoutId, it.customerId)?.requestPayload
            }?.let { runCatching { objectMapper.readPendingRequest(it).homeDestination }.getOrNull() }
                ?.let { deliveryJourneyPlace(null, it.area, it.city) }
        }
        val events = buildList {
            fun record(kind: DeliveryJourneyEventKind, at: Instant?, place: DeliveryJourneyPlace? = null) {
                if (at != null) add(DeliveryJourneyEvent(kind, at, place))
            }

            record(CREATED, mission.createdAt)
            record(ASSIGNED, mission.assignedAt)
            record(ACCEPTED, mission.acceptedAt)
            record(PICKED_UP, mission.pickupAt, if (consolidation) sequoCheckpoint else pickup)
            if (mission.destinationType == DeliveryMissionRecordDestination.RELAY_POINT) {
                record(REROUTED_TO_RELAY, mission.relayReroutedAt, destination)
                record(RECEIVED_AT_RELAY, mission.relayDepositedAt ?: parcel?.depositedAt, destination)
                when (parcel?.status) {
                    RelayParcelStatus.PickedUp -> record(COLLECTED_AT_RELAY, parcel.pickedUpAt ?: mission.deliveredAt, destination)
                    RelayParcelStatus.CollectedByCourier, RelayParcelStatus.CollectedBySequo ->
                        record(COLLECTED_FROM_RELAY, parcel.collectedAt, destination)
                    RelayParcelStatus.ReturnedToSeller -> record(RETURNED_TO_MERCHANT, parcel.collectedAt)
                    else -> if (mission.status == DeliveryMissionRecordStatus.RELEASED_BY_RELAY) {
                        record(COLLECTED_AT_RELAY, mission.deliveredAt, destination)
                    }
                }
            }
            if (mission.status == DeliveryMissionRecordStatus.HANDED_TO_SEQUO && part != null) {
                val history = consolidationManifests.findByOrderId(mission.orderId)?.historyJson
                val receipt = runCatching { readHistory(history) }.getOrDefault(emptyList())
                    .firstOrNull { it.action == "SEQUO_RECEIPT:${part.id}" }
                record(RECEIVED_BY_SEQUO, receipt?.createdAt, sequoCheckpoint)
            }
            if (mission.status == DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER) {
                record(DELIVERED, mission.deliveredAt, destination)
            }
            idempotencyKeys.findEventTimes(snapshot.id, DeliveryMissionEvent.ReportProblem).forEach {
                record(PROBLEM_REPORTED, it)
            }
            problemResolutions.findByMissionIdOrderByResolvedAtAsc(snapshot.id).forEach { resolution ->
                val kind = if (resolution.action == DeliveryProblemResolutionAction.CANCEL_MISSION) CANCELLED else PROBLEM_RESOLVED
                record(kind, resolution.resolvedAt)
            }
        }.sortedBy(DeliveryJourneyEvent::at)
        return DeliveryAdminJourney(pickup, destination, events)
    }

    private fun RelayPointRecord.journeyPlace() = deliveryJourneyPlace(name, neighborhood, city)

    @Transactional(readOnly = true)
    fun listForCourier(
        courierId: String,
        statuses: Set<DeliveryMissionRecordStatus> = activeCourierStatuses,
    ): List<DeliveryMissionSnapshot> {
        require(courierId.isNotBlank()) { "courierId cannot be blank." }
        return if (statuses.isEmpty()) {
            repository.findByCourierIdOrderByUpdatedAtDesc(courierId)
        } else {
            repository.findByCourierIdAndStatusInOrderByUpdatedAtDesc(courierId, statuses)
        }.map(::missionSnapshot)
    }

    @Transactional(readOnly = true)
    fun listOperational(
        statuses: Set<DeliveryMissionRecordStatus> = activeOperationalStatuses,
    ): List<DeliveryMissionSnapshot> {
        require(statuses.isNotEmpty()) { "At least one mission status is required." }
        val operational = repository.findByStatusInOrderByUpdatedAtDesc(statuses).map(::missionSnapshot)
        if (statuses != activeOperationalStatuses) return operational
        val unresolved = repository.findUnresolvedCancellationCandidates().map(::missionSnapshot).filter { it.incident != null }
        return (operational + unresolved).sortedByDescending { it.updatedAt }

    }

    @Transactional(readOnly = true)
    fun riderWorkAvailability(actorId: String): RiderWorkAvailability =
        riderWorkAvailability(couriers.findByUserId(actorId))

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun updateRiderWorkAvailability(actorId: String, availableForOffers: Boolean): RiderWorkAvailability {
        val courier = couriers.lockByUserId(actorId)
            ?: throw ApiStatusException(HttpStatus.NOT_FOUND, "A linked rider account is required to change availability.")
        if (eligibility.profileReason(courier) == RiderUnavailableReason.ACCOUNT_UNAVAILABLE) {
            throw ApiStatusException(HttpStatus.FORBIDDEN, "An active rider account is required to change availability.")
        }
        if (courier.availableForOffers != availableForOffers) {
            courier.availableForOffers = availableForOffers
            courier.updatedAt = Instant.now()
        }
        return riderWorkAvailability(courier)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun releaseExcludedPendingAssignments(actorId: String) {
        val courierId = couriers.findByUserId(actorId)?.id ?: return
        val pending = repository.findIdsByCourierAndStatuses(courierId, pendingAssignmentStatuses)
            .mapNotNull(repository::lockForAction)
        if (pending.isEmpty()) return
        // Preference writes have committed. Match the mission-first lock order used to assign and accept.
        if (couriers.lockByUserId(actorId)?.id != courierId) return
        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        pending.forEach { mission ->
            if (mission.courierId == courierId && mission.status in pendingAssignmentStatuses &&
                mission.acceptedAt == null && !mission.hasRecordedCustody() &&
                !eligibility.matchesPickup(courierId, mission) && merchantPart(mission)?.hasRecordedHandoff() != true
            ) {
                requeueForDispatch(mission, null, at)
            }
        }
    }

    private fun riderWorkAvailability(courier: CourierRecord?): RiderWorkAvailability {
        eligibility.profileReason(courier)?.let { reason ->
            return RiderWorkAvailability(
                canTakeNewWork = false,
                reason = reason,
                availableForOffers = courier?.availableForOffers ?: false,
                canChangeAvailability = reason != RiderUnavailableReason.ACCOUNT_UNAVAILABLE,
            )
        }
        val reservations = repository.findByCourierIdAndStatusInOrderByUpdatedAtDesc(
            requireNotNull(courier).id, eligibility.reservedStatuses,
        )
        // A rider can still accept their own single reserved offer, but cannot take another assignment.
        val reservedOffer = reservations.singleOrNull()?.takeIf {
            it.status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER && testBoundaryAllows(it.orderId, courier.id) &&
                eligibility.matchesPickup(courier.id, it)
        }
        val atCapacity = reservations.isNotEmpty() && reservedOffer == null
        return RiderWorkAvailability(
            canTakeNewWork = !atCapacity,
            reason = RiderUnavailableReason.AT_CAPACITY.takeIf { atCapacity },
            availableForOffers = courier.availableForOffers,
            canChangeAvailability = true,
        )
    }

    @Transactional(readOnly = true)
    fun listForRider(actorId: String, summary: Boolean = false): List<DeliveryMissionSnapshot> {
        require(actorId.isNotBlank()) { "actorId cannot be blank." }
        val courier = couriers.findByUserId(actorId)
        val resolvedCourierId = courier?.id ?: courierIdForActor(actorId) ?: return emptyList()
        val assigned = repository.findByCourierIdOrderByUpdatedAtDesc(resolvedCourierId)
        val profileAvailable = eligibility.profileReason(courier) == null
        val reservations = assigned.count { it.status in eligibility.reservedStatuses }
        val visibleAssigned = assigned.filter {
            it.status !in pendingAssignmentStatuses ||
                (profileAvailable && reservations == 1 && eligibility.matchesPickup(resolvedCourierId, it))
        }
        val availableOffers = if (courier != null && profileAvailable && reservations == 0) {
            repository.findSharedOffersForRider(DeliveryMissionRecordStatus.OFFERED_TO_COURIER, courier.id)
                .filter {
                    eligibility.matchesOpenOffer(courier, it.deliveryMode, it.subscriberPriority) &&
                        eligibility.matchesPickup(courier.id, it)
                }
        } else emptyList()
        val now = Instant.now()
        return (visibleAssigned + availableOffers)
            .filter { testBoundaryAllows(it.orderId, resolvedCourierId) }
            .filter { it.status != DeliveryMissionRecordStatus.OFFERED_TO_COURIER || now.isBefore(offerDeadline(it.updatedAt)) }
            .sortedByDescending { it.updatedAt }
            .map(::missionSnapshot)
            .map { riderRoute(it, actorId, includeRecipientDetails = !summary, offerServerTime = now) }
    }

    @Transactional(readOnly = true)
    fun canReadAsRider(mission: DeliveryMissionSnapshot, actorId: String): Boolean {
        val courierId = courierIdForActor(actorId) ?: return false
        val assigned = mission.courierId == courierId
        val openOffer = mission.courierId == null && mission.status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER
        if ((!assigned && !openOffer) || !testBoundaryAllows(mission.orderId, courierId)) return false
        if (mission.status !in pendingAssignmentStatuses) return true
        if (openOffer && mission.offerAttempt?.let {
                offerDeclines.existsByMissionIdAndOfferAttemptAndCourierId(mission.id, it, courierId)
            } == true
        ) return false
        val courier = couriers.findByUserId(actorId) ?: return false
        val record = find(mission.id) ?: return false
        return eligibility.rejection(courier, record) == null &&
            (!openOffer || eligibility.matchesOpenOffer(courier, mission.deliveryMode, mission.subscriberPriority))
    }

    private fun testBoundaryAllows(orderId: String, courierId: String): Boolean =
        testBoundaryAllows(orders.findById(orderId).orElse(null), courierId)

    private fun testBoundaryAllows(order: CustomerOrderRecord?, courierId: String): Boolean {
        val reference = order?.paymentReference.orEmpty()
        return dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(reference) == dev.orestegabo.sequo_api.domain.testaccess.isSeededTestRider(courierId)
    }

    @Transactional(readOnly = true)
    fun riderRoute(
        mission: DeliveryMissionSnapshot,
        actorId: String,
        includeRecipientDetails: Boolean = true,
        includePickupContact: Boolean = false,
        includeOfferMap: Boolean = false,
        offerServerTime: Instant = Instant.now(),
    ): DeliveryMissionSnapshot {
        val courierId = courierIdForActor(actorId)
        if(courierId != null && !testBoundaryAllows(mission.orderId,courierId)) throw org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN)
        val scopedMission = riderReadSnapshot(mission, summary = !includeRecipientDetails)
        val assigned = mission.courierId != null && mission.courierId == courierId
        val isOffered = mission.status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER
        if (!assigned && !(mission.courierId == null && isOffered)) {
            return scopedMission
        }
        val riderSnapshot = if (isOffered) scopedMission.copy(
            offerOpenedAt = mission.updatedAt,
            offerExpiresAt = offerDeadline(mission.updatedAt),
            offerServerTime = offerServerTime,
            offerFareCfa = mission.courierFeeCfa.takeIf { assigned && mission.assignmentWorkforceType == DeliveryWorkforceType.Freelancer },
        ) else scopedMission.copy(
            operationsSupportPhone = riderOperationsSupportPhone.takeIf {
                assigned && includePickupContact &&
                    (mission.status in riderReportableStatuses || mission.incident?.awaitingOperations == true)
            },
        )
        val order = orders.findById(mission.orderId).orElse(null) ?: return riderSnapshot
        val payload = pendingCheckouts.findById(order.checkoutId).orElse(null)?.requestPayload
        val destination = payload?.let { objectMapper.readPendingRequest(it).homeDestination }
        val subOrder = mission.merchantSubOrderId?.let { merchantSubOrders.findById(it).orElse(null) }
            ?.takeIf { it.orderId == order.id }
        val seller = subOrder?.let { lines.findByOrderIdAndSellerIdOrderByLineIndexAsc(order.id, it.merchantId).firstOrNull()?.sellerName }
        val storefront = subOrder?.merchantId?.let { storefronts.findById(it).orElse(null) }
            ?.takeIf { it.active }
        val storefrontArea = storefront?.area?.trim()?.takeIf(String::isNotBlank)
        val operatorOrigin = mission.merchantSubOrderId == null && mission.destinationType == DeliveryMissionRecordDestination.CUSTOMER_ADDRESS
        val finalConsolidation = if (operatorOrigin) pickupLookup.finalConsolidationFor(order.id, mission.deliveryCode) else null
        val relayPickup = if (operatorOrigin && finalConsolidation == null) pickupLookup.relayPickupFor(mission.id, order.id) else null
        val pickupSite = relayPickup?.relayPoint
        val pickupDetailsAllowed = includePickupContact && assigned && mission.status == DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER
        val finalPickupSite = if (pickupDetailsAllowed && finalConsolidation != null) {
            consolidationReceivingSite.finalPickupSite()
        } else null
        val merchantReference = mission.merchantSubOrderReference ?: subOrder?.subOrderCode
        val consolidationReceipt = if (includePickupContact && assigned &&
            mission.destinationType == DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION &&
            (mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER ||
                mission.status == DeliveryMissionRecordStatus.HANDED_TO_SEQUO)
        ) {
            val awaitingReceipt = mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER
            val receivingSite = if (awaitingReceipt && isConsolidationSellerPackage(order.id, subOrder?.id)) {
                consolidationReceivingSite.receivingSite()
            } else null
            RiderConsolidationReceiptSnapshot(merchantReference, awaitingReceipt, receivingSite)
        } else null
        val relayDestination = mission.relayDestination.takeIf {
            mission.destinationType == DeliveryMissionRecordDestination.RELAY_POINT
        }
        val assignedRelay = mission.relayPointId?.takeIf {
            mission.destinationType == DeliveryMissionRecordDestination.RELAY_POINT
        }
        val legacyRelay = assignedRelay?.takeIf { relayDestination == null }
            ?.let { relayPoints.findById(it).orElse(null) }
        val relayParcelReference = if (assigned && includePickupContact && assignedRelay != null &&
            (mission.status in setOf(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER,
                DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER) || mission.pickupAt != null || mission.relayDepositedAt != null)
        ) {
            val parcelId = relayParcels.findByDeliveryMissionId(mission.id).singleOrNull()?.id
                ?: relayDepositParcelId(mission.id)
            references.referenceOrNull(PublicReferenceKind.PARCEL, parcelId)
        } else null
        val offerMap = if (includeOfferMap && mission.status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER &&
            order.paymentStatus == PaymentValidationStatus.Validated && order.orderStatus == CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT
        ) {
            val pickup = if (finalConsolidation != null) {
                consolidationReceivingSite.finalPickupSite()?.let { coarseOfferPoint(it.latitude, it.longitude) }
            } else {
                coarseOfferPoint(pickupSite?.latitude, pickupSite?.longitude)
            }
            val dropoff = when (mission.destinationType) {
                DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> coarseOfferPoint(destination?.latitude, destination?.longitude)
                DeliveryMissionRecordDestination.RELAY_POINT -> when {
                    relayDestination != null -> coarseOfferPoint(relayDestination.latitude, relayDestination.longitude)
                    else -> coarseOfferPoint(legacyRelay?.latitude, legacyRelay?.longitude)
                }
                DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION ->
                    consolidationReceivingSite.receivingSite()?.let { coarseOfferPoint(it.latitude, it.longitude) }
            }
            RiderOfferMapSnapshot(pickup, dropoff).takeIf { pickup != null || dropoff != null }
        } else null
        return riderSnapshot.copy(
            packageCount = subOrder?.packageCount ?: if (finalConsolidation != null || relayPickup != null) 1 else mission.packageCount,
            merchantSubOrderReference = merchantReference,
            pickupName = if (finalConsolidation != null) finalPickupSite?.name ?: "SEQUO consolidation" else pickupSite?.name ?: seller,
            pickupArea = pickupSite?.let { listOfNotNull(it.neighborhood, it.city).distinct().joinToString(", ") } ?: storefrontArea,
            pickupContactPhone = storefront?.contactPhone?.trim()?.takeIf {
                it.isNotBlank() && pickupDetailsAllowed
            },
            pickupSource = when {
                finalConsolidation != null -> OperatorPickupSource.SEQUO_CONSOLIDATION.name
                relayPickup != null -> OperatorPickupSource.RELAY_POINT.name
                subOrder != null -> "MERCHANT"
                else -> null
            },
            pickupReference = if (pickupDetailsAllowed) {
                finalConsolidation?.let {
                    references.referenceOrNull(PublicReferenceKind.PACKAGE, it.id) ?: it.finalPackageId
                } ?: relayPickup?.let { references.referenceOrNull(PublicReferenceKind.PARCEL, it.id) }
            } else null,
            pickupSite = finalPickupSite?.let {
                RiderPickupSiteSnapshot(it.city, it.neighborhood, it.landmark, it.latitude, it.longitude, it.streetAddress)
            } ?: pickupSite?.takeIf { pickupDetailsAllowed }?.toPickupSiteSnapshot(),
            operatorPickupRequired = finalConsolidation != null || relayPickup != null,
            dropoffName = when (mission.destinationType) {
                DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> "SEQUO consolidation"
                DeliveryMissionRecordDestination.RELAY_POINT -> relayDestination?.name ?: legacyRelay?.name
                DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> null
            },
            dropoffArea = when (mission.destinationType) {
                DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> destination?.let { listOfNotNull(it.area, it.city) }
                DeliveryMissionRecordDestination.RELAY_POINT -> relayDestination?.let { listOfNotNull(it.neighborhood, it.city) }
                    ?: legacyRelay?.let { listOfNotNull(it.neighborhood, it.city) }
                DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> null
            }?.joinToString(", "),
            relayParcelReference = relayParcelReference,
            consolidationReceipt = consolidationReceipt,
            homeDestination = destination.takeIf {
                includeRecipientDetails && assigned && mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER &&
                    mission.destinationType == DeliveryMissionRecordDestination.CUSTOMER_ADDRESS
            },
            offerMap = offerMap,
        )
    }

    internal fun riderReadSnapshot(mission: DeliveryMissionSnapshot, summary: Boolean): DeliveryMissionSnapshot = with(mission) {
        val closed = status in riderHistoryStatuses && incident?.awaitingOperations != true
        if (!summary && !closed) return@with this
        copy(
            pickupProofMetadata = null,
            pickupProofActorId = null,
            pickupProofActorReference = null,
            dropoffProofMetadata = null,
            dropoffProofActorId = null,
            dropoffProofActorReference = null,
            problemMetadata = null,
            assignmentReason = null,
            incident = incident?.let { if (it.reasonCode == null) it.copy(note = null) else it },
            homeDestination = null,
            pickupContactPhone = null,
            pickupSite = null,
            consolidationReceipt = consolidationReceipt?.copy(receivingSite = null),
            dropoffName = dropoffName ?: relayDestination?.name,
            dropoffArea = dropoffArea ?: relayDestination?.let { listOfNotNull(it.neighborhood, it.city).joinToString(", ") },
            relayDestination = relayDestination.takeUnless { closed },
        )
    }

    @Transactional(readOnly = true)
    fun listProblemResolutions(missionId: String): List<DeliveryProblemResolutionSnapshot> {
        require(missionId.isNotBlank()) { "missionId cannot be blank." }
        return problemResolutions.findByMissionIdOrderByResolvedAtAsc(missionId).map { it.toSnapshot(references) }
    }

    @Transactional(readOnly = true)
    fun track(deliveryCode: String, orderId: String): DeliveryTrackingSnapshot? {
        require(deliveryCode.isNotBlank()) { "deliveryCode cannot be blank." }
        require(orderId.isNotBlank()) { "orderId cannot be blank." }
        return repository.findByDeliveryCodeAndOrderId(deliveryCode, orderId)?.toTrackingSnapshot(references)
    }

    @Transactional
    fun createManually(command: CreateDeliveryMissionCommand): DeliveryMissionSnapshot {
        // Manual creation must serialize with merchant cancellation just like readiness dispatch.
        val order = orders.lockForCompletion(command.orderId)
            ?: throw ApiStatusException(HttpStatus.NOT_FOUND, "Order is unavailable.")
        command.merchantSubOrderId?.let { subOrderId ->
            requireApiInput(merchantSubOrders.findOrderIdForAction(subOrderId) == order.id) {
                "The merchant sub-order does not belong to this order."
            }
        }
        val fingerprint = fingerprint(command)
        val existing = repository.findByDeliveryCode(command.deliveryCode)
        if (existing != null) {
            if (existing.orderId == order.id && existing.manualCreationFingerprint == fingerprint) return missionSnapshot(existing)
            throw manualCreationConflict(order.id, "The delivery code already identifies a different mission. Reload the order before retrying.")
        }
        if (command.merchantSubOrderId?.let(repository::existsByMerchantSubOrderId) == true) {
            throw manualCreationConflict(order.id, "This merchant sub-order already has a delivery mission.")
        }
        return try {
            createForOrder(command, order, Instant.now(), manualCreationFingerprint = fingerprint)
        } catch (failure: DataIntegrityViolationException) {
            val duplicateCode = generateSequence(failure.cause) { it.cause }
                .filterIsInstance<ConstraintViolationException>()
                .any { it.constraintName?.contains("uk_delivery_missions_code", ignoreCase = true) == true }
            if (!duplicateCode) throw failure
            throw manualCreationConflict(order.id, "The delivery code already identifies a different mission. Reload the order before retrying.")
        }
    }

    @Transactional
    fun create(command: CreateDeliveryMissionCommand, at: Instant = Instant.now()): DeliveryMissionSnapshot =
        createForOrder(command, orders.lockForCompletion(command.orderId), at)

    private fun createForOrder(command: CreateDeliveryMissionCommand, order: CustomerOrderRecord?, at: Instant,
        manualCreationFingerprint: String? = null): DeliveryMissionSnapshot {
        if (order?.orderStatus == CustomerOrderStatus.CANCELLED) {
            throw MerchantCancellationFailure(
                HttpStatus.CONFLICT, "merchant_cancellation_not_allowed", "A cancelled order cannot enter dispatch.",
            )
        }
        if (order != null && merchantCancellations.existsByOrderIdAndOutcome(order.id, MerchantCancellationOutcome.REVIEW_REQUESTED)) {
            throw MerchantCancellationFailure(
                HttpStatus.CONFLICT, "merchant_cancellation_review_required",
                "Sequo must review the merchant cancellation request before dispatch.",
            )
        }
        val mission = DeliveryMission(
            deliveryCode = command.deliveryCode,
            manualCreationFingerprint = manualCreationFingerprint,
            orderId = command.orderId,
            merchantSubOrderId = command.merchantSubOrderId,
            deliveryMode = command.deliveryMode,
            destinationType = command.destinationType,
            deliveryOptionPayload = command.deliveryOption?.let { objectMapper.writeValueAsString(it) },
            subscriberPriority = command.subscriberPriority,
            relayPointId = command.relayDestination?.id,
            relayDestinationPayload = command.relayDestination?.let { objectMapper.writeValueAsString(it) },
            customerDeliveryFeeCfa = command.customerDeliveryFeeCfa,
            courierFeeCfa = command.courierFeeCfa,
            freelancerFeeEstimateCfa = command.courierFeeCfa,
            shortfallCfa = command.shortfallCfa,
            createdAt = at,
            updatedAt = at,
        )
        if (manualCreationFingerprint != null) return missionSnapshot(repository.saveAndFlush(mission))
        return missionSnapshot(repository.save(mission))
    }

    private fun manualCreationConflict(orderId: String, message: String): ApiStatusException {
        transitionLogger.atWarn().addKeyValue("operation", "manual_mission_creation").addKeyValue("orderId", orderId)
            .addKeyValue("reasonCode", "mission_creation_conflict").addKeyValue("requestId", ApiRequestContext.currentId())
            .log("Delivery mission creation rejected")
        return ApiStatusException(HttpStatus.CONFLICT, message)
    }

    private fun fingerprint(value: Any): String =
        MessageDigest.getInstance("SHA-256").digest(objectMapper.writeValueAsBytes(value)).toHexString()

    private fun logTransitionFailure(missionId: String, event: DeliveryMissionEvent, result: DeliveryMissionServiceResult): DeliveryMissionServiceResult {
        if (result is DeliveryMissionServiceResult.Rejected) {
            transitionLogger.atWarn().addKeyValue("operation", event.name).addKeyValue("missionId", missionId)
                .addKeyValue("reasonCode", result.code).addKeyValue("requestId", ApiRequestContext.currentId())
                .log("Delivery transition rejected")
        }
        return result
    }

    @Transactional
    fun assignCourier(missionId: String, courierId: String, at: Instant = Instant.now()): DeliveryMissionServiceResult {
        if (courierId.isBlank()) return rejected("missing_courier", "Courier id is required.")
        if (courierAvailability.isPaused(courierId, at)) {
            return rejected("courier_paused", "Courier is paused and cannot receive delivery missions.")
        }
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (mission.status != DeliveryMissionRecordStatus.CREATED) return rejected("invalid_mission_state", "Only a new mission can be assigned.")
        refreshWorkforce(mission, courierId)
        mission.courierId = courierId
        mission.assignedAt = at
        mission.updatedAt = at
        return success(repository.save(mission), "Courier assigned to delivery mission.")
    }

    @Transactional
    fun reassignCourier(
        missionId: String,
        courierId: String,
        at: Instant = Instant.now(),
    ): DeliveryMissionServiceResult {
        if (courierId.isBlank()) return rejected("missing_courier", "Courier id is required.")
        if (courierAvailability.isPaused(courierId, at)) {
            return rejected("courier_paused", "Courier is paused and cannot receive delivery missions.")
        }
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (mission.status !in reassignableStatuses || mission.hasRecordedCustody() || hasMerchantHandoff(mission)) {
            return rejected("mission_not_reassignable", "Only missions that have not been picked up can be reassigned.")
        }

        refreshWorkforce(mission, courierId)
        mission.courierId = courierId
        mission.assignedAt = at
        mission.acceptedAt = null
        mission.status = DeliveryMissionRecordStatus.CREATED
        mission.updatedAt = at
        return success(repository.save(mission), "Courier reassigned; mission must be offered again.")
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun acceptForCourier(
        missionId: String,
        courierId: String,
        at: Instant? = null,
        allowOpenOffer: Boolean = true,
        expectedOfferAttempt: Long? = null,
    ): DeliveryMissionServiceResult {
        if (courierId.isBlank()) return rejected("missing_courier", "Courier id is required.")
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        // Load the current workforce and vehicle under the same row lock as operations edits and dispatch.
        val linkedCourier = couriers.lockByUserId(courierId)
        val resolvedCourierId = linkedCourier?.id ?: legacyCourierIdForActor(courierId)
            ?: return rejected("courier_scope_mismatch", "Courier account is unavailable.")
        if(!testBoundaryAllows(mission.orderId,resolvedCourierId)) return rejected("test_order_rider_boundary", "This rider cannot accept that order type.")
        if (mission.courierId == resolvedCourierId && mission.acceptedAt != null) {
            if (expectedOfferAttempt != null && mission.offerAttempt != expectedOfferAttempt) return offerUnavailable()
            return success(mission, "Courier acceptance was already recorded.")
        }
        if (mission.status != DeliveryMissionRecordStatus.OFFERED_TO_COURIER) {
            if (expectedOfferAttempt != null) return offerUnavailable()
            return rejected("invalid_mission_transition", "Only offered missions can be accepted by a rider.")
        }
        if (mission.courierId != resolvedCourierId && (mission.courierId != null || !allowOpenOffer)) {
            return rejected("courier_scope_mismatch", "Only the assigned courier can accept this mission.")
        }
        if (expectedOfferAttempt != null && mission.offerAttempt != expectedOfferAttempt) return offerUnavailable()
        val evaluatedAt = at ?: Instant.now()
        if (!evaluatedAt.isBefore(offerDeadline(mission.updatedAt))) {
            return rejected("offer_expired", "The response window for this offer has ended.")
        }
        if (offerDeclines.existsByMissionIdAndOfferAttemptAndCourierId(missionId, mission.offerAttempt, resolvedCourierId)) {
            return rejected("offer_declined", "You already declined this offer.")
        }
        val courier = linkedCourier
            ?: return rejected("courier_unavailable", "An active linked courier account is required for a new assignment.")
        eligibility.rejection(courier, mission, evaluatedAt)?.let { return it }
        if (mission.courierId == null && !eligibility.matchesOpenOffer(courier, mission.deliveryMode, mission.subscriberPriority)) {
            return rejected("courier_fleet_mismatch", "This courier is not eligible for this delivery mode.")
        }

        val result = workflow.transition(
            DeliveryMissionTransitionRequest(
                currentStatus = mission.status.toWorkflowStatus(),
                event = DeliveryMissionEvent.CourierAccepts,
                destinationType = mission.destinationType.toWorkflowType(),
            )
        )
        if (!result.accepted) return rejected("invalid_mission_transition", result.reason)

        if (mission.courierId == null) refreshWorkforce(mission, resolvedCourierId, "Rider accepted an open offer.")
        // Timestamp columns retain microseconds. The acknowledgement and a retry must return the same instant.
        val acceptedAt = evaluatedAt.truncatedTo(ChronoUnit.MICROS)
        mission.courierId = resolvedCourierId
        mission.assignedAt = mission.assignedAt ?: acceptedAt
        mission.status = result.nextStatus.toRecordStatus()
        mission.acceptedAt = acceptedAt
        mission.updatedAt = acceptedAt
        return success(repository.save(mission), result.reason)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun declineForCourier(missionId: String, actorId: String, offerAttempt: Long, at: Instant? = null): Boolean {
        if (offerAttempt <= 0 || actorId.isBlank()) return false
        val mission = repository.lockForAction(missionId) ?: return false
        val linkedCourier = couriers.lockByUserId(actorId)
        val courierId = linkedCourier?.id ?: legacyCourierIdForActor(actorId) ?: return false
        if (!testBoundaryAllows(mission.orderId, courierId)) return false
        if (offerDeclines.existsByMissionIdAndOfferAttemptAndCourierId(missionId, offerAttempt, courierId)) return true
        if (mission.status != DeliveryMissionRecordStatus.OFFERED_TO_COURIER || mission.offerAttempt != offerAttempt) return false
        val evaluatedAt = at ?: Instant.now()
        if (!evaluatedAt.isBefore(offerDeadline(mission.updatedAt))) return false
        if (mission.acceptedAt != null || mission.pickupAt != null || mission.relayDepositedAt != null || mission.deliveredAt != null) {
            return false
        }

        val targetedCourier = mission.courierId
        if (targetedCourier == null) {
            val courier = linkedCourier ?: return false
            if (eligibility.rejection(courier, mission, evaluatedAt) != null ||
                !eligibility.matchesOpenOffer(courier, mission.deliveryMode, mission.subscriberPriority)
            ) return false
        } else if (targetedCourier != courierId) {
            return false
        }

        offerDeclines.save(DeliveryOfferDecline(missionId = missionId, offerAttempt = offerAttempt, courierId = courierId, declinedAt = evaluatedAt))
        if (targetedCourier != null) {
            requeueForDispatch(mission, null, evaluatedAt)
        }
        return true
    }

    private fun offerDeadline(openedAt: Instant): Instant = openedAt.plus(riderOfferTimeout)

    private fun offerUnavailable() = rejected("offer_unavailable", "This offer is no longer available.")

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun releaseForRider(
        missionId: String,
        actorId: String,
        assignmentAttempt: Long,
        reason: String,
        at: Instant = Instant.now(),
    ): Boolean {
        require(assignmentAttempt >= 0) { "assignmentAttempt cannot be negative." }
        val safeReason = ApiInputPolicy.requiredShortText(reason, "reason", 1000)
        val mission = repository.lockForAction(missionId) ?: return false
        val courierId = couriers.lockByUserId(actorId)?.id ?: legacyCourierIdForActor(actorId) ?: return false
        if (!testBoundaryAllows(mission.orderId, courierId)) return false
        administrativeAudit.riderReleaseReason(missionId, actorId, assignmentAttempt)?.let {
            return it == safeReason
        }
        if (mission.courierId != courierId || mission.offerAttempt != assignmentAttempt ||
            mission.status != DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER ||
            mission.hasRecordedCustody() || hasMerchantHandoff(mission)
        ) return false

        requeueForDispatch(mission, null, at)
        administrativeAudit.recordRiderRelease(missionId, actorId, assignmentAttempt, safeReason, at)
        return true
    }

    @Transactional(readOnly = true)
    fun hasRiderReleaseReceipt(missionId: String, actorId: String, assignmentAttempt: Long): Boolean {
        require(assignmentAttempt >= 0) { "assignmentAttempt cannot be negative." }
        return administrativeAudit.riderReleaseReason(missionId, actorId, assignmentAttempt) != null
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun expireStaleMissions(
        evaluatedAt: Instant = Instant.now(),
        offerTimeout: Duration? = null,
        pickupTimeout: Duration = Duration.ofMinutes(45),
        limit: Int = 100,
        includePickups: Boolean = true,
        releaseExpiredOfferAssignment: Boolean = false,
    ): List<DeliveryMissionSnapshot> {
        val effectiveOfferTimeout = offerTimeout ?: riderOfferTimeout
        require(!effectiveOfferTimeout.isZero && !effectiveOfferTimeout.isNegative) { "Offer timeout must be positive." }
        require(!pickupTimeout.isZero && !pickupTimeout.isNegative) { "Pickup timeout must be positive." }
        require(limit in 1..200) { "Expiry scan limit must be between 1 and 200." }

        return repository.findExpiryCandidateIds(
            offered = DeliveryMissionRecordStatus.OFFERED_TO_COURIER,
            offerCutoff = evaluatedAt.minus(effectiveOfferTimeout),
            accepted = DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER,
            pickupCutoff = evaluatedAt.minus(pickupTimeout),
            includePickups = includePickups,
            page = PageRequest.of(0, limit),
        ).mapNotNull { id ->
            repository.lockForAction(id)?.takeIf {
                includePickups || it.status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER
            }?.expireIfStale(evaluatedAt, effectiveOfferTimeout, pickupTimeout, releaseExpiredOfferAssignment)
        }
    }

    @Transactional
    fun cancel(
        missionId: String,
        actorId: String,
        reason: String,
        at: Instant = Instant.now(),
    ): DeliveryMissionServiceResult =
        adminTransition(
            missionId = missionId,
            actorId = actorId,
            event = DeliveryMissionEvent.Cancel,
            reason = reason,
            at = at,
            metadataPrefix = "cancelled",
        )

    @Transactional
    fun reportRiderProblem(
        missionId: String,
        actorId: String,
        request: RiderDeliveryIncidentRequest,
        at: Instant = Instant.now(),
    ): DeliveryMissionServiceResult = recordRiderProblem(missionId, actorId, request, at)

    @Transactional
    internal fun reportRiderProblemWithPhoto(
        missionId: String,
        actorId: String,
        request: RiderDeliveryIncidentRequest,
        photos: List<MultipartFile>,
        evidenceSource: String,
        at: Instant = Instant.now(),
    ): DeliveryMissionServiceResult {
        val photo = photos.singleOrNull()
            ?: return rejected("invalid_incident_photo", "Attach one photo taken in Sequo Rider.")
        return recordRiderProblem(missionId, actorId, request, at) {
            requireRiderCameraCapture(evidenceSource)
            readRiderCameraPhoto(photo)
        }
    }

    private fun recordRiderProblem(
        missionId: String,
        actorId: String,
        request: RiderDeliveryIncidentRequest,
        at: Instant,
        preparePhoto: (() -> RiderCameraPhoto)? = null,
    ): DeliveryMissionServiceResult {
        val key = request.idempotencyKey?.takeIf(String::isNotBlank)
        if (key != null && key.length > 128) {
            return rejected("invalid_idempotency_key", "Idempotency key must be 1-128 characters.")
        }
        val reasonCode = request.reasonCode?.let { supplied ->
            DeliveryIncidentReason.entries.firstOrNull { it.name == supplied }
                ?: return rejected("invalid_problem_reason", "Choose a supported issue reason.")
        }
        val note = request.note?.trim()?.takeIf(String::isNotBlank)
        val reason = if (reasonCode != null) listOfNotNull(reasonCode.operationsLabel, note).joinToString("\n")
            else request.reason?.trim().orEmpty()
        if (reason.isBlank() || reason.length > 1000 || '\u0000' in reason || (note?.length ?: 0) > 500 ||
            (reasonCode == DeliveryIncidentReason.OTHER && note == null)
        ) {
            return rejected("invalid_problem_reason", "A valid issue reason and concise note are required.")
        }
        if (request.location?.isValid() == false) {
            return rejected("invalid_incident_location", "Provide valid latitude, longitude and any reported accuracy.")
        }
        if (request.hasAdditionalEvidence() && (key == null || request.expectedUpdatedAt == null || reasonCode == null)) {
            return rejected("incident_context_required", "Refresh the mission and select a reason before sharing roadside details.")
        }
        if (preparePhoto != null && (key == null || request.expectedUpdatedAt == null || reasonCode == null || note == null)) {
            return rejected("invalid_incident_photo", "Refresh the mission and include a reason and note with the photo.")
        }

        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        val courierId = courierIdForActor(actorId)
        if (courierId == null || !testBoundaryAllows(mission.orderId, courierId)) {
            return rejected("courier_scope_mismatch", "Only the assigned courier can report this issue.")
        }
        key?.let(idempotencyKeys::findByIdempotencyKey)?.let { report ->
            if (report.actorUserId != actorId && mission.courierId != courierId) {
                return rejected("courier_scope_mismatch", "Only the assigned courier can report this issue.")
            }
            if (report.missionId != missionId || report.actorUserId != actorId ||
                report.eventType != DeliveryMissionEvent.ReportProblem) {
                return rejected("idempotency_key_conflict", "This retry differs from the recorded issue.")
            }
            val retryFingerprint = request.problemFingerprint(reason, preparePhoto?.invoke()?.originalDigest)
            if ((report.requestFingerprint != null && report.requestFingerprint != retryFingerprint) ||
                (report.requestFingerprint == null && (preparePhoto != null || request.hasAdditionalEvidence()))
            ) return rejected("idempotency_key_conflict", "This retry differs from the recorded issue.")
            if (mission.courierId != courierId) {
                return rejected("incident_assignment_released", "Read the recorded issue outcome.")
            }
            return success(mission, "Delivery issue already recorded.")
        }
        if (mission.courierId != courierId) {
            return rejected("courier_scope_mismatch", "Only the assigned courier can report this issue.")
        }
        if (request.expectedUpdatedAt != null && request.expectedUpdatedAt != mission.updatedAt) {
            return rejected("incident_route_changed", "Refresh the mission before reporting this issue.")
        }
        if (mission.status !in riderReportableStatuses) {
            return rejected("invalid_mission_transition", "Only active pickup or delivery missions can report a field issue.")
        }
        val holder = currentParcelHolder(mission, merchantPart(mission))
        val confirmedRiderPickup = mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER &&
            mission.pickupAt != null && holder == DeliveryParcelHolder.RIDER
        if (reasonCode == DeliveryIncidentReason.PACKAGE_LOST && !confirmedRiderPickup) {
            return rejected("incident_pickup_required", "Report a lost parcel only after a pickup has been confirmed.")
        }
        if (request.requestParcelTransfer == true && (!confirmedRiderPickup || reasonCode == DeliveryIncidentReason.PACKAGE_LOST)) {
            return rejected("incident_transfer_unavailable", "A transfer request requires a confirmed pickup and a parcel available for handoff.")
        }
        val photo = preparePhoto?.invoke()
        val reportedAt = at.truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val result = transitionAuthorized(
            missionId, actorId, DeliveryMissionEvent.ReportProblem, null, false, false, false, reason, reportedAt,
        )
        if (result is DeliveryMissionServiceResult.Rejected) return result
        val report = idempotencyKeys.save(DeliveryMissionIdempotencyKey(
            idempotencyKey = key ?: "incident-${java.util.UUID.randomUUID()}",
            missionId = missionId,
            actorUserId = actorId,
            eventType = DeliveryMissionEvent.ReportProblem,
            createdAt = reportedAt,
            requestFingerprint = request.problemFingerprint(reason, photo?.originalDigest),
            reportHolder = holder,
            reportReasonCode = reasonCode,
            reportLatitude = request.location?.latitude,
            reportLongitude = request.location?.longitude,
            reportAccuracyMeters = request.location?.accuracyMeters,
            reportParcelTransferRequested = request.requestParcelTransfer == true,
        ))
        if (photo != null) {
            idempotencyKeys.flush()
            incidentPhotos.save(DeliveryIncidentPhotoRecord(requireNotNull(report.id), photo.bytes.size, photo.bytes))
        }
        return success(mission, "Delivery issue reported.")
    }

    @Transactional(readOnly = true)
    fun riderIncidentReceipt(missionId: String, actorId: String, key: String?): RiderIncidentReceipt? {
        val report = if (key == null) {
            idempotencyKeys.findFirstByMissionIdAndActorUserIdAndEventTypeOrderByCreatedAtDesc(
                missionId, actorId, DeliveryMissionEvent.ReportProblem,
            )
        } else {
            if (key.isBlank() || key.length > 128) return null
            idempotencyKeys.findByIdempotencyKey(key)
        } ?: return null
        if (report.missionId != missionId || report.actorUserId != actorId || report.eventType != DeliveryMissionEvent.ReportProblem) return null
        val mission = find(missionId) ?: return null
        val courierId = courierIdForActor(actorId) ?: return null
        if (!testBoundaryAllows(mission.orderId, courierId)) return null
        val active = if (mission.courierId == courierId &&
            (mission.updatedAt == report.createdAt || mission.status == DeliveryMissionRecordStatus.CANCELLED)
        ) {
            incidentSnapshot(mission, merchantPart(mission))?.copy(
                location = report.incidentLocation().takeIf { key != null && mission.updatedAt == report.createdAt },
            )
        } else null
        val resolved = problemResolutions.findByMissionIdOrderByResolvedAtAsc(missionId)
            .firstOrNull { it.resolvedAt.isAfter(report.createdAt) }
        val assignmentReleased = resolved != null && active?.holder != DeliveryParcelHolder.RIDER &&
            (resolved.action == DeliveryProblemResolutionAction.CANCEL_MISSION || resolved.replacementCourierId != courierId)
        return RiderIncidentReceipt(
            assignmentReleased, active, report.id?.let(incidentPhotos::existsById) == true,
            requestParcelTransfer = report.reportParcelTransferRequested,
        )
    }

    @Transactional
    fun forceProblem(
        missionId: String,
        actorId: String,
        reason: String,
        at: Instant = Instant.now(),
    ): DeliveryMissionServiceResult =
        adminTransition(
            missionId = missionId,
            actorId = actorId,
            event = DeliveryMissionEvent.ReportProblem,
            reason = reason,
            at = at,
            metadataPrefix = "admin_problem",
        )

    @Transactional
    fun resolveProblem(
        missionId: String,
        actorId: String,
        action: DeliveryProblemResolutionAction,
        reason: String,
        replacementCourierId: String? = null,
        at: Instant = Instant.now(),
    ): DeliveryMissionServiceResult {
        if (actorId.isBlank()) return rejected("missing_actor", "Actor id is required.")
        if (reason.isBlank() || reason.length > 1000) return rejected("invalid_resolution_reason", "Resolution reason must be 1-1000 characters.")
        if (replacementCourierId != null && replacementCourierId.isBlank()) return rejected("invalid_replacement_courier", "Replacement courier id cannot be blank.")

        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (mission.status != DeliveryMissionRecordStatus.PROBLEM_REPORTED) {
            return rejected("mission_not_in_problem", "Only missions in problem state can be resolved.")
        }

        assignmentCloseBlock(mission)?.let { return it }
        when (action) {
            DeliveryProblemResolutionAction.REQUEUE_FOR_DISPATCH -> {
                requeueForDispatch(mission, replacementCourierId, at)
                mission.problemMetadata = "resolved_requeued by $actorId: $reason"
            }
            DeliveryProblemResolutionAction.CANCEL_MISSION -> {
                mission.status = DeliveryMissionRecordStatus.CANCELLED
                mission.problemMetadata = "resolved_cancelled by $actorId: $reason"
            }
        }
        mission.updatedAt = at
        problemResolutions.save(
            DeliveryProblemResolutionRecord(
                missionId = requireNotNull(mission.id),
                actorUserId = actorId,
                action = action,
                replacementCourierId = replacementCourierId,
                reason = reason,
                resolvedAt = at,
            )
        )
        return success(repository.save(mission), "Delivery problem resolved.")
    }

    @Transactional
    fun lockDelivery(missionId: String, courierId: String): DeliveryMissionServiceResult {
        val mission = lockMissionForCustomerProof(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (mission.courierId == null || mission.courierId != courierIdForActor(courierId)) return rejected("courier_scope_mismatch", "Only the assigned courier can update this mission.")
        if (!testBoundaryAllows(mission.orderId, requireNotNull(mission.courierId))) {
            return rejected("test_order_rider_boundary", "This rider cannot deliver that order type.")
        }
        return success(mission, "Delivery mission locked.")
    }

    @Transactional(propagation = Propagation.MANDATORY)
    internal fun lockMissionForCustomerProof(missionId: String): DeliveryMission? {
        val orderId = repository.orderReference(missionId) ?: return null
        // Completion and credential issuance serialize with other holder actions at the order first.
        orders.lockForCompletion(orderId)
        return repository.lockForAction(missionId)
    }

    @Transactional
    fun validateDirectDeliveryAttempt(
        missionId: String,
        actorId: String,
    ): DeliveryMissionServiceResult {
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (mission.courierId == null || mission.courierId != courierIdForActor(actorId)) {
            return rejected("courier_scope_mismatch", "Only the assigned courier can update this mission.")
        }
        if (mission.status != DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER) {
            return rejected("invalid_mission_transition", "Package must be picked up before direct delivery.")
        }
        if (mission.destinationType != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS) {
            return rejected("unsupported_delivery_destination", "Only customer-address missions can be delivered directly.")
        }
        return success(mission, "Direct delivery attempt can proceed.")
    }

    @Transactional
    fun transitionIdempotent(
        missionId: String,
        actorId: String,
        event: DeliveryMissionEvent,
        idempotencyKey: String?,
        proof: String? = null,
        deliveryPinValidated: Boolean = false,
        relayPickupValidated: Boolean = false,
        identityValidated: Boolean = false,
        problemReason: String? = null,
        at: Instant = Instant.now(),
        receivedPackageCount: Int? = null,
        expectedAssignmentAt: Instant? = null,
    ): DeliveryMissionServiceResult {
        val key = idempotencyKey?.takeUnless(String::isBlank)
        if (key != null && key.length > 128) return logTransitionFailure(missionId, event,
            rejected("invalid_idempotency_key", "Idempotency key must be 1-128 characters."))
        val mission = if (event == DeliveryMissionEvent.CourierPicksUpFromSeller) lockMissionForCustomerProof(missionId)
            else repository.lockForAction(missionId)
        if (mission == null) return logTransitionFailure(missionId, event,
            rejected("mission_not_found", "Delivery mission was not found."))
        val fingerprint = key?.let {
            // Older clients omit these pickup fields. A supplied value still has to match the receipt.
            val isPickup = event == DeliveryMissionEvent.CourierPicksUpFromSeller
            val packCount = receivedPackageCount ?: if (isPickup) merchantPart(mission)?.packageCount else null
            val assignmentAt = expectedAssignmentAt ?: if (isPickup) mission.acceptedAt ?: mission.assignedAt else null
            fingerprint(listOf(proof, deliveryPinValidated, relayPickupValidated, identityValidated,
                problemReason, packCount, assignmentAt?.toString()))
        }
        key?.let(idempotencyKeys::findByIdempotencyKey)?.let { receipt ->
            val replay = replayReceipt(missionId, actorId, event, receipt)
            if (replay is DeliveryMissionServiceResult.Success) {
                val matches = receipt.requestFingerprint?.let { it == fingerprint } ?: when (event) {
                    DeliveryMissionEvent.CourierPicksUpFromSeller -> proof == replay.mission.pickupProofMetadata &&
                        (expectedAssignmentAt == null || expectedAssignmentAt == (mission.acceptedAt ?: mission.assignedAt)) &&
                        (receivedPackageCount == null || (replay.mission.merchantSubOrderId != null && receivedPackageCount > 0 &&
                            receivedPackageCount == replay.mission.packageCount))
                    DeliveryMissionEvent.CourierDepositsAtRelay -> proof == mission.relayDepositProofMetadata
                    DeliveryMissionEvent.CourierDeliversToCustomer, DeliveryMissionEvent.RelayReleasesToCustomer ->
                        proof == replay.mission.dropoffProofMetadata
                    DeliveryMissionEvent.ReportProblem -> problemReason == replay.mission.problemMetadata
                    else -> true
                }
                if (!matches) return logTransitionFailure(missionId, event,
                    rejected("idempotency_key_conflict", "This retry differs from the recorded delivery operation."))
            }
            return logTransitionFailure(missionId, event, replay)
        }

        val result = transitionAuthorized(
            missionId, actorId, event, proof, deliveryPinValidated, relayPickupValidated, identityValidated,
            problemReason, at, receivedPackageCount = receivedPackageCount, expectedAssignmentAt = expectedAssignmentAt,
        )
        if (result is DeliveryMissionServiceResult.Success && key != null) {
            idempotencyKeys.save(
                DeliveryMissionIdempotencyKey(
                    idempotencyKey = key,
                    missionId = missionId,
                    actorUserId = actorId,
                    eventType = event,
                    createdAt = at.truncatedTo(ChronoUnit.MICROS),
                    requestFingerprint = fingerprint,
                )
            )
        }
        return logTransitionFailure(missionId, event, result)
    }

    @Transactional(readOnly = true)
    fun replayIdempotentOperation(
        missionId: String,
        actorId: String,
        event: DeliveryMissionEvent,
        idempotencyKey: String?,
    ): DeliveryMissionServiceResult? {
        if (idempotencyKey.isNullOrBlank()) return null
        if (idempotencyKey.length > 128) {
            return rejected("invalid_idempotency_key", "Idempotency key must be 1-128 characters.")
        }
        val existing = idempotencyKeys.findByIdempotencyKey(idempotencyKey) ?: return null
        return replayReceipt(missionId, actorId, event, existing)
    }

    private fun replayReceipt(missionId: String, actorId: String, event: DeliveryMissionEvent,
        existing: DeliveryMissionIdempotencyKey): DeliveryMissionServiceResult {
        if (existing.missionId != missionId || existing.eventType != event || existing.actorUserId != actorId) {
            return rejected("idempotency_key_conflict", "Idempotency key was already used for a different delivery operation.")
        }
        val mission = find(existing.missionId)
            ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (event in courierScopedEvents && (mission.courierId == null || mission.courierId != courierIdForActor(actorId))) {
            return rejected("courier_scope_mismatch", "Only the assigned courier can replay this mission.")
        }
        if (event == DeliveryMissionEvent.CourierPicksUpFromSeller &&
            !testBoundaryAllows(mission.orderId, requireNotNull(mission.courierId))
        ) return rejected("test_order_rider_boundary", "This rider cannot collect that order type.")
        return success(mission, "Idempotent delivery operation replayed.")
    }

    @Transactional
    fun transition(missionId: String, actorId: String, event: DeliveryMissionEvent, proof: String? = null, deliveryPinValidated: Boolean = false, relayPickupValidated: Boolean = false, identityValidated: Boolean = false, problemReason: String? = null, at: Instant = Instant.now()): DeliveryMissionServiceResult {
        if (event == DeliveryMissionEvent.CourierPicksUpFromSeller && lockMissionForCustomerProof(missionId) == null) {
            return rejected("mission_not_found", "Delivery mission was not found.")
        }
        return transitionAuthorized(missionId, actorId, event, proof, deliveryPinValidated, relayPickupValidated, identityValidated, problemReason, at)
    }

    /** Called only by a holder-scoped service that records its own custody event in the same transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun completeOperatorPickup(
        missionId: String,
        courierId: String,
        assignmentAttempt: Long,
        operatorId: String,
        proof: String,
        source: OperatorPickupSource,
        at: Instant,
    ): DeliveryMissionServiceResult {
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (mission.status != DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER || mission.courierId != courierId ||
            mission.offerAttempt != assignmentAttempt || mission.hasRecordedCustody() || operatorPickupSource(mission) != source
        ) return rejected("operator_pickup_unavailable", "This pickup is unavailable for the selected rider.")
        if (!testBoundaryAllows(mission.orderId, courierId)) {
            return rejected("test_order_rider_boundary", "This rider cannot collect that order type.")
        }
        return transitionAuthorized(
            missionId, operatorId, DeliveryMissionEvent.CourierPicksUpFromSeller, proof,
            false, false, false, null, at, operatorPickup = true,
        )
    }

    /** SEQUO can confirm physical relay receipt after an actual rider pickup; the real staff actor is retained. */
    @Transactional
    fun sequoDepositsAtRelay(missionId: String, actorId: String, proof: String, at: Instant = Instant.now()): DeliveryMissionServiceResult {
        val actor = administrativeUsers.findById(actorId).orElse(null)
        require(actor != null && actor.active && actor.status.canAuthenticate() &&
            actor.roles.any { it in dev.orestegabo.sequo_api.domain.auth.RoleGroups.AdminOnly }) { "An active administrator is required." }
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        require(mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER && mission.pickupAt != null &&
            mission.destinationType == DeliveryMissionRecordDestination.RELAY_POINT && proof.isNotBlank()) {
            "Recorded rider pickup and actual physical relay receipt are required."
        }
        return transitionAuthorized(missionId, actorId, DeliveryMissionEvent.CourierDepositsAtRelay, proof,
            false, false, false, null, at, sequoRelayDeposit = true)
    }

    private fun transitionAuthorized(missionId: String, actorId: String, event: DeliveryMissionEvent, proof: String?,
        deliveryPinValidated: Boolean, relayPickupValidated: Boolean, identityValidated: Boolean, problemReason: String?,
        at: Instant, sequoRelayDeposit: Boolean = false, receivedPackageCount: Int? = null,
        operatorPickup: Boolean = false, expectedAssignmentAt: Instant? = null): DeliveryMissionServiceResult {
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (!sequoRelayDeposit && !operatorPickup && event in courierScopedEvents &&
            (mission.courierId == null || mission.courierId != courierIdForActor(actorId))
        ) {
            return rejected("courier_scope_mismatch", "Only the assigned courier can update this mission.")
        }
        if (event == DeliveryMissionEvent.CourierDeliversToCustomer) {
            if (!testBoundaryAllows(mission.orderId, requireNotNull(mission.courierId))) {
                return rejected("test_order_rider_boundary", "This rider cannot deliver that order type.")
            }
            if (mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER &&
                requiresDeliveryPin(mission) && !deliveryPinValidated
            ) {
                return rejected("delivery_pin_required", "Confirm the recipient's delivery PIN before handing over the parcel.")
            }
        }
        val riderPickup = event == DeliveryMissionEvent.CourierPicksUpFromSeller && !operatorPickup
        if (riderPickup && expectedAssignmentAt != null && expectedAssignmentAt != (mission.acceptedAt ?: mission.assignedAt)) {
            return rejected("pickup_assignment_changed", "Refresh the mission before confirming pickup for this assignment.")
        }
        if (riderPickup && operatorPickupSource(mission) != null) {
            return rejected("pickup_operator_confirmation_required", "The current package holder must confirm pickup.")
        }
        if (event == DeliveryMissionEvent.RelayReleasesToCustomer &&
            relayParcels.findByDeliveryMissionId(missionId).any {
                it.riderPickupMissionId != null && it.status != RelayParcelStatus.PickedUp
            }
        ) {
            return rejected("relay_parcel_reserved_for_rider", "Recorded relay customer custody is required for this release.")
        }
        if (proof != null && proof.isNotBlank() && event in proofEvents && proofAlreadySubmitted(mission, event)) {
            return rejected("proof_already_submitted", "Proof for this delivery step was already submitted.")
        }
        val result = workflow.transition(
            DeliveryMissionTransitionRequest(
                currentStatus = mission.status.toWorkflowStatus(),
                event = event,
                destinationType = mission.destinationType.toWorkflowType(),
                proofProvided = !proof.isNullOrBlank(),
                deliveryPinValidated = deliveryPinValidated,
                relayPickupCodeValidated = relayPickupValidated,
                identityValidated = identityValidated,
                problemReason = problemReason,
            )
        )
        if (!result.accepted) return rejected("invalid_mission_transition", result.reason)
        val recordedAt = at.truncatedTo(ChronoUnit.MICROS)
        if (riderPickup) {
            recordMerchantPickup(mission, receivedPackageCount, recordedAt)?.let { return it }
        }
        mission.status = result.nextStatus.toRecordStatus()
        mission.updatedAt = recordedAt
        when (event) {
            DeliveryMissionEvent.CourierAccepts -> mission.acceptedAt = recordedAt
            DeliveryMissionEvent.CourierPicksUpFromSeller -> { mission.pickupAt = recordedAt; mission.pickupProofMetadata = proof; mission.pickupProofActorId = actorId }
            DeliveryMissionEvent.CourierDeliversToCustomer,
            DeliveryMissionEvent.RelayReleasesToCustomer -> { mission.deliveredAt = recordedAt; mission.dropoffProofMetadata = proof; mission.dropoffProofActorId = actorId }
            DeliveryMissionEvent.CourierDepositsAtRelay -> { mission.relayDepositedAt = recordedAt; mission.relayDepositProofMetadata = proof; mission.relayDepositProofActorId = actorId }
            DeliveryMissionEvent.ReportProblem -> mission.problemMetadata = problemReason
            DeliveryMissionEvent.OfferToCourier -> mission.offerAttempt++
            DeliveryMissionEvent.Cancel -> Unit
        }
        val saved = repository.save(mission)
        val collectedSubOrderId = saved.merchantSubOrderId
        if (event == DeliveryMissionEvent.CourierPicksUpFromSeller &&
            saved.destinationType == DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION &&
            collectedSubOrderId != null
        ) {
            publisher.publishEvent(
                ConsolidationPackageCollectedEvent(
                    orderId = saved.orderId,
                    subOrderId = collectedSubOrderId,
                    collectedAt = recordedAt,
                    actorUserId = actorId,
                )
            )
        }
        if (event in setOf(DeliveryMissionEvent.CourierDeliversToCustomer, DeliveryMissionEvent.CourierDepositsAtRelay,
                DeliveryMissionEvent.RelayReleasesToCustomer)) publisher.publishEvent(
            dev.orestegabo.sequo_api.domain.settlement.DeliverySettlementReadyEvent(requireNotNull(saved.id)))
        if (event == DeliveryMissionEvent.ReportProblem) publishProblemEvent(saved)
        if (event == DeliveryMissionEvent.OfferToCourier) {
            publishRiderMissionEvent(saved, NotificationEventType.RIDER_MISSION_OFFERED,
                "rider-offer:${saved.offerAttempt}", offerAttempt = saved.offerAttempt)
        }
        return success(saved, result.reason)
    }

    private fun adminTransition(
        missionId: String,
        actorId: String,
        event: DeliveryMissionEvent,
        reason: String,
        at: Instant,
        metadataPrefix: String,
    ): DeliveryMissionServiceResult {
        if (actorId.isBlank()) return rejected("missing_actor", "Actor id is required.")
        if (reason.isBlank()) return rejected("missing_reason", "A reason is required.")
        val mission = repository.lockForAction(missionId) ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (event == DeliveryMissionEvent.Cancel) {
            assignmentCloseBlock(mission, allowRecordedRelayReturn = true)?.let { return it }
        }
        if (event == DeliveryMissionEvent.ReportProblem && hasActiveLostParcelReport(mission)) {
            return rejected("parcel_loss_under_review", "The recorded lost parcel is still under review.")
        }
        val result = workflow.transition(
            DeliveryMissionTransitionRequest(
                currentStatus = mission.status.toWorkflowStatus(),
                event = event,
                destinationType = mission.destinationType.toWorkflowType(),
                problemReason = reason,
            )
        )
        if (!result.accepted) return rejected("invalid_mission_transition", result.reason)

        mission.status = result.nextStatus.toRecordStatus()
        mission.problemMetadata = "$metadataPrefix by $actorId: $reason"
        mission.updatedAt = at
        val saved = repository.save(mission)
        if (event == DeliveryMissionEvent.ReportProblem) publishProblemEvent(saved)
        return success(saved, result.reason)
    }

    private fun find(id: String) = repository.findById(id).orElse(null)

    private fun hasMerchantHandoff(mission: DeliveryMission): Boolean =
        mission.merchantSubOrderId?.let(merchantSubOrders::lockForAction)?.hasRecordedHandoff() == true

    private fun isConsolidationSellerPackage(orderId: String, subOrderId: String?): Boolean {
        if (subOrderId == null) return false
        val manifest = consolidationManifests.findByOrderId(orderId) ?: return false
        return objectMapper.readTree(manifest.sellerPackagesJson).any { it.path("subOrderId").asText() == subOrderId }
    }

    private fun operatorPickupSource(mission: DeliveryMission): OperatorPickupSource? {
        if (mission.merchantSubOrderId != null || mission.destinationType != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS) return null
        return when {
            pickupLookup.finalConsolidationFor(mission.orderId, mission.deliveryCode) != null -> OperatorPickupSource.SEQUO_CONSOLIDATION
            pickupLookup.relayPickupFor(requireNotNull(mission.id), mission.orderId) != null -> OperatorPickupSource.RELAY_POINT
            else -> null
        }
    }

    private fun recordMerchantPickup(
        mission: DeliveryMission,
        receivedPackageCount: Int?,
        at: Instant,
    ): DeliveryMissionServiceResult.Rejected? {
        // Rider pickup has already locked the order before the mission, like other custody actions.
        val part = mission.merchantSubOrderId?.let(merchantSubOrders::lockForAction)
        val order = orders.findById(mission.orderId).orElse(null)
        if (!testBoundaryAllows(order, requireNotNull(mission.courierId))) {
            return rejected("test_order_rider_boundary", "This rider cannot collect that order type.")
        }
        if (order?.route == dev.orestegabo.sequo_api.domain.order.OrderRoute.Pickup) {
            return rejected("customer_pickup_confirmation_required", "The customer confirms collection separately.")
        }
        if (mission.merchantSubOrderId == null) {
            if (merchantCancellations.existsByOrderIdAndOutcome(mission.orderId, MerchantCancellationOutcome.REVIEW_REQUESTED)) {
                return rejected("merchant_cancellation_review_required", "Sequo must review this order before pickup.")
            }
            return if (receivedPackageCount == null) null else pickupPackageCountMismatch()
        }
        if (part == null || part.orderId != mission.orderId ||
            order?.paymentStatus != PaymentValidationStatus.Validated ||
            order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT || part.packageCount <= 0 ||
            (part.status != MerchantSubOrderStatus.PACKED_READY && part.status != MerchantSubOrderStatus.HANDED_TO_COURIER)
        ) return rejected("merchant_pickup_not_ready", "The merchant parcel is not ready for handoff.")
        if (merchantCancellations.existsBySubOrderIdAndOutcome(requireNotNull(part.id), MerchantCancellationOutcome.REVIEW_REQUESTED)) {
            return rejected("merchant_cancellation_review_required", "Sequo must review this merchant part before pickup.")
        }
        if (mission.destinationType != order.merchantFulfillmentMode(mission.destinationType).riderDestination() ||
            (mission.destinationType == DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION &&
                consolidationManifests.findByOrderId(order.id)?.hasReadySellerHandoff(part, objectMapper) != true)) {
            return rejected("merchant_pickup_route_unavailable", "The package is not ready for collection on this route.")
        }
        if (receivedPackageCount != null && (receivedPackageCount <= 0 || receivedPackageCount != part.packageCount)) {
            return pickupPackageCountMismatch()
        }
        if (part.status == MerchantSubOrderStatus.PACKED_READY || part.handedToCourierAt == null) {
            part.applyTransition(
                MerchantSubOrderStatus.HANDED_TO_COURIER,
                MerchantFulfillmentEvent.CourierCollectsPackage,
                packageCount = part.packageCount,
                occurredAt = at,
                rejectionReason = null,
            )
        }
        return null
    }

    private fun pickupPackageCountMismatch() =
        rejected("pickup_package_count_mismatch", "The received package count does not match the merchant parcel.")

    private fun requeueForDispatch(mission: DeliveryMission, replacementCourierId: String?, at: Instant) {
        if (replacementCourierId != null) {
            refreshWorkforce(mission, replacementCourierId)
        } else {
            mission.assignmentWorkforceType = null
            mission.assignmentReason = null
        }
        mission.status = DeliveryMissionRecordStatus.CREATED
        mission.courierId = replacementCourierId
        mission.assignedAt = replacementCourierId?.let { at }
        mission.acceptedAt = null
        mission.updatedAt = at
    }

    private fun proofAlreadySubmitted(mission: DeliveryMission, event: DeliveryMissionEvent) =
        when (event) {
            DeliveryMissionEvent.CourierPicksUpFromSeller -> mission.pickupProofMetadata != null
            DeliveryMissionEvent.CourierDeliversToCustomer,
            DeliveryMissionEvent.RelayReleasesToCustomer -> mission.dropoffProofMetadata != null
            DeliveryMissionEvent.CourierDepositsAtRelay -> mission.relayDepositProofMetadata != null
            else -> false
        }
    private fun refreshWorkforce(mission: DeliveryMission, courierId: String, reason: String = "Explicit staff assignment.") {
        val courier = couriers.findById(courierId).orElse(null)
        require(courier == null || courier.status == "ACTIVE") { "Courier is unavailable." }
        val estimate = mission.freelancerFeeEstimateCfa ?: mission.courierFeeCfa
        mission.freelancerFeeEstimateCfa = estimate
        mission.assignmentWorkforceType = when (courier?.workforceType?.uppercase()) {
            "SEQUO_SALARIED", "SEQUOSALARIED", "SALARIED" -> DeliveryWorkforceType.SequoSalaried
            "FREELANCER", "INDEPENDENT" -> DeliveryWorkforceType.Freelancer
            else -> null
        }
        mission.assignmentReason = reason
        mission.courierFeeCfa = if (mission.assignmentWorkforceType == DeliveryWorkforceType.SequoSalaried) 0 else estimate
        mission.shortfallCfa = if (mission.assignmentWorkforceType == DeliveryWorkforceType.SequoSalaried) 0 else (estimate - mission.customerDeliveryFeeCfa).coerceAtLeast(0)
    }

    private fun merchantPart(mission: DeliveryMission): MerchantSubOrder? =
        mission.merchantSubOrderId?.let { merchantSubOrders.findById(it).orElse(null) }
            ?.takeIf { it.orderId == mission.orderId }

    private fun activeRiderReport(mission: DeliveryMission): DeliveryMissionIdempotencyKey? =
        idempotencyKeys.findFirstByMissionIdAndEventTypeOrderByCreatedAtDesc(
            requireNotNull(mission.id), DeliveryMissionEvent.ReportProblem,
        )?.takeIf { it.createdAt == mission.updatedAt }

    internal fun hasActiveLostParcelReport(mission: DeliveryMission): Boolean =
        mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED &&
            activeRiderReport(mission)?.reportReasonCode == DeliveryIncidentReason.PACKAGE_LOST

    private fun assignmentCloseBlock(
        mission: DeliveryMission,
        allowRecordedRelayReturn: Boolean = false,
    ): DeliveryMissionServiceResult.Rejected? {
        val parcels = relayParcels.findByDeliveryMissionId(requireNotNull(mission.id))
        // The authorized relay seller-return transaction records custody before closing its delivery.
        if (allowRecordedRelayReturn && parcels.singleOrNull()?.status == RelayParcelStatus.ReturnedToSeller) return null
        val report = if (mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED) activeRiderReport(mission) else null
        val part = mission.merchantSubOrderId?.let(merchantSubOrders::lockForAction)?.takeIf { it.orderId == mission.orderId }
        return assignmentCloseBlock(mission, part, parcels, report) { currentParcelHolder(mission, part, parcels) }
    }

    private fun assignmentCloseBlock(
        mission: DeliveryMission,
        part: MerchantSubOrder?,
        parcels: List<RelayParcelRecord>,
        report: DeliveryMissionIdempotencyKey?,
        holder: () -> DeliveryParcelHolder,
    ): DeliveryMissionServiceResult.Rejected? {
        if (mission.hasRecordedCustody() || part?.hasRecordedHandoff() == true ||
            report?.reportHolder == DeliveryParcelHolder.RIDER ||
            parcels.any { it.status != RelayParcelStatus.Created }
        ) {
            return rejected("mission_already_in_custody", "Keep this mission open until the parcel's custody is resolved.")
        }
        // An operations no-show before any acceptance can still be resolved as before.
        if (mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED &&
            (mission.acceptedAt != null || report != null) && holder() == DeliveryParcelHolder.UNKNOWN
        ) {
            return rejected("incident_holder_unknown", "Confirm who holds the parcel before closing this assignment.")
        }
        return null
    }

    private fun currentParcelHolder(
        mission: DeliveryMission,
        part: MerchantSubOrder?,
        parcels: List<RelayParcelRecord> = relayParcels.findByDeliveryMissionId(requireNotNull(mission.id)),
    ): DeliveryParcelHolder {
        val missionId = requireNotNull(mission.id)
        if (parcels.size > 1) return DeliveryParcelHolder.UNKNOWN
        val deposited = parcels.singleOrNull()
        if (deposited != null) {
            return when {
                deposited.status.awaitingPickup ||
                    (deposited.status == RelayParcelStatus.Problem && deposited.depositedAt != null) -> DeliveryParcelHolder.RELAY
                deposited.status == RelayParcelStatus.ReturnedToSeller -> DeliveryParcelHolder.MERCHANT
                deposited.status == RelayParcelStatus.CollectedBySequo -> DeliveryParcelHolder.SEQUO
                else -> DeliveryParcelHolder.UNKNOWN
            }
        }
        if (mission.deliveredAt != null) return DeliveryParcelHolder.UNKNOWN
        if (mission.relayDepositedAt != null) return DeliveryParcelHolder.RELAY
        if (mission.destinationType == DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION &&
            mission.dropoffProofActorId != null && !mission.dropoffProofMetadata.isNullOrBlank()
        ) return DeliveryParcelHolder.SEQUO
        val reserved = pickupLookup.relayPickupFor(missionId, mission.orderId)
        if (reserved?.status?.awaitingPickup == true) return DeliveryParcelHolder.RELAY
        if (reserved?.status == RelayParcelStatus.CollectedByCourier ||
            mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER ||
            mission.pickupAt != null || mission.pickupProofActorId != null || !mission.pickupProofMetadata.isNullOrBlank() ||
            part?.hasRecordedHandoff() == true
        ) return DeliveryParcelHolder.RIDER
        if (pickupLookup.finalConsolidationFor(mission.orderId, mission.deliveryCode)?.sequoCustodyAt != null) return DeliveryParcelHolder.SEQUO
        return if (part != null) DeliveryParcelHolder.MERCHANT else DeliveryParcelHolder.UNKNOWN
    }

    internal fun incidentForQueue(mission: DeliveryMission): DeliveryIncidentSnapshot? =
        incidentSnapshot(mission, merchantPart(mission))

    private fun incidentSnapshot(mission: DeliveryMission, part: MerchantSubOrder?): DeliveryIncidentSnapshot? {
        if (mission.status != DeliveryMissionRecordStatus.PROBLEM_REPORTED &&
            mission.status != DeliveryMissionRecordStatus.CANCELLED
        ) return null
        val report = activeRiderReport(mission)
        val parcels = relayParcels.findByDeliveryMissionId(requireNotNull(mission.id))
        val current = currentParcelHolder(mission, part, parcels)
        val holder = if (current == DeliveryParcelHolder.UNKNOWN || current == DeliveryParcelHolder.MERCHANT) {
            report?.reportHolder?.takeIf { it == DeliveryParcelHolder.RIDER } ?: current
        } else current
        // Historical cancellations that retained the parcel still require custody recovery.
        if (mission.status == DeliveryMissionRecordStatus.CANCELLED && holder != DeliveryParcelHolder.RIDER) return null
        val nextAction = when {
            report?.reportReasonCode == DeliveryIncidentReason.PACKAGE_LOST -> DeliveryIncidentNextAction.CONTACT_OPERATIONS
            holder == DeliveryParcelHolder.RIDER -> DeliveryIncidentNextAction.KEEP_PARCEL_AND_CONTACT_OPERATIONS
            holder == DeliveryParcelHolder.UNKNOWN -> DeliveryIncidentNextAction.CONTACT_OPERATIONS
            else -> DeliveryIncidentNextAction.WAIT_FOR_OPERATIONS
        }
        return DeliveryIncidentSnapshot(
            holder = holder,
            nextAction = nextAction,
            canResolveBeforePickup = mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED &&
                assignmentCloseBlock(mission, part, parcels, report) { current } == null,
            reasonCode = report?.reportReasonCode,
            note = mission.problemMetadata?.let {
                if (report?.reportReasonCode != null) it.substringAfter('\n', "").takeIf(String::isNotBlank) else it
            },
            reportedAt = report?.createdAt ?: mission.updatedAt.takeIf { mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED },
            photoAttached = report?.id?.let(incidentPhotos::existsById) == true,
            requestParcelTransfer = report?.reportParcelTransferRequested == true,
        )
    }

    internal fun missionSnapshot(mission: DeliveryMission): DeliveryMissionSnapshot {
        val subOrder = merchantPart(mission)
        val finalPackage = mission.merchantSubOrderId == null &&
            mission.destinationType == DeliveryMissionRecordDestination.CUSTOMER_ADDRESS &&
            pickupLookup.finalConsolidationFor(mission.orderId, mission.deliveryCode) != null
        val snapshot = mission.toSnapshot(references)
        return snapshot.copy(
            packageCount = subOrder?.packageCount ?: if (finalPackage) 1 else 0,
            incident = incidentSnapshot(mission, subOrder),
            assignmentAttempt = snapshot.assignmentAttempt.takeUnless { subOrder?.hasRecordedHandoff() == true },
            deliveryPinRequired = if (mission.status == DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER ||
                mission.status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER
            ) requiresDeliveryPin(mission) else null,
        )
    }

    private fun requiresDeliveryPin(mission: DeliveryMission): Boolean =
        mission.destinationType == DeliveryMissionRecordDestination.CUSTOMER_ADDRESS &&
            (orders.findById(mission.orderId).orElse(null)?.paymentStatus == PaymentValidationStatus.Validated ||
                deliveryPins.isRequiredForMission(requireNotNull(mission.id)))

    private fun success(mission: DeliveryMission, message: String) = DeliveryMissionServiceResult.Success(missionSnapshot(mission), message)
    private fun rejected(code: String, message: String) = DeliveryMissionServiceResult.Rejected(code, message)

    companion object {
        val activeCourierStatuses = setOf(
            DeliveryMissionRecordStatus.CREATED,
            DeliveryMissionRecordStatus.OFFERED_TO_COURIER,
            DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER,
            DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER,
            DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY,
            DeliveryMissionRecordStatus.PROBLEM_REPORTED,
        )
        val activeOperationalStatuses = activeCourierStatuses
        private val riderReportableStatuses = setOf(
            DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER,
            DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER,
        )
        private val pendingAssignmentStatuses = setOf(
            DeliveryMissionRecordStatus.CREATED,
            DeliveryMissionRecordStatus.OFFERED_TO_COURIER,
        )
        val reassignableStatuses = setOf(
            DeliveryMissionRecordStatus.CREATED,
            DeliveryMissionRecordStatus.OFFERED_TO_COURIER,
            DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER,
        )
        val courierScopedEvents = setOf(
            DeliveryMissionEvent.CourierAccepts,
            DeliveryMissionEvent.CourierPicksUpFromSeller,
            DeliveryMissionEvent.CourierDeliversToCustomer,
            DeliveryMissionEvent.CourierDepositsAtRelay,
            DeliveryMissionEvent.ReportProblem,
        )
        val proofEvents = setOf(
            DeliveryMissionEvent.CourierPicksUpFromSeller,
            DeliveryMissionEvent.CourierDeliversToCustomer,
            DeliveryMissionEvent.CourierDepositsAtRelay,
            DeliveryMissionEvent.RelayReleasesToCustomer,
        )
    }

    private fun DeliveryMission.expireIfStale(
        evaluatedAt: Instant,
        offerTimeout: Duration,
        pickupTimeout: Duration,
        releaseExpiredOfferAssignment: Boolean,
    ): DeliveryMissionSnapshot? {
        val (startedAt, timeout, reason) = when (status) {
            DeliveryMissionRecordStatus.OFFERED_TO_COURIER -> Triple(
                updatedAt,
                offerTimeout,
                "Courier offer expired before acceptance.",
            )
            DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER -> Triple(
                acceptedAt ?: updatedAt,
                pickupTimeout,
                "Courier accepted mission but did not pick up before deadline.",
            )
            else -> return null
        }
        if (evaluatedAt.isBefore(startedAt.plus(timeout))) return null

        if (releaseExpiredOfferAssignment && status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER) {
            requeueForDispatch(this, null, evaluatedAt)
        }
        status = DeliveryMissionRecordStatus.PROBLEM_REPORTED
        problemMetadata = "auto_no_show at $evaluatedAt: $reason"
        updatedAt = evaluatedAt
        val saved = repository.save(this)
        publishProblemEvent(saved)
        return missionSnapshot(saved)
    }

    internal fun publishRiderRelayReroute(mission: DeliveryMission) {
        publishRiderMissionEvent(mission, NotificationEventType.RIDER_MISSION_UPDATED,
            "relay-rerouted:${requireNotNull(mission.relayReroutedAt)}")
    }

    private fun publishProblemEvent(mission: DeliveryMission) {
        publishRiderMissionEvent(mission, NotificationEventType.DELIVERY_PROBLEM_REPORTED,
            "delivery-problem:${mission.updatedAt}")
    }

    private fun publishRiderMissionEvent(
        mission: DeliveryMission,
        eventType: NotificationEventType,
        eventSuffix: String,
        offerAttempt: Long? = null,
    ) {
        val courierId = mission.courierId ?: return
        val userId = couriers.findById(courierId).orElse(null)?.userId ?: return
        val user = administrativeUsers.findById(userId).orElse(null) ?: return
        if (!user.active || !user.status.canAuthenticate() || RoleCode.COURIER !in user.roles) return

        val missionId = requireNotNull(mission.id)
        val messagePayload = buildMap<String, Any> {
            put("missionId", missionId)
            references.referenceOrNull(PublicReferenceKind.DELIVERY, missionId)?.let { put("missionReference", it) }
            offerAttempt?.let { put("offerAttempt", it) }
        }
        publisher.publishEvent(
            NotificationWorkflowEvent(
                eventId = "$missionId:$eventSuffix",
                eventType = eventType,
                aggregateType = "DELIVERY_MISSION",
                aggregateId = missionId,
                payload = objectMapper.writeValueAsString(
                    mapOf(
                        "riderUserIds" to listOf(userId),
                        "actionUrl" to "sequo://rider/missions/$missionId",
                        "messagePayload" to messagePayload,
                    )
                ),
            )
        )
    }
}

fun DeliveryMission.toSnapshot(references: PublicReferenceRegistry? = null) =
    DeliveryMissionSnapshot(
        id = requireNotNull(id),
        deliveryCode = deliveryCode,
        publicReference = references.referenceOrNull(PublicReferenceKind.DELIVERY, id),
        orderReference = references.referenceOrNull(PublicReferenceKind.ORDER, orderId),
        merchantSubOrderReference = references.referenceOrNull(PublicReferenceKind.MERCHANT_ORDER, merchantSubOrderId),
        courierReference = references.referenceOrNull(PublicReferenceKind.COURIER, courierId),
        relayReference = references.referenceOrNull(PublicReferenceKind.RELAY, relayPointId),
        relayPointId = relayPointId.takeIf { destinationType == DeliveryMissionRecordDestination.RELAY_POINT },
        pickupProofActorReference = references.referenceOrNull(PublicReferenceKind.USER, pickupProofActorId),
        dropoffProofActorReference = references.referenceOrNull(PublicReferenceKind.USER, dropoffProofActorId),
        orderId = orderId,
        merchantSubOrderId = merchantSubOrderId,
        courierId = courierId,
        deliveryMode = deliveryMode,
        status = status,
        offerAttempt = offerAttempt.takeIf { status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER },
        assignmentAttempt = offerAttempt.takeIf {
            status == DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER && courierId != null && !hasRecordedCustody()
        },
        destinationType = destinationType,
        assignedAt = assignedAt,
        acceptedAt = acceptedAt,
        pickupAt = pickupAt,
        deliveredAt = deliveredAt,
        relayDepositedAt = relayDepositedAt,
        customerDeliveryFeeCfa = customerDeliveryFeeCfa,
        courierFeeCfa = courierFeeCfa,
        shortfallCfa = shortfallCfa,
        pickupProofMetadata = pickupProofMetadata,
        pickupProofActorId = pickupProofActorId,
        dropoffProofMetadata = dropoffProofMetadata,
        dropoffProofActorId = dropoffProofActorId,
        problemMetadata = problemMetadata,
        createdAt = createdAt,
        updatedAt = updatedAt,
        deliveryOption = deliveryOptionPayload?.let(::readDeliveryModeOffer),
        subscriberPriority = subscriberPriority,
        assignmentWorkforceType = assignmentWorkforceType,
        assignmentReason = assignmentReason,
        relayDestination = relayDestinationPayload?.let { dev.orestegabo.sequo_api.domain.relay.readRelayDestination(it) },
    )

internal fun DeliveryMission.hasRecordedCustody(): Boolean =
    pickupAt != null || pickupProofMetadata != null || pickupProofActorId != null ||
        relayDepositedAt != null || relayDepositProofMetadata != null || relayDepositProofActorId != null ||
        deliveredAt != null || dropoffProofMetadata != null || dropoffProofActorId != null

private fun MerchantSubOrder.hasRecordedHandoff(): Boolean =
    handedToCourierAt != null || status == MerchantSubOrderStatus.HANDED_TO_COURIER

internal fun RelayPointRecord.toPickupSiteSnapshot(): RiderPickupSiteSnapshot {
    val lat = latitude
    val lon = longitude
    val validPin = lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0
    return RiderPickupSiteSnapshot(city, neighborhood, landmark, lat.takeIf { validPin }, lon.takeIf { validPin })
}

fun DeliveryProblemResolutionRecord.toSnapshot(references: PublicReferenceRegistry? = null) =
    DeliveryProblemResolutionSnapshot(
        id = requireNotNull(id),
        missionId = missionId,
        actorReference = references.referenceOrNull(PublicReferenceKind.USER, actorUserId),
        missionReference = references.referenceOrNull(PublicReferenceKind.DELIVERY, missionId),
        replacementCourierReference = references.referenceOrNull(PublicReferenceKind.COURIER, replacementCourierId),
        actorUserId = actorUserId,
        action = action,
        replacementCourierId = replacementCourierId,
        reason = reason,
        resolvedAt = resolvedAt,
    )

internal fun DeliveryMission.toTrackingSnapshot(references: PublicReferenceRegistry? = null) =
    DeliveryTrackingSnapshot(
        deliveryCode = deliveryCode,
        publicReference = references.referenceOrNull(PublicReferenceKind.DELIVERY, id),
        orderReference = references.referenceOrNull(PublicReferenceKind.ORDER, orderId),
        relayReference = references.referenceOrNull(PublicReferenceKind.RELAY, relayPointId),
        orderId = orderId,
        status = status,
        deliveryMode = deliveryMode,
        destinationType = destinationType,
        courierAssigned = courierId != null,
        currentStep = status.customerFacingStep(destinationType),
        nextStep = status.nextCustomerFacingStep(destinationType),
        terminal = status in trackingTerminalStatuses,
        acceptedAt = acceptedAt,
        pickupAt = pickupAt,
        relayDepositedAt = relayDepositedAt,
        deliveredAt = deliveredAt,
        updatedAt = updatedAt,
        deliveryOption = deliveryOptionPayload?.let(::readDeliveryModeOffer),
        subscriberPriority = subscriberPriority,
        assignmentWorkforceType = assignmentWorkforceType,
        assignmentReason = assignmentReason,
        relayDestination = relayDestinationPayload?.let { dev.orestegabo.sequo_api.domain.relay.readRelayDestination(it) },
    )

private val riderHistoryStatuses = setOf(
    DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY,
    DeliveryMissionRecordStatus.RELEASED_BY_RELAY,
    DeliveryMissionRecordStatus.HANDED_TO_SEQUO,
    DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER,
    DeliveryMissionRecordStatus.CANCELLED,
)

private val trackingTerminalStatuses = setOf(
    DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER,
    DeliveryMissionRecordStatus.RELEASED_BY_RELAY,
    DeliveryMissionRecordStatus.HANDED_TO_SEQUO,
    DeliveryMissionRecordStatus.PROBLEM_REPORTED,
    DeliveryMissionRecordStatus.CANCELLED,
)

private fun DeliveryMissionRecordStatus.customerFacingStep(destination: DeliveryMissionRecordDestination): String =
    when (this) {
        DeliveryMissionRecordStatus.CREATED -> "Preparing dispatch"
        DeliveryMissionRecordStatus.OFFERED_TO_COURIER -> "Waiting for courier acceptance"
        DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER -> "Courier assigned"
        DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER -> when (destination) {
            DeliveryMissionRecordDestination.RELAY_POINT -> "On the way to relay point"
            DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> "On the way to SEQUO consolidation"
            DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> "On the way to customer"
        }
        DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY -> "Available at relay point"
        DeliveryMissionRecordStatus.HANDED_TO_SEQUO -> "Received by SEQUO for consolidation"
        DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER -> "Delivered"
        DeliveryMissionRecordStatus.RELEASED_BY_RELAY -> "Collected from relay point"
        DeliveryMissionRecordStatus.PROBLEM_REPORTED -> "Delivery needs support"
        DeliveryMissionRecordStatus.CANCELLED -> "Delivery cancelled"
    }

private fun DeliveryMissionRecordStatus.nextCustomerFacingStep(destination: DeliveryMissionRecordDestination): String? =
    when (this) {
        DeliveryMissionRecordStatus.CREATED -> "Courier offer"
        DeliveryMissionRecordStatus.OFFERED_TO_COURIER -> "Courier acceptance"
        DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER -> "Seller pickup"
        DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER -> when (destination) {
            DeliveryMissionRecordDestination.RELAY_POINT -> "Relay deposit"
            DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> "SEQUO receipt"
            DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> "Customer delivery"
        }
        DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY -> "Customer pickup at relay"
        DeliveryMissionRecordStatus.HANDED_TO_SEQUO,
        DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER,
        DeliveryMissionRecordStatus.RELEASED_BY_RELAY,
        DeliveryMissionRecordStatus.PROBLEM_REPORTED,
        DeliveryMissionRecordStatus.CANCELLED -> null
    }
private fun DeliveryMissionRecordStatus.toWorkflowStatus(): DeliveryMissionStatus =
    when (this) {
        DeliveryMissionRecordStatus.CREATED -> DeliveryMissionStatus.Created
        DeliveryMissionRecordStatus.OFFERED_TO_COURIER -> DeliveryMissionStatus.OfferedToCourier
        DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER -> DeliveryMissionStatus.AcceptedByCourier
        DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER -> DeliveryMissionStatus.PickedUpFromSeller
        DeliveryMissionRecordStatus.HANDED_TO_SEQUO -> DeliveryMissionStatus.HandedToSequo
        DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY -> DeliveryMissionStatus.DepositedAtRelay
        DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER -> DeliveryMissionStatus.DeliveredToCustomer
        DeliveryMissionRecordStatus.RELEASED_BY_RELAY -> DeliveryMissionStatus.ReleasedByRelay
        DeliveryMissionRecordStatus.PROBLEM_REPORTED -> DeliveryMissionStatus.ProblemReported
        DeliveryMissionRecordStatus.CANCELLED -> DeliveryMissionStatus.Cancelled
    }

private fun DeliveryMissionStatus.toRecordStatus(): DeliveryMissionRecordStatus =
    when (this) {
        DeliveryMissionStatus.Created -> DeliveryMissionRecordStatus.CREATED
        DeliveryMissionStatus.OfferedToCourier -> DeliveryMissionRecordStatus.OFFERED_TO_COURIER
        DeliveryMissionStatus.AcceptedByCourier -> DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER
        DeliveryMissionStatus.PickedUpFromSeller -> DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER
        DeliveryMissionStatus.HandedToSequo -> DeliveryMissionRecordStatus.HANDED_TO_SEQUO
        DeliveryMissionStatus.DepositedAtRelay -> DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY
        DeliveryMissionStatus.DeliveredToCustomer -> DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER
        DeliveryMissionStatus.ReleasedByRelay -> DeliveryMissionRecordStatus.RELEASED_BY_RELAY
        DeliveryMissionStatus.ProblemReported -> DeliveryMissionRecordStatus.PROBLEM_REPORTED
        DeliveryMissionStatus.Cancelled -> DeliveryMissionRecordStatus.CANCELLED
    }

private fun DeliveryMissionRecordDestination.toWorkflowType(): DeliveryDestinationType =
    when (this) {
        DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> DeliveryDestinationType.CustomerAddress
        DeliveryMissionRecordDestination.RELAY_POINT -> DeliveryDestinationType.RelayPoint
        DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> DeliveryDestinationType.SequoConsolidation
    }
