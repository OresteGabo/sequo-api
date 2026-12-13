package dev.orestegabo.sequo_api.config

import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

data class StartupSecuritySettings(
    val activeProfiles: Set<String>,
    val allowDevDefaults: Boolean,
    val jwtSecret: String?,
    val notificationTokenEncryptionSecret: String?,
    val corsAllowedOrigins: List<String>,
    val datasourceUrl: String?,
    val datasourceUsername: String?,
    val datasourcePassword: String?,
    val hibernateDdlAuto: String?,
    val h2ConsoleEnabled: Boolean,
    val adminCodeEncryptionSecret: String? = null,
    val debugMode: Boolean = false,
    val traceMode: Boolean = false,
    val publicErrorDetails: Boolean = false,
    val actuatorWebExposure: Set<String> = setOf("health"),
    val actuatorHealthDetailsExposed: Boolean = false,
    val actuatorHealthComponentsExposed: Boolean = false,
)

object StartupSecurityChecks {
    fun unsafeProductionFindings(settings: StartupSecuritySettings): List<String> {
        if (!requiresStrictSecurity(settings)) return emptyList()

        val findings = mutableListOf<String>()
        if (settings.allowDevDefaults) {
            findings += "sequo.security.allow-dev-defaults must be false outside isolated Docker development."
        }
        requireSecret(
            propertyName = "sequo.auth.jwt.secret",
            value = settings.jwtSecret,
            knownUnsafeValues = KNOWN_UNSAFE_JWT_SECRETS,
            findings = findings,
        )
        requireSecret(
            propertyName = "sequo.notifications.token-encryption-secret",
            value = settings.notificationTokenEncryptionSecret,
            knownUnsafeValues = KNOWN_UNSAFE_NOTIFICATION_SECRETS,
            findings = findings,
        )
        requireSecret(
            propertyName = "sequo.admin-auth.code-encryption-secret",
            value = settings.adminCodeEncryptionSecret,
            knownUnsafeValues = KNOWN_UNSAFE_ADMIN_CODE_SECRETS + KNOWN_UNSAFE_JWT_SECRETS + KNOWN_UNSAFE_NOTIFICATION_SECRETS,
            findings = findings,
        )
        val adminSecret = settings.adminCodeEncryptionSecret.orEmpty().trim()
        if (adminSecret.isNotEmpty() && listOf(settings.jwtSecret, settings.notificationTokenEncryptionSecret)
                .any { it?.trim() == adminSecret }) {
            findings += "sequo.admin-auth.code-encryption-secret must be distinct from the JWT and notification encryption secrets."
        }
        requireSafeCorsSettings(settings.corsAllowedOrigins, findings)
        requireSafeDatabaseSettings(settings, findings)
        requireNoTrackedPlaceholders(settings, findings)
        if (settings.debugMode || settings.traceMode) {
            findings += "Spring Boot debug and trace must be false in production-like profiles."
        }
        if (settings.publicErrorDetails) {
            findings += "spring.web.error must exclude exception diagnostics from responses in production-like profiles."
        }
        if ((settings.actuatorWebExposure - SAFE_ACTUATOR_WEB_ENDPOINTS).isNotEmpty()) {
            findings += "management.endpoints.web.exposure.include may only expose health and info in production-like profiles."
        }
        if (settings.actuatorHealthDetailsExposed) {
            findings += "management.endpoint.health.show-details must be never in production-like profiles."
        }
        if (settings.actuatorHealthComponentsExposed) {
            findings += "management.endpoint.health.show-components must be never in production-like profiles."
        }

        return findings
    }

    fun requiresStrictSecurity(settings: StartupSecuritySettings): Boolean {
        val activeProfiles = settings.activeProfiles.map { it.lowercase() }.toSet()
        if (activeProfiles.any { it in DEPLOYED_PROFILES }) return true
        return "docker" in activeProfiles && !settings.allowDevDefaults
    }

