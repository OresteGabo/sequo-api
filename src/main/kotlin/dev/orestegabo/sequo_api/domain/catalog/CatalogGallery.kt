package dev.orestegabo.sequo_api.domain.catalog

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

@Service
class CatalogGallery(private val jdbc: NamedParameterJdbcTemplate) {
    fun approvedImages(productIds: Collection<String>): Map<String, List<String>> = productIds.distinct().chunked(500)
        .flatMap { ids ->
            jdbc.query(
                """
                select product_id, public_url
                from catalog_images
                where product_id in (:productIds) and moderation_status = 'Approved'
                  and public_url like :managedPrefix
                order by product_id, created_at, id
                """.trimIndent(),
                mapOf("productIds" to ids, "managedPrefix" to "$catalogMediaBase%"),
            ) { row, _ -> row.getString("product_id") to row.getString("public_url") }
        }
        .filter { (_, url) -> managedImageUrl.matches(url) && ".." !in url.substringAfterLast('/') }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, urls) -> urls.distinct() }

    private companion object {
        const val catalogMediaBase = "https://api.sequoservice.com/test-catalog/"

        // This is the existing first-party catalogue image host. Do not expose unverified legacy URLs.
        val managedImageUrl = Regex("${Regex.escape(catalogMediaBase)}[A-Za-z0-9][A-Za-z0-9_.-]{0,195}\\.(?:jpg|jpeg|png|webp)")
    }
}
