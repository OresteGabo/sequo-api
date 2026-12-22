package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class ProductLibraryFamilyWrite(
    val name: String = "",
    val category: String = "",
    val aliases: List<String> = emptyList(),
    val idempotencyKey: String = "",
    val reason: String = "",
)

@Service
class ProductLibraryFamilyService internal constructor(
    private val categories: CatalogCategoryRepository,
    private val families: ProductReferenceRepository,
    private val jdbc: JdbcTemplate,
    private val audit: ProductLibraryAudit,
) {
    @Transactional
    fun create(input: ProductLibraryFamilyWrite, actor: Authentication): ProductReferenceDto {
        audit.administrator(actor)
        val command = audit.command(actor.name, "FAMILY_CREATE", null, input.idempotencyKey, input.reason, input)
        val category = ApiInputPolicy.requiredIdentifier(input.category, "category")
        val categoryRecord = categories.lockProductLibraryCategory(category)
        audit.replay(command, ProductReferenceDto::class.java)?.let { return it }
        requireApiInput(categoryRecord?.active == true) { "Choose an active catalog category." }

        val name = ApiInputPolicy.requiredShortText(input.name, "name", ProductLibraryNameLimit)
        val normalizedName = normalizeProductName(name)
        requireApiInput(normalizedName.length >= 2) { "Enter a product family name with at least two letters or numbers." }
        val aliases = libraryAliases(input.aliases).filterNot { normalizeProductName(it) == normalizedName }
        requireApiInput(aliases.none { '|' in it }) { "Product family aliases cannot contain a pipe character." }
        val proposed = (listOf(name) + aliases).map(::normalizeProductName).toSet()
        val duplicate = families.findByCategoryAndCanonicalReferenceIdIsNull(category).any { family ->
            (listOf(family.name) + family.dto().aliases).any { normalizeProductName(it) in proposed }
        }
        if (duplicate) libraryConflict("product_library_family_exists", "Choose the existing matching family in this category.")

        val id = UUID.randomUUID().toString()
        val result = ProductReferenceDto(id, name, category, aliases)
        jdbc.update(
            "insert into catalog_product_references(id, name, category, aliases, essential) values (?, ?, ?, ?, false)",
            id, name, category, aliases.joinToString("|"),
        )
        audit.record(command, id, null, LibrarySnapshot(result, 1))
        return result
    }
}

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-families")
class ProductLibraryFamilyController(private val families: ProductLibraryFamilyService) {
    @PostMapping
    fun create(actor: Authentication, @RequestBody request: ProductLibraryFamilyWrite): ResponseEntity<ProductReferenceDto> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(families.create(request, actor))
}