    private fun requireSecret(
        propertyName: String,
        value: String?,
        knownUnsafeValues: Set<String>,
        findings: MutableList<String>,
    ) {
        val normalized = value.orEmpty().trim()
        if (normalized.length < MIN_SECRET_LENGTH || normalized in knownUnsafeValues) {
            findings += "$propertyName must be set to a non-default secret of at least $MIN_SECRET_LENGTH characters."
        }
    }

    private fun requireSafeDatabaseSettings(
        settings: StartupSecuritySettings,
        findings: MutableList<String>,
    ) {
        val datasourceUrl = settings.datasourceUrl.orEmpty().trim()
        val hibernateDdlAuto = settings.hibernateDdlAuto.orEmpty().trim().lowercase()

        if (datasourceUrl.isBlank()) {
            findings += "spring.datasource.url must be configured."
        }
        if (datasourceUrl.lowercase().startsWith("jdbc:h2:")) {
            findings += "spring.datasource.url must not use H2 in production-like profiles."
        }
        if (settings.datasourceUsername.isNullOrBlank() || settings.datasourcePassword.isNullOrBlank()) {
            findings += "spring.datasource.username and spring.datasource.password must be explicitly configured."
        }
        if (hibernateDdlAuto in UNSAFE_DDL_AUTO_VALUES) {
            findings += "spring.jpa.hibernate.ddl-auto must not be '$hibernateDdlAuto' in production-like profiles."
        }
        if (settings.h2ConsoleEnabled) {
            findings += "spring.h2.console.enabled must be false in production-like profiles."
        }
    }

    private fun requireNoTrackedPlaceholders(
        settings: StartupSecuritySettings,
        findings: MutableList<String>,
    ) {
        mapOf(
            "sequo.auth.jwt.secret" to listOf(settings.jwtSecret),
            "sequo.notifications.token-encryption-secret" to listOf(settings.notificationTokenEncryptionSecret),
            "sequo.admin-auth.code-encryption-secret" to listOf(settings.adminCodeEncryptionSecret),
            "sequo.security.cors.allowed-origins" to settings.corsAllowedOrigins,
            "spring.datasource.url" to listOf(settings.datasourceUrl),
            "spring.datasource.username" to listOf(settings.datasourceUsername),
            "spring.datasource.password" to listOf(settings.datasourcePassword),
        ).forEach { (propertyName, values) ->
            values.filterNotNull().forEach { value ->
                val normalized = value.trim().lowercase()
                if (TRACKED_PLACEHOLDER_MARKERS.any { it in normalized }) {
                    findings += "$propertyName must not contain tracked placeholder, test, local, or example values in production-like profiles."
                }
            }
        }
    }

    private fun requireSafeCorsSettings(
        allowedOrigins: List<String>,
        findings: MutableList<String>,
    ) {
        val normalizedOrigins = allowedOrigins.map { it.trim() }.filter { it.isNotBlank() }
        if (normalizedOrigins.isEmpty()) {
            findings += "sequo.security.cors.allowed-origins must list explicit HTTPS origins for production-like profiles."
            return
        }

        normalizedOrigins.forEach { origin ->
            if (origin == "*" || origin.contains("*")) {
                findings += "sequo.security.cors.allowed-origins must not contain wildcard origins in production-like profiles."
            }
            if (!origin.startsWith("https://")) {
                findings += "sequo.security.cors.allowed-origins must use HTTPS origins in production-like profiles."
            }
        }
    }

