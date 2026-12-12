package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

internal data class MerchantNotificationScope(val merchantId: String, val subOrderId: String?)

@Component
class MerchantNotificationAudience(
    private val memberships: MerchantMembershipRepository,
    private val accountAccess: AccountAccessPolicy,
    private val subOrders: MerchantSubOrderRepository,
    private val orders: CustomerOrderRecordRepository,
) {
    private val json = ObjectMapper()

    internal fun scope(payload: String?, actionUrl: String?): MerchantNotificationScope? {
        val data = payload?.let { raw -> runCatching { json.readTree(raw)?.takeIf(JsonNode::isObject) }.getOrNull() }
        val payloadMerchant = data.text("merchantId")
        val payloadPart = data.text("subOrderId")
        if (payloadMerchant != null && !Identifier.matches(payloadMerchant) || payloadPart != null && !Identifier.matches(payloadPart)) return null
        val linkedPart = actionUrl?.let { MerchantSubOrderLink.matchEntire(it)?.groupValues?.get(1) }
        if (payloadPart != null && linkedPart != null && payloadPart != linkedPart) return null
        val part = linkedPart ?: payloadPart
        if (part == null) return payloadMerchant?.let { MerchantNotificationScope(it, null) }
        // Older fulfillment events only carried a linked part. Resolve its persisted shop.
        val merchantId = subOrders.findMerchantIdForAction(part) ?: return null
        if (payloadMerchant != null && payloadMerchant != merchantId) return null
        return MerchantNotificationScope(merchantId, part)
    }

    @Transactional(readOnly = true)
    fun hasActiveMembership(userId: String, merchantId: String? = null): Boolean =
        accountAccess.canAuthenticate(userId) && memberships.findWorkspaceMemberships(userId).any {
            (merchantId == null || merchantId == it.merchantId) && it.merchant?.status == "ACTIVE"
        }

    internal fun incomingDeadline(scope: MerchantNotificationScope, now: Instant): Instant? {
        val part = scope.subOrderId?.let { subOrders.findById(it).orElse(null) } ?: return null
        if (part.merchantId != scope.merchantId || part.status != MerchantSubOrderStatus.MERCHANT_PENDING || part.responseExpiredAt != null) return null
        val order = orders.findById(part.orderId).orElse(null)
        if (order?.paymentStatus != PaymentValidationStatus.Validated || order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT) return null
        return part.responseDeadlineAt?.takeIf { it.isAfter(now) }
    }

    private fun JsonNode?.text(field: String): String? = this?.get(field)?.takeIf(JsonNode::isTextual)?.asText()

    private companion object {
        val Identifier = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        val MerchantSubOrderLink = Regex("sequo://merchant/sub-orders/(${Identifier.pattern})")
    }
}
