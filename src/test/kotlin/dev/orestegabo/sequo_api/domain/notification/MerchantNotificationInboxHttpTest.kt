package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:merchant_inbox;DB_CLOSE_DELAY=-1",
])
class MerchantNotificationInboxHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository,
    private val orders: MerchantSubOrderRepository,
    private val messages: NotificationMessageRepository,
    private val jwt: JwtService,
    private val auth: AuthService,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun twoShopInboxAppliesScopeBeforeLimitAndRejectsCrossShopActions() {
        val operator = user()
        val firstShop = shop()
        val secondShop = shop()
        membership(operator, firstShop, RoleCode.MERCHANT_OWNER)
        membership(operator, secondShop, RoleCode.MERCHANT_STAFF)
        val firstOrder = subOrder(firstShop)
        val secondOrder = subOrder(secondShop)
        val first = alert(operator, firstOrder, createdAt = Instant.parse("2026-09-10T12:00:00Z"))
        val second = alert(operator, secondOrder, payloadMerchant = secondShop.id)
        val unrelated = user()
        membership(unrelated, firstShop, RoleCode.MERCHANT_STAFF)
        val privateMessage = alert(unrelated, firstOrder)
        val customer = message(operator, NotificationAppFamily.SEQUO_CUSTOMER)
        val token = token(operator)

        val firstPage = request(token, "?merchantId=${firstShop.id}&limit=1")
        assertEquals(200, firstPage.statusCode())
        assertEquals("no-store", firstPage.headers().firstValue("Cache-Control").orElse(null))
        val item = json.readTree(firstPage.body()).single()
        assertEquals(first.id, item["id"].asText())
        assertEquals(firstShop.id, item["merchantId"].asText())
        assertEquals(listOf(second.id), inboxIds(token, secondShop))
        assertEquals(listOf(customer.id), inboxIds(token))
        assertEquals(listOf(first.id), inboxIds(token, "?merchantId=${firstShop.id}&appFamily=SEQUO_MERCHANT"))
        assertEquals(emptyList(), inboxIds(token, "?appFamily=SEQUO_MERCHANT"))

        val messagePath = "/${first.id}"
        assertEquals(404, request(token, "$messagePath/archive?merchantId=${secondShop.id}", "POST").statusCode())
        assertEquals(404, request(token, "$messagePath/read", "PATCH").statusCode())
        assertEquals(404, request(token, "/${privateMessage.id}/read?merchantId=${firstShop.id}", "PATCH").statusCode())
        val unchanged = messages.findById(first.id!!).orElseThrow()
        assertNull(unchanged.archivedAt)
        assertNull(unchanged.readAt)

        assertEquals(200, request(token, "$messagePath/read?merchantId=${firstShop.id}", "PATCH").statusCode())
        assertEquals(200, request(token, "$messagePath/archive?merchantId=${firstShop.id}", "POST").statusCode())
        assertEquals(emptyList(), inboxIds(token, firstShop))
        assertEquals(404, request(token, "$messagePath/archive?merchantId=${secondShop.id}", "DELETE").statusCode())
        assertEquals(200, request(token, "$messagePath/archive?merchantId=${firstShop.id}", "DELETE").statusCode())
        assertEquals(listOf(first.id), inboxIds(token, firstShop))
    }

    @Test
    fun removedStaffCannotReuseAnAccessTokenOrItsOwnedNotification() {
        val staff = user()
        val shop = shop()
        val membership = membership(staff, shop, RoleCode.MERCHANT_STAFF)
        val notification = alert(staff, subOrder(shop))
        val oldToken = token(staff)
        assertEquals(listOf(notification.id), inboxIds(oldToken, shop))

        membership.active = false
        memberships.saveAndFlush(membership)
        assertEquals(403, request(oldToken, "?merchantId=${shop.id}").statusCode())
        val oldPath = "/${notification.id}/read?merchantId=${shop.id}"
        assertEquals(403, request(oldToken, oldPath, "PATCH").statusCode())
        assertEquals(403, request(token(staff), oldPath, "PATCH").statusCode())
        assertEquals(404, request(oldToken, "/${notification.id}/read", "PATCH").statusCode())
        assertNull(messages.findById(notification.id!!).orElseThrow().readAt)
    }

    @Test
    fun conflictingLinkAndUnmatchedLegacyAlertsHaveNoShopScope() {
        val operator = user()
        val firstShop = shop()
        val secondShop = shop()
        membership(operator, firstShop, RoleCode.MERCHANT_OWNER)
        membership(operator, secondShop, RoleCode.MERCHANT_OWNER)
        val conflict = alert(operator, subOrder(secondShop), payloadMerchant = firstShop.id)
        message(operator, NotificationAppFamily.SEQUO_MERCHANT, action = "sequo://merchant/sub-orders/missing")
        val token = token(operator)

        for (shop in listOf(firstShop, secondShop)) {
            assertEquals(emptyList(), inboxIds(token, shop))
            assertEquals(404, request(token, "/${conflict.id}/read?merchantId=${shop.id}", "PATCH").statusCode())
        }
    }

    @Test
    fun filtersRiderInboxBeforeLimitingToOwnVisibleMessages() {
        val rider = user(RoleCode.COURIER)
        val anotherRider = user(RoleCode.COURIER)
        val old = Instant.parse("2026-09-10T12:00:00Z")
        val visible = message(rider, NotificationAppFamily.SEQUO_RIDER, createdAt = old)
        val archived = message(rider, NotificationAppFamily.SEQUO_RIDER, createdAt = old.plusSeconds(5))
        val customer = message(rider, NotificationAppFamily.SEQUO_CUSTOMER, createdAt = old.plusSeconds(10))
        val privateMessage = message(anotherRider, NotificationAppFamily.SEQUO_RIDER, createdAt = old.plusSeconds(15))
        val token = token(rider)
        assertEquals(200, request(token, "/${archived.id}/archive", "POST").statusCode())

        assertEquals(listOf(visible.id), inboxIds(token, "?appFamily=SEQUO_RIDER&limit=1"))
        assertEquals(listOf(archived.id), inboxIds(token, "?appFamily=SEQUO_RIDER&limit=1&includeArchived=true"))
        assertEquals(listOf(customer.id), inboxIds(token, "?limit=1"))
        assertEquals(404, request(token, "/${privateMessage.id}/read", "PATCH").statusCode())
        assertEquals(listOf(privateMessage.id), inboxIds(token(anotherRider), "?appFamily=SEQUO_RIDER"))
    }

    @Test
    fun riderMarkAllReadCoversUnreadInboxBeyondThePageAndPreservesScopeAndTimestamps() {
        val rider = user(RoleCode.COURIER)
        val otherRider = user(RoleCode.COURIER)
        val customer = user(RoleCode.CUSTOMER)
        val older = Instant.parse("2026-09-10T12:00:00Z")
        val unread = List(101) { message(rider, NotificationAppFamily.SEQUO_RIDER, createdAt = older) }
        val alreadyRead = message(rider, NotificationAppFamily.SEQUO_RIDER, readAt = older)
        val archived = message(rider, NotificationAppFamily.SEQUO_RIDER, archivedAt = older)
        val otherFamily = message(rider, NotificationAppFamily.SEQUO_CUSTOMER)
        val otherRecipient = message(otherRider, NotificationAppFamily.SEQUO_RIDER)
        val customerOwned = message(customer, NotificationAppFamily.SEQUO_RIDER)
        val path = "/rider/read-all"
        val riderToken = token(rider)

        assertEquals(401, request(null, path, "PATCH").statusCode())
        assertEquals(403, request(token(customer), path, "PATCH").statusCode())
        assertNull(stored(customerOwned).readAt)

        val first = request(riderToken, path, "PATCH")
        assertEquals(204, first.statusCode())
        assertEquals("no-store", first.headers().firstValue("Cache-Control").orElse(null))
        assertEquals("", first.body())
        val readAt = assertNotNull(stored(unread.first()).readAt)
        assertEquals(setOf(readAt), messages.findAllById(unread.map { requireNotNull(it.id) }).map { it.readAt }.toSet())

        assertEquals(204, request(riderToken, path, "PATCH").statusCode())
        assertEquals(readAt, stored(unread.first()).readAt)
        assertEquals(older, stored(alreadyRead).readAt)
        assertEquals(older, stored(archived).archivedAt)
        assertNull(stored(archived).readAt)
        assertNull(stored(otherFamily).readAt)
        assertNull(stored(otherRecipient).readAt)
    }

    private fun stored(message: NotificationMessage): NotificationMessage =
        messages.findById(requireNotNull(message.id)).orElseThrow()

    private fun user(vararg roles: RoleCode) = users.saveAndFlush(User(
        email = "${UUID.randomUUID()}@fixture.invalid",
        name = "Fixture operator",
        roles = roles.toMutableSet().ifEmpty { mutableSetOf(RoleCode.CUSTOMER) },
    ))

    private fun shop() = merchants.saveAndFlush(MerchantRecord(UUID.randomUUID().toString(), name = "Fixture shop"))

    private fun membership(user: User, shop: MerchantRecord, role: RoleCode) = memberships.saveAndFlush(
        MerchantMembership(userId = user.id!!, merchantId = shop.id, role = role),
    )

    private fun subOrder(shop: MerchantRecord) = orders.saveAndFlush(
        MerchantSubOrder(subOrderCode = UUID.randomUUID().toString(), orderId = "fixture-order", merchantId = shop.id),
    )

    private fun token(user: User) = jwt.generateAccessToken(auth.accountSession(users.findById(user.id!!).orElseThrow()))

    private fun alert(
        user: User,
        order: MerchantSubOrder,
        payloadMerchant: String? = null,
        createdAt: Instant = Instant.parse("2026-09-10T13:00:00Z"),
    ) = message(user, NotificationAppFamily.SEQUO_MERCHANT, "sequo://merchant/sub-orders/${order.id}",
        json.writeValueAsString(mapOf("subOrderId" to order.id, "merchantId" to payloadMerchant)), createdAt)

    private fun message(
        user: User,
        family: NotificationAppFamily,
        action: String? = null,
        payload: String? = null,
        createdAt: Instant = Instant.parse("2026-09-10T13:00:00Z"),
        readAt: Instant? = null,
        archivedAt: Instant? = null,
    ) = messages.saveAndFlush(NotificationMessage(
        eventId = UUID.randomUUID().toString(), recipientUserId = user.id!!, appFamily = family,
        eventType = NotificationEventType.ORDER_CREATED, severity = NotificationSeverity.INFO,
        title = "Fixture alert", body = "A synthetic event was recorded.", actionUrl = action,
        payload = payload, createdAt = createdAt, readAt = readAt, archivedAt = archivedAt,
    ))

    private fun inboxIds(token: String, shop: MerchantRecord? = null): List<String> =
        inboxIds(token, shop?.let { "?merchantId=${it.id}" }.orEmpty())

    private fun inboxIds(token: String, query: String): List<String> {
        val response = request(token, query)
        assertEquals(200, response.statusCode())
        return json.readTree(response.body()).map { it["id"].asText() }
    }

    private fun request(token: String?, suffix: String, method: String = "GET"): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/notifications/inbox$suffix"))
            .apply { token?.let { header("Authorization", "Bearer $it") } }
            .method(method, HttpRequest.BodyPublishers.noBody()).build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
