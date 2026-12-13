package dev.orestegabo.sequo_api.config

import org.springframework.beans.factory.BeanCreationException
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.WebApplicationType
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProductionStartupGuardrailsIntegrationTest {
    @Test
    fun productionProfileFailsApplicationStartupWithDevelopmentDefaults() {
        val failure = assertFailsWith<BeanCreationException> {
            startGuardrailContext(
                "spring.profiles.active=prod",
                "sequo.auth.jwt.secret=sequo_auth_dev_secret_key_2026_v1",
                "sequo.notifications.token-encryption-secret=sequo_notifications_dev_encryption_key_2026_change_before_prod",
                "sequo.auth.google.client-id=google_dev_client_id",
                "sequo.auth.facebook.app-id=facebook_dev_app_id",
                "sequo.auth.apple.client-id=apple_dev_client_id",
                "sequo.wallets.yas-togo.api-key=yas_togo_dev_api_key_2026_change_before_prod",
                "sequo.wallets.yas-togo.webhook-secret=yas_togo_dev_webhook_secret_2026_change_before_prod",
                "sequo.wallets.moov-africa.api-key=moov_africa_dev_api_key_2026_change_before_prod",
                "sequo.wallets.moov-africa.webhook-secret=moov_africa_dev_webhook_secret_2026_change_before_prod",
                "sequo.security.cors.allowed-origins=*",
                "spring.datasource.url=jdbc:h2:mem:sequodb",
                "spring.datasource.username=sa",
                "spring.datasource.password=sequo_dev_password",
                "spring.jpa.hibernate.ddl-auto=update",
                "spring.h2.console.enabled=true",
            )
        }

        val message = failure.fullMessage()
        assertTrue(message.contains("Unsafe production configuration"))
        assertTrue(message.contains("sequo.auth.jwt.secret"))
        assertTrue(message.contains("sequo.security.cors.allowed-origins"))
        assertTrue(message.contains("spring.datasource.url"))
    }

    @Test
    fun productionProfileRejectsExplicitDevelopmentDefaultAllowance() {
        val failure = assertFailsWith<BeanCreationException> {
            startGuardrailContext(
                "spring.profiles.active=prod",
                "sequo.security.allow-dev-defaults=true",
            ).close()
        }
        assertTrue(failure.fullMessage().contains("sequo.security.allow-dev-defaults"))
    }

    @Test
    fun productionProfileRejectsDevelopmentDefaultAllowanceFromEnvironmentStyleProperty() {
        val failure = assertFailsWith<BeanCreationException> {
            startGuardrailContext(
                "spring.profiles.active=prod",
                "SEQUO_ALLOW_DEV_DEFAULTS=true",
            ).close()
        }
        assertTrue(failure.fullMessage().contains("sequo.security.allow-dev-defaults"))
    }

    @Test
    fun deployedProfileRejectsOverridesThatExposeWebDiagnostics() {
        val failure = assertFailsWith<BeanCreationException> {
            startGuardrailContext(
                "spring.profiles.active=prod",
                "sequo.auth.jwt.secret=realistic_prod_jwt_secret_2026_value_64_chars_minimum",
                "sequo.notifications.token-encryption-secret=realistic_notification_secret_2026_value_64_chars_minimum",
                "sequo.admin-auth.code-encryption-secret=realistic_admin_code_secret_2026_distinct_value_64_chars_minimum",
                "sequo.security.cors.allowed-origins=https://admin.sequo.tg",
                "spring.datasource.url=jdbc:postgresql://postgres:5432/sequo",
                "spring.datasource.username=sequo_app",
                "spring.datasource.password=distinct_database_material_2026",
                "spring.web.error.include-stacktrace=on_param",
                "management.endpoints.web.exposure.include[0]=env",
                "management.endpoint.health.show-details=always",
            ).close()
        }
        val message = failure.fullMessage()
        assertTrue(message.contains("spring.web.error"))
        assertTrue(message.contains("management.endpoints.web.exposure.include"))
        assertTrue(message.contains("management.endpoint.health.show-details"))
    }

    @Test
    fun dockerProfileCanUseExplicitDevelopmentDefaultsForLocalComposeAndCi() {
        startGuardrailContext(
            "spring.profiles.active=docker",
            "sequo.security.allow-dev-defaults=true",
            "sequo.auth.jwt.secret=sequo_compose_dev_secret_key_2026_change_before_prod",
            "sequo.notifications.token-encryption-secret=sequo_compose_notification_token_secret_2026_change_before_prod",
            "sequo.auth.google.client-id=google_docker_dev_client_id",
            "sequo.auth.facebook.app-id=facebook_docker_dev_app_id",
            "sequo.auth.apple.client-id=apple_docker_dev_client_id",
            "sequo.wallets.yas-togo.api-key=yas_togo_dev_api_key_2026_change_before_prod",
            "sequo.wallets.yas-togo.webhook-secret=yas_togo_dev_webhook_secret_2026_change_before_prod",
            "sequo.wallets.moov-africa.api-key=moov_africa_dev_api_key_2026_change_before_prod",
            "sequo.wallets.moov-africa.webhook-secret=moov_africa_dev_webhook_secret_2026_change_before_prod",
            "sequo.security.cors.allowed-origins=*",
            "spring.datasource.url=jdbc:postgresql://postgres:5432/sequo",
            "spring.datasource.username=sequo",
            "spring.datasource.password=sequo_dev_password",
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.h2.console.enabled=false",
        ).close()
    }

    @Test
    fun productionProfileStartsWithSecureSettings() {
        startGuardrailContext(
            "spring.profiles.active=prod",
            "sequo.auth.jwt.secret=realistic_prod_jwt_secret_2026_value_64_chars_minimum",
            "sequo.notifications.token-encryption-secret=realistic_notification_secret_2026_value_64_chars_minimum",
            "sequo.admin-auth.code-encryption-secret=realistic_admin_code_secret_2026_distinct_value_64_chars_minimum",
            "sequo.auth.google.client-id=7643198250-prod.apps.googleusercontent.com",
            "sequo.auth.facebook.app-id=581049273650184",
            "sequo.auth.apple.client-id=com.sequo.service.signin.production",
            "sequo.wallets.yas-togo.api-key=realistic_yas_togo_api_key_2026_value_64_chars_minimum",
            "sequo.wallets.yas-togo.webhook-secret=realistic_yas_togo_webhook_secret_2026_value_64_chars_minimum",
            "sequo.wallets.moov-africa.api-key=realistic_moov_africa_api_key_2026_value_64_chars_minimum",
            "sequo.wallets.moov-africa.webhook-secret=realistic_moov_africa_webhook_secret_2026_value_64_chars_minimum",
            "sequo.security.cors.allowed-origins=https://app.sequo.tg,https://admin.sequo.tg",
            "spring.datasource.url=jdbc:postgresql://postgres:5432/sequo",
            "spring.datasource.username=sequo_app",
            "spring.datasource.password=realistic_database_password_2026_value_64_chars_minimum",
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.h2.console.enabled=false",
        ).close()
    }

    @Test
    fun productionProfileCanStartWithPlaceholderIntegrationProviderValues() {
        startGuardrailContext(
            "spring.profiles.active=prod",
            "sequo.auth.jwt.secret=realistic_prod_jwt_secret_2026_value_64_chars_minimum",
            "sequo.notifications.token-encryption-secret=realistic_notification_secret_2026_value_64_chars_minimum",
            "sequo.admin-auth.code-encryption-secret=realistic_admin_code_secret_2026_distinct_value_64_chars_minimum",
            "sequo.auth.google.client-id=google_dev_client_id",
            "sequo.auth.facebook.app-id=facebook_dev_app_id",
            "sequo.auth.apple.client-id=apple_dev_client_id",
            "sequo.wallets.yas-togo.api-key=placeholder",
            "sequo.wallets.yas-togo.webhook-secret=yas_togo_dev_webhook_secret_2026_change_before_prod",
            "sequo.wallets.moov-africa.api-key=moov_africa_dev_api_key_2026_change_before_prod",
            "sequo.wallets.moov-africa.webhook-secret=moov_africa_dev_webhook_secret_2026_change_before_prod",
            "sequo.security.cors.allowed-origins=https://app.sequo.tg,https://admin.sequo.tg",
            "spring.datasource.url=jdbc:postgresql://postgres:5432/sequo",
            "spring.datasource.username=sequo_app",
            "spring.datasource.password=realistic_database_password_2026_value_64_chars_minimum",
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.h2.console.enabled=false",
        ).close()
    }

    @Test
    fun stagingRefusesUneditedEnvironmentTemplateSecrets() {
        val failure = kotlin.test.assertFails {
            startGuardrailContext(
                "spring.profiles.active=staging",
                "sequo.security.allow-dev-defaults=false",
                "sequo.auth.jwt.secret=replace_with_at_least_32_random_characters",
                "sequo.notifications.token-encryption-secret=replace_with_another_32_random_characters",
                "sequo.security.cors.allowed-origins=https://admin.fixture.invalid",
                "spring.datasource.url=jdbc:postgresql://postgres:5432/sequo_staging",
                "spring.datasource.username=sequo_staging",
                "spring.datasource.password=replace_with_a_unique_database_password",
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.h2.console.enabled=false",
            ).close()
        }
        assertTrue(failure.fullMessage().contains("tracked placeholder"))
    }

    @Test
    fun adminEncryptionConfigurationFailsClosedUntilDistinctExplicitKeyIsProvided() {
        val jwt = "realistic_prod_jwt_secret_2026_value_64_chars_minimum"
        val notifications = "realistic_notification_secret_2026_value_64_chars_minimum"
        val secure = arrayOf(
            "spring.profiles.active=prod", "sequo.security.allow-dev-defaults=false",
            "sequo.auth.jwt.secret=$jwt", "sequo.notifications.token-encryption-secret=$notifications",
            "sequo.security.cors.allowed-origins=https://admin.sequo.tg",
            "spring.datasource.url=jdbc:postgresql://postgres:5432/sequo",
            "spring.datasource.username=sequo_app", "spring.datasource.password=distinct_database_material_2026_not_shared",
            "spring.jpa.hibernate.ddl-auto=validate", "spring.h2.console.enabled=false",
        )
        for (key in listOf("", "short", "sequo_admin_auth_code_secret_2026_change_before_prod", jwt, notifications,
                "replace_with_a_distinct_admin_encryption_secret")) {
            val failure = assertFailsWith<BeanCreationException> {
                startGuardrailContext(*secure, "sequo.admin-auth.code-encryption-secret=$key")
            }
            assertTrue(failure.fullMessage().contains("sequo.admin-auth.code-encryption-secret"))
            if (key.isNotBlank()) assertTrue(!failure.fullMessage().contains(key), "Guard diagnostics must not disclose configured keys")
        }
        // Verify the deployment environment slot reaches the same existing property/key consumer.
        startGuardrailContext(*secure,
            "ADMIN_CODE_ENCRYPTION_SECRET=realistic_admin_code_secret_2026_distinct_value_64_chars_minimum",
        ).close()
    }

    private fun startGuardrailContext(vararg properties: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(GuardrailContext::class.java)
            .web(WebApplicationType.NONE)
            .run(*properties.map { "--$it" }.toTypedArray())

    private fun Throwable.fullMessage(): String =
        generateSequence(this) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")

    @Configuration(proxyBeanMethods = false)
    @Import(ProductionStartupGuardrails::class)
    private class GuardrailContext
}
