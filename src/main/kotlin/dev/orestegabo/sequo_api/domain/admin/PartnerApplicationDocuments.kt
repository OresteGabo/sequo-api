package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.annotation.JsonInclude
import dev.orestegabo.sequo_api.api.requireApiInput
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.util.UUID
import org.hibernate.annotations.DynamicUpdate
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

enum class PartnerDocumentKind {
    IDENTITY_PHOTO, BUSINESS_REGISTRATION, PICKUP_SITE_PROOF,
    OPERATOR_IDENTITY, SITE_AUTHORIZATION, RELAY_SITE_PHOTO,
}

enum class PartnerDocumentState { MISSING, RECEIVED, REPLACEMENT_REQUESTED }

data class PartnerDocumentReplacementRequest(
    val message: String?,
    val expectedApplicationUpdatedAt: java.time.Instant?,
    val idempotencyKey: String?,
)

data class PartnerApplicationDocument(
    val kind: PartnerDocumentKind,
    val revision: String,
    val state: PartnerDocumentState,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val attachment: RiderApplicationReviewAttachmentDto? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val replacementReason: String? = null,
    val canRequestReplacement: Boolean = false,
)

data class PartnerDocumentReview(val required: Boolean, val documents: List<PartnerApplicationDocument>)
data class PartnerPortalDocumentStatus(val state: PartnerApplicationState, val documentReview: PartnerDocumentReview)

private const val MaxReplacementsPerDocument = 5
internal val PartnerDocumentRevision = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
internal val PartnerDocumentAccessKey = Regex("[a-f0-9]{64}")

private fun partnerDocumentKinds(kind: PartnerKind): List<PartnerDocumentKind> = when (kind) {
    PartnerKind.VENDOR -> listOf(PartnerDocumentKind.IDENTITY_PHOTO, PartnerDocumentKind.BUSINESS_REGISTRATION,
        PartnerDocumentKind.PICKUP_SITE_PROOF)
    PartnerKind.HUB -> listOf(PartnerDocumentKind.OPERATOR_IDENTITY, PartnerDocumentKind.SITE_AUTHORIZATION,
        PartnerDocumentKind.RELAY_SITE_PHOTO)
    PartnerKind.RIDER -> emptyList()
}

@Entity
@DynamicUpdate
@Table(name = "partner_application_documents", uniqueConstraints = [
    UniqueConstraint(name = "uk_partner_application_document_kind", columnNames = ["application_id", "kind"]),
])
class PartnerApplicationDocumentRecord(
    @Id val id: String = UUID.randomUUID().toString(),
    @Column(name = "application_id", nullable = false, updatable = false) val applicationId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, updatable = false, length = 40) val kind: PartnerDocumentKind,
) {
    @Column(nullable = false, length = 36)
    final var revision: String = UUID.randomUUID().toString()
        private set

    @Column(name = "file_id", length = 36, unique = true)
    final var fileId: String? = null
        private set

    @Column(name = "byte_size")
    final var byteSize: Int? = null
        private set

    @Column(name = "file_bytes", columnDefinition = "bytea")
    final var bytes: ByteArray? = null
        private set

    @Column(name = "received_from_revision", length = 36)
    final var receivedFromRevision: String? = null
        private set

    @Column(name = "replacement_reason", length = 1000)
    final var replacementReason: String? = null
        private set

    @Column(name = "replacement_count", nullable = false)
    final var replacementCount: Int = 0
        private set

    internal fun requestReplacement(reason: String) {
        if (fileId == null || replacementReason != null || replacementCount >= MaxReplacementsPerDocument) {
            throw AdminPartyConflict("partner_document_replacement_unavailable", "This document cannot be requested again right now.")
        }
        replacementReason = reason
        replacementCount++
        revision = UUID.randomUUID().toString()
    }

    internal fun receive(image: ByteArray) {
        fileId = UUID.randomUUID().toString()
        byteSize = image.size
        bytes = image
        receivedFromRevision = revision
        replacementReason = null
        revision = UUID.randomUUID().toString()
    }
}

interface PartnerApplicationDocumentMetadata {
    val kind: PartnerDocumentKind
    val revision: String
    val fileId: String?
    val byteSize: Int?
    val replacementReason: String?
    val replacementCount: Int
}

