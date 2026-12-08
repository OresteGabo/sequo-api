package dev.orestegabo.sequo_api.config

import org.springframework.core.MethodParameter
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Display seeded names in the apps without rewriting fixtures or historical order snapshots. */
@RestControllerAdvice
class MobileFixtureLabelAdvice(private val json: JsonMapper) : ResponseBodyAdvice<Any> {
    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>): Boolean =
        JacksonJsonHttpMessageConverter::class.java.isAssignableFrom(converterType)

    override fun beforeBodyWrite(
        body: Any?,
        returnType: MethodParameter,
        selectedContentType: MediaType,
        selectedConverterType: Class<out HttpMessageConverter<*>>,
        request: ServerHttpRequest,
        response: ServerHttpResponse,
    ): Any? {
        if (body == null || !isMobileDisplayPath(request.uri.path)) return body
        if (response is ServletServerHttpResponse && response.servletResponse.status !in 200..299) return body

        val view = json.valueToTree<JsonNode>(body)
        stripFixtureDisplayLabels(view)
        return view
    }
}

private val mobileDisplayPaths = listOf(
    "/api/catalog", "/api/cart", "/api/orders", "/api/bargaining", "/api/customer/addresses",
    "/api/customer/profile", "/api/merchant/catalog", "/api/merchant/store", "/api/merchant/sub-orders",
    "/api/delivery/missions", "/api/delivery/tracking", "/api/rider/missions", "/api/hub",
    "/api/relay/parcels", "/api/returns", "/api/consolidations",
)

private fun isMobileDisplayPath(path: String): Boolean =
    path == "/api/auth/me" || path == "/api/v1/auth/me" ||
        mobileDisplayPaths.any { path == it || path.startsWith("$it/") }

private val displayFields = setOf(
    "name", "displayName", "label", "title", "productName", "sellerName", "merchantName", "storeName",
    "customerName", "recipientName", "riderName", "courierName", "pickupName", "dropoffName",
    "relayName", "relayPointName", "addressLabel", "destinationLabel", "optionLabel", "lockerLabel",
    "reason", "message", "conditionAssessment",
)
private val fixturePrefix = Regex("^(?:\\s*\\[TEST\\])+\\s*")

private fun stripFixtureDisplayLabels(node: JsonNode) {
    when {
        node is ObjectNode -> node.properties().forEach { (field, value) ->
            if (field in displayFields && value.isString) {
                val label = value.stringValue()
                val cleanLabel = fixturePrefix.replaceFirst(label, "")
                if (cleanLabel != label) node.put(field, cleanLabel)
            } else {
                stripFixtureDisplayLabels(value)
            }
        }
        node.isArray -> node.forEach(::stripFixtureDisplayLabels)
    }
}
