package dev.orestegabo.sequo_api.domain.payment

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import java.time.DateTimeException
import java.time.Instant
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/payments/webhooks")
class PaymentWebhookController(
    private val service: PaymentWebhookService,
) {
    @PostMapping("/{provider}")
    fun receive(
        @PathVariable provider: String,
        @RequestHeader("X-Sequo-Webhook-Timestamp") timestamp: Long,
        @RequestHeader("X-Sequo-Webhook-Signature") signature: String,
        @RequestBody rawPayload: String,
    ): ResponseEntity<Any> {
        // Retained normalized intake contract. Production adapters currently reject it until
        // actual provider verification and payload mapping have been implemented and approved.
        val now = Instant.now()
        val root = readPaymentWebhookObject(rawPayload)
        val occurredAt = readWebhookTimestamp("occurredAt") {
            Instant.parse(ApiInputPolicy.requiredShortText(root.requiredText("occurredAt"), "occurredAt", 64))
        }
        requireApiInput(occurredAt >= Instant.EPOCH && occurredAt <= now.plusSeconds(300)) {
            "Payment webhook occurredAt is outside the supported time range."
        }
        val result = service.accept(
            PaymentWebhookCommand(
                provider = ApiInputPolicy.requiredIdentifier(provider, "provider").toPaymentProviderId(),
                eventId = ApiInputPolicy.requiredIdentifier(root.requiredText("eventId"), "eventId"),
                checkoutId = ApiInputPolicy.requiredIdentifier(root.requiredText("checkoutId"), "checkoutId"),
                paymentReference = ApiInputPolicy.requiredIdentifier(root.requiredText("paymentReference"), "paymentReference"),
                providerReference = ApiInputPolicy.optionalIdentifier(root.optionalText("providerReference"), "providerReference"),
                amountCfa = root.requiredInt("amountCfa"),
                status = ApiInputPolicy.requiredShortText(root.requiredText("status"), "status", 32)
                    .uppercase().toPaymentWebhookStatus(),
                occurredAt = occurredAt,
                receivedAt = now,
                signatureTimestamp = readWebhookTimestamp("signature timestamp") { Instant.ofEpochSecond(timestamp) },
                signature = ApiInputPolicy.requiredShortToken(signature, "signature"),
                rawPayload = rawPayload,
                currency = if (root.has("currency")) ApiInputPolicy.requiredShortText(root.requiredText("currency"), "currency", 3) else "XOF",
            )
        )
        return ResponseEntity.accepted().body(result)
    }
}

private val PaymentWebhookReader = ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).build())
    .build())
    .readerFor(JsonNode::class.java)
    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

internal fun readPaymentWebhookObject(payload: String): JsonNode {
    requireApiInput(payload.toByteArray(Charsets.UTF_8).size <= ApiInputPolicy.MAX_WEBHOOK_BODY_BYTES) { "Payment payload is too large." }
    val root = try {
        PaymentWebhookReader.readValue<JsonNode?>(payload)
    } catch (_: JsonProcessingException) {
        throw ApiInputException("Payment payload must be a valid JSON object.")
    }
    return root?.takeIf(JsonNode::isObject) ?: throw ApiInputException("Payment payload must be a valid JSON object.")
}

private inline fun readWebhookTimestamp(field: String, parse: () -> Instant): Instant = try {
    parse()
} catch (_: DateTimeException) {
    throw ApiInputException("Payment webhook $field must be a valid timestamp.")
}

private fun String.toPaymentProviderId(): PaymentProviderId = when (trim().lowercase()) {
    SequoPaymentProviders.YasTogo.value -> SequoPaymentProviders.YasTogo
    SequoPaymentProviders.MoovAfrica.value -> SequoPaymentProviders.MoovAfrica
    else -> throw ApiInputException("Unsupported payment webhook provider.")
}

private fun String.toPaymentWebhookStatus(): PaymentWebhookProviderStatus = when (this) {
    "PENDING" -> PaymentWebhookProviderStatus.PENDING
    "VALIDATED", "SUCCESS", "SUCCEEDED" -> PaymentWebhookProviderStatus.VALIDATED
    "FAILED" -> PaymentWebhookProviderStatus.FAILED
    "CANCELLED", "CANCELED" -> PaymentWebhookProviderStatus.CANCELLED
    else -> throw ApiInputException("Unsupported payment webhook status.")
}

internal fun JsonNode.requiredText(name: String): String =
    get(name)?.takeIf { it.isTextual && it.textValue().isNotBlank() }?.textValue()
        ?: throw ApiInputException("Payment webhook field $name requires text.")

private fun JsonNode.optionalText(name: String): String? =
    if (hasNonNull(name)) requiredText(name) else null

private fun JsonNode.requiredInt(name: String): Int =
    get(name)?.takeIf { it.isInt && it.intValue() >= 0 }?.intValue()
        ?: throw ApiInputException("Payment webhook field $name must be a non-negative integer.")
