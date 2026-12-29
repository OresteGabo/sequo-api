package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.domain.auth.AdminAuthAuditEventType
import dev.orestegabo.sequo_api.domain.auth.AdminAuthAuditEventType.*
import jakarta.persistence.criteria.CriteriaBuilder
import jakarta.persistence.criteria.CriteriaQuery
import jakarta.persistence.criteria.Expression
import jakarta.persistence.criteria.Predicate
import jakarta.persistence.criteria.Root
import org.springframework.data.jpa.domain.Specification
import java.time.Instant

private const val AuthEvent = "AUTH_EVENT"
private val AccountMutationActions = listOf(
    "POST /api/admin/web/directory/accounts",
    ACCOUNT_PROFILE_ACTIVITY,
    "PUT /api/admin/web/users/{userId}/access",
    "PUT /api/admin/web/users/{userId}/roles/{roleCode}",
    "DELETE /api/admin/web/users/{userId}/roles/{roleCode}",
    "PUT /api/admin/web/merchant-memberships/{merchantId}/{userId}/{roleCode}",
    "POST /api/admin/web/account-deletion-requests/{id}/review",
)

private val PhoneSignInStages = mapOf(
    LOGIN_REQUEST_CREATED to 1,
    LOGIN_REQUEST_APPROVED to 2,
    LOGIN_REQUEST_EXPIRED to 3,
    LOGIN_REQUEST_REJECTED to 3,
    LOGIN_REQUEST_EXCHANGED to 4,
).mapKeys { authAction(it.key) }

private val EmailSignInStages = mapOf(
    EMAIL_OTP_REQUESTED to 1,
    EMAIL_OTP_DELIVERY_FAILED to 2,
    EMAIL_OTP_VERIFIED to 4,
).mapKeys { authAction(it.key) }

private val StagesByRank = (PhoneSignInStages + EmailSignInStages).entries
    .groupBy(keySelector = { it.value }, valueTransform = { it.key })

private val SignInTransportActions = listOf(
    "POST /api/admin-auth/login-requests",
    "POST /api/admin-auth/login-requests/{requestId}/exchange",
    "POST /api/admin-auth/mobile/login-requests/{requestId}/approve",
    "POST /api/admin-auth/mobile/login-requests/{requestId}/reject",
    "POST /api/admin-auth/mobile/login-requests/qr/preview",
    "POST /api/admin-auth/mobile/login-requests/qr/approve",
    "POST /api/admin-auth/email-codes",
    "POST /api/admin-auth/email-codes/verify",
)

private fun authAction(type: AdminAuthAuditEventType) = "ADMIN_AUTH $type"
private val AdminAuthActions = AdminAuthAuditEventType.entries.map(::authAction)

private fun CriteriaBuilder.signInStage(action: Expression<String>): Expression<Int> =
    selectCase<Int>().apply {
        StagesByRank.forEach { (rank, actions) -> `when`(action.`in`(actions), rank) }
    }.otherwise(0)

private fun CriteriaBuilder.hasTransportCompletion(row: Root<ActivityJournalRecord>, query: CriteriaQuery<*>): Predicate {
    val transportCompletion = query.subquery(Int::class.javaObjectType)
    val completion = transportCompletion.from(ActivityJournalRecord::class.java)
    transportCompletion.select(literal(1)).where(
        equal(completion.get<String>("operationId"), row.get<String>("operationId")),
        equal(completion.get<String>("action"), row.get<String>("action")),
        completion.get<String>("phase").`in`("HTTP_SUCCEEDED", "HTTP_FAILED"),
    )
    return exists(transportCompletion)
}

internal fun accountActivity(): Specification<ActivityJournalRecord> = Specification { row, query, builder ->
    val action = row.get<String>("action")
    val phase = row.get<String>("phase")
    val accountMutation = builder.and(
        action.`in`(AccountMutationActions),
        builder.or(
            phase.`in`("HTTP_SUCCEEDED", "HTTP_FAILED"),
            builder.and(builder.equal(phase, "STARTED"), builder.not(builder.hasTransportCompletion(row, requireNotNull(query)))),
        ),
    )
    builder.or(accountMutation, builder.and(builder.equal(phase, AuthEvent), action.`in`(AdminAuthActions)))
}

/** Choose the operational row in the database, before date, actor and pagination constraints. */
internal fun operationalActivity(): Specification<ActivityJournalRecord> = Specification { row, query, builder ->
    val activityQuery = requireNotNull(query)
    val phase = row.get<String>("phase")
    val action = row.get<String>("action")
    val operationId = row.get<String>("operationId")

    val laterMilestone = activityQuery.subquery(Int::class.javaObjectType)
    val milestone = laterMilestone.from(ActivityJournalRecord::class.java)
    val milestoneAction = milestone.get<String>("action")
    val sameFlow = builder.or(
        builder.and(action.`in`(PhoneSignInStages.keys), milestoneAction.`in`(PhoneSignInStages.keys)),
        builder.and(action.`in`(EmailSignInStages.keys), milestoneAction.`in`(EmailSignInStages.keys)),
    )
    val rank = builder.signInStage(action)
    val milestoneRank = builder.signInStage(milestoneAction)
    val createdAt = row.get<Instant>("createdAt")
    val milestoneAt = milestone.get<Instant>("createdAt")
    val newerAtSameStage = builder.and(
        builder.equal(milestoneRank, rank),
        builder.or(
            builder.greaterThan(milestoneAt, createdAt),
            builder.and(
                builder.equal(milestoneAt, createdAt),
                builder.greaterThan(milestone.get<String>("id"), row.get<String>("id")),
            ),
        ),
    )
    // A confirmed exchange wins over earlier stages, even if an expiry check was recorded late.
    laterMilestone.select(builder.literal(1)).where(
        builder.equal(milestone.get<String>("operationId"), operationId),
        builder.equal(milestone.get<String>("phase"), AuthEvent),
        sameFlow,
        builder.or(builder.greaterThan(milestoneRank, rank), newerAtSameStage),
    )

    // Transport operation IDs belong to individual calls. They cannot identify the sign-in flow.
    val routineTransport = builder.and(
        action.`in`(SignInTransportActions),
        builder.or(
            builder.equal(phase, "HTTP_SUCCEEDED"),
            builder.and(builder.equal(phase, "STARTED"), builder.hasTransportCompletion(row, activityQuery)),
        ),
    )

    builder.and(
        builder.notEqual(action, "POST /api/references/resolve"),
        builder.or(builder.notEqual(phase, AuthEvent), builder.not(builder.exists(laterMilestone))),
        builder.not(routineTransport),
    )
}
