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
    private val productLibrary: ProductLibraryService,
    @Value("\${sequo.catalog.approved-generic-image-url:}") approvedGenericImageUrl: String,
) {
    private val approvedStandardReference = approvedGenericImageUrl.trim().let { url ->
        val uri = runCatching { URI.create(url) }.getOrNull()
        url.takeIf { it.length <= 500 && uri?.scheme == "https" && uri.host != null && uri.userInfo == null && uri.fragment == null }
            ?.let { CatalogGalleryReference("standard", it) }
    }

    internal fun references(product: ProductRecord): List<CatalogGalleryReference> =
        if (!product.usesLibraryManagedListing && product.kind == CatalogProductKind.GenericSealedItem) {
            listOfNotNull(approvedStandardReference)
        } else emptyList()

    internal fun galleries(
        products: Collection<ProductRecord>,
        libraryItems: Map<String, ProductLibraryItemDto> = productLibrary.byIds(
            products.filter { it.usesLibraryManagedListing }.mapNotNull { it.productLibraryItemId },
        ),
    ): Map<String, CatalogGalleryView> {
        val sellerOffers = products.filterNot { it.usesLibraryManagedListing }
        val galleryRows = approvedImages(sellerOffers.map { it.id })
        val verifiedPrimaryIds = sellerOffers.asSequence()
            .filter { it.cameraVerified && it.imageUrl == catalogProductImagePath(it.id) }
            .map { it.id }
            .distinct()
            .chunked(500)
            .flatMap { ids ->
                jdbc.queryForList(
                    "select product_id from catalog_camera_payloads where product_id in (:productIds)",
                    mapOf("productIds" to ids),
                    String::class.java,
                )
            }
            .toSet()
        return products.associate { product ->
            val gallery = if (product.usesLibraryManagedListing) {
                libraryItems[product.productLibraryItemId]?.offerGallery(product.id) ?: CatalogGalleryView(emptyList(), null)
            } else {
                view(product, galleryRows[product.id].orEmpty(), product.id in verifiedPrimaryIds)
            }
            product.id to gallery
        }
    }

    private fun ProductLibraryItemDto.offerGallery(productId: String): CatalogGalleryView {
        val prefix = "/api/catalog/packaged-items/$id/images/"
        fun imageId(url: String): String? = url.takeIf { it.startsWith(prefix) }
            ?.removePrefix(prefix)?.takeIf(libraryMediaId::matches)

        val coverId = imageUrl?.let(::imageId)
        val images = (listOfNotNull(imageUrl) + imageUrls).mapNotNull(::imageId).distinct().map { imageId ->
            // The offer-scoped path is supported by existing Sequo image clients and keeps offer visibility checks.
            CatalogGalleryImage(
                id = "library:$imageId",
                publicUrl = catalogGalleryImagePath(productId, imageId),
                source = "SequoProductLibrary",
                coverEligible = true,
                cover = imageId == coverId,
            )
        }
        return CatalogGalleryView(images, coverId?.let { "library:$it" })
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
        product.requireShopManagedPhotos()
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
        val removedCaptures = before.images.filter { it.cameraVerified && it.id.startsWith("catalog:") && it.id !in ids }
            .map { it.id.removePrefix("catalog:") }
        if (removedCaptures.isNotEmpty()) {
            jdbc.update("delete from catalog_gallery_camera_payloads where image_id in (:ids)", mapOf("ids" to removedCaptures))
            jdbc.update("delete from catalog_images where product_id = :productId and id in (:ids)",
                mapOf("productId" to product.id, "ids" to removedCaptures))
        }
        product.gallerySelection = json.writeValueAsString(CatalogGallerySelection(ids, request.coverId))
        return true
    }

    /** The caller holds the same product row lock used for cover uploads and gallery edits. */
    internal fun appendCamera(
        product: ProductRecord,
        imageId: String,
        capturedAt: Instant,
        expectedRevision: Long,
        jpeg: ByteArray,
    ): Boolean {
        val previous = cameraPayload(imageId)
        if (previous != null) {
            if (!previous.contentEquals(jpeg)) throw CatalogCameraConflict()
            return false
        }
        if (product.version != expectedRevision) throw CatalogCameraConflict()
        val before = current(product)
        if (before.images.count { it.id.startsWith("catalog:") && it.cameraVerified } >= maxCameraPhotos) {
            throw CatalogGalleryError(HttpStatus.BAD_REQUEST, "catalog_gallery_photo_limit",
                "Remove an additional photo before adding another. A product can have up to $maxCameraPhotos additional camera photos.")
        }

        jdbc.update("""
            insert into catalog_images (id, product_id, storage_key, public_url, source, moderation_status, created_at, updated_at, version)
            values (:id, :productId, :storageKey, :url, 'SellerLiveCapture', 'Approved', current_timestamp, current_timestamp, 0)
        """.trimIndent(), mapOf(
            "id" to imageId, "productId" to product.id,
            "storageKey" to "products/${product.id}/gallery/$imageId.jpg",
            "url" to catalogGalleryImagePath(product.id, imageId),
        ))
        jdbc.update("""
            insert into catalog_gallery_camera_payloads (image_id, captured_at, jpeg)
            values (:id, :capturedAt, :jpeg)
        """.trimIndent(), mapOf("id" to imageId, "capturedAt" to capturedAt.toString(), "jpeg" to jpeg))
        val newEntry = "catalog:$imageId"
        val entries = before.images.map { it.id }
        val updatedEntries = if (before.coverId == null) listOf(newEntry) + entries else entries + newEntry
        product.gallerySelection = json.writeValueAsString(CatalogGallerySelection(updatedEntries, before.coverId ?: newEntry))
        return true
    }

    internal fun offerPhoto(product: ProductRecord, imageId: String): ByteArray? {
        if (!product.usesLibraryManagedListing && current(product).images.any { it.id == "catalog:$imageId" && it.cameraVerified }) {
            return cameraPayload(imageId)
        }
        return product.productLibraryItemId?.let { productLibrary.publicImage(it, imageId) }
    }

    private fun cameraPayload(imageId: String): ByteArray? = jdbc.query(
        "select jpeg from catalog_gallery_camera_payloads where image_id = :id",
        mapOf("id" to imageId),
    ) { row, _ -> row.getBytes("jpeg") }.singleOrNull()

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

    private fun view(product: ProductRecord, rows: List<GalleryRow>, verifiedPrimary: Boolean): CatalogGalleryView {
        val primary = product.imageUrl?.takeIf(String::isNotBlank)?.let { primaryImage(product, it, verifiedPrimary) }
        val images = (listOfNotNull(primary) + rows.map { row -> row.toImage(product.kind) }).distinctBy { it.publicUrl }
        val saved = selection(product)
        val ordered = if (saved == null) images else {
            val byId = images.associateBy { it.id }
            saved.imageIds.mapNotNull(byId::get)
        }
        val coverId = (if (saved == null) primary?.id else saved.coverId)?.takeIf { id -> ordered.any { it.id == id } }
        return CatalogGalleryView(ordered.map { it.copy(cover = it.id == coverId) }, coverId)
    }

    private fun primaryImage(product: ProductRecord, url: String, verifiedPrimary: Boolean): CatalogGalleryImage {
        val ownPayload = url == catalogProductImagePath(product.id)
        val capture = product.capturedAtLabel?.takeIf { verifiedPrimary }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val camera = capture != null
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
                select ci.id, ci.product_id, ci.public_url, ci.source, camera.captured_at
                from catalog_images ci
                left join catalog_gallery_camera_payloads camera on camera.image_id = ci.id
                where ci.product_id in (:productIds) and ci.moderation_status = 'Approved'
                  and (ci.public_url like :managedPrefix or camera.image_id is not null)
                order by ci.product_id, ci.created_at, ci.id
                """.trimIndent(),
                mapOf("productIds" to ids, "managedPrefix" to "$catalogMediaBase%"),
            ) { row, _ ->
                GalleryRow(row.getString("id"), row.getString("product_id"), row.getString("public_url"),
                    row.getString("source"), row.getString("captured_at")?.let(Instant::parse))
            }
        }
        .filter { isManagedUrl(it.url) || it.verifiedCapture }
        .groupBy { it.productId }

    private data class GalleryRow(val id: String, val productId: String, val url: String, val storedSource: String, val capturedAt: Instant?) {
        val verifiedCapture = capturedAt != null && storedSource == "SellerLiveCapture" && url == catalogGalleryImagePath(productId, id)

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
                cameraVerified = verifiedCapture,
                capturedAt = capturedAt.takeIf { verifiedCapture },
                coverEligible = verifiedCapture || if (kind == CatalogProductKind.SellerSpecific) camera else generic || storedSource == "SequoManaged",
            )
        }
    }

    private companion object {
        const val primaryId = "primary"
        val libraryMediaId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        const val maxCameraPhotos = 10
        const val catalogMediaBase = "https://api.sequoservice.com/test-catalog/"
        val managedImageUrl = Regex("${Regex.escape(catalogMediaBase)}[A-Za-z0-9][A-Za-z0-9_.-]{0,195}\\.(?:jpg|jpeg|png|webp)")

        fun isManagedUrl(url: String): Boolean = managedImageUrl.matches(url) && ".." !in url.substringAfterLast('/')
    }
}

internal fun ProductRecord.requireShopManagedPhotos() {
    if (usesLibraryManagedListing) {
        throw CatalogGalleryError(HttpStatus.CONFLICT, "catalog_gallery_library_managed",
            "Sequo manages the photos for this library item.")
    }
}
