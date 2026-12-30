package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.requireApiInput
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import jakarta.persistence.Version
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.multipart.MultipartFile
import java.io.IOException
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

data class RiderApplicationReviewAttachmentDto(
    val id: String,
    val fileName: String,
    val contentType: String,
    val byteSize: Int,
)

data class RiderApplicationReviewRequestDto(
    val id: String,
    val message: String,
    val attachmentRequired: Boolean,
    val requestedAt: Instant,
    val respondedAt: Instant?,
    val responseNote: String?,
    val attachments: List<RiderApplicationReviewAttachmentDto>,
)

class RiderApplicationReviewValidatedAttachment internal constructor(
    val fileName: String,
    val contentType: String,
    val sha256: String,
    internal val bytes: ByteArray,
) {
    val byteSize: Int get() = bytes.size
}

class RiderApplicationReviewDownload internal constructor(
    val fileName: String,
    val contentType: String,
    val byteSize: Int,
    val bytes: ByteArray,
)

@Entity
@Table(name = "rider_application_review_requests", uniqueConstraints = [
    UniqueConstraint(name = "uk_rider_review_request_key", columnNames = ["application_id", "request_idempotency_key"]),
    UniqueConstraint(name = "uk_rider_review_open_slot", columnNames = ["application_id", "open_slot"]),
])
class RiderApplicationReviewRequestRecord(
    @Id val id: String = UUID.randomUUID().toString(),
    @Column(name = "application_id", nullable = false, updatable = false) val applicationId: String,
    @Column(name = "requested_by_user_id", nullable = false, updatable = false) val requestedByUserId: String,
    @Column(nullable = false, updatable = false, length = 1000) val message: String,
    @Column(name = "attachment_required", nullable = false, updatable = false) val attachmentRequired: Boolean,
    @Column(name = "requested_at", nullable = false, updatable = false) val requestedAt: Instant,
    @Column(name = "request_idempotency_key", nullable = false, updatable = false, length = 128) val requestIdempotencyKey: String,
    @Column(name = "request_intent_hash", nullable = false, updatable = false, length = 64) val requestIntentHash: String,
) {
    @Column(name = "open_slot")
    var openSlot: Boolean? = true
        internal set

    @Column(name = "responded_at")
    var respondedAt: Instant? = null
        internal set

    @Column(name = "response_note", length = 2000)
    var responseNote: String? = null
        internal set

    @Column(name = "response_idempotency_key", length = 128)
    var responseIdempotencyKey: String? = null
        internal set

    @Column(name = "response_intent_hash", length = 64)
    var responseIntentHash: String? = null
        internal set

    @Version @Column(nullable = false)
    var version: Long = 0
        internal set

    internal fun recordResponse(note: String?, idempotencyKey: String, intentHash: String, at: Instant) {
        check(openSlot == true)
        respondedAt = at
        responseNote = note
        responseIdempotencyKey = idempotencyKey
        responseIntentHash = intentHash
        openSlot = null
    }
}

@Entity
@Table(name = "rider_application_review_attachments", uniqueConstraints = [
    UniqueConstraint(name = "uk_rider_review_attachment_position", columnNames = ["request_id", "file_position"]),
])
class RiderApplicationReviewAttachmentRecord(
    @Id val id: String = UUID.randomUUID().toString(),
    @Column(name = "request_id", nullable = false, updatable = false) val requestId: String,
    @Column(name = "file_position", nullable = false, updatable = false) val filePosition: Int,
    @Column(name = "file_name", nullable = false, updatable = false, length = 120) val fileName: String,
    @Column(name = "content_type", nullable = false, updatable = false, length = 40) val contentType: String,
    @Column(name = "byte_size", nullable = false, updatable = false) val byteSize: Int,
    @Column(name = "file_bytes", nullable = false, updatable = false, columnDefinition = "bytea") val bytes: ByteArray,
)

interface RiderApplicationReviewRequestRepository : JpaRepository<RiderApplicationReviewRequestRecord, String> {
    fun findByApplicationIdAndId(applicationId: String, id: String): RiderApplicationReviewRequestRecord?
    fun findByApplicationIdAndRequestIdempotencyKey(applicationId: String, requestIdempotencyKey: String): RiderApplicationReviewRequestRecord?
    fun findAllByApplicationIdOrderByRequestedAtAscIdAsc(applicationId: String): List<RiderApplicationReviewRequestRecord>
    fun existsByApplicationIdAndOpenSlotTrue(applicationId: String): Boolean
}

interface RiderApplicationReviewAttachmentSummary {
    val requestId: String
    val id: String
    val fileName: String
    val contentType: String
    val byteSize: Int
}

interface RiderApplicationReviewAttachmentRepository : JpaRepository<RiderApplicationReviewAttachmentRecord, String> {
    @Query("""
        select a.requestId as requestId, a.id as id, a.fileName as fileName, a.contentType as contentType, a.byteSize as byteSize
        from RiderApplicationReviewAttachmentRecord a, RiderApplicationReviewRequestRecord r
        where a.requestId = r.id and r.applicationId = :applicationId
        order by a.filePosition
    """)
    fun listMetadata(applicationId: String): List<RiderApplicationReviewAttachmentSummary>

    @Query("""
        select a from RiderApplicationReviewAttachmentRecord a, RiderApplicationReviewRequestRecord r
        where a.id = :attachmentId and a.requestId = r.id and r.applicationId = :applicationId
    """)
    fun findForDownload(applicationId: String, attachmentId: String): RiderApplicationReviewAttachmentRecord?
}

