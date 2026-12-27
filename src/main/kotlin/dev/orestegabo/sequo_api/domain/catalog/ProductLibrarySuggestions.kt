package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-items/suggestions", produces = [MediaType.APPLICATION_JSON_VALUE])
internal class AdminProductLibrarySuggestionsController(private val suggestions: ProductLibrarySuggestionQueries) {
    @GetMapping
    fun page(
        actor: Authentication,
        @RequestParam(defaultValue = "") q: String,
        @RequestParam(required = false) barcode: String?,
        @RequestParam(required = false) category: String?,
        @RequestParam(required = false) completeness: SuggestionCompleteness?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "24") limit: Int,
    ): ResponseEntity<ProductSuggestionPage> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(suggestions.page(actor, q, barcode, category, completeness, page, limit))

    @GetMapping("/{id}")
    fun detail(
        actor: Authentication,
        @PathVariable id: String,
        @RequestParam datasetRevision: String,
    ): ResponseEntity<ProductSuggestionDetail> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(suggestions.detail(actor, ProductSuggestionSelection(id, datasetRevision)))
}

@Service
internal class ProductLibrarySuggestionQueries(
    private val snapshot: ProductLibrarySuggestionSnapshot,
    private val matcher: ProductLibrarySuggestionMatcher,
    private val audit: ProductLibraryAudit,
) {
    @Transactional(readOnly = true)
    fun page(
        actor: Authentication, query: String, barcode: String?, category: String?,
        completeness: SuggestionCompleteness?, page: Int, limit: Int,
    ): ProductSuggestionPage {
        audit.administrator(actor)
        requireApiInput(page in 0..10_000 && limit in 1..50) {
            "Use a zero-based suggestion page up to 10000 and a limit between 1 and 50."
        }
        val text = ApiInputPolicy.optionalShortText(query, "q", 120).orEmpty()
        val categoryCode = ApiInputPolicy.optionalIdentifier(category, "category")?.lowercase()
        val exactCode = barcode?.let { ApiInputPolicy.requiredShortText(it, "barcode", 14) }
            ?: text.takeIf(String::validGtin)
        requireApiInput(exactCode == null || exactCode.validGtin()) {
            "Enter a complete 8-, 12-, 13-, or 14-digit GTIN with a valid check digit."
        }
        val result = snapshot.search(if (exactCode == text) "" else text, exactCode, categoryCode, completeness, page, limit)
        val matches = matcher.match(result.items)
        val items = result.items.map { ProductSuggestionResult(it, matches[it.id] ?: ProductSuggestionMatches()) }
        return ProductSuggestionPage(snapshot.revision, items, page, limit, result.hasMore)
    }

    @Transactional(readOnly = true)
    fun detail(actor: Authentication, selection: ProductSuggestionSelection): ProductSuggestionDetail {
        audit.administrator(actor)
        val suggestion = snapshot.selectedSuggestion(selection) ?: throw ProductLibraryProblem(
            HttpStatus.NOT_FOUND, "product_library_suggestion_not_found", "This Product Library suggestion is unavailable.",
        )
        val matches = matcher.match(listOf(suggestion))[suggestion.id] ?: ProductSuggestionMatches()
        return ProductSuggestionDetail(selection.datasetRevision, ProductSuggestionResult(suggestion, matches))
    }
}

internal val SuggestionIdPattern = Regex("^tgo-pack-[a-z0-9]+(?:-[a-z0-9]+)*$")
internal val SuggestionRevisionPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$")

private fun ProductLibrarySuggestionSnapshot.selectedSuggestion(selection: ProductSuggestionSelection): ProductLibrarySuggestion? {
    requireApiInput(selection.id.length <= 100 && SuggestionIdPattern.matches(selection.id)) {
        "Choose a valid Product Library suggestion."
    }
    requireApiInput(SuggestionRevisionPattern.matches(selection.datasetRevision)) { "Use a valid suggestion dataset revision." }
    if (revision != selection.datasetRevision) {
        libraryConflict("product_library_suggestion_stale", "Reload the suggestions and review the current snapshot before saving.")
    }
    return find(selection.id)
}

internal fun ProductLibrarySuggestionSnapshot.requireDraftSelection(selection: ProductSuggestionSelection) {
    if (selectedSuggestion(selection) == null) {
        libraryConflict("product_library_suggestion_withdrawn", "This suggestion is unavailable. Review a current suggestion before saving.")
    }
}
