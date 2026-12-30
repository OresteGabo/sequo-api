package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.time.Instant

enum class RiderVerificationMethod { IN_APP, IN_PERSON }

data class RiderVerificationSite(
    val id: String,
    val name: String,
    val address: String,
    val hours: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
)

data class RiderVerificationVisitDto(
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val reference: String?,
    val site: RiderVerificationSite,
    val selectedAt: Instant,
    val verifiedAt: Instant?,
    val siteAvailable: Boolean,
    val requiredOriginalKinds: List<String>,
    val qrRows: List<String> = emptyList(),
)

data class RiderVerificationDto(val method: RiderVerificationMethod, val visit: RiderVerificationVisitDto? = null)
data class RiderVerificationLookupRequest(val visitReference: String? = null)
data class RiderVerificationLookup(val applicationId: String)

@Component
class RiderVerificationSites(@Value("\${sequo.rider.verification.sites-json:[]}") raw: String) {
    private val byId = parseRiderVerificationSites(raw).associateBy(RiderVerificationSite::id)

    fun all(): List<RiderVerificationSite> = byId.values.toList()
    fun find(id: String): RiderVerificationSite? = byId[id]
    fun currentSite(site: RiderVerificationSite): RiderVerificationSite? = byId[site.id]?.takeIf {
        it.address == site.address && it.latitude == site.latitude && it.longitude == site.longitude
    }
}

internal fun parseRiderVerificationSites(raw: String): List<RiderVerificationSite> {
    if (raw.isBlank()) return emptyList()
    val invalid = "Configure Rider verification sites as a JSON list with unique id, name, address and optional hours and coordinates."
    val input = runCatching {
        ObjectMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .readTree(raw)
    }
        .getOrNull()?.takeIf { it.isArray && it.size() <= 20 } ?: throw IllegalArgumentException(invalid)
    val keys = setOf("id", "name", "address", "hours", "latitude", "longitude")
    val sites = input.map { node ->
        require(node.isObject && node.fieldNames().asSequence().all { it in keys }) { invalid }
        fun text(key: String, limit: Int): String = node.get(key)?.takeIf { it.isTextual }?.asText()?.trim()
            ?.takeIf { it.length in 1..limit && it.none(Char::isISOControl) } ?: throw IllegalArgumentException(invalid)
        fun coordinate(key: String, range: ClosedFloatingPointRange<Double>): Double? = node.get(key)
            ?.takeUnless { it.isNull }?.let { value ->
                value.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() && it in range }
                    ?: throw IllegalArgumentException(invalid)
            }
        val id = text("id", 64)
        require(id.matches(Regex("[a-z0-9][a-z0-9_-]*"))) { invalid }
        val hours = node.get("hours")?.takeUnless { it.isNull }?.let { text("hours", 200) }
        val latitude = coordinate("latitude", -90.0..90.0)
        val longitude = coordinate("longitude", -180.0..180.0)
        require((latitude == null) == (longitude == null)) { invalid }
        RiderVerificationSite(id, text("name", 160), text("address", 400), hours, latitude, longitude)
    }
    require(sites.map(RiderVerificationSite::id).distinct().size == sites.size) { invalid }
    return sites
}

@Entity
@Table(name = "rider_application_verification_visits")
class RiderVerificationVisitRecord(
    @Id @Column(name = "application_id") val applicationId: String,
    @Column(name = "review_request_id", nullable = false, updatable = false) val reviewRequestId: String,
    @Column(name = "visit_reference", nullable = false, length = 40) var reference: String,
    @Column(name = "site_id", nullable = false, length = 64) var siteId: String,
    @Column(name = "site_name", nullable = false, length = 160) var siteName: String,
    @Column(name = "site_address", nullable = false, length = 400) var siteAddress: String,
    @Column(name = "site_hours", length = 200) var siteHours: String?,
    @Column(name = "site_latitude") var siteLatitude: Double?,
    @Column(name = "site_longitude") var siteLongitude: Double?,
    @Column(name = "selected_at", nullable = false) var selectedAt: Instant,
    @Column(name = "selection_key", nullable = false, length = 128) var selectionKey: String,
    @Column(name = "selection_hash", nullable = false, length = 64) var selectionHash: String,
) {
    @Column(name = "cancelled_at") var cancelledAt: Instant? = null
        internal set

    @Column(name = "verified_at") var verifiedAt: Instant? = null
        internal set

    @Column(name = "verified_by_user_id") var verifiedByUserId: String? = null
        internal set

    val site: RiderVerificationSite get() = RiderVerificationSite(siteId, siteName, siteAddress, siteHours, siteLatitude, siteLongitude)
    val active: Boolean get() = cancelledAt == null

    internal fun select(site: RiderVerificationSite, at: Instant, retry: String, digest: String) {
        check(verifiedAt == null)
        reference = newRiderVerificationReference()
        siteId = site.id
        siteName = site.name
        siteAddress = site.address
        siteHours = site.hours
        siteLatitude = site.latitude
        siteLongitude = site.longitude
        selectedAt = at
        cancelledAt = null
        selectionKey = retry
        selectionHash = digest
    }

    internal fun cancel(at: Instant, retry: String, digest: String) {
        check(verifiedAt == null)
        cancelledAt = at
        selectionKey = retry
        selectionHash = digest
    }

    internal fun verify(actorId: String, at: Instant) {
        check(active && verifiedAt == null)
        verifiedAt = at
        verifiedByUserId = actorId
    }

    companion object {
        internal fun create(applicationId: String, reviewRequestId: String, site: RiderVerificationSite, now: Instant,
            retry: String, digest: String): RiderVerificationVisitRecord =
            RiderVerificationVisitRecord(applicationId, reviewRequestId, newRiderVerificationReference(), site.id, site.name,
                site.address, site.hours, site.latitude, site.longitude, now, retry, digest)
    }
}

interface RiderVerificationVisitRepository : JpaRepository<RiderVerificationVisitRecord, String> {
    fun findByReferenceAndCancelledAtIsNullAndVerifiedAtIsNull(reference: String): RiderVerificationVisitRecord?
}

private const val VisitReferenceAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
internal val RiderVerificationReferenceFormat = Regex("RV(-[$VisitReferenceAlphabet]{4}){3}")
private val visitReferenceRandom = SecureRandom()

private fun newRiderVerificationReference(): String = buildString(17) {
    append("RV")
    repeat(3) {
        append('-')
        repeat(4) { append(VisitReferenceAlphabet[visitReferenceRandom.nextInt(VisitReferenceAlphabet.length)]) }
    }
}

internal fun riderVerificationQrRows(reference: String): List<String> {
    val matrix = Encoder.encode(reference, ErrorCorrectionLevel.M).matrix
    return List(matrix.height) { y ->
        buildString(matrix.width) {
            repeat(matrix.width) { x -> append(if (matrix[x, y].toInt() == 1) '1' else '0') }
        }
    }
}
