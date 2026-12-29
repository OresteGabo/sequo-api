package dev.orestegabo.sequo_api.domain.deliveryrequest

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.RateLimitExceededException
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.notification.EnqueueNotificationEventCommand
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxService
import dev.orestegabo.sequo_api.domain.order.HomeDeliveryDestination
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.UUID
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

internal const val DELIVERY_REQUEST_ADDRESS_PREFIX = "delivery-request-"

enum class DeliveryRequestStatus { PENDING, READY, DECLINED, EXPIRED, CANCELLED, USED }

@Entity
@Table(name = "customer_delivery_requests")
internal class CustomerDeliveryRequest(
    @Id @Column(length = 36) val id: String,
    @Column(name = "sender_id", nullable = false, updatable = false) val senderId: String,
    @Column(name = "recipient_id", updatable = false) val recipientId: String?,
    @Column(name = "link_token_hash", length = 64, unique = true, updatable = false) val linkTokenHash: String?,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
    @Column(name = "expires_at", nullable = false, updatable = false) val expiresAt: Instant,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) var status: DeliveryRequestStatus = DeliveryRequestStatus.PENDING,
    @Column(name = "recipient_name", length = 120) var recipientName: String? = null,
    @Column(name = "phone_number", length = 16) var phoneNumber: String? = null,
    @Column(length = 80) var city: String? = null,
    @Column(length = 100) var area: String? = null,
    @Column(length = 180) var landmark: String? = null,
    @Column(length = 500) var directions: String? = null,
    var latitude: Double? = null,
    var longitude: Double? = null,
) {
    fun currentStatus(now: Instant): DeliveryRequestStatus =
        if (status in activeStatuses && !expiresAt.isAfter(now)) DeliveryRequestStatus.EXPIRED else status

    fun removeDestination(newStatus: DeliveryRequestStatus) {
        status = newStatus
        recipientName = null
        phoneNumber = null
        city = null
        area = null
        landmark = null
        directions = null
        latitude = null
        longitude = null
    }
}

internal interface CustomerDeliveryRequestRepository : JpaRepository<CustomerDeliveryRequest, String> {
    fun findByIdAndSenderId(id: String, senderId: String): CustomerDeliveryRequest?
    fun findByLinkTokenHash(linkTokenHash: String): CustomerDeliveryRequest?
    fun findTop20BySenderIdOrderByCreatedAtDesc(senderId: String): List<CustomerDeliveryRequest>
    fun findTop20ByRecipientIdOrderByCreatedAtDesc(recipientId: String): List<CustomerDeliveryRequest>
    fun countBySenderIdAndCreatedAtAfter(senderId: String, createdAt: Instant): Long
    fun existsBySenderIdAndStatusInAndExpiresAtAfter(senderId: String, statuses: Set<DeliveryRequestStatus>, now: Instant): Boolean

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CustomerDeliveryRequest r where r.id = :id and r.senderId = :senderId")
    fun lockOwned(id: String, senderId: String): CustomerDeliveryRequest?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CustomerDeliveryRequest r where r.id = :id and r.recipientId = :recipientId")
    fun lockIncoming(id: String, recipientId: String): CustomerDeliveryRequest?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from CustomerDeliveryRequest r where r.linkTokenHash = :hash")
    fun lockLink(hash: String): CustomerDeliveryRequest?

    @Modifying
    @Query("""
        update CustomerDeliveryRequest r set r.status = :expired, r.recipientName = null,
            r.phoneNumber = null, r.city = null, r.area = null, r.landmark = null,
            r.directions = null, r.latitude = null, r.longitude = null
        where r.expiresAt <= :now and r.status in :active
    """)
    fun expire(now: Instant, expired: DeliveryRequestStatus, active: Set<DeliveryRequestStatus>): Int

    @Modifying
    @Query("delete from CustomerDeliveryRequest r where r.expiresAt < :before")
    fun deleteExpiredHistory(before: Instant): Int
}

data class CreateDeliveryRequest(val sequoId: String? = null)
data class ViewDeliveryRequestLink(val token: String)

