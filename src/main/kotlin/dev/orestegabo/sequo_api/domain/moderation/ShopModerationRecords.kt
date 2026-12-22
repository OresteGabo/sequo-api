package dev.orestegabo.sequo_api.domain.moderation

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

enum class ShopReportReason { MISLEADING_LISTING, ORDER_ISSUE, UNSAFE_PRODUCT, INAPPROPRIATE_BEHAVIOR, OTHER }
enum class ShopReportStatus { OPEN, AWAITING_VENDOR, RESOLVED }
enum class ShopReportAction { REQUEST_EXPLANATION, WARN, SUSPEND, LIFT_SUSPENSION, RESOLVE }
enum class ShopReportEntryKind { REQUEST_EXPLANATION, WARN, SUSPEND, LIFT_SUSPENSION, RESOLVE, VENDOR_REPLY }

@Entity
@Table(
    name = "shop_reports",
    uniqueConstraints = [UniqueConstraint(name = "uk_shop_report_retry", columnNames = ["reporter_user_id", "request_id"])],
)
class ShopReportRecord(
    @Id @Column(length = 36) val id: String = UUID.randomUUID().toString(),
    @Column(name = "merchant_id", nullable = false) val merchantId: String,
    @Column(name = "reporter_user_id") val reporterUserId: String?,
    @Column(name = "request_id", nullable = false, length = 128) val requestId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 40) val reason: ShopReportReason,
    @Column(length = 1000) val details: String?,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) var status: ShopReportStatus = ShopReportStatus.OPEN,
    @Column(name = "shared_with_vendor", nullable = false) var sharedWithVendor: Boolean = false,
    @Column(nullable = false) var revision: Long = 0,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt,
)

@Entity
@Table(
    name = "shop_report_entries",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_shop_report_entry_retry", columnNames = ["report_id", "actor_user_id", "request_id"]),
        UniqueConstraint(name = "uk_shop_report_entry_revision", columnNames = ["report_id", "case_revision"]),
    ],
)
class ShopReportEntryRecord(
    @Id @Column(length = 36) val id: String = UUID.randomUUID().toString(),
    @Column(name = "report_id", nullable = false, length = 36) val reportId: String,
    @Column(name = "actor_user_id") val actorUserId: String?,
    @Column(name = "request_id", nullable = false, length = 128) val requestId: String,
    @Column(name = "case_revision", nullable = false) val caseRevision: Long,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 40) val kind: ShopReportEntryKind,
    @Column(nullable = false, length = 1000) val message: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "ends_at") val endsAt: Instant? = null,
)

interface ShopReportRepository : JpaRepository<ShopReportRecord, String> {
    fun findByReporterUserIdAndRequestId(reporterUserId: String, requestId: String): ShopReportRecord?
    fun countByReporterUserIdAndCreatedAtAfter(reporterUserId: String, createdAt: Instant): Long
    fun findByMerchantIdAndSharedWithVendorTrueOrderByUpdatedAtDescIdAsc(merchantId: String, pageable: Pageable): List<ShopReportRecord>
    fun findAllByOrderByUpdatedAtDescIdAsc(pageable: Pageable): List<ShopReportRecord>
    fun findByStatusOrderByUpdatedAtDescIdAsc(status: ShopReportStatus, pageable: Pageable): List<ShopReportRecord>

    @Query("select r.merchantId from ShopReportRecord r where r.id = :id")
    fun findMerchantId(id: String): String?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ShopReportRecord r where r.id = :id")
    fun lockCase(id: String): ShopReportRecord?
}

interface ShopReportEntryRepository : JpaRepository<ShopReportEntryRecord, String> {
    fun findByReportIdAndActorUserIdAndRequestId(reportId: String, actorUserId: String, requestId: String): ShopReportEntryRecord?
    fun findByReportIdInOrderByCaseRevisionAsc(reportIds: Collection<String>): List<ShopReportEntryRecord>
}
