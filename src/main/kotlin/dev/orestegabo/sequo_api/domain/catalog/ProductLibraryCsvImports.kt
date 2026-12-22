package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.dao.TransientDataAccessException
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "product_library_csv_imports")
internal class ProductLibraryCsvImport(
    @Id @Column(length = 36) val id: String,
    @Column(name = "actor_id", length = 128, nullable = false) val actorId: String,
    @Column(name = "reviewed_rows", nullable = false, columnDefinition = "text") val reviewedRows: String,
    @Column(name = "expires_at", nullable = false) val expiresAt: Instant,
    @Column(name = "selection_fingerprint", length = 64) var selectionFingerprint: String? = null,
)

internal interface ProductLibraryCsvImportRepository : JpaRepository<ProductLibraryCsvImport, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from ProductLibraryCsvImport i where i.id = :id and i.actorId = :actorId")
    fun lockOwned(id: String, actorId: String): ProductLibraryCsvImport?

    fun countByActorId(actorId: String): Long

    @Modifying
    @Query("delete from ProductLibraryCsvImport i where i.expiresAt <= :now")
    fun deleteExpired(now: Instant)
}

data class ProductLibraryCsvPreviewRow(
    val line: Int,
    val status: ProductLibraryCsvRowStatus,
    val pack: ProductLibraryCsvPack?,
    val existing: ProductLibraryCsvExisting?,
    val issues: List<ProductLibraryCsvIssue>,
)

data class ProductLibraryCsvPreview(
    val importId: String,
    val expiresAt: Instant,
    val acceptedCount: Int,
    val skippedCount: Int,
    val rows: List<ProductLibraryCsvPreviewRow>,
)

enum class ProductLibraryCsvAction { CREATE_DRAFT, UPDATE_DRAFT }
data class ProductLibraryCsvSelection(val line: Int, val action: ProductLibraryCsvAction)
data class ProductLibraryCsvApplyRequest(val selections: List<ProductLibraryCsvSelection>, val reason: String)

enum class ProductLibraryCsvApplyStatus { CREATED, UPDATED, SKIPPED, FAILED }
data class ProductLibraryCsvApplyRow(
    val line: Int,
    val status: ProductLibraryCsvApplyStatus,
    val itemId: String? = null,
    val revision: Long? = null,
    val issues: List<ProductLibraryCsvIssue> = emptyList(),
)

data class ProductLibraryCsvApplyResult(
    val importId: String,
    val acceptedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val rows: List<ProductLibraryCsvApplyRow>,
)

