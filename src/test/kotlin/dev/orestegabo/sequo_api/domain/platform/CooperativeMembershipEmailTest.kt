package dev.orestegabo.sequo_api.domain.platform

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AdminEmailTransport
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.junit.jupiter.api.Test
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:cooperative_membership_email;DB_CLOSE_DELAY=-1",
    "spring.flyway.enabled=true",
    "spring.jpa.hibernate.ddl-auto=validate",
    "sequo.admin-auth.email.enabled=false",
    "sequo.admin-auth.email.from=partners@fixture.invalid",
])
class CooperativeMembershipEmailTest @Autowired constructor(
    private val service: PlatformCommerceService,
    private val users: UserRepository,
    private val merchants: CommerceMerchantRepository,
    private val memberships: MerchantMembershipRepository,
    private val emails: CooperativeMembershipEmailRepository,
    private val outbox: CooperativeMembershipEmailOutbox,
    private val transactions: PlatformTransactionManager,
) {
    @MockitoBean private lateinit var productionTransport: AdminEmailTransport

    @Test
    fun onlyCommittedNewMembershipsNotifyTheAuthorizedOwnersAndReplaysKeepOneEmail() {
        val operatorId = requireNotNull(users.save(User(roles = mutableSetOf(RoleCode.ADMIN))).id)
        val primary = owner("founder@fixture.invalid")
        val ownerWithoutEmail = owner(null)
        val previousOwner = owner("previous@fixture.invalid")
        val currentOwner = owner("current@fixture.invalid")
        registerShop("mail-fixture-primary", "Primary shop", primary)
        registerShop("mail-fixture-no-email", "Shop without email", ownerWithoutEmail)
        registerShop("mail-fixture-addition", "New shop", previousOwner, activeOwner = false)
        memberships.save(MerchantMembership(userId = currentOwner, merchantId = "mail-fixture-addition", role = RoleCode.MERCHANT_OWNER))

        val create = CreateCooperativeRequest(
            name = "Tokoin Market",
            city = "Lomé",
            ownerMerchantId = "mail-fixture-primary",
            memberMerchantIds = listOf("mail-fixture-no-email"),
            idempotencyKey = "cooperative-mail-fixture",
        )
        val cooperative = service.createCooperative(create, operatorId)
        val repeatedCreation = service.createCooperative(create, operatorId)
        assertEquals(cooperative.id, repeatedCreation.id)
        assertEquals(cooperative.members.toSet(), repeatedCreation.members.toSet())
        val foundingNotices = cooperative.members.map { it.id }.toSet()
        assertEquals(foundingNotices, emails.findAll().map { it.membershipId }.toSet())

        service.reviewCooperative(cooperative.id, operatorId, ReviewCooperativeRequest(CooperativeApprovalStatus.APPROVED, "Reviewed"))
        val add = AddCooperativeMemberRequest(merchantIds = listOf("mail-fixture-addition"))
        assertFailsWith<IllegalArgumentException> {
            service.addCooperativeMember(cooperative.id, AddCooperativeMemberRequest(merchantIds = listOf("mail-fixture-addition", "missing-shop")))
        }
        TransactionTemplate(transactions).executeWithoutResult { status ->
            service.addCooperativeMember(cooperative.id, add)
            status.setRollbackOnly()
        }
        val afterRollback = service.cooperatives().single { it.id == cooperative.id }
        assertEquals(CooperativeApprovalStatus.APPROVED, afterRollback.status)
        assertEquals(2, afterRollback.members.size)
        assertEquals(foundingNotices, emails.findAll().map { it.membershipId }.toSet())

        val added = service.addCooperativeMember(cooperative.id, add)
        assertEquals(CooperativeApprovalStatus.PENDING_REVIEW, added.status)
        assertEquals(1, added.history.size)
        assertEquals(added.members.toSet(), service.addCooperativeMember(cooperative.id, add).members.toSet())
        assertEquals(added.members.map { it.id }.toSet(), emails.findAll().map { it.membershipId }.toSet())
        verifyNoInteractions(productionTransport)

        val json = ObjectMapper()
        val sends = mutableListOf<Pair<String, String>>()
        val addedMembershipId = added.members.single { it.merchantId == "mail-fixture-addition" }.id
        val addedEmailKey = "sequo-cooperative-membership-$addedMembershipId"
        val fakeTransport = AdminEmailTransport { _, payload, idempotencyKey ->
            sends += idempotencyKey to payload
            if (idempotencyKey == addedEmailKey && sends.count { it.first == addedEmailKey } == 1) {
                throw IOException("Synthetic lost acknowledgement")
            }
            true
        }
        val worker = CooperativeMembershipEmailWorker(
            outbox, CooperativeMembershipMailer(true, "fixture-key", "partners@fixture.invalid", fakeTransport),
        )
        val now = Instant.now().plusSeconds(1)
        worker.deliverReady { now }
        assertEquals(CooperativeMembershipEmailStatus.QUEUED, emails.findById(addedMembershipId).orElseThrow().status)
        val persisted = service.cooperatives(includeMerchantNames = true).single { it.id == cooperative.id }
        assertEquals(added.members.toSet(), persisted.members.toSet())
        assertEquals(
            setOf("founder@fixture.invalid", "current@fixture.invalid"),
            sends.map { (_, payload) -> json.readTree(payload)["to"].single().asText() }.toSet(),
        )
        worker.deliverReady { now.plusSeconds(59) }
        assertEquals(2, sends.size)
        worker.deliverReady { now.plusSeconds(61) }
        assertEquals(3, sends.size)
        assertEquals(1, sends.filter { it.first == addedEmailKey }.distinct().size)

        val message = json.readTree(sends.single { it.first != addedEmailKey }.second)
        assertTrue(message["text"].asText().contains("Tokoin Market"))
        assertTrue(message["text"].asText().contains("Les commandes groupées nécessitent son approbation."))
        assertTrue(message["text"].asText().contains("Grouped orders require SEQUO approval."))
        val html = message["html"].asText()
        assertTrue(html.contains("Tokoin Market"))
        assertTrue(html.contains("Primary shop"))
        assertTrue(html.contains(cooperative.code))
        assertTrue(html.contains("Grouped orders require SEQUO approval."))
        assertTrue(html.contains("lang=\"en\""))
        assertTrue(html.contains("src=\"cid:sequo-logo\""))
        assertFalse(html.contains("src=\"http"))
        val logo = message["attachments"].single()
        assertEquals("sequo-logo", logo["content_id"].asText())
        assertEquals("image/png", logo["content_type"].asText())
        val states = emails.findAll().associateBy { it.membershipId }
        for (member in added.members) {
            val email = states.getValue(member.id)
            val expected = if (member.merchantId == "mail-fixture-no-email") CooperativeMembershipEmailStatus.SKIPPED
                else CooperativeMembershipEmailStatus.SENT
            assertEquals(expected, email.status)
            assertNull(email.providerPayload)
        }
        worker.deliverReady { now.plus(Duration.ofHours(1)) }
        assertEquals(3, sends.size)
        verifyNoInteractions(productionTransport)
    }

    @Test
    fun namesAreRenderedAsTextInBothEmailFormats() {
        val mailer = CooperativeMembershipMailer(true, "fixture-key", "partners@fixture.invalid") { _, _, _ ->
            error("Preparing a message must not send email")
        }
        val cooperative = MerchantCooperativeRecord(
            id = "coop-fixture",
            code = "COOP-123",
            name = "Tokoin <Market>",
            city = "Lomé",
            status = CooperativeApprovalStatus.PENDING_REVIEW,
        )
        val merchantName = "Shop <One> & {{CODE}}"
        val message = ObjectMapper().readTree(mailer.prepare(cooperative, merchantName, "owner@fixture.invalid"))
        val html = message["html"].asText()
        assertTrue(html.contains("Shop &lt;One&gt; &amp; {{CODE}}"))
        assertTrue(html.contains("Tokoin &lt;Market&gt;"))
        assertTrue(html.contains("Code COOP-123"))
        assertFalse(html.contains("<One>"))
        assertFalse(html.contains("<Market>"))
        assertTrue(message["text"].asText().contains(merchantName))
        assertTrue(message["text"].asText().contains(cooperative.name))
    }

    @Test
    fun retryWindowExpiresBeforeTheProviderIdempotencyKeyDoes() {
        val now = Instant.parse("2026-12-10T09:00:00Z")
        val email = CooperativeMembershipEmail("fixture", now, attemptCount = 1, firstAttemptAt = now)
        assertTrue(email.mayRetryAt(now.plus(Duration.ofHours(23)).minusSeconds(1)))
        assertFalse(email.mayRetryAt(now.plus(Duration.ofHours(23))))
        email.attemptCount = 5
        assertFalse(email.mayRetryAt(now.plusSeconds(60)))
    }

    private fun owner(email: String?): String =
        requireNotNull(users.save(User(email = email, roles = mutableSetOf(RoleCode.MERCHANT_OWNER))).id)

    private fun registerShop(id: String, name: String, owner: String, activeOwner: Boolean = true) {
        merchants.save(MerchantRecord(id = id, ownerUserId = owner, name = name))
        memberships.save(MerchantMembership(userId = owner, merchantId = id, role = RoleCode.MERCHANT_OWNER, active = activeOwner))
    }
}
