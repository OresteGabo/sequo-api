package dev.orestegabo.sequo_api.domain.catalog

import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.annotation.JsonDeserialize
import dev.orestegabo.sequo_api.domain.commerce.CatalogRevisionDeserializer
import java.net.URI
import java.time.Instant
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

class CatalogGalleryError(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

data class SaveCatalogGalleryRequest(
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedRevision: Long? = null,
    val imageIds: List<String>,
    val coverId: String? = null,
)

data class CatalogGalleryImage(
    val id: String,
    val publicUrl: String?,
    val source: String,
    val moderationStatus: ProductMediaModerationStatus = ProductMediaModerationStatus.Approved,
    val cameraVerified: Boolean = false,
    val capturedAt: Instant? = null,
    val catalogImageId: String? = null,
    val coverEligible: Boolean = false,
    val cover: Boolean = false,
)

data class CatalogGalleryReference(
    val id: String,
    val publicUrl: String,
    val source: ProductMediaSource = ProductMediaSource.GenericCatalogReference,
    val moderationStatus: ProductMediaModerationStatus = ProductMediaModerationStatus.Approved,
)

data class MerchantCatalogGalleryDto(
    val productId: String,
    val revision: Long,
    val coverId: String?,
    val images: List<CatalogGalleryImage>,
    val approvedReferences: List<CatalogGalleryReference>,
)

internal data class CatalogGallerySelection(val imageIds: List<String>, val coverId: String?)

internal data class CatalogGalleryView(val images: List<CatalogGalleryImage>, val coverId: String?) {
    val cover = images.firstOrNull { it.id == coverId }

    fun approvedPhotoUrl(catalogImageId: String): String? =
        images.firstOrNull {
            it.id == "catalog:$catalogImageId" && it.moderationStatus == ProductMediaModerationStatus.Approved
        }?.publicUrl
}

@Service
class CatalogGallery(
    private val jdbc: NamedParameterJdbcTemplate,
    private val json: ObjectMapper,
    @Value("\${sequo.catalog.approved-generic-image-url:}") approvedGenericImageUrl: String,
) {
    private val approvedStandardReference = approvedGenericImageUrl.trim().let { url ->
        val uri = runCatching { URI.create(url) }.getOrNull()
        url.takeIf { it.length <= 500 && uri?.scheme == "https" && uri.host != null && uri.userInfo == null && uri.fragment == null }
            ?.let { CatalogGalleryReference("standard", it) }
    }

    internal fun references(product: ProductRecord): List<CatalogGalleryReference> =
        if (product.kind == CatalogProductKind.GenericSealedItem) listOfNotNull(approvedStandardReference) else emptyList()

    internal fun galleries(products: Collection<ProductRecord>): Map<String, CatalogGalleryView> {
        val galleryRows = approvedImages(products.map { it.id })
        return products.associate { it.id to view(it, galleryRows[it.id].orEmpty()) }
    }

    internal fun forMerchant(product: ProductRecord): MerchantCatalogGalleryDto {
        val gallery = current(product)
        return MerchantCatalogGalleryDto(product.id, product.version, gallery.coverId, gallery.images.map { image ->
            // Legacy primary URLs remain visible in the historical storefront, but only vetted sources are fetched in Vendor.
            if (image.id == primaryId && image.publicUrl != catalogProductImagePath(product.id) &&
                image.publicUrl != approvedStandardReference?.publicUrl && image.publicUrl?.let(::isManagedUrl) != true) {
                image.copy(publicUrl = null)
            } else image
        }, references(product))
    }

    /** The caller holds the product row lock, shared with the camera, reference and product update paths. */
    internal fun replace(product: ProductRecord, request: SaveCatalogGalleryRequest): Boolean {
        val before = current(product)
        val ids = request.imageIds
        if (request.expectedRevision == null || request.expectedRevision < 0 || ids.toSet().size != ids.size ||
            (request.coverId != null && request.coverId != ids.firstOrNull())) {
            throw CatalogGalleryError(HttpStatus.BAD_REQUEST, "catalog_gallery_invalid", "Choose each photo once and place the cover first.")
        }
        if (ids == before.images.map { it.id } && request.coverId == before.coverId) return false
        verifyRevision(product, request.expectedRevision)
        val currentImages = before.images.associateBy { it.id }
        val cover = currentImages[request.coverId]
        if (ids.any { it !in currentImages } || (request.coverId != null && cover?.coverEligible != true && request.coverId != before.coverId)) {
            throw CatalogGalleryError(HttpStatus.BAD_REQUEST, "catalog_gallery_media_ineligible", "Select a photo approved for this product and use an eligible cover.")
        }
        if (product.photoRequired && product.status == CatalogProductStatus.ACTIVE && before.coverId != null && request.coverId == null) {
            throw CatalogGalleryError(HttpStatus.BAD_REQUEST, "catalog_gallery_photo_required", "This active product needs a cover photo.")
        }
        product.gallerySelection = json.writeValueAsString(CatalogGallerySelection(ids, request.coverId))
        return true
    }

    internal fun verifyRevision(product: ProductRecord, expectedRevision: Long?) {
        if (expectedRevision != null && expectedRevision != product.version) {
            throw CatalogGalleryError(HttpStatus.CONFLICT, "catalog_gallery_stale", "The product photos changed. Refresh the gallery and try again.")
        }
    }

    internal fun primaryReplaced(product: ProductRecord) {
        val selection = selection(product) ?: return
        product.gallerySelection = json.writeValueAsString(CatalogGallerySelection(
            listOf(primaryId) + selection.imageIds.filterNot { it == primaryId }, primaryId,
        ))
    }

    internal fun isPrimaryCover(product: ProductRecord): Boolean = current(product).coverId == primaryId

    internal fun primaryVisible(product: ProductRecord): Boolean = selection(product)?.imageIds?.contains(primaryId) ?: true

    internal fun canPublish(product: ProductRecord, view: CatalogGalleryView = current(product)): Boolean {
        val cover = view.cover ?: return false
        return product.gallerySelection == null || cover.coverEligible
    }

    private fun current(product: ProductRecord): CatalogGalleryView = galleries(listOf(product)).getValue(product.id)

    private fun selection(product: ProductRecord): CatalogGallerySelection? = product.gallerySelection?.let {
        json.readValue(it, CatalogGallerySelection::class.java)
    }

    private fun view(product: ProductRecord, rows: List<GalleryRow>): CatalogGalleryView {
        val primary = product.imageUrl?.takeIf(String::isNotBlank)?.let { primaryImage(product, it) }
        val images = (listOfNotNull(primary) + rows.map { row -> row.toImage(product.kind) }).distinctBy { it.publicUrl }
        val saved = selection(product)
        val ordered = if (saved == null) images else {
            val byId = images.associateBy { it.id }
            saved.imageIds.mapNotNull(byId::get)
        }
        val coverId = (if (saved == null) primary?.id else saved.coverId)?.takeIf { id -> ordered.any { it.id == id } }
        return CatalogGalleryView(ordered.map { it.copy(cover = it.id == coverId) }, coverId)
    }

    private fun primaryImage(product: ProductRecord, url: String): CatalogGalleryImage {
        val ownPayload = url == catalogProductImagePath(product.id)
        val camera = ownPayload && product.cameraVerified
        val capture = if (camera) product.capturedAtLabel?.let { runCatching { Instant.parse(it) }.getOrNull() } else null
        val standard = approvedStandardReference?.takeIf { it.publicUrl == url }
        val generic = product.kind == CatalogProductKind.GenericSealedItem && (ownPayload || standard != null)
        val managed = isManagedUrl(url)
        return CatalogGalleryImage(
            id = primaryId,
            publicUrl = url,
            source = when {
                camera -> ProductMediaSource.LiveCamera.name
                generic -> ProductMediaSource.GenericCatalogReference.name
                else -> "SequoManaged"
            },
            moderationStatus = if (camera || generic || managed) ProductMediaModerationStatus.Approved else ProductMediaModerationStatus.NeedsReview,
            cameraVerified = camera,
            capturedAt = capture,
            catalogImageId = standard?.id?.takeIf { generic },
            coverEligible = camera || generic || (managed && product.kind == CatalogProductKind.GenericSealedItem),
        )
    }

    private fun approvedImages(productIds: Collection<String>): Map<String, List<GalleryRow>> = productIds.distinct().chunked(500)
        .flatMap { ids ->
            jdbc.query(
                """
                select id, product_id, public_url, source
                from catalog_images
                where product_id in (:productIds) and moderation_status = 'Approved'
                  and public_url like :managedPrefix
                order by product_id, created_at, id
                """.trimIndent(),
                mapOf("productIds" to ids, "managedPrefix" to "$catalogMediaBase%"),
            ) { row, _ -> GalleryRow(row.getString("id"), row.getString("product_id"), row.getString("public_url"), row.getString("source")) }
        }
        .filter { isManagedUrl(it.url) }
        .groupBy { it.productId }

    private data class GalleryRow(val id: String, val productId: String, val url: String, val storedSource: String) {
        fun toImage(kind: CatalogProductKind): CatalogGalleryImage {
            val camera = storedSource == "SellerLiveCapture" || storedSource == ProductMediaSource.LiveCamera.name
            val generic = storedSource == "SupplierReference" || storedSource == ProductMediaSource.GenericCatalogReference.name
            return CatalogGalleryImage(
                id = "catalog:$id",
                publicUrl = url,
                source = when {
                    camera -> ProductMediaSource.LiveCamera.name
                    generic -> ProductMediaSource.GenericCatalogReference.name
                    else -> "SequoManaged"
                },
                coverEligible = if (kind == CatalogProductKind.SellerSpecific) camera else generic || storedSource == "SequoManaged",
            )
        }
    }

    private companion object {
        const val primaryId = "primary"
        const val catalogMediaBase = "https://api.sequoservice.com/test-catalog/"
        val managedImageUrl = Regex("${Regex.escape(catalogMediaBase)}[A-Za-z0-9][A-Za-z0-9_.-]{0,195}\\.(?:jpg|jpeg|png|webp)")

        fun isManagedUrl(url: String): Boolean = managedImageUrl.matches(url) && ".." !in url.substringAfterLast('/')
    }
}
