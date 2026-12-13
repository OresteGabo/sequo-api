package dev.orestegabo.sequo_api.domain.operations

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

@SpringBootTest
class OperationalSchedulersTest @Autowired constructor(
    private val context: ApplicationContext,
) {
    @Test
    fun `operational schedulers are disabled by default`() {
        assertFalse(context.containsBean("notificationOutboxScheduler"))
        assertFalse(context.containsBean("notificationProviderDeliveryScheduler"))
        assertFalse(context.containsBean("deviceTokenPruningScheduler"))
        assertFalse(context.containsBean("relayDelayedParcelScheduler"))
        assertFalse(context.containsBean("deliveryMissionExpiryScheduler"))
        assertFalse(context.containsBean("deliveryReadinessDispatchScheduler"))
        assertFalse(context.containsBean("automaticDeliveryDispatchScheduler"))
        assertFalse(context.containsBean("merchantFulfillmentSlaWarningScheduler"))
        assertFalse(context.containsBean("settlementEligibilityScheduler"))
        kotlin.runCatching { context.getBean(NotificationOutboxScheduler::class.java) }
            .onSuccess { error("Notification scheduler should be disabled by default.") }
            .onFailure { assertTrue(it is NoSuchBeanDefinitionException) }
        kotlin.runCatching { context.getBean(NotificationProviderDeliveryScheduler::class.java) }
            .onSuccess { error("Notification provider delivery scheduler should be disabled by default.") }
            .onFailure { assertTrue(it is NoSuchBeanDefinitionException) }
        kotlin.runCatching { context.getBean(DeviceTokenPruningScheduler::class.java) }
            .onSuccess { error("Device token pruning scheduler should be disabled by default.") }
            .onFailure { assertTrue(it is NoSuchBeanDefinitionException) }
        kotlin.runCatching { context.getBean(DeliveryMissionExpiryScheduler::class.java) }
            .onSuccess { error("Delivery mission expiry scheduler should be disabled by default.") }
            .onFailure { assertTrue(it is NoSuchBeanDefinitionException) }
        kotlin.runCatching { context.getBean(DeliveryReadinessDispatchScheduler::class.java) }
            .onSuccess { error("Delivery readiness dispatch scheduler should be disabled by default.") }
            .onFailure { assertTrue(it is NoSuchBeanDefinitionException) }
        kotlin.runCatching { context.getBean(MerchantFulfillmentSlaWarningScheduler::class.java) }
            .onSuccess { error("Merchant fulfillment SLA warning scheduler should be disabled by default.") }
            .onFailure { assertTrue(it is NoSuchBeanDefinitionException) }
    }

    @Test
    fun `production enables automatic delivery dispatch by default without enabling it in imported profiles`() {
        assertTrue(dispatchEnabled("prod"))
        assertFalse(dispatchEnabled("staging"))
        assertFalse(dispatchEnabled("demo"))
        assertFalse(dispatchEnabled("prod", "test"))
    }

    @Test
    fun `automatic delivery dispatch respects the environment override`() {
        assertFalse(dispatchEnabled("prod", overrideEnabled = false))
        assertTrue(dispatchEnabled("staging", overrideEnabled = true))
    }

    @Test
    fun `failed jobs delay subsequent runs with a cap and recover their normal schedule`() {
        var now = Instant.parse("2026-09-10T12:00:00Z")
        val job = ScheduledJob("fixture") { now }
        val delays = listOf(60L, 120L, 240L, 480L, 900L, 900L)
        var attempts = 0

        for ((index, delay) in delays.withIndex()) {
            job.run {
                attempts++
                error("temporary database failure")
            }
            now = now.plusSeconds(delay - 1)
            job.run { attempts++ }
            assertEquals(index + 1, attempts)
            now = now.plusSeconds(1)
        }
        assertEquals(delays.size, attempts)
        job.run { attempts++ }
        job.run { attempts++ }
        assertEquals(delays.size + 2, attempts)
    }

    private fun dispatchEnabled(vararg profiles: String, overrideEnabled: Boolean? = null): Boolean {
        val environment = StandardEnvironment()
        environment.propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
        environment.propertySources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)
        environment.setActiveProfiles(*profiles)
        if (overrideEnabled != null) {
            environment.propertySources.addFirst(
                MapPropertySource(
                    "dispatch-override",
                    mapOf("SEQUO_DELIVERY_AUTOMATIC_DISPATCH_ENABLED" to overrideEnabled.toString()),
                ),
            )
        }
        ConfigDataEnvironmentPostProcessor.applyTo(environment)
        return environment.getProperty("sequo.delivery.automatic-dispatch.enabled", Boolean::class.java, false)
    }
}
