package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import kotlin.test.Test
import kotlin.test.assertEquals

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:customer_route_authorization;DB_CLOSE_DELAY=-1"],
)
class CustomerRouteAuthorizationHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val auth: AuthService,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun personnelOnlySessionCannotEnterCustomerRoutes() {
        val courier = token(AppSource.SEQUO_RIDER, RoleCode.COURIER)
        assertEquals(200, call("GET", "/api/auth/me", courier).statusCode())

        val customerRoutes = listOf(
            "GET" to "/api/cart",
            "GET" to "/api/cart/quote",
            "PUT" to "/api/cart/items",
            "DELETE" to "/api/cart",
            "GET" to "/api/orders",
            "GET" to "/api/orders/fixture-order/pickup-confirmations",
            "POST" to "/api/orders/fixture-order/pickup-confirmations",
            "POST" to "/api/orders/process",
            "GET" to "/api/orders/checkouts",
            "POST" to "/api/orders/checkouts",
            "POST" to "/api/orders/checkouts/fixture-checkout/kkiapay-session",
            "POST" to "/api/orders/checkouts/fixture-checkout/kkiapay-refresh",
            "POST" to "/api/orders/checkouts/fixture-checkout/test-payment",
            "POST" to "/api/orders/fixture-order/relay-pickups/fixture-parcel/credential",
            "POST" to "/api/orders/fixture-order/deliveries/fixture-delivery/delivery-pin",
            "PUT" to "/api/customer/profile",
            "POST" to "/api/customer/addresses",
            "GET" to "/api/subscriptions/me",
            "GET" to "/api/referrals/credits",
        )
        for ((method, path) in customerRoutes) {
            val body = if (method == "POST" || method == "PUT") "{}" else null
            assertEquals(403, call(method, path, courier, body).statusCode(), "$method $path")
        }
    }

    @Test
    fun combinedCustomerAndPersonnelRolesRetainAccessOnlyToTheirOwnRecords() {
        val buyer = token(AppSource.SEQUO_APP, RoleCode.CUSTOMER, RoleCode.COURIER)
        val otherBuyer = token(AppSource.SEQUO_APP, RoleCode.CUSTOMER)
        val address = """
            {"kind":"HOME","label":"Fixture destination","recipientName":"Fixture buyer","phoneNumber":"+22890000001","city":"Lomé"}
        """.trimIndent()

        val created = call("POST", "/api/customer/addresses", buyer, address)
        assertEquals(200, created.statusCode())
        val addressId = json.readTree(created.body()).path("id").asText()
        val ownedAddress = "/api/customer/addresses/$addressId"

        assertEquals(400, call("PUT", ownedAddress, otherBuyer, address).statusCode())
        assertEquals(200, call("PUT", ownedAddress, buyer, address).statusCode())
        assertEquals(200, call("GET", "/api/cart", buyer).statusCode())
        assertEquals(200, call("GET", "/api/orders", buyer).statusCode())
        assertEquals(200, call("GET", "/api/payments/providers").statusCode())
        assertEquals(200, call("GET", "/api/subscriptions/plans").statusCode())
    }

    private fun token(source: AppSource, vararg roles: RoleCode): String {
        val fixture = UUID.randomUUID().toString()
        val user = users.save(User(
            email = "$fixture@sequo.test",
            provider = AuthProvider.GOOGLE,
            roles = roles.toMutableSet(),
        ))
        val binding = DeviceBinding("customer-route-$fixture", source, fcmToken = null)
        return requireNotNull(auth.issueTokensForExistingUser(requireNotNull(user.id), user.provider, binding)).accessToken
    }

    private fun call(method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.header("Content-Type", "application/json") }
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
