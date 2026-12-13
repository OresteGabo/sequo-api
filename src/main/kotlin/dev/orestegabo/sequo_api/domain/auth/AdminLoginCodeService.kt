package dev.orestegabo.sequo_api.domain.auth

import org.springframework.stereotype.Service
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant

internal const val CompactCodeHashPrefix = "compact:"

data class AdminLoginCode(
    val code: String,
    val codeHash: String,
    val expiresAt: Instant,
    val keypadKeys: String? = null,
)

@Service
class AdminLoginCodeService(
    private val tokenService: PasswordResetTokenService,
) {
    private val secureRandom = SecureRandom()

    fun generate(
        now: Instant = Instant.now(),
        ttl: Duration = DefaultTtl,
        compactKeypad: Boolean = false,
    ): AdminLoginCode {
        require(!ttl.isNegative && !ttl.isZero) { "ttl must be positive." }
        val keypadKeys = if (compactKeypad) generateCompactKeypad() else null
        val codeAlphabet = keypadKeys ?: Alphabet
        val rawCode = buildString(CodeLength) {
            repeat(CodeLength) {
                append(codeAlphabet[secureRandom.nextInt(codeAlphabet.length)])
            }
        }
        val codeHash = tokenService.hash(rawCode)
        return AdminLoginCode(
            code = format(rawCode),
            // A pre-compact API rejects this verifier if an in-flight request survives a rollback.
            codeHash = if (compactKeypad) CompactCodeHashPrefix + codeHash else codeHash,
            expiresAt = now.plus(ttl),
            keypadKeys = keypadKeys,
        )
    }

    private fun generateCompactKeypad(): String {
        val letters = Alphabet.filter { it in 'A'..'Z' }.toList().shuffled(secureRandom).take(CompactLetters)
        val digits = Alphabet.filter { it in '0'..'9' }.toList().shuffled(secureRandom).take(CompactDigits)
        return (letters + digits).shuffled(secureRandom).joinToString("")
    }

    internal fun isValidCompactKeypad(keys: String): Boolean =
        keys.length == CompactLetters + CompactDigits && keys.toSet().size == keys.length &&
            keys.all { it in Alphabet } && keys.count { it in '0'..'9' } == CompactDigits

    fun verify(input: String, codeHash: String, compactKeypad: Boolean = false): Boolean {
        if (codeHash.startsWith(CompactCodeHashPrefix) != compactKeypad) return false
        val normalized = normalize(input)
        if (normalized.length != CodeLength) return false
        if (normalized.any { it !in Alphabet }) return false
        return tokenService.matches(normalized, codeHash.removePrefix(CompactCodeHashPrefix))
    }

    fun expired(expiresAt: Instant, now: Instant = Instant.now()): Boolean =
        !expiresAt.isAfter(now)

    fun normalize(input: String): String =
        input.trim()
            .uppercase()
            .filter { it != '-' && !it.isWhitespace() }

    fun format(rawCode: String): String {
        val normalized = normalize(rawCode)
        require(normalized.length == CodeLength) { "code must contain $CodeLength characters." }
        require(normalized.all { it in Alphabet }) { "code contains unsupported characters." }
        return normalized.chunked(3).joinToString("-")
    }

    companion object {
        const val CodeLength: Int = 6
        const val Alphabet: String = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        val DefaultTtl: Duration = Duration.ofMinutes(3)
        private const val CompactLetters = 6
        private const val CompactDigits = 7
    }
}
