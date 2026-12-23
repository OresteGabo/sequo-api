package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserStatus
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commission.MerchantCommissionConfigurationService
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.reference.MerchantSupportReferences
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import jakarta.persistence.criteria.CriteriaBuilder
import jakarta.persistence.criteria.Predicate
import jakarta.persistence.criteria.Root
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Slice
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.domain.Specification
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class AdminDirectoryPage<T>(
    val items: List<T>,
    val page: Int,
    val limit: Int,
    val hasNext: Boolean,
)

private const val MAX_DIRECTORY_PAGE = 1000

@Service
class AdminDirectorySearchService(
    private val users: UserRepository,
    private val merchants: CommerceMerchantRepository,
    private val references: PublicReferenceRegistry,
    private val commissions: MerchantCommissionConfigurationService,
    private val supportReferences: MerchantSupportReferences,
) {
    @Transactional(readOnly = true)
    fun users(q: String?, role: RoleCode?, page: Int, limit: Int): AdminDirectoryPage<AdminUserDto> {
        val paging = pageRequest(page, limit)
        val term = searchTerm(q)
        val referencedId = term?.let { references.resolve(PublicReferenceKind.USER, it) }
        val filters = Specification<User> { root, _, builder ->
            val roleMatch = role?.let { builder.isMember(it, root.get<Set<RoleCode>>("roles")) }
            val searchMatch = term?.let {
                val matches = builder.textMatches(root, it, "id", "name", "email", "phoneNumber")
                referencedId?.let { id -> matches += builder.equal(root.get<String>("id"), id) }
                AuthProvider.entries.filter { provider -> provider.name.contains(it, ignoreCase = true) }
                    .forEach { provider -> matches += builder.equal(root.get<AuthProvider>("provider"), provider) }
                UserStatus.entries.filter { status -> status.name.contains(it, ignoreCase = true) }
                    .forEach { status -> matches += builder.equal(root.get<UserStatus>("status"), status) }
                RoleCode.entries.filter { code -> code.name.contains(it, ignoreCase = true) }
                    .forEach { code -> matches += builder.isMember(code, root.get<Set<RoleCode>>("roles")) }
                builder.or(*matches.toTypedArray())
            }
            builder.and(*listOfNotNull(roleMatch, searchMatch).toTypedArray())
        }
        val result = users.findBy<User, Slice<User>>(filters) { it.slice(paging) }
        return result.directoryPage(User::toAdminDto)
    }

    @Transactional(readOnly = true)
    fun merchants(q: String?, page: Int, limit: Int): AdminDirectoryPage<AdminMerchantDto> {
        val paging = pageRequest(page, limit)
        val result = merchants.findBy<MerchantRecord, Slice<MerchantRecord>>(merchantSearchFilters(q)) { it.slice(paging) }
        return result.directoryPage { merchant ->
            merchant.toAdminDto().copy(
                commissionRateBps = commissions.resolveRateBps(merchant.id),
                supportReference = supportReferences.reference(merchant),
            )
        }
    }

    internal fun merchantSearchFilters(q: String?): Specification<MerchantRecord> {
        val term = searchTerm(q)
        val supportReferencedId = term?.let(supportReferences::resolve)
        val referencedId = term?.let { references.resolve(PublicReferenceKind.MERCHANT, it) }
        val referencedOwner = term?.let { references.resolve(PublicReferenceKind.USER, it) }
        return Specification { root, _, builder ->
            when {
                term == null -> builder.conjunction()
                supportReferencedId != null -> builder.equal(root.get<String>("id"), supportReferencedId)
                else -> {
                    val matches = builder.textMatches(root, term, "id", "name", "status", "walletProvider", "ownerUserId")
                    referencedId?.let { matches += builder.equal(root.get<String>("id"), it) }
                    referencedOwner?.let { matches += builder.equal(root.get<String>("ownerUserId"), it) }
                    builder.or(*matches.toTypedArray())
                }
            }
        }
    }

    private fun searchTerm(q: String?): String? = ApiInputPolicy.optionalShortText(q, "q", 160)?.lowercase()

    private fun pageRequest(page: Int, limit: Int): PageRequest {
        requireApiInput(page in 0..MAX_DIRECTORY_PAGE) { "page must be between 0 and $MAX_DIRECTORY_PAGE." }
        requireApiInput(limit in 1..100) { "limit must be between 1 and 100." }
        return PageRequest.of(page, limit, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id")))
    }

    private fun CriteriaBuilder.textMatches(root: Root<*>, term: String, vararg fields: String): MutableList<Predicate> {
        val escaped = term.replace("!", "!!").replace("%", "!%").replace("_", "!_")
        return fields.mapTo(mutableListOf()) { like(lower(root.get(it)), "%$escaped%", '!') }
    }

    private fun <T : Any, R> Slice<T>.directoryPage(convert: (T) -> R) =
        AdminDirectoryPage(content.map(convert), number, size, number < MAX_DIRECTORY_PAGE && hasNext())
}

@RestController
@RequestMapping("/api/admin/web")
class AdminDirectorySearchController(private val service: AdminDirectorySearchService) {
    @GetMapping("/users/search")
    fun users(
        authentication: Authentication?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) role: RoleCode?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") limit: Int,
    ): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.users(q, role, page, limit))
    }

    @GetMapping("/merchants/search")
    fun merchants(
        authentication: Authentication?,
        @RequestParam(required = false) q: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") limit: Int,
    ): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.merchants(q, page, limit))
    }
}
