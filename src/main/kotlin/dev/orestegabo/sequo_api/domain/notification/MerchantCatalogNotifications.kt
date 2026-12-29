package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import dev.orestegabo.sequo_api.domain.commerce.CatalogProductDto
import dev.orestegabo.sequo_api.domain.delivery.MerchantOrderNotificationRecipients
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class MerchantCatalogNotifications(
    private val categories: CatalogCategoryRepository,
    private val recipients: MerchantOrderNotificationRecipients,
    private val outbox: NotificationOutboxService,
) {
    private val json = ObjectMapper()

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueReclassification(product: CatalogProductDto, previousCategory: String?, previousSubcategory: String?) {
        val merchantId = product.merchantId ?: return
        if (previousCategory == product.category && previousSubcategory == product.subcategory) return
        val merchantUsers = recipients.users(merchantId)
        if (merchantUsers.isEmpty()) return

        val previousPlacement = placement(previousCategory, previousSubcategory)
        val placement = placement(product.category, product.subcategory)
        val reference = product.publicReference?.let { " ($it)" }.orEmpty()
        val body = "Nous avons déplacé « ${product.name.take(180)} »$reference de « $previousPlacement » vers « $placement ». " +
            "Vérifiez la catégorie et la sous-catégorie avant de publier vos prochains produits. " +
            "Une catégorie adaptée aide les clients à trouver vos articles et peut avoir un effet sur vos ventes."
        val eventId = "catalog-reclassification:${UUID.randomUUID()}"
        merchantUsers.chunked(8).forEachIndexed { index, batch ->
            outbox.enqueue(EnqueueNotificationEventCommand(
                eventId = "$eventId:$index",
                eventType = NotificationEventType.MERCHANT_PRODUCT_RECLASSIFIED,
                aggregateType = "CATALOG_PRODUCT",
                aggregateId = product.id,
                payload = json.writeValueAsString(mapOf(
                    "merchantUserIds" to batch,
                    "title" to ReclassificationTitle,
                    "body" to body,
                    "messagePayload" to mapOf("merchantId" to merchantId, "productId" to product.id),
                )),
            ))
        }
    }

    private fun placement(category: String?, subcategory: String?): String {
        val title = category?.let { categories.findById(it).orElse(null)?.title ?: it } ?: "Sans catégorie"
        return listOfNotNull(title, subcategory).joinToString(" / ").take(180)
    }

    internal companion object {
        const val ReclassificationTitle = "Catégorie de produit mise à jour"
    }
}
