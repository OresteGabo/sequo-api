package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

@Service
class ProductLibraryService internal constructor(
    private val items: ProductLibraryItemRepository,
    private val brands: ProductLibraryBrandRepository,
    private val images: ProductLibraryImageRepository,
    private val families: ProductReferenceService,
    private val categories: CatalogCategoryRepository,
    private val db: NamedParameterJdbcTemplate,
    private val audit: ProductLibraryAudit,
) {
    @Transactional(readOnly = true)
    fun browse(
        q: String, category: String?, page: Int, limit: Int,
    ): ProductLibraryPage<ProductLibraryItemDto> =
        search(q, category, ProductLibraryStatus.PUBLISHED, null, null, page, limit, admin = false)

    @Transactional(readOnly = true)
    fun publicItem(id: String): ProductLibraryItemDto? =
        items.findById(libraryId(id)).orElse(null)?.takeIf { it.status == ProductLibraryStatus.PUBLISHED }
            ?.let { project(listOf(it)).single().takeIf { dto -> dto.imageUrl != null } }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun lookupBarcode(code: String?): ProductLibraryBarcodeDto {
        if (code == null || !code.validGtin()) {
            throw ProductLibraryProblem(HttpStatus.BAD_REQUEST, "catalog_library_barcode_unsupported",
                "Enter the complete 8-, 12-, 13-, or 14-digit barcode printed on the package.")
        }
        val key = code.gtin14Key()
        val matches = items.publishedBarcodeMatches(key, PageRequest.of(0, 2))
        if (matches.size > 1 || matches.any { it.barcode?.takeIf(String::validGtin)?.gtin14Key() != key }) {
            return ProductLibraryBarcodeDto(ProductLibraryBarcodeStatus.CONFLICT)
        }
        val item = project(matches).singleOrNull()?.takeIf { it.imageUrl != null }
        return if (item == null) ProductLibraryBarcodeDto(ProductLibraryBarcodeStatus.NOT_FOUND)
        else ProductLibraryBarcodeDto(ProductLibraryBarcodeStatus.MATCHED, item)
    }

    @Transactional
    fun requireSelectable(id: String): ProductLibraryItemDto {
        val unavailable = "This package is no longer available. Choose another item from the Sequo Product Library."
        val item = items.lockForSelection(libraryId(id))
        if (item?.status != ProductLibraryStatus.PUBLISHED) {
            libraryConflict("catalog_library_item_unavailable", unavailable)
        }
        val dto = project(listOf(item)).single()
        if (dto.imageUrl == null) {
            libraryConflict("catalog_library_item_unavailable", unavailable)
        }
        return dto
    }

    @Transactional(readOnly = true)
    fun byIds(ids: Collection<String>): Map<String, ProductLibraryItemDto> {
        if (ids.isEmpty()) return emptyMap()
        val publishedOrRetired = items.findAllById(ids.distinct()).filter { it.status != ProductLibraryStatus.DRAFT }
        return project(publishedOrRetired).associateBy { it.id }
    }

    @Transactional(readOnly = true)
    internal fun offerReviewItems(ids: List<String>): List<ProductLibraryItemDto> {
        val records = items.findAllById(ids).associateBy { it.id }
        return project(ids.mapNotNull(records::get))
    }

    @Transactional(readOnly = true)
    fun publicPickerImage(id: String, imageId: String): ByteArray? {
        val item = items.findById(libraryId(id)).orElse(null) ?: return null
        if (item.status != ProductLibraryStatus.PUBLISHED) return null
        return imageBytes(item.id, imageId, onlyApproved = true)
    }

    /** Existing offers retain access to approved media after an item leaves the library picker. */
    @Transactional(readOnly = true)
    fun publicImage(id: String, imageId: String): ByteArray? {
        val item = items.findById(libraryId(id)).orElse(null) ?: return null
        if (item.status == ProductLibraryStatus.DRAFT) return null
        return imageBytes(item.id, imageId, onlyApproved = true)
    }

    @Transactional(readOnly = true)
    fun adminPage(
        actor: Authentication, q: String, category: String?, status: ProductLibraryStatus?, brandId: String?,
        missingCover: Boolean?, page: Int, limit: Int,
    ): ProductLibraryPage<ProductLibraryItemDto> {
        audit.administrator(actor)
        return search(q, category, status, brandId, missingCover, page, limit, admin = true)
    }

    @Transactional(readOnly = true)
    fun adminItem(actor: Authentication, id: String): ProductLibraryItemDto {
        audit.administrator(actor)
        return items.findById(libraryId(id)).orElse(null)?.let(::adminProjection) ?: libraryMissing()
    }

    @Transactional
    fun save(actor: Authentication, id: String?, request: ProductLibraryItemWrite): ProductLibraryItemDto {
        audit.administrator(actor)
        return saveVersionedItem(actor, id, request, draftOnly = false)
    }

    @Transactional
    internal fun saveImportedDraft(actor: Authentication, id: String?, request: ProductLibraryItemWrite): ProductLibraryItemDto {
        audit.administrator(actor, RoleGroups.StaffManagers)
        return saveVersionedItem(actor, id, request, draftOnly = true)
    }

    private fun saveVersionedItem(actor: Authentication, id: String?, request: ProductLibraryItemWrite,
                                  draftOnly: Boolean): ProductLibraryItemDto {
        val current = id?.let { items.lock(libraryId(it)) ?: libraryMissing() }
        val command = audit.command(actor.name, if (current == null) "CREATE_ITEM" else "EDIT_ITEM",
            current?.id, request.idempotencyKey, request.reason, request, if (draftOnly) "pack-csv-import" else "")
        audit.replay(command, ProductLibraryItemDto::class.java)?.let { return it }
        if (draftOnly && current != null && current.status != ProductLibraryStatus.DRAFT) {
            libraryConflict("product_library_csv_draft_only", "This item is no longer a draft. CSV import only updates drafts.")
        }
        current?.let { libraryRevision(request.expectedRevision, it.revision) }

        val before = current?.let(::adminProjection)
        val updated = normalizedItem(current?.id ?: UUID.randomUUID().toString(), request)
        if (current != null) {
            if (current.status != ProductLibraryStatus.DRAFT) {
                val immutableChanged = current.identityKey != updated.identityKey || current.category != updated.category ||
                    !current.subcategory.equals(updated.subcategory, ignoreCase = true) ||
                    (current.barcodeKey != null && current.barcodeKey != updated.barcodeKey)
                if (immutableChanged) libraryConflict("product_library_identity_locked",
                    "Published packs retain their exact identity. Create a different item for a different pack.")
            }
            updated.status = current.status
            updated.coverImageId = current.coverImageId
            if (current.status == ProductLibraryStatus.DRAFT && current.galleryIdentity() != updated.galleryIdentity()) {
                images.reopenApprovals(current.id)
                updated.coverImageId = null
            }
            updated.replacementItemId = current.replacementItemId
            updated.revision = current.revision + 1
        }
        validateUniqueIdentity(updated)
        val saved = saveItem(updated)
        val after = adminProjection(saved)
        audit.record(command, saved.id, before?.snapshot(), after.snapshot())
        return after
    }

    @Transactional
    fun transition(
        actor: Authentication, id: String, request: ProductLibraryChangeRequest, publish: Boolean,
    ): ProductLibraryItemDto = mutate(actor, id, request, if (publish) "PUBLISH_ITEM" else "RETIRE_ITEM") { item ->
        if (publish) {
            requireApiInput(item.status == ProductLibraryStatus.DRAFT) { "Only a draft can be published." }
            requireApiInput(request.replacementItemId == null) { "A replacement belongs to a retirement." }
            val missing = requirements(item, imageRecords(item.id))
            if (missing.isNotEmpty()) throw ProductLibraryProblem(HttpStatus.CONFLICT, "product_library_incomplete",
                "Complete the required item information and approve its exact cover before publishing.")
            requireCategory(item.category)
            item.status = ProductLibraryStatus.PUBLISHED
        } else {
            requireApiInput(item.status != ProductLibraryStatus.RETIRED) { "This item is already retired." }
            item.replacementItemId = request.replacementItemId?.let {
                val replacement = libraryId(it)
                requireApiInput(replacement != item.id) { "Choose a different published pack as the replacement." }
                val candidate = items.findById(replacement).orElse(null)
                requireApiInput(candidate?.status == ProductLibraryStatus.PUBLISHED && candidate.familyId == item.familyId) {
                    "Choose a published replacement in the same product family."
                }
                replacement
            }
            item.status = ProductLibraryStatus.RETIRED
        }
    }

    @Transactional
    fun upload(
        actor: Authentication, id: String, request: ProductLibraryChangeRequest, source: String?,
        fileName: String?, contentType: String?, bytes: ByteArray,
    ): ProductLibraryItemDto {
        audit.administrator(actor)
        val item = items.lock(libraryId(id)) ?: libraryMissing()
        val provenance = ApiInputPolicy.requiredShortText(source ?: request.reason, "image provenance", 300)
        val command = audit.command(actor.name, "UPLOAD_IMAGE", item.id, request.idempotencyKey, request.reason,
            listOf(request, provenance, libraryDigest(bytes)))
        audit.replay(command, ProductLibraryItemDto::class.java)?.let { return it }
        libraryRevision(request.expectedRevision, item.revision)
        editableGallery(item)
        val records = imageRecords(item.id)
        requireApiInput(records.size < ProductLibraryImageLimit) { "The gallery can have up to $ProductLibraryImageLimit photos." }
        val pixels = prepareLibraryJpeg(fileName, contentType, bytes)
        val before = adminProjection(item)
        val photo = ProductLibraryImage(
            UUID.randomUUID().toString(), item.id, ProductLibraryImageStatus.PENDING,
            (records.maxOfOrNull { it.position } ?: 0) + 1, provenance, jpeg = pixels,
        )
        images.saveAndFlush(photo)
        return finishItemChange(item, command, before)
    }

    @Transactional
    fun approveImage(actor: Authentication, id: String, imageId: String, request: ProductLibraryChangeRequest): ProductLibraryItemDto =
        mutate(actor, id, request, "APPROVE_IMAGE", imageId) { item ->
            editableGallery(item)
            val photo = editableImage(item, imageId)
            images.setStatus(item.id, photo.id, ProductLibraryImageStatus.APPROVED)
            if (request.makeCover != false) item.coverImageId = photo.id
        }

    @Transactional
    fun reorderImages(actor: Authentication, id: String, request: ProductLibraryChangeRequest): ProductLibraryItemDto =
        mutate(actor, id, request, "REORDER_IMAGES") { item ->
            editableGallery(item)
            val approvedIds = imageRecords(item.id).filter { it.status == ProductLibraryImageStatus.APPROVED }.map { it.id }
            val requested = request.imageIds.orEmpty().map(::libraryId)
            requireApiInput(requested.size == approvedIds.size && requested.toSet() == approvedIds.toSet()) {
                "Include every approved gallery photo once."
            }
            requested.forEachIndexed { index, imageId -> images.reposition(item.id, imageId, index + 1) }
        }

    @Transactional
    fun removeImage(actor: Authentication, id: String, imageId: String, request: ProductLibraryChangeRequest): ProductLibraryItemDto =
        mutate(actor, id, request, "REMOVE_IMAGE", imageId) { item ->
            editableGallery(item)
            val photo = editableImage(item, imageId)
            if (item.coverImageId == photo.id) {
                val alternative = imageRecords(item.id).firstOrNull {
                    it.id != photo.id && it.status == ProductLibraryImageStatus.APPROVED
                }
                requireApiInput(alternative != null || item.status != ProductLibraryStatus.PUBLISHED) {
                    "Approve another cover before removing the published cover photo."
                }
                item.coverImageId = alternative?.id
            }
            images.setStatus(item.id, photo.id, ProductLibraryImageStatus.REMOVED)
        }

    @Transactional(readOnly = true)
    fun adminImage(actor: Authentication, id: String, imageId: String): ByteArray? {
        audit.administrator(actor)
        return imageBytes(libraryId(id), imageId, onlyApproved = false)
    }

    private fun search(
        q: String, category: String?, status: ProductLibraryStatus?, brandId: String?, missingCover: Boolean?,
        page: Int, limit: Int, admin: Boolean,
    ): ProductLibraryPage<ProductLibraryItemDto> {
        libraryPage(page, limit)
        val query = ApiInputPolicy.optionalShortText(q, "q", 160).orEmpty()
        val terms = searchTerms(query)
        val clauses = mutableListOf<String>()
        val params = mutableMapOf<String, Any>("limit" to limit + 1, "offset" to page * limit)
        status?.let { params["status"] = it.name; clauses += "i.status = :status" }
        ApiInputPolicy.optionalIdentifier(category, "category")?.let { params["category"] = it; clauses += "i.category = :category" }
        brandId?.let { params["brand"] = libraryId(it); clauses += "i.brand_id = :brand" }
        missingCover?.let { clauses += if (it) "i.cover_image_id is null" else "i.cover_image_id is not null" }
        if (!admin) clauses += "i.cover_image_id is not null"

        val ranking = mutableListOf<String>()
        if (query.validGtin()) {
            params["barcode"] = query.gtin14Key()
            clauses += "i.barcode_key = :barcode"
        } else if (terms.isNotEmpty()) {
            val text = "concat(i.search_text, coalesce(b.search_text, ''))"
            terms.forEachIndexed { index, term ->
                params["term$index"] = if (term.startsWith("packcount") || term.startsWith("measure")) "% $term %" else "%$term%"
                clauses += "$text like :term$index"
            }
            params["exact"] = "%|${normalizeProductName(query)}|%"
            ranking += "case when i.search_text like :exact then 0 else 1 end"
        }
        ranking += listOf("i.name", "i.id")
        val where = if (clauses.isEmpty()) "" else " where " + clauses.joinToString(" and ")
        val ids = db.queryForList(
            "select i.id from product_library_items i left join product_library_brands b on b.id = i.brand_id" +
                where + " order by " + ranking.joinToString() + " limit :limit offset :offset",
            params, String::class.java,
        ).filterNotNull()
        val byId = items.findAllById(ids.take(limit)).associateBy { it.id }
        return ProductLibraryPage(project(ids.take(limit).mapNotNull(byId::get), admin), page, limit, ids.size > limit)
    }

    internal fun normalizeImportedDraft(input: ProductLibraryItemWrite): ProductLibraryItem =
        normalizedItem("csv-preview", input)

    private fun normalizedItem(id: String, input: ProductLibraryItemWrite): ProductLibraryItem {
        val name = ApiInputPolicy.requiredShortText(input.name, "name", ProductLibraryNameLimit)
        requireApiInput(normalizeProductName(name).isNotBlank()) { "The product name must contain a letter or number." }
        val family = ApiInputPolicy.optionalIdentifier(input.familyId, "familyId")?.let {
            families.get(it) ?: throw ApiInputException("Choose an existing shared product family.")
        }
        val requestedCategory = ApiInputPolicy.optionalIdentifier(input.category, "category")
        val category = family?.categoryFor(requestedCategory) ?: requestedCategory
        requireCategory(category)
        val brand = input.brandId?.let { brands.findById(libraryId(it)).orElse(null) ?: throw ApiInputException("Choose an existing brand.") }
        requireApiInput(brand == null || input.unbranded != true) { "Choose a managed brand or mark the item as unbranded." }
        val quantity = libraryNetQuantity(input.netQuantity, input.netUnit)
        requireApiInput(family?.id != "ref-water" || input.netUnit == null ||
            input.netUnit in setOf(ProductPackUnit.ML, ProductPackUnit.L)) { "Use millilitres or litres for bottled water." }
        val count = libraryPackCount(input.packCount)
        val (barcode, barcodeKey) = libraryBarcode(input.barcode)
        val aliases = libraryAliases(input.aliases.orEmpty())
        requireApiInput(input.grossWeightGrams == null || input.grossWeightGrams in 1..1_000_000) {
            "Enter a gross delivery weight between 1 and 1,000,000 grams."
        }
        val item = ProductLibraryItem(
            id, family?.id, category, ApiInputPolicy.optionalShortText(input.subcategory, "subcategory", 100), name,
            ApiInputPolicy.optionalShortText(input.nameFr, "nameFr", ProductLibraryNameLimit), brand?.id, input.unbranded == true,
            ApiInputPolicy.optionalShortText(input.variant, "variant", 100), input.packType, quantity, input.netUnit,
            count, barcode, barcodeKey, null,
            productLibraryDescription(input.description, "description"),
            productLibraryDescription(input.descriptionFr, "descriptionFr"),
            libraryAliasText(aliases), input.grossWeightGrams, "",
        )
        item.identityKey = item.packIdentity()
        val exactNames = listOfNotNull(name, item.nameFr) + aliases
        val normalized = (exactNames + listOfNotNull(item.category, item.subcategory, item.variant, item.packType?.searchTerms, family?.name) +
            family?.aliases.orEmpty()).joinToString(" ", transform = ::normalizeProductName)
        val measurement = if (quantity != null && input.netUnit != null) measureSearchToken(quantity, input.netUnit) else ""
        val packCount = count?.let { " packcount$it $it" }.orEmpty()
        item.searchText = exactNames.joinToString("|", prefix = "|", postfix = "|", transform = ::normalizeProductName) +
            " $normalized $measurement$packCount ${barcode.orEmpty()} "
        return item
    }

    private fun requireCategory(category: String?) {
        if (category != null) requireApiInput(categories.findById(category).orElse(null)?.active == true) {
            "Choose an active catalog category."
        }
    }

    private fun validateUniqueIdentity(item: ProductLibraryItem) {
        if (item.barcodeKey?.let(items::findByBarcodeKey)?.id?.let { it != item.id } == true)
            libraryConflict("product_library_barcode_duplicate", "A Product Library item already uses this barcode.")
        if (item.identityKey?.let(items::findByIdentityKey)?.id?.let { it != item.id } == true)
            libraryConflict("product_library_identity_duplicate", "A Product Library item already uses this exact pack identity.")
    }

    private fun project(records: List<ProductLibraryItem>, admin: Boolean = false): List<ProductLibraryItemDto> {
        if (records.isEmpty()) return emptyList()
        val ids = records.map { it.id }
        val brandById = brands.findAllById(records.mapNotNull { it.brandId }.distinct()).associateBy { it.id }
        val galleryById = images.records(ids).groupBy { it.itemId }
        val counts = if (admin) db.query(
            "select product_library_item_id, count(*) as offer_count from products where product_library_item_id in (:ids) group by product_library_item_id",
            mapOf("ids" to ids),
        ) { row, _ -> row.getString("product_library_item_id") to row.getLong("offer_count") }.toMap() else emptyMap()

        return records.map { item ->
            val gallery = galleryById[item.id].orEmpty()
            val approved = gallery.filter { it.status == ProductLibraryImageStatus.APPROVED }
            val cover = approved.firstOrNull { it.id == item.coverImageId }
            val approvedUrls = if (cover == null || item.status == ProductLibraryStatus.DRAFT) emptyList() else
                (listOf(cover) + approved.filter { it.id != cover.id }).map { libraryImageUrl(item.id, it.id) }
            ProductLibraryItemDto(
                item.id, item.familyId, item.category, item.subcategory, item.name, item.nameFr,
                item.brandId, brandById[item.brandId]?.name, item.unbranded, item.variant, item.packType,
                item.netQuantity?.stripTrailingZeros(), item.netUnit, item.packCount, item.barcode, item.description, item.descriptionFr,
                approvedUrls.firstOrNull(), approvedUrls, item.status, item.revision, item.packSummary(),
                libraryAliasesFromText(item.aliases), item.grossWeightGrams,
                if (admin) counts[item.id] ?: 0 else null, if (admin) requirements(item, gallery) else null,
                if (admin) gallery.map {
                    ProductLibraryImageDto(it.id, it.status, libraryAdminImageUrl(item.id, it.id), it.id == item.coverImageId, it.source, it.createdAt)
                } else null,
                item.replacementItemId.takeIf { admin },
            )
        }
    }

    private fun requirements(item: ProductLibraryItem, gallery: List<ProductLibraryImageRecord>): List<String> = buildList {
        if (item.familyId == null) add("FAMILY")
        if (item.category == null) add("CATEGORY")
        if (item.subcategory == null) add("SUBCATEGORY")
        if (item.brandId == null && !item.unbranded) add("BRAND_IDENTITY")
        if (item.packType == null) add("PACK_TYPE")
        if (item.netQuantity == null || item.netUnit == null) add("NET_CONTENT")
        if (item.packCount == null) add("PACK_COUNT")
        if (gallery.none { it.id == item.coverImageId && it.status == ProductLibraryImageStatus.APPROVED }) add("APPROVED_COVER")
    }

    private fun adminProjection(item: ProductLibraryItem): ProductLibraryItemDto = project(listOf(item), admin = true).single()
    private fun imageRecords(id: String): List<ProductLibraryImageRecord> = images.records(listOf(id))
    private fun ProductLibraryItemDto.snapshot() = LibrarySnapshot(this, revision)

    private fun saveItem(item: ProductLibraryItem): ProductLibraryItem {
        return try {
            items.saveAndFlush(item)
        } catch (error: org.springframework.dao.DataIntegrityViolationException) {
            libraryConflict("product_library_write_conflict", "Another update saved this identity first. Refresh before trying again.")
        }
    }

    private fun mutate(
        actor: Authentication, id: String, request: ProductLibraryChangeRequest, action: String,
        imageId: String? = null, change: (ProductLibraryItem) -> Unit,
    ): ProductLibraryItemDto {
        audit.administrator(actor, RoleGroups.StaffManagers)
        val item = items.lock(libraryId(id)) ?: libraryMissing()
        val command = audit.command(actor.name, action, item.id, request.idempotencyKey, request.reason, listOf(request, imageId))
        audit.replay(command, ProductLibraryItemDto::class.java)?.let { return it }
        libraryRevision(request.expectedRevision, item.revision)
        val before = adminProjection(item)
        change(item)
        return finishItemChange(item, command, before)
    }

    private fun finishItemChange(item: ProductLibraryItem, command: LibraryCommand, before: ProductLibraryItemDto): ProductLibraryItemDto {
        item.revision += 1
        val after = adminProjection(saveItem(item))
        audit.record(command, item.id, before.snapshot(), after.snapshot())
        return after
    }

    private fun imageBytes(itemId: String, imageId: String, onlyApproved: Boolean): ByteArray? =
        images.bytes(itemId, libraryId(imageId), onlyApproved)

    private fun editableGallery(item: ProductLibraryItem) =
        requireApiInput(item.status != ProductLibraryStatus.RETIRED) { "The gallery of a retired item is retained for existing offers." }

    private fun editableImage(item: ProductLibraryItem, imageId: String): ProductLibraryImageRecord {
        val safeId = libraryId(imageId)
        return imageRecords(item.id).firstOrNull { it.id == safeId } ?: libraryMissing()
    }
}

