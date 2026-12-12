package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import com.google.auth.oauth2.GoogleCredentials
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

@Component
class MerchantFcmHttpV1Sender(
    private val protector: FcmTokenProtector,
    private val deviceTokens: DeviceTokenService,
    @Value("\${sequo.notifications.fcm.enabled:false}") private val enabled: Boolean,
    @Value("\${sequo.notifications.fcm.project-id:}") private val projectId: String,
) : FcmNotificationSender {
    private val json = ObjectMapper()
    private val credentials by lazy {
        GoogleCredentials.getApplicationDefault().createScoped(listOf(FirebaseMessagingScope))
    }
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    override fun send(command: NotificationProviderSendCommand): NotificationProviderSendResult {
        val target = command.installation
        if (!enabled || !ProjectId.matches(projectId) || target == null || command.notificationId == null) {
            return retry("fcm_provider_not_configured", "Firebase delivery is not configured for this application.")
        }
        val now = Instant.now()
        if (command.expiresAt?.isAfter(now) == false) {
            return NotificationProviderSendResult.FinalFailure("merchant_notice_expired", "The merchant response window has ended.")
        }
        return try {
            val endpoint = URI.create("https://fcm.googleapis.com/v1/projects/$projectId/messages:send")
            val body = merchantFcmPayload(command, target.platform, protector.reveal(target.fcmTokenCiphertext), now)
            val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
            credentials.getRequestMetadata(endpoint).forEach { (name, values) -> values.forEach { request.header(name, it) } }
            val response = client.send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString())
            providerResult(response, target, now)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            retry("fcm_transport_unavailable", "Firebase delivery was interrupted.")
        } catch (_: IOException) {
            retry("fcm_transport_unavailable", "Firebase delivery is temporarily unavailable.")
        } catch (_: Exception) {
            retry("fcm_delivery_unavailable", "Firebase delivery could not be completed.")
        }
    }

    private fun providerResult(response: HttpResponse<String>, target: DeviceFcmToken, now: Instant): NotificationProviderSendResult {
        val data = runCatching { json.readTree(response.body()) }.getOrNull()
        val status = response.statusCode()
        if (status in 200..299) {
            val reference = data?.path("name")?.textValue()?.takeIf {
                it.startsWith("projects/$projectId/messages/") && it.length <= 255 && !it.any(Char::isISOControl)
            }
            return reference?.let { NotificationProviderSendResult.Sent(it) }
                ?: retry("fcm_invalid_receipt", "Firebase did not return a delivery reference.")
        }
        val errors = data?.path("error")?.path("details")?.mapNotNull { it.path("errorCode").textValue() }.orEmpty()
        if ("UNREGISTERED" in errors) {
            deviceTokens.markStaleByTokenHash(target.fcmTokenHash, now)
            return NotificationProviderSendResult.FinalFailure("fcm_unregistered", "The app installation is no longer registered.")
        }
        if (status == 429 || status == 401 || status == 403 || status in 500..599) {
            val seconds = response.headers().firstValue("Retry-After").orElse("").trim().toLongOrNull()?.coerceIn(1, 3600)
            return retry("fcm_provider_unavailable", "Firebase could not deliver the update.", seconds?.let(Duration::ofSeconds))
        }
        return NotificationProviderSendResult.FinalFailure("fcm_request_rejected", "Firebase rejected the delivery request.")
    }

    private fun retry(code: String, message: String, after: Duration? = null) = NotificationProviderSendResult.RetryableFailure(
        code, message, after ?: Duration.ofMinutes(5),
    )

    private companion object {
        val ProjectId = Regex("[a-z][a-z0-9-]{5,29}")
        const val FirebaseMessagingScope = "https://www.googleapis.com/auth/firebase.messaging"
    }
}

internal fun merchantFcmPayload(
    command: NotificationProviderSendCommand,
    platform: NotificationPlatform,
    fcmToken: String,
    now: Instant,
): Map<String, Any> {
    val notificationId = requireNotNull(command.notificationId)
    val message = buildMap<String, Any> {
        put("token", fcmToken)
        put("data", mapOf("appFamily" to NotificationAppFamily.SEQUO_MERCHANT.name, "notificationId" to notificationId))
        when (platform) {
            // Android posts its own generic/private text and deduplicates before displaying.
            NotificationPlatform.ANDROID -> put("android", buildMap {
                put("priority", "HIGH")
                command.expiresAt?.let { put("ttl", "${Duration.between(now, it).seconds.coerceAtLeast(0)}s") }
            })
            NotificationPlatform.IOS -> put("apns", mapOf<String, Any>(
                "headers" to buildMap<String, String> {
                    put("apns-push-type", "alert")
                    put("apns-priority", "10")
                    put("apns-collapse-id", notificationId)
                    command.expiresAt?.let { put("apns-expiration", it.epochSecond.toString()) }
                },
                "payload" to mapOf("aps" to mapOf<String, Any>(
                    "alert" to mapOf("title" to "Sequo Vendor", "body" to merchantPushBody(command.installation?.locale)),
                    "sound" to "default",
                )),
            ))
            NotificationPlatform.WEB -> error("Merchant push does not support web installations.")
        }
    }
    return mapOf("message" to message)
}

internal fun merchantPushBody(locale: String?): String =
    if (locale?.substringBefore('-')?.substringBefore('_').equals("en", ignoreCase = true)) {
        "An update is available in your merchant workspace."
    } else "Une mise à jour est disponible dans votre espace vendeur."