@Service
class RiderApplicationReviewEvidence(
    private val requests: RiderApplicationReviewRequestRepository,
    private val attachments: RiderApplicationReviewAttachmentRepository,
) {
    fun list(applicationId: String): List<RiderApplicationReviewRequestDto> {
        val applicationRequests = requests.findAllByApplicationIdOrderByRequestedAtAscIdAsc(applicationId)
        if (applicationRequests.isEmpty()) return emptyList()
        val filesByRequest = attachments.listMetadata(applicationId).groupBy(RiderApplicationReviewAttachmentSummary::requestId)
        return applicationRequests.map { request ->
            RiderApplicationReviewRequestDto(
                id = request.id,
                message = request.message,
                attachmentRequired = request.attachmentRequired,
                requestedAt = request.requestedAt,
                respondedAt = request.respondedAt,
                responseNote = request.responseNote,
                attachments = filesByRequest[request.id].orEmpty().map {
                    RiderApplicationReviewAttachmentDto(it.id, it.fileName, it.contentType, it.byteSize)
                },
            )
        }
    }

    fun findRequest(applicationId: String, requestId: String): RiderApplicationReviewRequestRecord? =
        requests.findByApplicationIdAndId(applicationId, requestId)

    fun findByRequestKey(applicationId: String, idempotencyKey: String): RiderApplicationReviewRequestRecord? =
        requests.findByApplicationIdAndRequestIdempotencyKey(applicationId, idempotencyKey)

    fun hasOpenRequest(applicationId: String): Boolean = requests.existsByApplicationIdAndOpenSlotTrue(applicationId)

    @Transactional(propagation = Propagation.MANDATORY)
    fun createRequest(
        applicationId: String,
        requestedByUserId: String,
        message: String,
        attachmentRequired: Boolean,
        idempotencyKey: String,
        intentHash: String,
        requestedAt: Instant,
    ): RiderApplicationReviewRequestRecord = requests.save(RiderApplicationReviewRequestRecord(
        applicationId = applicationId,
        requestedByUserId = requestedByUserId,
        message = message,
        attachmentRequired = attachmentRequired,
        requestedAt = requestedAt,
        requestIdempotencyKey = idempotencyKey,
        requestIntentHash = intentHash,
    ))

    fun prepareAttachments(files: List<MultipartFile>): List<RiderApplicationReviewValidatedAttachment> =
        validateRiderApplicationReviewAttachments(files)

    @Transactional(propagation = Propagation.MANDATORY)
    fun saveResponse(
        request: RiderApplicationReviewRequestRecord,
        responseNote: String?,
        idempotencyKey: String,
        intentHash: String,
        files: List<RiderApplicationReviewValidatedAttachment>,
        respondedAt: Instant,
    ) {
        request.recordResponse(responseNote, idempotencyKey, intentHash, respondedAt)
        requests.save(request)
        attachments.saveAll(files.mapIndexed { index, file ->
            RiderApplicationReviewAttachmentRecord(
                requestId = request.id,
                filePosition = index,
                fileName = file.fileName,
                contentType = file.contentType,
                byteSize = file.byteSize,
                bytes = file.bytes,
            )
        })
    }

    fun findAttachment(applicationId: String, attachmentId: String): RiderApplicationReviewDownload? =
        attachments.findForDownload(applicationId, attachmentId)?.let {
            RiderApplicationReviewDownload(it.fileName, it.contentType, it.byteSize, it.bytes)
        }
}

private const val MaxReviewFiles = 3
private const val MaxReviewFileSize = 5 * 1024 * 1024
private const val MaxReviewResponseSize = 8 * 1024 * 1024

private enum class ReviewAttachmentFormat(val contentType: String, val extension: String, val signature: ByteArray) {
    Pdf("application/pdf", "pdf", "%PDF-".encodeToByteArray()),
    Jpeg("image/jpeg", "jpg", byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())),
    Png("image/png", "png", byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a));

    fun matches(bytes: ByteArray): Boolean = bytes.size >= signature.size && signature.indices.all { bytes[it] == signature[it] }
}

internal fun validateRiderApplicationReviewAttachments(files: List<MultipartFile>): List<RiderApplicationReviewValidatedAttachment> {
    requireApiInput(files.size <= MaxReviewFiles) { "Attach up to 3 files per response." }
    files.forEach { file ->
        requireApiInput(file.size in 1..MaxReviewFileSize.toLong()) { "Each attachment must be between 1 byte and 5 MiB." }
    }
    requireApiInput(files.sumOf(MultipartFile::getSize) <= MaxReviewResponseSize) { "Attachments must total 8 MiB or less." }

    return files.map { file ->
        val bytes = try {
            file.inputStream.use { it.readNBytes(file.size.toInt() + 1) }
        } catch (_: IOException) {
            throw ApiInputException("Could not read the attachment. Select the file again.")
        }
        requireApiInput(bytes.size.toLong() == file.size) { "Could not read the complete attachment. Select the file again." }
        val format = ReviewAttachmentFormat.entries.firstOrNull { it.matches(bytes) }
            ?: throw ApiInputException("Attach a PDF, JPEG, or PNG file.")
        val fileName = safeReviewFileName(file.originalFilename, format.extension)
        val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        RiderApplicationReviewValidatedAttachment(fileName, format.contentType, sha256, bytes)
    }
}

private fun safeReviewFileName(fileName: String?, extension: String): String {
    val normalized = Normalizer.normalize(fileName.orEmpty(), Normalizer.Form.NFKC)
    val basename = normalized.substringAfterLast('/').substringAfterLast('\\')
    val stem = basename.substringBeforeLast('.').map { char ->
        if (char.isLetterOrDigit() || char in " -_()") char else '_'
    }.joinToString("").trim(' ', '_').take(110).trimEnd()
    return "${stem.ifEmpty { "attachment" }}.$extension"
}