enum class DeliveryRequestDecision { ACCEPT, DECLINE }

data class ReplyToDeliveryRequest(
    val decision: DeliveryRequestDecision,
    val token: String? = null,
    val recipientName: String? = null,
    val phoneNumber: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val area: String? = null,
    val city: String? = null,
    val landmark: String? = null,
    val directions: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class DeliveryRequestView(
    val id: String,
    val status: DeliveryRequestStatus,
    val expiresAt: Instant,
    val requesterName: String? = null,
    val linkToken: String? = null,
)

data class MyDeliveryRequests(
    val sequoId: String,
    val incoming: List<DeliveryRequestView>,
    val outgoing: List<DeliveryRequestView>,
)

@Service
class CustomerDeliveryRequestService internal constructor(
    private val requests: CustomerDeliveryRequestRepository,
    private val users: UserRepository,
    private val accountAccess: AccountAccessPolicy,
    private val outbox: NotificationOutboxService,
) {
    @Transactional
    fun mine(userId: String): MyDeliveryRequests {
        val user = lockCustomer(userId)
        val shareId = user.deliveryShareId ?: ("SQ-" + randomBytes(8).toHexString().uppercase(Locale.ROOT))
            .also { user.deliveryShareId = it }
        return MyDeliveryRequests(shareId,
            requests.findTop20ByRecipientIdOrderByCreatedAtDesc(userId).map { it.view(showSender = true) },
            requests.findTop20BySenderIdOrderByCreatedAtDesc(userId).map { it.view() })
    }

    @Transactional
    fun create(senderId: String, request: CreateDeliveryRequest): DeliveryRequestView {
        lockCustomer(senderId)
        val now = Instant.now()
        if (requests.countBySenderIdAndCreatedAtAfter(senderId, now.minus(Duration.ofHours(1))) >= MAX_HOURLY_REQUESTS) {
            throw RateLimitExceededException(3600)
        }
        if (requests.existsBySenderIdAndStatusInAndExpiresAtAfter(senderId, activeStatuses, now)) {
            throw ApiStatusException(HttpStatus.CONFLICT, "You already have an active delivery request.")
        }
        val sequoId = ApiInputPolicy.optionalShortText(request.sequoId, "sequoId", 19)?.uppercase(Locale.ROOT)
        val recipientId = sequoId?.let {
            requireApiInput(SHARE_ID.matches(it)) { "Enter the recipient's Sequo ID." }
            users.findByDeliveryShareId(it)?.takeIf { user -> user.id != senderId && activeCustomer(user) }?.id ?: unavailable()
        }
        val token = if (recipientId == null) Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32)) else null
        val entry = requests.save(CustomerDeliveryRequest(UUID.randomUUID().toString(), senderId, recipientId,
            token?.let(::tokenHash), now, now.plus(requestLifetime)))
        recipientId?.let { enqueue(entry, it, NotificationEventType.DELIVERY_REQUEST_RECEIVED) }
        return entry.view().copy(linkToken = token)
    }

    @Transactional
    fun reply(userId: String, id: String, reply: ReplyToDeliveryRequest): DeliveryRequestView {
        val entry = requests.lockIncoming(requestId(id), userId) ?: unavailable()
        return entry.applyReply(reply).view(showSender = true)
    }

    @Transactional(readOnly = true)
    fun viewLink(token: String): DeliveryRequestView =
        requests.findByLinkTokenHash(tokenHash(token))?.takeIf { activeCustomer(it.senderId) }
            ?.view(showSender = true) ?: unavailable()

    @Transactional
    fun replyLink(reply: ReplyToDeliveryRequest): DeliveryRequestView {
        val entry = requests.lockLink(tokenHash(reply.token.orEmpty())) ?: unavailable()
        return entry.applyReply(reply).view(showSender = true)
    }

    @Transactional
    fun cancel(senderId: String, id: String): DeliveryRequestView {
        val entry = requests.lockOwned(requestId(id), senderId) ?: unavailable()
        if (entry.currentStatus(Instant.now()) in activeStatuses) entry.removeDestination(DeliveryRequestStatus.CANCELLED)
        return entry.view()
    }

    internal fun destination(senderId: String, id: String, lockForCheckout: Boolean): HomeDeliveryDestination {
        val requestId = requestId(id)
        val entry = (if (lockForCheckout) requests.lockOwned(requestId, senderId) else requests.findByIdAndSenderId(requestId, senderId))
            ?: unavailable()
        checkReady(entry)
        return HomeDeliveryDestination(
            deliveryRequestAddressId(entry.id), "Delivery to a friend", requireNotNull(entry.recipientName),
            requireNotNull(entry.phoneNumber), requireNotNull(entry.city), entry.area,
            listOfNotNull(entry.landmark, entry.directions).joinToString(" · "), requireNotNull(entry.latitude), requireNotNull(entry.longitude),
        )
    }

    /** Called under the same row lock and transaction used to review the checkout destination. */
    internal fun consume(senderId: String, id: String) {
        val entry = requests.lockOwned(requestId(id), senderId) ?: unavailable()
        check(entry.status == DeliveryRequestStatus.READY)
        entry.removeDestination(DeliveryRequestStatus.USED)
    }

    @Scheduled(initialDelay = 3_600_000, fixedDelay = 3_600_000)
    @Transactional
    fun cleanExpired() {
        val now = Instant.now()
        requests.expire(now, DeliveryRequestStatus.EXPIRED, activeStatuses)
        requests.deleteExpiredHistory(now.minus(Duration.ofDays(30)))
    }

    private fun CustomerDeliveryRequest.applyReply(reply: ReplyToDeliveryRequest): CustomerDeliveryRequest {
        if (currentStatus(Instant.now()) != DeliveryRequestStatus.PENDING || !activeCustomer(senderId)) {
            throw ApiStatusException(HttpStatus.CONFLICT, "This delivery request is no longer waiting for a reply.")
        }
        if (reply.decision == DeliveryRequestDecision.DECLINE) {
            removeDestination(DeliveryRequestStatus.DECLINED)
        } else {
            val lat = reply.latitude
            val lon = reply.longitude
            requireApiInput(lat != null && lon != null && isInTogo(lat, lon)) { "Choose a delivery pin in Togo." }
            recipientName = ApiInputPolicy.requiredShortText(reply.recipientName.orEmpty(), "recipientName", 120)
            phoneNumber = normalizedPhone(reply.phoneNumber.orEmpty())
            city = ApiInputPolicy.requiredShortText(reply.city.orEmpty(), "city", 80)
            area = ApiInputPolicy.requiredShortText(reply.area.orEmpty(), "area", 100)
            landmark = ApiInputPolicy.requiredShortText(reply.landmark.orEmpty(), "landmark", 180)
            directions = ApiInputPolicy.optionalShortText(reply.directions, "directions", 500)
            latitude = lat
            longitude = lon
            status = DeliveryRequestStatus.READY
        }
        enqueue(this, senderId, NotificationEventType.DELIVERY_REQUEST_ANSWERED)
        return this
    }

    private fun checkReady(entry: CustomerDeliveryRequest) {
        if (entry.currentStatus(Instant.now()) != DeliveryRequestStatus.READY || entry.recipientId?.let(::activeCustomer) == false) {
            throw ApiStatusException(HttpStatus.CONFLICT, "The recipient needs to share their delivery point before you can continue.")
        }
    }

    private fun CustomerDeliveryRequest.view(showSender: Boolean = false): DeliveryRequestView {
        val current = currentStatus(Instant.now())
        val name = if (showSender && current == DeliveryRequestStatus.PENDING) users.findById(senderId).orElse(null)?.shareableName() else null
        return DeliveryRequestView(id, current, expiresAt, name)
    }

    private fun enqueue(entry: CustomerDeliveryRequest, userId: String, type: NotificationEventType) {
        val payload = mapper.writeValueAsString(mapOf("customerUserId" to userId,
            "actionUrl" to "sequo://delivery-requests", "messagePayload" to mapOf("deliveryRequestId" to entry.id)))
        outbox.enqueue(EnqueueNotificationEventCommand("delivery-request:${entry.id}:${type.name}", type,
            "CUSTOMER_DELIVERY_REQUEST", entry.id, payload))
    }

    private fun lockCustomer(id: String) = users.lockCheckoutOwner(id)?.takeIf(::activeCustomer) ?: unavailable()

    private fun activeCustomer(user: User) = RoleCode.CUSTOMER in user.roles && accountAccess.canAuthenticate(user)

    private fun activeCustomer(id: String) = users.findById(id).orElse(null)?.let(::activeCustomer) == true

    private fun User.shareableName() = name?.trim()?.takeIf { it.isNotBlank() && !it.contains('@') && PHONE.find(it) == null }
        ?.take(120)

    private fun normalizedPhone(value: String): String {
        val raw = ApiInputPolicy.requiredShortText(value, "phoneNumber", 32)
        val phone = raw.filterNot { it in " -()." }
        val international = if (LOCAL_PHONE.matches(phone)) "+228$phone" else phone
        requireApiInput(PHONE.matches(international)) { "Enter a reachable phone number with its country code." }
        return international
    }

    private fun requestId(value: String): String = ApiInputPolicy.requiredIdentifier(value, "deliveryRequestId")
        .takeIf { REQUEST_ID.matches(it) } ?: unavailable()

    private fun tokenHash(value: String): String {
        if (!LINK_TOKEN.matches(value)) unavailable()
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHexString()
    }

    private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)

    private fun unavailable(): Nothing = throw ApiStatusException(HttpStatus.NOT_FOUND, "Delivery request or recipient is unavailable.")

    private companion object {
        val mapper = ObjectMapper()
        val random = SecureRandom()
        val requestLifetime: Duration = Duration.ofHours(24)
        const val MAX_HOURLY_REQUESTS = 5
        val SHARE_ID = Regex("SQ-[0-9A-F]{16}")
        val LINK_TOKEN = Regex("[A-Za-z0-9_-]{43}")
        val REQUEST_ID = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        val LOCAL_PHONE = Regex("[0-9]{8}")
        val PHONE = Regex("\\+[1-9][0-9]{7,14}")
    }
}

