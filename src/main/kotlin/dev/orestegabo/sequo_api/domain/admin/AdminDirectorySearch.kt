package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.annotation.JsonInclude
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
import jakarta.persistence.EntityManager
import jakarta.persistence.criteria.CriteriaBuilder
import jakarta.persistence.criteria.JoinType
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
import org.springframework.transaction.annotation.Isolation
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
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val counts: AdminUserDirectoryCounts? = null,
)

data class AdminUserDirectoryCounts(val all: Long, val customers: Long, val relay: Long, val merchants: Long, val admins: Long)

enum class AdminUserDirectoryGroup(val roles: Set<RoleCode>) {
    CUSTOMERS(setOf(RoleCode.CUSTOMER)),
    RELAY(setOf(RoleCode.RELAY_PARTNER)),
    MERCHANTS(setOf(RoleCode.MERCHANT_OWNER, RoleCode.MERCHANT_STAFF)),
    ADMINS(setOf(RoleCode.ADMIN, RoleCode.STAFF_MANAGER, RoleCode.SUPER_ADMIN)),
}

enum class AdminUserDirectoryState(val status: UserStatus, val active: Boolean? = null) {
    ACTIVE(UserStatus.ACTIVE, true),
    INACTIVE(UserStatus.ACTIVE, false),
    PENDING(UserStatus.PENDING),
    LOCKED(UserStatus.LOCKED),
    SUSPENDED(UserStatus.SUSPENDED),
    DELETED(UserStatus.DELETED),
}

private const val MAX_DIRECTORY_PAGE = 1000

@Service
class AdminDirectorySearchService(
    private val users: UserRepository,
    private val merchants: CommerceMerchantRepository,
    private val references: PublicReferenceRegistry,
    private val commissions: MerchantCommissionConfigurationService,
    private val supportReferences: MerchantSupportReferences,
    private val entities: EntityManager,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun users(
        q: String?,
        role: RoleCode?,
        page: Int,
        limit: Int,
        group: AdminUserDirectoryGroup? = null,
        state: AdminUserDirectoryState? = null,
        includeCounts: Boolean = false,
    ): AdminDirectoryPage<AdminUserDto> {
        val paging = pageRequest(page, limit)
        val term = searchTerm(q)
        val referencedId = term?.let { references.resolve(PublicReferenceKind.USER, it) }
        val searchAndState = Specification<User> { root, _, builder ->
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
            val statusMatch = state?.let { builder.equal(root.get<UserStatus>("status"), it.status) }
            val activeMatch = state?.active?.let { builder.equal(root.get<Boolean>("active"), it) }
            builder.and(*listOfNotNull(searchMatch, statusMatch, activeMatch).toTypedArray())
        }
        val audience = Specification<User> { root, _, builder ->
            val roles = root.get<Set<RoleCode>>("roles")
            val roleMatch = role?.let { builder.isMember(it, roles) }
            val groupMatch = group?.let { builder.or(*it.roles.map { code -> builder.isMember(code, roles) }.toTypedArray()) }
            builder.and(*listOfNotNull(roleMatch, groupMatch).toTypedArray())
        }
        val result = users.findBy<User, Slice<User>>(searchAndState.and(audience)) { it.slice(paging) }.directoryPage(User::toAdminDto)
        return if (includeCounts) result.copy(counts = userCounts(searchAndState)) else result
    }

    private fun userCounts(filters: Specification<User>): AdminUserDirectoryCounts {
        val builder = entities.criteriaBuilder
        val query = builder.createTupleQuery()
        val root = query.from(User::class.java)
        val userId = root.get<String>("id")
        val role = root.joinSet<User, RoleCode>("roles", JoinType.LEFT)
        val groupCounts = AdminUserDirectoryGroup.entries.map { group ->
            val groupUser = builder.selectCase<String>()
                .`when`(role.`in`(group.roles), userId)
                .otherwise(builder.nullLiteral(String::class.java))
            builder.countDistinct(groupUser).alias(group.name)
        }
        query.select(builder.tuple(builder.countDistinct(userId).alias("all"), *groupCounts.toTypedArray()))
        filters.toPredicate(root, query, builder)?.let { query.where(it) }
        val row = entities.createQuery(query).singleResult
        return AdminUserDirectoryCounts(
            all = row.get("all", Long::class.javaObjectType),
            customers = row.get(AdminUserDirectoryGroup.CUSTOMERS.name, Long::class.javaObjectType),
            relay = row.get(AdminUserDirectoryGroup.RELAY.name, Long::class.javaObjectType),
            merchants = row.get(AdminUserDirectoryGroup.MERCHANTS.name, Long::class.javaObjectType),
            admins = row.get(AdminUserDirectoryGroup.ADMINS.name, Long::class.javaObjectType),
        )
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
        @RequestParam(required = false) group: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(defaultValue = "false") includeCounts: Boolean,
    ): ResponseEntity<Any> = adminControlRead(authentication) {
        val selectedGroup = AdminUserDirectoryGroup.entries.firstOrNull { it.name.equals(group, ignoreCase = true) }
        val selectedState = AdminUserDirectoryState.entries.firstOrNull { it.name.equals(state, ignoreCase = true) }
        requireApiInput(group == null || selectedGroup != null) { "group must be customers, relay, merchants or admins." }
        requireApiInput(state == null || selectedState != null) { "state must be active, inactive, pending, locked, suspended or deleted." }
        ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(service.users(q, role, page, limit, selectedGroup, selectedState, includeCounts))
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