    private const val MIN_SECRET_LENGTH = 32
    private val DEPLOYED_PROFILES = setOf("prod", "production", "stage", "staging", "demo")
    private val SAFE_ACTUATOR_WEB_ENDPOINTS = setOf("health", "info")
    private val UNSAFE_DDL_AUTO_VALUES = setOf("create", "create-drop", "update")
    private val KNOWN_UNSAFE_JWT_SECRETS = setOf(
        "sequo_auth_dev_secret_key_2026_v1",
        "sequo_compose_dev_secret_key_2026_change_before_prod",
        "ci_only_sequo_auth_secret_2026_change_me",
    )
    private val KNOWN_UNSAFE_NOTIFICATION_SECRETS = setOf(
        "sequo_notifications_dev_encryption_key_2026_change_before_prod",
        "sequo_compose_notification_token_secret_2026_change_before_prod",
        "ci_only_sequo_notification_secret_2026_change_me",
    )
    private val KNOWN_UNSAFE_ADMIN_CODE_SECRETS = setOf(
        "sequo_admin_auth_code_secret_2026_change_before_prod",
    )
    private val TRACKED_PLACEHOLDER_MARKERS = setOf(
        ".example",
        ".test",
        ".local",
        "localhost",
        "127.0.0.1",
        "0.0.0.0",
        "sequo_dev_password",
        "replace_this",
        "replace_with",
        "change_before_prod",
        "change_me",
        "dev_client_id",
        "docker_dev",
        "ci_only",
        "1234567890-sequo.apps.googleusercontent.com",
        "123456789012345",
    )
}

@Component
class ProductionStartupGuardrails(
    private val environment: Environment,
    @Value("\${sequo.security.allow-dev-defaults:false}")
    private val allowDevDefaults: Boolean,
    @Value("\${sequo.auth.jwt.secret:}")
    private val jwtSecret: String?,
    @Value("\${sequo.notifications.token-encryption-secret:}")
    private val notificationTokenEncryptionSecret: String?,
    @Value("\${sequo.security.cors.allowed-origins:}")
    private val corsAllowedOrigins: List<String>,
    @Value("\${spring.datasource.url:}")
    private val datasourceUrl: String?,
    @Value("\${spring.datasource.username:}")
    private val datasourceUsername: String?,
    @Value("\${spring.datasource.password:}")
    private val datasourcePassword: String?,
    @Value("\${spring.jpa.hibernate.ddl-auto:}")
    private val hibernateDdlAuto: String?,
    @Value("\${spring.h2.console.enabled:false}")
    private val h2ConsoleEnabled: Boolean,
    @Value("\${sequo.admin-auth.code-encryption-secret:}")
    private val adminCodeEncryptionSecret: String?,
) : InitializingBean {
    override fun afterPropertiesSet() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            StartupSecuritySettings(
                activeProfiles = environment.activeProfiles.toSet(),
                allowDevDefaults = allowDevDefaults,
                jwtSecret = jwtSecret,
                notificationTokenEncryptionSecret = notificationTokenEncryptionSecret,
                corsAllowedOrigins = corsAllowedOrigins,
                datasourceUrl = datasourceUrl,
                datasourceUsername = datasourceUsername,
                datasourcePassword = datasourcePassword,
                hibernateDdlAuto = hibernateDdlAuto,
                h2ConsoleEnabled = h2ConsoleEnabled,
                adminCodeEncryptionSecret = adminCodeEncryptionSecret,
                debugMode = environment.getProperty("debug", Boolean::class.java, false),
                traceMode = environment.getProperty("trace", Boolean::class.java, false),
                publicErrorDetails = environment.getProperty("spring.web.error.include-exception", Boolean::class.java, false) ||
                    listOf("message", "stacktrace", "binding-errors").any {
                        !environment.getProperty("spring.web.error.include-$it", "never").equals("never", ignoreCase = true)
                    },
                actuatorWebExposure = Binder.get(environment)
                    .bind("management.endpoints.web.exposure.include", Bindable.setOf(String::class.java))
                    .orElse(null) ?: setOf("health"),
                actuatorHealthDetailsExposed = publicHealthVisibilityEnabled("show-details"),
                actuatorHealthComponentsExposed = publicHealthVisibilityEnabled("show-components"),
            )
        )

        check(findings.isEmpty()) {
            "Unsafe production configuration: ${findings.joinToString(" ")}"
        }
    }

    private fun publicHealthVisibilityEnabled(property: String): Boolean =
        listOf("management.endpoint.health", "management.endpoint.health.group.liveness", "management.endpoint.health.group.readiness")
            .any { !environment.getProperty("$it.$property", "never").equals("never", ignoreCase = true) }
}
