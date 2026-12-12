package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.api.ApiInputPolicy

internal class DisplayEmailException(val code: String, message: String) : IllegalArgumentException(message)

/** Mailbox equivalence for profile spelling only. Authentication still uses normalizedIdentityEmail. */
internal object DisplayEmailPolicy {
    private val googleDomains = setOf("gmail.com", "googlemail.com")
    private val protonDomains = setOf("proton.me", "protonmail.com", "pm.me", "protonmail.ch")

    fun canEdit(identity: String?): Boolean = mailbox(identity) != null

    fun retainedSpelling(identity: String?, spelling: String?): String? =
        spelling?.takeIf { identity != null && sameMailbox(identity, it) }

    fun fromVerifiedGoogleClaim(identity: String?, claim: String?): String? {
        val account = identity ?: return null
        val spelling = claim?.trim()?.takeIf { it != account } ?: return null
        if (validatedAddress(account)?.substringAfter('@') !in googleDomains) return null
        return spelling.takeIf { sameMailbox(account, it) }
    }

    fun requireEquivalentSpelling(identity: String?, candidate: String?): String {
        val spelling = candidate?.takeIf { validatedAddress(it) != null }
            ?: throw DisplayEmailException("display_email_invalid", "Enter a valid email address.")
        if (identity == null || !sameMailbox(identity, spelling))
            throw DisplayEmailException("display_email_not_equivalent", "Use a spelling of your existing email address.")
        return spelling.trim()
    }

    private fun sameMailbox(identity: String, spelling: String): Boolean {
        val accountMailbox = mailbox(identity) ?: return false
        return accountMailbox == mailbox(spelling)
    }

    private fun mailbox(address: String?): String? {
        val normalized = validatedAddress(address) ?: return null
        val domain = normalized.substringAfter('@')
        return when (domain) {
            in googleDomains -> runCatching { ApiInputPolicy.normalizedIdentityEmail(normalized) }.getOrNull()
            in protonDomains -> {
                val local = normalized.substringBefore('@').substringBefore('+')
                    .filterNot { it == '.' || it == '_' || it == '-' }
                local.takeIf { it.isNotEmpty() }?.let { "$it@$domain" }
            }
            else -> null
        }
    }

    private fun validatedAddress(address: String?): String? {
        if (address == null || address.trim().any { it.code > 127 }) return null
        val normalized = runCatching { ApiInputPolicy.normalizedEmail(address, "displayEmail") }.getOrNull() ?: return null
        val local = normalized.substringBefore('@')
        return normalized.takeUnless { local.startsWith('.') || local.endsWith('.') || ".." in local }
    }
}
