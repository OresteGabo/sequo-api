package dev.orestegabo.sequo_api.domain.store

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.catalog.MAX_PUBLIC_JPEG_BYTES
import dev.orestegabo.sequo_api.domain.catalog.normalizeJpeg
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class MerchantStorefrontImageKind(val path: String) {
    LOGO("logo"), COVER("cover");

    companion object {
        fun fromPath(path: String): MerchantStorefrontImageKind =
            entries.firstOrNull { it.path == path } ?: throw IllegalArgumentException("Choose a logo or cover image.")
    }
}

@Entity
@Table(name = "merchant_storefront_images")
class MerchantStorefrontImage(
    @Id @Column(length = 36) val id: String,
    @Column(name = "merchant_id", nullable = false) val merchantId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 8) val kind: MerchantStorefrontImageKind,
    @Column(nullable = false, columnDefinition = "bytea") val jpeg: ByteArray,
)

interface MerchantStorefrontImageRepository : JpaRepository<MerchantStorefrontImage, String> {
    fun findByIdAndMerchantIdAndKind(id: String, merchantId: String, kind: MerchantStorefrontImageKind): MerchantStorefrontImage?

    @Modifying
    @Query("delete from MerchantStorefrontImage i where i.id = :id and i.merchantId = :merchantId and i.kind = :kind")
    fun deleteOwned(id: String, merchantId: String, kind: MerchantStorefrontImageKind)
}

@Entity
@Table(
    name = "merchant_storefront_image_changes",
    uniqueConstraints = [UniqueConstraint(name = "uk_merchant_storefront_image_retry", columnNames = ["merchant_id", "idempotency_key"])],
)
class MerchantStorefrontImageChange(
    @Id @Column(length = 36) val id: String,
    @Column(name = "merchant_id", nullable = false) val merchantId: String,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 8) val kind: MerchantStorefrontImageKind,
    @Column(name = "asset_id", length = 36) val assetId: String?,
    @Column(name = "idempotency_key", nullable = false, length = 128) val idempotencyKey: String,
    @Column(name = "intent_hash", nullable = false, length = 64) val intentHash: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
)

interface MerchantStorefrontImageChangeRepository : JpaRepository<MerchantStorefrontImageChange, String> {
    fun findByMerchantIdAndIdempotencyKey(merchantId: String, idempotencyKey: String): MerchantStorefrontImageChange?
}

internal fun merchantStorefrontImageUrl(merchantId: String, kind: String, imageId: String): String =
    "/api/catalog/merchant-images/$merchantId/$kind/$imageId"