internal fun deliveryRequestAddressId(id: String) = "$DELIVERY_REQUEST_ADDRESS_PREFIX$id"

private val activeStatuses = setOf(DeliveryRequestStatus.PENDING, DeliveryRequestStatus.READY)

@RestController
@RequestMapping("/api/delivery-requests")
class CustomerDeliveryRequestController(private val requests: CustomerDeliveryRequestService) {
    @GetMapping("/me")
    fun mine(@AuthenticationPrincipal userId: String) = noStore(requests.mine(userId))

    @PostMapping
    fun create(@AuthenticationPrincipal userId: String, @RequestBody body: CreateDeliveryRequest) = noStore(requests.create(userId, body))

    @PostMapping("/{id}/reply")
    fun reply(@AuthenticationPrincipal userId: String, @PathVariable id: String, @RequestBody body: ReplyToDeliveryRequest) =
        noStore(requests.reply(userId, id, body))

    @PostMapping("/{id}/cancel")
    fun cancel(@AuthenticationPrincipal userId: String, @PathVariable id: String) = noStore(requests.cancel(userId, id))

    @PostMapping("/link/view")
    fun viewLink(@RequestBody body: ViewDeliveryRequestLink) = noStore(requests.viewLink(body.token))

    @PostMapping("/link/reply")
    fun replyLink(@RequestBody body: ReplyToDeliveryRequest) = noStore(requests.replyLink(body))

    private fun <T> noStore(body: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)

    @org.springframework.web.bind.annotation.ExceptionHandler(ApiStatusException::class)
    internal fun status(error: ApiStatusException) = ResponseEntity.status(error.statusCode).cacheControl(CacheControl.noStore())
        .body(dev.orestegabo.sequo_api.api.ApiErrorResponse("delivery_request_unavailable", error.publicMessage))
}
