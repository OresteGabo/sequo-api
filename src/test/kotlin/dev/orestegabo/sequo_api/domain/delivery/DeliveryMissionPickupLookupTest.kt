package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelCategory
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecordRepository
import dev.orestegabo.sequo_api.domain.relay.RelayParcelStatus
import org.mockito.Mockito
import org.springframework.mock.env.MockEnvironment
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeliveryMissionPickupLookupTest {
    private val manifests = Mockito.mock(ConsolidationManifestRepository::class.java)
    private val parcels = Mockito.mock(RelayParcelRecordRepository::class.java)
    private val site = MockEnvironment()
        .withProperty("sequo.consolidation.receiving-site.city", "Lomé")
        .withProperty("sequo.consolidation.receiving-site.neighborhood", "Wuiti")
    private val lookup = DeliveryMissionPickupLookup(
        Mockito.mock(MerchantSubOrderRepository::class.java), Mockito.mock(MerchantStorefrontRepository::class.java),
        manifests, ConsolidationReceivingSite(site), parcels, RiderPickupZoneCatalog(),
    )
    private val at = Instant.parse("2026-12-30T12:00:00Z")

    @Test
    fun usesTheReservedRelayOnlyForItsOwnCustomerDelivery() {
        val relay = RelayPointRecord("relay-fixture", name = "Fixture relay", city = "Lomé", neighborhood = "Dékon")
        val parcel = RelayParcelRecord("parcel-fixture", relay.id, relayPoint = relay, orderId = "order-fixture",
            category = RelayParcelCategory.GeneralGoods, status = RelayParcelStatus.Deposited, createdAt = at, updatedAt = at)
        Mockito.`when`(parcels.findByRiderPickupMissionId("mission-fixture")).thenReturn(parcel)

        assertEquals("dekon-centre-ville", lookup.zoneFor(mission()))
        assertNull(lookup.zoneFor(mission(orderId = "unrelated-order")))
        assertNull(lookup.zoneFor(mission(destination = DeliveryMissionRecordDestination.RELAY_POINT)))
    }

    @Test
    fun verifiesFinalConsolidationAndRequiresConfiguredPickupSite() {
        val finalCode = finalDeliveryCode("manifest-fixture")
        val manifest = ConsolidationManifestRecord("manifest-fixture", "order-fixture", customerId = "customer-fixture",
            sellerPackagesJson = "[]", status = ConsolidationStatus.Dispatched, finalPackageId = "package-fixture",
            createdAt = at, updatedAt = at)
        Mockito.`when`(manifests.findByOrderId("order-fixture")).thenReturn(manifest)

        assertNull(lookup.zoneFor(mission(deliveryCode = finalCode)))
        site.setProperty("sequo.consolidation.receiving-site.use-for-final-pickup", "true")
        assertEquals("tokoin-universite", lookup.zoneFor(mission(deliveryCode = finalCode)))
        assertNull(lookup.zoneFor(mission(deliveryCode = finalDeliveryCode("unrelated-manifest"))))
    }

    private fun mission(
        orderId: String = "order-fixture",
        deliveryCode: String = "legacy-fixture",
        destination: DeliveryMissionRecordDestination = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
    ) = DeliveryMission(id = "mission-fixture", orderId = orderId, deliveryCode = deliveryCode,
        deliveryMode = DeliveryMissionRecordMode.STANDARD, destinationType = destination)
}
