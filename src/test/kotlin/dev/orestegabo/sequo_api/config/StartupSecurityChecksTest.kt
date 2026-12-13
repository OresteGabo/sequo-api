package dev.orestegabo.sequo_api.config

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupSecurityChecksTest {
    @Test
    fun localProfileAllowsDevelopmentDefaults() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = emptySet(),
                jwtSecret = "sequo_auth_dev_secret_key_2026_v1",
                notificationTokenEncryptionSecret = "sequo_notifications_dev_encryption_key_2026_change_before_prod",
                googleClientId = "google_dev_client_id",
                facebookAppId = "facebook_dev_app_id",
                appleClientId = "apple_dev_client_id",
                datasourceUrl = "jdbc:h2:mem:sequodb",
                datasourcePassword = "sequo_dev_password",
                hibernateDdlAuto = "update",
                h2ConsoleEnabled = true,
            )
        )

        assertTrue(findings.isEmpty())
    }

    @Test
    fun dockerProfileIsStrictByDefault() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("docker"),
                jwtSecret = "sequo_compose_dev_secret_key_2026_change_before_prod",
            )
        )

        assertTrue(findings.any { it.contains("sequo.auth.jwt.secret") })
    }

    @Test
    fun explicitDevelopmentAllowanceBypassesDockerStrictness() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("docker"),
                allowDevDefaults = true,
                jwtSecret = "sequo_compose_dev_secret_key_2026_change_before_prod",
                notificationTokenEncryptionSecret = "sequo_compose_notification_token_secret_2026_change_before_prod",
                googleClientId = "google_docker_dev_client_id",
                facebookAppId = "facebook_docker_dev_app_id",
                appleClientId = "apple_docker_dev_client_id",
                datasourceUrl = "jdbc:postgresql://postgres:5432/sequo",
                datasourcePassword = "sequo_dev_password",
            )
        )

        assertTrue(findings.isEmpty())
    }

    @Test
    fun deployedProfilesRejectDevelopmentDefaultsEvenWithDockerActive() {
        for (profile in listOf("prod", "production", "stage", "staging", "demo")) {
            val findings = StartupSecurityChecks.unsafeProductionFindings(
                secureSettings(
                    activeProfiles = setOf(profile, "docker"),
                    allowDevDefaults = true,
                    jwtSecret = "sequo_compose_dev_secret_key_2026_change_before_prod",
                    h2ConsoleEnabled = true,
                )
            )

            assertTrue(findings.any { it.contains("sequo.security.allow-dev-defaults") }, profile)
            assertTrue(findings.any { it.contains("sequo.auth.jwt.secret") }, profile)
            assertTrue(findings.any { it.contains("spring.h2.console.enabled") }, profile)
        }
    }

    @Test
    fun productionProfileRejectsDebugAndWebDiagnosticOverrides() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(secureSettings().copy(
            debugMode = true,
            traceMode = true,
            publicErrorDetails = true,
            actuatorWebExposure = setOf("health", "env", "*"),
            actuatorHealthDetailsExposed = true,
            actuatorHealthComponentsExposed = true,
        ))

        assertTrue(findings.any { it.contains("debug and trace") })
        assertTrue(findings.any { it.contains("spring.web.error") })
        assertTrue(findings.any { it.contains("management.endpoints.web.exposure.include") })
        assertTrue(findings.any { it.contains("management.endpoint.health.show-details") })
        assertTrue(findings.any { it.contains("management.endpoint.health.show-components") })
    }

    @Test
    fun productionProfileRefusesMissingDatabaseCredentials() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(secureSettings().copy(
            datasourceUsername = "",
            datasourcePassword = null,
        ))

        assertTrue(findings.any { it.contains("spring.datasource.username and spring.datasource.password") })
    }

    @Test
    fun productionProfileRejectsUnsafeAuthAndNotificationConfig() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                jwtSecret = "short",
                notificationTokenEncryptionSecret = "sequo_notifications_dev_encryption_key_2026_change_before_prod",
            )
        )

        assertTrue(findings.any { it.contains("sequo.auth.jwt.secret") })
        assertTrue(findings.any { it.contains("sequo.notifications.token-encryption-secret") })
    }

    @Test
    fun productionProfileAllowsPlaceholderIntegrationProviderValues() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                googleClientId = "google_dev_client_id",
                facebookAppId = "facebook_dev_app_id",
                appleClientId = "apple_dev_client_id",
                yasTogoApiKey = "placeholder",
                yasTogoWebhookSecret = "yas_togo_dev_webhook_secret_2026_change_before_prod",
                moovAfricaApiKey = "moov_africa_dev_api_key_2026_change_before_prod",
                moovAfricaWebhookSecret = "moov_africa_dev_webhook_secret_2026_change_before_prod",
            )
        )

        assertTrue(findings.none { it.contains("sequo.auth.google.client-id") })
        assertTrue(findings.none { it.contains("sequo.auth.facebook.app-id") })
        assertTrue(findings.none { it.contains("sequo.auth.apple.client-id") })
        assertTrue(findings.none { it.contains("sequo.wallets.yas-togo.api-key") })
        assertTrue(findings.none { it.contains("sequo.wallets.yas-togo.webhook-secret") })
        assertTrue(findings.none { it.contains("sequo.wallets.moov-africa.api-key") })
        assertTrue(findings.none { it.contains("sequo.wallets.moov-africa.webhook-secret") })
        assertTrue(findings.isEmpty())
    }

    @Test
    fun productionProfileRejectsUnsafeDatabaseConfig() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("production"),
                datasourceUrl = "jdbc:h2:mem:sequodb",
                hibernateDdlAuto = "update",
                h2ConsoleEnabled = true,
            )
        )

        assertTrue(findings.any { it.contains("spring.datasource.url") })
        assertTrue(findings.any { it.contains("spring.jpa.hibernate.ddl-auto") })
        assertTrue(findings.any { it.contains("spring.h2.console.enabled") })
    }

    @Test
    fun productionProfileRejectsMissingWildcardOrNonHttpsCorsOrigins() {
        val missingFindings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                corsAllowedOrigins = emptyList(),
            )
        )
        val wildcardFindings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                corsAllowedOrigins = listOf("https://app.sequo.example", "*"),
            )
        )
        val insecureFindings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                corsAllowedOrigins = listOf("http://app.sequo.example"),
            )
        )

        assertTrue(missingFindings.any { it.contains("sequo.security.cors.allowed-origins") })
        assertTrue(wildcardFindings.any { it.contains("wildcard origins") })
        assertTrue(insecureFindings.any { it.contains("HTTPS origins") })
    }

    @Test
    fun productionProfileRejectsTrackedPlaceholderValues() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                googleClientId = "1234567890-sequo.apps.googleusercontent.com",
                facebookAppId = "123456789012345",
                corsAllowedOrigins = listOf("https://app.sequo.example"),
                datasourceUrl = "jdbc:postgresql://localhost:5432/sequo",
                datasourcePassword = "sequo_dev_password",
            )
        )

        assertTrue(findings.any { it.contains("sequo.security.cors.allowed-origins") })
        assertTrue(findings.any { it.contains("spring.datasource.url") })
        assertTrue(findings.any { it.contains("spring.datasource.password") })
    }

    @Test
    fun productionProfileAcceptsExplicitHttpsNonPlaceholderCorsOrigins() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(
                activeProfiles = setOf("prod"),
                corsAllowedOrigins = listOf(
                    "https://app.sequo.tg",
                    "https://admin.sequo.tg",
                ),
            )
        )

        assertTrue(findings.isEmpty())
    }

    @Test
    fun productionProfileAcceptsSecureConfig() {
        val findings = StartupSecurityChecks.unsafeProductionFindings(
            secureSettings(activeProfiles = setOf("prod"))
        )

        assertFalse(findings.isNotEmpty())
    }

    @Test
    fun strictProfilesRejectMissingShortDevelopmentAndPlaceholderAdminCodeKeys() {
        val badKeys = listOf(null, "", "short", "sequo_admin_auth_code_secret_2026_change_before_prod",
            "replace_with_a_distinct_admin_encryption_secret", "sequo_auth_dev_secret_key_2026_v1")
        for (profile in listOf("prod", "production", "docker", "stage", "staging")) {
            for (key in badKeys) {
                val findings = StartupSecurityChecks.unsafeProductionFindings(secureSettings(
                    activeProfiles = setOf(profile), adminCodeEncryptionSecret = key,
                ))
                assertTrue(findings.any { it.startsWith("sequo.admin-auth.code-encryption-secret") }, "$profile must refuse an unsafe admin-code key")
                if (!key.isNullOrBlank()) assertTrue(findings.none { it.contains(key) }, "Diagnostics must not reveal key material")
            }
        }
    }

    @Test
    fun adminCodeKeyMustBeDistinctFromJwtAndNotificationKeys() {
        val safe = secureSettings()
        for (key in listOf(safe.jwtSecret, safe.notificationTokenEncryptionSecret)) {
            val findings = StartupSecurityChecks.unsafeProductionFindings(safe.copy(adminCodeEncryptionSecret = key))
            assertTrue(findings.any { it.contains("must be distinct") })
            assertTrue(findings.none { it.contains(requireNotNull(key)) })
        }
        assertTrue(StartupSecurityChecks.unsafeProductionFindings(safe).isEmpty())
    }

    @Test
    fun localAndExplicitDevelopmentAllowancePreserveExistingAdminCodeFallbackBehavior() {
        assertTrue(StartupSecurityChecks.unsafeProductionFindings(secureSettings(
            activeProfiles = setOf("local"), adminCodeEncryptionSecret = null,
        )).isEmpty())
        assertTrue(StartupSecurityChecks.unsafeProductionFindings(secureSettings(
            activeProfiles = setOf("docker"), allowDevDefaults = true,
            adminCodeEncryptionSecret = "sequo_admin_auth_code_secret_2026_change_before_prod",
        )).isEmpty())
    }

    private fun secureSettings(
        activeProfiles: Set<String> = setOf("prod"),
        allowDevDefaults: Boolean = false,
        jwtSecret: String? = "realistic_prod_jwt_secret_2026_value_64_chars_minimum",
        notificationTokenEncryptionSecret: String? = "realistic_notification_secret_2026_value_64_chars_minimum",
        adminCodeEncryptionSecret: String? = "realistic_admin_code_secret_2026_distinct_value_64_chars_minimum",
        googleClientId: String? = "7643198250-prod.apps.googleusercontent.com",
        facebookAppId: String? = "581049273650184",
        appleClientId: String? = "com.sequo.service.signin.production",
        yasTogoApiKey: String? = "realistic_yas_togo_api_key_2026_value_64_chars_minimum",
        yasTogoWebhookSecret: String? = "realistic_yas_togo_webhook_secret_2026_value_64_chars_minimum",
        moovAfricaApiKey: String? = "realistic_moov_africa_api_key_2026_value_64_chars_minimum",
        moovAfricaWebhookSecret: String? = "realistic_moov_africa_webhook_secret_2026_value_64_chars_minimum",
        corsAllowedOrigins: List<String> = listOf("https://app.sequo.tg"),
        datasourceUrl: String? = "jdbc:postgresql://postgres:5432/sequo",
        datasourceUsername: String? = "sequo_app",
        datasourcePassword: String? = "realistic_database_password_2026_value_64_chars_minimum",
        hibernateDdlAuto: String? = "validate",
        h2ConsoleEnabled: Boolean = false,
    ): StartupSecuritySettings =
        StartupSecuritySettings(
            activeProfiles = activeProfiles,
            allowDevDefaults = allowDevDefaults,
            jwtSecret = jwtSecret,
            notificationTokenEncryptionSecret = notificationTokenEncryptionSecret,
            adminCodeEncryptionSecret = adminCodeEncryptionSecret,
            corsAllowedOrigins = corsAllowedOrigins,
            datasourceUrl = datasourceUrl,
            datasourceUsername = datasourceUsername,
            datasourcePassword = datasourcePassword,
            hibernateDdlAuto = hibernateDdlAuto,
            h2ConsoleEnabled = h2ConsoleEnabled,
        )
}
