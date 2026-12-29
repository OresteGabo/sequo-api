package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo.reference.PublicReferenceKind
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

data class AdminCatalogExportListing(
    val reference: String,
    val name: String,
    val category: String?,
    val subcategory: String?,
    val status: String,
    val shopName: String?,
)

@Service
class AdminCatalogExportService(private val jdbc: JdbcTemplate) {
    @Transactional(readOnly = true)
    fun listings(): List<AdminCatalogExportListing> = jdbc.query(
        """
        select p.id, p.name, p.category, p.subcategory, p.status, m.name as shop_name, r.public_reference
        from products p
        left join merchants m on m.id = p.merchant_id
        left join public_entity_references r on r.entity_kind = 'PRODUCT' and r.internal_id = p.id
        order by p.category nulls last, p.subcategory nulls last, p.name, p.id
        """.trimIndent(),
    ) { row, _ ->
        AdminCatalogExportListing(
            reference = row.getString("public_reference")?.takeIf { HumanReference.isValid(it, PublicReferenceKind.PRODUCT) }
                ?: row.getString("id"),
            name = row.getString("name"),
            category = row.getString("category"),
            subcategory = row.getString("subcategory"),
            status = row.getString("status"),
            shopName = row.getString("shop_name"),
        )
    }
}

@RestController
class AdminCatalogExportController(private val catalog: AdminCatalogExportService) {
    @GetMapping("/api/admin/web/catalog/export")
    fun export(authentication: Authentication?): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.listings())
    }
}
