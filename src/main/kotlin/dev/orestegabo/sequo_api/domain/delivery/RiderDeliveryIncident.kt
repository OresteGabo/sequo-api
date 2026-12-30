package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.MediaType
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant

enum class DeliveryParcelHolder { MERCHANT, RIDER, SEQUO, RELAY, UNKNOWN }

enum class DeliveryIncidentNextAction {
    WAIT_FOR_OPERATIONS, KEEP_PARCEL_AND_CONTACT_OPERATIONS, CONTACT_OPERATIONS,
}

enum class DeliveryIncidentReason(val operationsLabel: String) {
    PACKAGE_MISSING("Package missing or incomplete"),
    PACKAGE_DAMAGED("Package damaged"),
    PICKUP_UNAVAILABLE("Pickup site unavailable"),
    RECIPIENT_UNREACHABLE("Recipient unreachable"),
    ADDRESS_UNCLEAR("Delivery address unclear"),
    RELAY_UNAVAILABLE("Relay or slot unavailable"),
    SEQUO_UNAVAILABLE("SEQUO receiving point unavailable"),
    FLAT_TIRE("Flat tire"),
    COLLISION("Collision"),
    MECHANICAL_BREAKDOWN("Vehicle breakdown"),
    POLICE_STOP("Police stop"),
    ROAD_BLOCKED_WEATHER("Road blocked or unsafe weather"),
    PACKAGE_LOST("Parcel reported lost"),
    OTHER("Other field problem"),
}

data class DeliveryIncidentLocation(
    val latitude: Double? = null,
    val longitude: Double? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val accuracyMeters: Double? = null,
) {
    internal fun isValid(): Boolean = latitude != null && longitude != null &&
        latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
        (accuracyMeters == null || accuracyMeters.isFinite() && accuracyMeters >= 0)
}

data class RiderDeliveryIncidentRequest(
    val reason: String? = null,
    val reasonCode: String? = null,
    val note: String? = null,
    val expectedUpdatedAt: Instant? = null,
    val idempotencyKey: String? = null,
    val location: DeliveryIncidentLocation? = null,
    val requestParcelTransfer: Boolean? = null,
) {
    internal fun hasAdditionalEvidence(): Boolean = location != null || requestParcelTransfer == true
}

data class DeliveryIncidentSnapshot(
    val holder: DeliveryParcelHolder,
    val nextAction: DeliveryIncidentNextAction,
    val awaitingOperations: Boolean = true,
    val canResolveBeforePickup: Boolean = false,
    val reasonCode: DeliveryIncidentReason? = null,
    val note: String? = null,
    val reportedAt: Instant? = null,
    val photoAttached: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val photoEvidence: DeliveryIncidentPhotoEvidence? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val location: DeliveryIncidentLocation? = null,
    val requestParcelTransfer: Boolean = false,
)

data class DeliveryIncidentPhotoEvidence(val id: String, val byteSize: Int, val contentType: String = MediaType.IMAGE_JPEG_VALUE)

data class RiderIncidentReceipt(
    val assignmentReleased: Boolean,
    val incident: DeliveryIncidentSnapshot? = null,
    val photoAttached: Boolean = false,
    val requestParcelTransfer: Boolean = false,
)

@Entity
@Table(name = "delivery_incident_photos")
class DeliveryIncidentPhotoRecord(
    @Id @Column(name = "report_id", updatable = false) val reportId: String,
    @Column(name = "byte_size", nullable = false, updatable = false) val byteSize: Int,
    @Column(name = "file_bytes", nullable = false, updatable = false, columnDefinition = "bytea") val bytes: ByteArray,
)

interface DeliveryIncidentPhotoRepository : JpaRepository<DeliveryIncidentPhotoRecord, String> {
    @Query("select p.byteSize from DeliveryIncidentPhotoRecord p where p.reportId = :reportId")
    fun findPhotoByteSize(reportId: String): Int?
}

internal fun RiderDeliveryIncidentRequest.problemFingerprint(reason: String, originalPhotoDigest: String? = null): String {
    val fields = listOfNotNull(expectedUpdatedAt?.toString().orEmpty(), reasonCode.orEmpty(), reason, originalPhotoDigest)
    // Retain the stored signature for earlier reports that supplied only the note or photo.
    val roadside = if (hasAdditionalEvidence()) listOf(
        "roadside-v1", (requestParcelTransfer == true).toString(), location?.latitude?.toString().orEmpty(),
        location?.longitude?.toString().orEmpty(), location?.accuracyMeters?.toString().orEmpty(),
    ) else emptyList()
    return MessageDigest.getInstance("SHA-256")
        .digest((fields + roadside).joinToString("\u0000").toByteArray(StandardCharsets.UTF_8))
        .toHexString()
}

internal fun DeliveryMissionIdempotencyKey.incidentLocation(): DeliveryIncidentLocation? {
    val latitude = reportLatitude ?: return null
    val longitude = reportLongitude ?: return null
    return DeliveryIncidentLocation(latitude, longitude, reportAccuracyMeters)
}
