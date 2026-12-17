package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.domain.notification.SequoEmail
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal object AdminSignInEmail {
    private val codeFormat = Regex("[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{3}-[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{3}")
    private val expiryFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd · HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    fun preview(code: String): String = "$code · Votre code Sequo Admin / Your Sequo Admin sign-in code"

    fun html(code: String, expiresAt: Instant): String {
        require(code.matches(codeFormat)) { "Invalid admin sign-in code format." }
        return SequoEmail.html(
            template = SequoEmail.Template.ADMIN_SIGN_IN,
            values = mapOf("CODE" to code, "EXPIRY" to expiryFormat.format(expiresAt)),
            preheader = preview(code),
        )
    }
}
