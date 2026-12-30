package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecordRepository
import org.springframework.stereotype.Component

@Component
class DeliveryMissionPickupLookup(
    private val subOrders: MerchantSubOrderRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val manifests: ConsolidationManifestRepository,
    private val consolidationSite: ConsolidationReceivingSite,
    private val relayParcels: RelayParcelRecordRepository,
    private val zones: RiderPickupZoneCatalog,
) {
    fun zoneFor(mission: DeliveryMission): String? {
        val subOrderId = mission.merchantSubOrderId
        if (subOrderId != null) {
            val subOrder = subOrders.findById(subOrderId).orElse(null)
                ?.takeIf { it.orderId == mission.orderId } ?: return null
            val storefront = storefronts.findById(subOrder.merchantId).orElse(null)?.takeIf { it.active }
            return zones.resolve(merchantArea = storefront?.area)
        }
        val site = operatorPickupSite(mission) ?: return null
        return zones.resolve(city = site.city, neighborhood = site.neighborhood)
    }

    internal fun operatorPickupSite(mission: DeliveryMission): RiderPickupSiteSnapshot? {
        if (mission.merchantSubOrderId != null || mission.destinationType != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS) return null
        if (finalConsolidationFor(mission.orderId, mission.deliveryCode) != null) {
            return consolidationSite.finalPickupSite()?.let {
                RiderPickupSiteSnapshot(it.city, it.neighborhood, it.landmark, it.latitude, it.longitude, it.streetAddress)
            }
        }
        return mission.id?.let { relayPickupFor(it, mission.orderId) }?.relayPoint?.toPickupSiteSnapshot()
    }

    fun finalConsolidationFor(orderId: String, deliveryCode: String): ConsolidationManifestRecord? {
        if (!deliveryCode.startsWith("SEQ-FINAL-")) return null
        return manifests.findByOrderId(orderId)?.takeIf {
            !it.finalPackageId.isNullOrBlank() && deliveryCode == finalDeliveryCode(it.id)
        }
    }

    fun relayPickupFor(missionId: String, orderId: String): RelayParcelRecord? =
        relayParcels.findByRiderPickupMissionId(missionId)?.takeIf { it.orderId == orderId }
}
