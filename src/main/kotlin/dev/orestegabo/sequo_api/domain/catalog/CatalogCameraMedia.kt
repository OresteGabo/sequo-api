package dev.orestegabo.sequo_api.domain.catalog

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import org.springframework.dao.DataAccessException
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Service

internal const val MAX_PUBLIC_JPEG_BYTES = 8 * 1024 * 1024
internal const val MAX_PUBLIC_JPEG_PIXELS = 12_000_000L
internal const val MAX_CATALOG_CAPTURE_AGE_SECONDS = 900L

class CatalogCameraRejected(val code: String, message: String) : IllegalArgumentException(message)
internal class CatalogCameraConflict : RuntimeException()
internal class CatalogCameraStorageUnavailable(cause: Throwable) : RuntimeException(cause)

internal data class CatalogCameraWrite(val snapshot: ProductMediaSnapshot, val changed: Boolean)

internal fun catalogProductImagePath(productId: String): String = "/api/catalog/products/$productId/image"

internal fun catalogGalleryImagePath(productId: String, imageId: String): String =
    "/api/catalog/products/$productId/gallery/$imageId/image"

@Entity
@Table(name = "catalog_gallery_camera_payloads")
class CatalogGalleryCameraPayload(
    @Id @Column(name = "image_id") val imageId: String,
    @Column(name = "captured_at", nullable = false, length = 40) val capturedAt: String,
    @Column(nullable = false, columnDefinition = "bytea") val jpeg: ByteArray,
)

@Entity
@Table(name = "catalog_camera_payloads")
class CatalogCameraPayload(
    @Id @Column(name = "product_id") val productId: String,
    @Column(nullable = false, columnDefinition = "bytea") val jpeg: ByteArray,
)

interface CatalogCameraPayloadRepository : JpaRepository<CatalogCameraPayload, String>

@Service
class CatalogCameraMedia(private val payloads: CatalogCameraPayloadRepository) {
    /** Authorized SEQUO generic approval stores actual pixels without claiming camera evidence. */
    fun storeApprovedGeneric(product: ProductRecord, fileName: String, contentType: String, bytes: ByteArray): StoredProductMedia {
        require(product.kind == CatalogProductKind.GenericSealedItem) { "Generic uploads are limited to standard sealed products." }
        require(contentType == "image/jpeg") { "Generic uploads must be JPEG images." }
        require(fileName.isNotBlank() && fileName.none { it.isISOControl() || it == '/' || it == '\\' } &&
            fileName.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg")) { "Use a JPEG file name without paths." }
        require(bytes.size in 1..MAX_PUBLIC_JPEG_BYTES) { "Generic images must be at most 8 MiB." }
        require(bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()) { "The image is not a JPEG." }
        payloads.save(CatalogCameraPayload(product.id, normalizeJpeg(bytes)))
        return StoredProductMedia("products/${product.id}/generic.jpg", "/api/catalog/products/${product.id}/image")
    }

    internal fun upload(
        product: ProductRecord,
        fileName: String,
        contentType: String,
        bytes: ByteArray,
        capturedAt: java.time.Instant,
        deviceId: String,
        compareWithSaved: Boolean,
        verifyChange: () -> Unit,
    ): CatalogCameraWrite {
        var changed = false
        val snapshot = verifyAndStore(product, fileName, contentType, bytes, capturedAt, deviceId) { jpeg ->
            val previous = if (compareWithSaved) read(product.id) else null
            if (previous != null) {
                if (!previous.contentEquals(jpeg)) throw CatalogCameraConflict()
            } else {
                verifyChange()
                usingStorage { payloads.saveAndFlush(CatalogCameraPayload(product.id, jpeg)) }
                changed = true
            }
            StoredProductMedia("products/${product.id}/camera.jpg", catalogProductImagePath(product.id))
        }
        return CatalogCameraWrite(snapshot, changed)
    }

    internal fun verifyAndStore(
        product: ProductRecord,
        fileName: String,
        contentType: String,
        bytes: ByteArray,
        capturedAt: java.time.Instant,
        deviceId: String,
        store: (ByteArray) -> StoredProductMedia,
    ): ProductMediaSnapshot {
        require(contentType == "image/jpeg") { "Camera uploads must be JPEG images." }
        val hash = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val policy = ProductMediaPolicyService(
            storage = { capture ->
                val jpeg = normalizeJpeg(capture.contentBytes, requireCompleteImage = true)
                usingStorage { store(jpeg) }
            },
            moderator = { ProductMediaModerationResult(ProductMediaModerationStatus.Approved) },
        )
        return when (val result = policy.accept(
            ProductMediaSubmission.LiveCameraCapture(
                product.id, product.kind, fileName, contentType, bytes.size.toLong(), bytes,
                LiveCameraMetadata(capturedAt, deviceId, hash),
            )
        )) {
            is ProductMediaUploadResult.Accepted -> result.snapshot
            is ProductMediaUploadResult.Rejected -> throw CatalogCameraRejected(result.error.code, result.error.message)
        }
    }

    fun read(productId: String): ByteArray? =
        usingStorage { payloads.findById(productId).orElse(null)?.jpeg }

    private fun <T> usingStorage(operation: () -> T): T = try {
        operation()
    } catch (error: DataAccessException) {
        throw CatalogCameraStorageUnavailable(error)
    }
}

internal fun normalizeJpeg(bytes: ByteArray, requireCompleteImage: Boolean = false): ByteArray {
    val reader = ImageIO.getImageReadersByFormatName("JPEG").next()
    var decodeWarning = false
    if (requireCompleteImage) reader.addIIOReadWarningListener { _, _ -> decodeWarning = true }
    try {
        MemoryCacheImageInputStream(bytes.inputStream()).use { stream ->
            reader.input = stream
            require(reader.getWidth(0).toLong() * reader.getHeight(0) <= MAX_PUBLIC_JPEG_PIXELS) {
                "Image dimensions are too large."
            }
            val decoded = reader.read(0)
            require(!decodeWarning) { "The JPEG image is incomplete or damaged." }
            val output = ByteArrayOutputStream()
            check(ImageIO.write(decoded, "jpeg", output))
            require(output.size() <= MAX_PUBLIC_JPEG_BYTES) { "Processed image exceeds the upload size limit." }
            return output.toByteArray()
        }
    } catch (error: IOException) {
        throw IllegalArgumentException("The image is not a readable JPEG.", error)
    } finally {
        reader.dispose()
    }
}
