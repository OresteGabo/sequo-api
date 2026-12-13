package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.config.outboundFailureOutcome
import dev.orestegabo.sequo_api.config.reportOutboundFailure
import dev.orestegabo.sequo_api.config.sendWithinDeadline
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

fun interface AdminEmailTransport {
    fun send(apiKey: String, payload: String, idempotencyKey: String): Boolean
}

internal class AdminEmailTransportUncertainException : RuntimeException("Email delivery could not be confirmed.")

@Component
class ResendAdminEmailTransport internal constructor(
    private val client: HttpClient,
    private val endpoint: URI,
) : AdminEmailTransport {
    private val json = ObjectMapper()

    @org.springframework.beans.factory.annotation.Autowired
    constructor() : this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build(),
        URI.create("https://api.resend.com/emails"),
    )

    override fun send(apiKey: String, payload: String, idempotencyKey: String): Boolean {
        val deadline = Duration.ofSeconds(10)
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(deadline)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", idempotencyKey)
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()
        return try {
            val response = client.sendWithinDeadline(request, deadline)
            val status = response.statusCode()
            if (status !in 200..299) {
                reportOutboundFailure("resend", "send_email", "http_error", status)
                if (status in 400..499 && status != 408 && status != 409) return false
                throw AdminEmailTransportUncertainException()
            }
            val acknowledged = json.readTree(response.body())?.path("id")?.textValue()?.isNotBlank() == true
            if (!acknowledged) {
                reportOutboundFailure("resend", "send_email", "invalid_response", status)
                throw AdminEmailTransportUncertainException()
            }
            true
        } catch (failure: AdminEmailTransportUncertainException) {
            throw failure
        } catch (failure: Exception) {
            reportOutboundFailure("resend", "send_email", failure.outboundFailureOutcome(), failure = failure)
            if (failure is InterruptedException) throw failure
            throw AdminEmailTransportUncertainException()
        }
    }
}
