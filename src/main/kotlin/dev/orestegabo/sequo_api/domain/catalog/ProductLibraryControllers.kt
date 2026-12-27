package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.commerce.CommerceService
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

@RestController
@RequestMapping("/api/catalog/packaged-items")
class PublicProductLibraryController(
    private val library: ProductLibraryService,
    private val commerce: CommerceService,
) {
    @GetMapping
    fun page(
        @RequestParam(defaultValue = "") q: String,
        @RequestParam(required = false) category: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "24") limit: Int,
    ) = library.browse(q, category, page, limit)

    @GetMapping("/barcode")
    fun barcode(@RequestParam(required = false) code: String?): ResponseEntity<ProductLibraryBarcodeDto> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(library.lookupBarcode(code))

    @GetMapping("/{id}")
    fun item(@PathVariable id: String) = library.publicItem(id) ?: libraryMissing()

    @GetMapping("/{id}/offers")
    fun offers(
        @PathVariable id: String,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") limit: Int,
    ): ResponseEntity<PackagedItemOffersDto> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(commerce.packagedItemOffers(id, page, limit))

    @GetMapping("/{id}/images/{imageId}", produces = [MediaType.IMAGE_JPEG_VALUE])
    fun image(@PathVariable id: String, @PathVariable imageId: String): ResponseEntity<ByteArray> =
        libraryJpeg(library.publicPickerImage(id, imageId))
}

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-items")
class AdminProductLibraryController(private val library: ProductLibraryService) {
    @GetMapping
    fun page(
        actor: Authentication,
        @RequestParam(defaultValue = "") q: String,
        @RequestParam(required = false) category: String?,
        @RequestParam(required = false) status: ProductLibraryStatus?,
        @RequestParam(required = false) brandId: String?,
        @RequestParam(required = false) missingCover: Boolean?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "24") limit: Int,
    ) = libraryPrivate(library.adminPage(actor, q, category, status, brandId, missingCover, page, limit))

    @GetMapping("/{id}")
    fun item(actor: Authentication, @PathVariable id: String) = libraryPrivate(library.adminItem(actor, id))

    @PostMapping
    fun create(actor: Authentication, @RequestBody request: ProductLibraryItemWrite) = libraryPrivate(library.save(actor, null, request))

    @PatchMapping("/{id}")
    fun edit(actor: Authentication, @PathVariable id: String, @RequestBody request: ProductLibraryItemWrite) =
        libraryPrivate(library.save(actor, id, request))

    @PostMapping("/{id}/publish")
    fun publish(actor: Authentication, @PathVariable id: String, @RequestBody request: ProductLibraryChangeRequest) =
        libraryPrivate(library.transition(actor, id, request, publish = true))

    @PostMapping("/{id}/retire")
    fun retire(actor: Authentication, @PathVariable id: String, @RequestBody request: ProductLibraryChangeRequest) =
        libraryPrivate(library.transition(actor, id, request, publish = false))

    @PostMapping("/{id}/images", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun upload(
        actor: Authentication, @PathVariable id: String,
        @RequestParam file: MultipartFile,
        @RequestParam expectedRevision: Long,
        @RequestParam idempotencyKey: String,
        @RequestParam reason: String,
        @RequestParam(required = false) source: String?,
    ): ResponseEntity<ProductLibraryItemDto> {
        requireApiInput(file.size in 1..MAX_PUBLIC_JPEG_BYTES.toLong()) { "The product image must be at most 8 MiB." }
        val request = ProductLibraryChangeRequest(expectedRevision, idempotencyKey, reason)
        return libraryPrivate(library.upload(actor, id, request, source, file.originalFilename, file.contentType, file.bytes))
    }

    @GetMapping("/{id}/images/{imageId}", produces = [MediaType.IMAGE_JPEG_VALUE])
    fun image(actor: Authentication, @PathVariable id: String, @PathVariable imageId: String): ResponseEntity<ByteArray> =
        libraryJpeg(library.adminImage(actor, id, imageId))

    @PostMapping("/{id}/images/{imageId}/approve")
    fun approve(
        actor: Authentication, @PathVariable id: String, @PathVariable imageId: String,
        @RequestBody request: ProductLibraryChangeRequest,
    ) = libraryPrivate(library.approveImage(actor, id, imageId, request))

    @PostMapping("/{id}/images/{imageId}/remove")
    fun remove(
        actor: Authentication, @PathVariable id: String, @PathVariable imageId: String,
        @RequestBody request: ProductLibraryChangeRequest,
    ) = libraryPrivate(library.removeImage(actor, id, imageId, request))

    @PostMapping("/{id}/images/reorder")
    fun reorder(actor: Authentication, @PathVariable id: String, @RequestBody request: ProductLibraryChangeRequest) =
        libraryPrivate(library.reorderImages(actor, id, request))
}

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-brands")
class AdminProductLibraryBrandController(private val operations: ProductLibraryOperations) {
    @GetMapping
    fun page(
        actor: Authentication,
        @RequestParam(defaultValue = "") q: String,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "24") limit: Int,
    ) = libraryPrivate(operations.brandPage(actor, q, page, limit))

    @GetMapping("/matches")
    fun matches(
        actor: Authentication,
        @RequestParam q: String,
        @RequestParam(defaultValue = "12") limit: Int,
        @RequestParam parameters: Map<String, String>,
    ): ResponseEntity<ProductLibraryBrandMatches> {
        val aliases = parameters.filterKeys { it.startsWith("alias") }
        requireApiInput(aliases.keys.all(BrandMatchAliasParameter::matches)) { "Use alias1 through alias15 for observed spellings." }
        return libraryPrivate(operations.brandMatches(actor, q, aliases.values.toList(), limit))
    }

    @PostMapping
    fun create(actor: Authentication, @RequestBody request: ProductLibraryBrandWrite) =
        libraryPrivate(operations.saveBrand(actor, null, request))

    @PatchMapping("/{id}")
    fun edit(actor: Authentication, @PathVariable id: String, @RequestBody request: ProductLibraryBrandWrite) =
        libraryPrivate(operations.saveBrand(actor, id, request))
}

private val BrandMatchAliasParameter = Regex("alias(?:[1-9]|1[0-5])")

@RestController
@RequestMapping("/api/merchant/catalog/packaged-item-requests")
class MerchantProductLibraryRequestController(private val operations: ProductLibraryOperations) {
    @GetMapping
    fun mine(actor: Authentication, @RequestParam(required = false) merchantId: String?) =
        libraryPrivate(operations.merchantRequests(actor, merchantId))

    @PostMapping
    fun submit(actor: Authentication, @RequestParam(required = false) merchantId: String?, @RequestBody request: PackRequestWrite) =
        libraryPrivate(operations.submitRequest(actor, merchantId, request))
}

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-item-requests")
class AdminProductLibraryRequestController(private val operations: ProductLibraryOperations) {
    @GetMapping
    fun page(
        actor: Authentication,
        @RequestParam(required = false) status: PackRequestStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "24") limit: Int,
    ) = libraryPrivate(operations.requestPage(actor, status, page, limit))

    @PostMapping("/{id}/review")
    fun review(actor: Authentication, @PathVariable id: String, @RequestBody request: PackRequestReview) =
        libraryPrivate(operations.reviewRequest(actor, id, request))
}

private fun libraryJpeg(bytes: ByteArray?): ResponseEntity<ByteArray> =
    if (bytes == null) ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
    else ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG).body(bytes)

private fun <T : Any> libraryPrivate(body: T): ResponseEntity<T> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)