private fun ProductLibraryItem.galleryIdentity(): List<Any?> {
    val unit = netUnit
    val amount = netQuantity
    val normalizedMeasure = if (amount != null && unit != null) {
        libraryBaseAmount(amount, unit).let { (quantity, base) -> quantity.stripTrailingZeros() to base }
    } else amount to unit
    return listOf(
        familyId, category, subcategory?.let(::normalizeProductName), brandId, unbranded,
        libraryVariant(variant), packType, normalizedMeasure, packCount, barcodeKey,
    )
}

private val PackageSearchAmount = Regex("(?<![\\p{L}\\p{N}])([0-9]{1,7}(?:[.,][0-9]{1,6})?)\\s*(ml|kg|l|g)(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)

private val PackageSearchCountPrefix =
    Regex("(?<![\\p{L}\\p{N}])(?:pack of|case of|lot de|caisse de|x|×)\\s*([1-9][0-9]{0,3})(?![0-9.,])", RegexOption.IGNORE_CASE)
private val PackageSearchCountSuffix =
    Regex("(?<![\\p{L}\\p{N}])([1-9][0-9]{0,3})\\s*[x×](?!\\p{L})", RegexOption.IGNORE_CASE)

private fun searchTerms(query: String): List<String> {
    val withPackPrefix = PackageSearchCountPrefix.replace(query) { " packcount${it.groupValues[1]} " }
    val withPackCount = PackageSearchCountSuffix.replace(withPackPrefix) { " packcount${it.groupValues[1]} " }
    val amounts = PackageSearchAmount.replace(withPackCount) {
        val amount = it.groupValues[1].replace(',', '.').toBigDecimal()
        " " + measureSearchToken(amount, ProductPackUnit.valueOf(it.groupValues[2].uppercase(java.util.Locale.ROOT))) + " "
    }
    return normalizeProductName(amounts).split(' ').filter(String::isNotEmpty).distinct().take(12)
}

private fun measureSearchToken(quantity: BigDecimal, unit: ProductPackUnit): String {
    val (amount, baseUnit) = libraryBaseAmount(quantity, unit)
    return "measure${amount.stripTrailingZeros().toPlainString().replace('.', 'x')}${baseUnit.name.lowercase(java.util.Locale.ROOT)}"
}

private fun prepareLibraryJpeg(fileName: String?, type: String?, bytes: ByteArray): ByteArray {
    requireApiInput(type == "image/jpeg") { "Use a JPEG product image." }
    requireApiInput(!fileName.isNullOrBlank() && fileName.none { it.isISOControl() || it == '/' || it == '\\' } &&
        fileName.substringAfterLast('.').lowercase(java.util.Locale.ROOT) in setOf("jpg", "jpeg")) { "Use a JPEG file name without paths." }
    requireApiInput(bytes.size in 1..MAX_PUBLIC_JPEG_BYTES) { "The product image must be at most 8 MiB." }
    requireApiInput(bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()) {
        "The product image is not a JPEG."
    }
    return try {
        normalizeJpeg(bytes, requireCompleteImage = true)
    } catch (error: IllegalArgumentException) {
        throw ApiInputException("Use a complete, readable JPEG within the supported image dimensions.")
    }
}