interface PartnerApplicationDocumentRepository : JpaRepository<PartnerApplicationDocumentRecord, String> {
    @Query("""
        select d.kind as kind, d.revision as revision, d.fileId as fileId, d.byteSize as byteSize,
            d.replacementReason as replacementReason, d.replacementCount as replacementCount
        from PartnerApplicationDocumentRecord d where d.applicationId = :applicationId
    """)
    fun listMetadata(applicationId: String): List<PartnerApplicationDocumentMetadata>
    fun findByApplicationIdAndKind(applicationId: String, kind: PartnerDocumentKind): PartnerApplicationDocumentRecord?
    fun findByApplicationIdAndFileId(applicationId: String, fileId: String): PartnerApplicationDocumentRecord?
}

@Service
class PartnerApplicationDocuments(private val documents: PartnerApplicationDocumentRepository) {
    // All writes run inside the application transaction and serialize on its row lock.
    fun start(application: PartnerApplicationRecord) {
        documents.saveAll(partnerDocumentKinds(application.kind).map { kind ->
            PartnerApplicationDocumentRecord(applicationId = application.id, kind = kind)
        })
    }

    fun status(application: PartnerApplicationRecord, reviewer: Boolean = false): PartnerDocumentReview? {
        if (!application.documentReviewRequired) return null
        val rows = documents.listMetadata(application.id).associateBy(PartnerApplicationDocumentMetadata::kind)
        return PartnerDocumentReview(true, partnerDocumentKinds(application.kind).map { kind ->
            val row = checkNotNull(rows[kind]) { "Required document slot is missing." }
            val state = when {
                row.replacementReason != null -> PartnerDocumentState.REPLACEMENT_REQUESTED
                row.fileId != null -> PartnerDocumentState.RECEIVED
                else -> PartnerDocumentState.MISSING
            }
            PartnerApplicationDocument(kind, row.revision, state,
                attachment = row.fileId?.takeIf { reviewer }?.let {
                    RiderApplicationReviewAttachmentDto(it, documentName(kind), "image/jpeg", checkNotNull(row.byteSize))
                },
                replacementReason = row.replacementReason,
                canRequestReplacement = reviewer && application.state == PartnerApplicationState.PENDING &&
                    state == PartnerDocumentState.RECEIVED && row.replacementCount < MaxReplacementsPerDocument)
        })
    }

    fun readyToApprove(application: PartnerApplicationRecord): Boolean =
        status(application)?.documents?.all { it.state == PartnerDocumentState.RECEIVED } != false

    fun requestReplacement(application: PartnerApplicationRecord, kind: PartnerDocumentKind, reason: String) {
        document(application, kind).requestReplacement(reason)
    }

    fun receive(application: PartnerApplicationRecord, kind: PartnerDocumentKind, expectedRevision: String,
        file: MultipartFile): Boolean {
        requireApiInput(PartnerDocumentRevision.matches(expectedRevision)) { "Use a current document revision." }
        val slot = document(application, kind)
        // Replaying the same bytes is safe only while the result is still the current document.
        val retry = slot.receivedFromRevision == expectedRevision && slot.replacementReason == null
        val acceptsUpload = slot.revision == expectedRevision && application.state == PartnerApplicationState.PENDING &&
            (slot.fileId == null || slot.replacementReason != null)
        if (!retry && !acceptsUpload) throw AdminPartyConflict("partner_document_changed", "This document has changed. Refresh the application.")
        val normalized = normalizePartnerDocument(file)
        if (retry) {
            if (slot.bytes?.contentEquals(normalized) == true) return false
            throw AdminPartyConflict("partner_retry_conflict", "This retry differs from the saved document.")
        }
        slot.receive(normalized)
        return true
    }

    fun attachment(applicationId: String, fileId: String): RiderApplicationReviewDownload? =
        documents.findByApplicationIdAndFileId(applicationId, fileId)?.let {
            RiderApplicationReviewDownload(documentName(it.kind), "image/jpeg", checkNotNull(it.byteSize), checkNotNull(it.bytes))
        }

    private fun document(application: PartnerApplicationRecord, kind: PartnerDocumentKind): PartnerApplicationDocumentRecord {
        requireApiInput(kind in partnerDocumentKinds(application.kind)) { "Choose a document required for this application." }
        return documents.findByApplicationIdAndKind(application.id, kind)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }

    private fun documentName(kind: PartnerDocumentKind) = kind.name.lowercase().replace('_', '-') + ".jpg"
}
