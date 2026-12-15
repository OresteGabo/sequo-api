package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AdminEmailTransport
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class PartnerRejectionEmailTest {
    @Test
    fun retryPolicyStopsBeforeTheProviderIdempotencyWindowEnds() {
        val now = Instant.parse("2026-11-09T10:00:00Z")
        val email = PartnerRejectionEmail("operation", "application", now, attemptCount = 1, firstAttemptAt = now)
        assertTrue(email.mayRetryAt(now.plusSeconds(23 * 3600 - 1)))
        assertFalse(email.mayRetryAt(now.plusSeconds(23 * 3600)))
        email.attemptCount = 5
        assertFalse(email.mayRetryAt(now.plusSeconds(60)))

        email.providerPayload = "synthetic payload"
        email.leaseToken = "synthetic lease"
        email.complete(PartnerRejectionEmailStatus.FAILED, now)
        assertNull(email.providerPayload)
        assertNull(email.leaseToken)
        assertNull(email.nextAttemptAt)
        assertEquals(now, email.completedAt)
    }

    @Test
    fun messageShowsTheReviewedReasonInTextAndEscapedHtmlWithoutInternalFields() {
        val json = ObjectMapper()
        val operation = PartnerOnboardingOperation(
            id = "fixture-rejection", actorUserId = "internal-reviewer", applicationId = "internal-application",
            kind = PartnerKind.HUB, action = "REJECT", userId = null, entityId = null,
            detailsJson = json.writeValueAsString(PartnerDetails(email = "Original@fixture.invalid", phoneNumber = "+22890123458")),
            reason = "La zone indiquée n’est pas encore desservie. <Motif> & adresse\nVérifiez votre dossier.",
            idempotencyKey = "private-retry", intentHash = "private-intent",
        )
        val sends = mutableListOf<String>()
        val mailer = PartnerRejectionMailer(true, "fixture-key", "partners@fixture.invalid",
            AdminEmailTransport { _, _, idempotencyKey -> sends += idempotencyKey; true })
        val payload = mailer.prepare(operation)
        val message = json.readTree(payload)
        assertEquals("original@fixture.invalid", message["to"].single().asText())
        assertTrue(message["text"].asText().contains(operation.reason))
        val html = message["html"].asText()
        assertTrue(html.contains("Votre candidature n’a pas été retenue"))
        assertTrue(html.contains("Your application to become a SEQUO partner was declined."))
        assertTrue(html.contains("&lt;Motif&gt; &amp; adresse<br>Vérifiez votre dossier."))
        assertFalse(html.contains("<Motif>"))
        assertFalse(html.contains("{{REASON}}"))
        assertTrue(html.contains("src=\"cid:sequo-logo\""))
        assertEquals("sequo-logo", message["attachments"].single()["content_id"].asText())
        assertFalse(listOf("internal-reviewer", "internal-application", "private-retry", "+22890123458").any { payload.contains(it) })

        assertTrue(mailer.send(ClaimedPartnerRejectionEmail(operation.id, "synthetic-lease", payload)))
        assertEquals(listOf("sequo-partner-rejection-fixture-rejection"), sends)
    }
}