@Service
class MerchantStorefrontImageService(
    private val profiles: MerchantStorefrontProfileService,
    private val storefronts: MerchantStorefrontRepository,
    private val images: MerchantStorefrontImageRepository,
    private val changes: MerchantStorefrontImageChangeRepository,
) {
    @Transactional(rollbackFor = [Exception::class])
    fun replace(
        actor: String,
        merchantId: String,
        kind: MerchantStorefrontImageKind,
        expectedRevision: String,
        idempotencyKey: String,
        file: MultipartFile,
    ): MerchantStorefrontProfileDto {
        val locked = profiles.lockForOwnerUpdate(actor, ApiInputPolicy.requiredIdentifier(merchantId, "merchantId"))
        require(file.contentType == MediaType.IMAGE_JPEG_VALUE) { "Shop images must be JPEG files." }
        require(file.size in 1..MAX_PUBLIC_JPEG_BYTES.toLong()) { "Shop images must be at most 8 MiB." }
        val bytes = try {
            file.bytes
        } catch (error: IOException) {
            throw IllegalArgumentException("The image upload could not be read.", error)
        }
        require(bytes.size in 5..MAX_PUBLIC_JPEG_BYTES &&
            bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() &&
            bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte()
        ) { "The image upload must be a complete JPEG." }
        return change(locked, actor, kind, expectedRevision, idempotencyKey, bytes)
    }

    @Transactional(rollbackFor = [Exception::class])
    fun remove(
        actor: String,
        merchantId: String,
        kind: MerchantStorefrontImageKind,
        expectedRevision: String,
        idempotencyKey: String,
    ): MerchantStorefrontProfileDto {
        val locked = profiles.lockForOwnerUpdate(actor, ApiInputPolicy.requiredIdentifier(merchantId, "merchantId"))
        return change(locked, actor, kind, expectedRevision, idempotencyKey, null)
    }

    private fun change(
        locked: LockedMerchantStorefrontProfile,
        actor: String,
        kind: MerchantStorefrontImageKind,
        expectedRevision: String,
        rawKey: String,
        bytes: ByteArray?,
    ): MerchantStorefrontProfileDto {
        val merchantId = locked.merchant.id
        val key = ApiInputPolicy.requiredIdempotencyKey(rawKey)
        val revision = ApiInputPolicy.requiredShortToken(expectedRevision, "expectedRevision")
        val content = bytes?.let(::sha256) ?: "remove"
        val intent = sha256(listOf(actor, merchantId, kind.name, revision, content).joinToString("\u0000").toByteArray())
        changes.findByMerchantIdAndIdempotencyKey(merchantId, key)?.let { earlier ->
            if (earlier.intentHash != intent) throw MerchantStorefrontProfileConflict("This retry key belongs to a different shop image change.")
            return locked.snapshot()
        }
        locked.requireRevision(revision)
        val oldId = locked.storefront?.assetId(kind)
        val newId = bytes?.let {
            val jpeg = normalizeJpeg(it, requireCompleteImage = true)
            UUID.randomUUID().toString().also { id -> images.save(MerchantStorefrontImage(id, merchantId, kind, jpeg)) }
        }
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        if (oldId != newId) {
            val storefront = locked.storefrontForUpdate()
            when (kind) {
                MerchantStorefrontImageKind.LOGO -> storefront.logoAssetId = newId
                MerchantStorefrontImageKind.COVER -> storefront.coverAssetId = newId
            }
        }
        changes.save(MerchantStorefrontImageChange(UUID.randomUUID().toString(), merchantId, actor, kind, newId, key, intent, now))
        val updated = locked.snapshot()
        oldId?.let { images.deleteOwned(it, merchantId, kind) }
        return updated
    }

    @Transactional(readOnly = true)
    fun publicImage(merchantId: String, kind: MerchantStorefrontImageKind, imageId: String): ByteArray? {
        val shopId = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        if (runCatching { UUID.fromString(imageId).toString() }.getOrNull() != imageId) return null
        val storefront = storefronts.findById(shopId).orElse(null) ?: return null
        if (!storefront.active || storefront.merchant?.status != "ACTIVE" || storefront.assetId(kind) != imageId) return null
        return images.findByIdAndMerchantIdAndKind(imageId, shopId, kind)?.jpeg
    }

    private fun MerchantStorefrontRecord.assetId(kind: MerchantStorefrontImageKind): String? = when (kind) {
        MerchantStorefrontImageKind.LOGO -> logoAssetId
        MerchantStorefrontImageKind.COVER -> coverAssetId
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

@RestController
class MerchantStorefrontImageController(private val images: MerchantStorefrontImageService) {
    @PostMapping("/api/merchant/storefront/profile/images/{kind}", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun upload(
        @AuthenticationPrincipal actor: String?,
        @PathVariable kind: String,
        @RequestParam merchantId: String,
        @RequestParam expectedRevision: String,
        @RequestParam idempotencyKey: String,
        @RequestParam file: MultipartFile,
    ): ResponseEntity<Any> {
        if (actor == null) return ResponseEntity.status(401).build()
        val result = images.replace(actor, merchantId, MerchantStorefrontImageKind.fromPath(kind), expectedRevision, idempotencyKey, file)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
    }

    @DeleteMapping("/api/merchant/storefront/profile/images/{kind}")
    fun remove(
        @AuthenticationPrincipal actor: String?,
        @PathVariable kind: String,
        @RequestParam merchantId: String,
        @RequestParam expectedRevision: String,
        @RequestParam idempotencyKey: String,
    ): ResponseEntity<Any> {
        if (actor == null) return ResponseEntity.status(401).build()
        val result = images.remove(actor, merchantId, MerchantStorefrontImageKind.fromPath(kind), expectedRevision, idempotencyKey)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
    }

    @GetMapping("/api/catalog/merchant-images/{merchantId}/{kind}/{imageId}", produces = [MediaType.IMAGE_JPEG_VALUE])
    fun publicImage(@PathVariable merchantId: String, @PathVariable kind: String, @PathVariable imageId: String): ResponseEntity<ByteArray> {
        val bytes = images.publicImage(merchantId, MerchantStorefrontImageKind.fromPath(kind), imageId)
            ?: return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG).body(bytes)
    }
}