@Service
class ProductLibraryCsvImports internal constructor(
    private val reviewer: ProductLibraryCsvReview,
    private val imports: ProductLibraryCsvImportRepository,
    private val library: ProductLibraryService,
    private val audit: ProductLibraryAudit,
    private val users: UserRepository,
    private val json: ObjectMapper,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val rowsType = object : TypeReference<List<ProductLibraryCsvReviewedRow>>() {}

    fun template(actor: Authentication): String {
        audit.administrator(actor)
        return reviewer.template()
    }

    fun preview(actor: Authentication, file: MultipartFile): ProductLibraryCsvPreview {
        audit.administrator(actor)
        if (file.size > ProductLibraryCsvMaxBytes.toLong()) {
            throw ProductLibraryProblem(HttpStatus.PAYLOAD_TOO_LARGE, "product_library_csv_too_large", "Upload a CSV file no larger than 256 KiB.")
        }
        val rows = reviewer.review(file.bytes)
        val now = Instant.now()
        val batch = ProductLibraryCsvImport(UUID.randomUUID().toString(), actor.name,
            json.writeValueAsString(rows), now.plus(PreviewLifetime))
        transaction.executeWithoutResult {
            users.lockCheckoutOwner(actor.name) ?: libraryForbidden()
            audit.administrator(actor)
            imports.deleteExpired(now)
            if (imports.countByActorId(actor.name) >= MaxActivePreviews) {
                throw ProductLibraryProblem(HttpStatus.TOO_MANY_REQUESTS, "product_library_csv_preview_limit",
                    "There are 24 recent previews for this account. Reuse an existing preview or wait for it to expire.")
            }
            imports.saveAndFlush(batch)
        }
        val accepted = rows.count { it.write != null }
        return ProductLibraryCsvPreview(batch.id, batch.expiresAt, accepted, rows.size - accepted,
            rows.map { ProductLibraryCsvPreviewRow(it.line, it.status, it.pack, it.existing, it.issues) })
    }

    fun apply(actor: Authentication, importId: String, request: ProductLibraryCsvApplyRequest): ProductLibraryCsvApplyResult {
        audit.administrator(actor, RoleGroups.StaffManagers)
        val id = libraryId(importId)
        requireApiInput(request.selections.size in 1..ProductLibraryCsvMaxRows) { "Select the rows you have reviewed." }
        val choices = request.selections.associateBy { it.line }
        requireApiInput(choices.size == request.selections.size) { "Select each CSV row at most once." }
        val reason = ApiInputPolicy.requiredLongText(request.reason, "reason", 500)
        val fingerprint = libraryDigest(json.writeValueAsString(listOf(reason, request.selections.sortedBy { it.line })))
        val reviewed = requireNotNull(transaction.execute {
            val batch = ownedBatch(id, actor)
            if (batch.selectionFingerprint != null && batch.selectionFingerprint != fingerprint) {
                libraryConflict("product_library_csv_selection_locked", "These selections already started. Retry them or upload a new preview.")
            }
            val rows = json.readValue(batch.reviewedRows, rowsType)
            val byLine = rows.associateBy { it.line }
            requireApiInput(request.selections.all { choice ->
                val row = byLine[choice.line]
                row?.write != null && row.status.name == choice.action.name
            }) { "Choose only the draft actions listed in this preview." }
            batch.selectionFingerprint = fingerprint
            rows
        })
        val results = reviewed.map { row ->
            val choice = choices[row.line]
            if (choice == null) {
                ProductLibraryCsvApplyRow(row.line, ProductLibraryCsvApplyStatus.SKIPPED, issues = row.issues)
            } else {
                applyRow(actor, id, row, choice.action, reason)
            }
        }
        val skipped = results.count { it.status == ProductLibraryCsvApplyStatus.SKIPPED }
        val failed = results.count { it.status == ProductLibraryCsvApplyStatus.FAILED }
        return ProductLibraryCsvApplyResult(id, results.size - skipped - failed, skipped, failed, results)
    }

    private fun applyRow(actor: Authentication, id: String, row: ProductLibraryCsvReviewedRow,
                         action: ProductLibraryCsvAction, reason: String): ProductLibraryCsvApplyRow {
        val existing = row.existing.takeIf { action == ProductLibraryCsvAction.UPDATE_DRAFT }
        val request = requireNotNull(row.write).copy(
            expectedRevision = existing?.revision,
            idempotencyKey = "pack-csv-$id-${row.line}",
            reason = reason,
        )
        return try {
            val item = requireNotNull(transaction.execute {
                // Serialize attempts at this batch, while each row commits or rolls back on its own.
                ownedBatch(id, actor)
                library.saveImportedDraft(actor, existing?.id, request)
            })
            val status = if (existing == null) ProductLibraryCsvApplyStatus.CREATED else ProductLibraryCsvApplyStatus.UPDATED
            ProductLibraryCsvApplyRow(row.line, status, item.id, item.revision)
        } catch (problem: ProductLibraryProblem) {
            if (problem.status == HttpStatus.FORBIDDEN || problem.code == "product_library_csv_expired") throw problem
            failedRow(row.line, problem.code, problem.message.orEmpty(),
                "Run a new preview and review this row against the current Product Library.")
        } catch (problem: ApiInputException) {
            failedRow(row.line, "product_library_csv_row_invalid", problem.publicMessage,
                "Correct this row in the spreadsheet and upload a new preview.")
        } catch (_: TransientDataAccessException) {
            failedRow(row.line, "product_library_csv_row_retry", "This draft could not be saved right now.",
                "Retry the same import. Saved drafts will be recognized without creating duplicates.")
        }
    }

    private fun ownedBatch(id: String, actor: Authentication): ProductLibraryCsvImport {
        val batch = imports.lockOwned(id, actor.name) ?: libraryMissing()
        if (!batch.expiresAt.isAfter(Instant.now())) {
            throw ProductLibraryProblem(HttpStatus.GONE, "product_library_csv_expired", "This CSV preview has expired. Upload the file again.")
        }
        return batch
    }

    private fun failedRow(line: Int, code: String, message: String, fix: String) = ProductLibraryCsvApplyRow(
        line, ProductLibraryCsvApplyStatus.FAILED, issues = listOf(ProductLibraryCsvIssue(code, null, message, fix)),
    )

    private companion object {
        val PreviewLifetime: Duration = Duration.ofHours(24)
        const val MaxActivePreviews = 24L
    }
}

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-item-imports")
class ProductLibraryCsvImportsController(private val imports: ProductLibraryCsvImports) {
    @GetMapping("/template", produces = ["text/csv"])
    fun template(actor: Authentication): ResponseEntity<ByteArray> = ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType("text", "csv", Charsets.UTF_8))
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("sequo-packaged-items.csv").build().toString())
        .body(imports.template(actor).toByteArray(Charsets.UTF_8))

    @PostMapping("/preview", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun preview(actor: Authentication, @RequestParam file: MultipartFile): ResponseEntity<ProductLibraryCsvPreview> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(imports.preview(actor, file))

    @PostMapping("/{id}/apply")
    fun apply(actor: Authentication, @PathVariable id: String, @RequestBody request: ProductLibraryCsvApplyRequest): ResponseEntity<ProductLibraryCsvApplyResult> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(imports.apply(actor, id, request))
}
