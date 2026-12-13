package dev.orestegabo.sequo_api.config

import com.google.api.client.http.HttpTransport
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Supplies explicit deadlines to the existing Google verification and credential SDKs. */
internal class BoundedGoogleTransport(
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val deadline: Duration = Duration.ofSeconds(5),
) : HttpTransport() {
    override fun buildRequest(method: String, url: String): LowLevelHttpRequest = object : LowLevelHttpRequest() {
        private val request = HttpRequest.newBuilder(URI.create(url)).timeout(deadline)

        override fun addHeader(name: String, value: String) {
            // The JDK client supplies the framing headers from the buffered request content.
            if (!name.equals("Content-Length", ignoreCase = true)) request.header(name, value)
        }

        override fun execute(): LowLevelHttpResponse {
            contentType?.let { request.setHeader("Content-Type", it) }
            contentEncoding?.let { request.setHeader("Content-Encoding", it) }
            val publisher = streamingContent?.let { content ->
                val bytes = ByteArrayOutputStream()
                content.writeTo(bytes)
                HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())
            } ?: HttpRequest.BodyPublishers.noBody()
            request.method(method, publisher)
            val response = try {
                client.sendWithinDeadline(request.build(), deadline)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Google HTTP exchange was interrupted.")
            }
            return GoogleSdkResponse(response)
        }
    }
}

private class GoogleSdkResponse(private val response: HttpResponse<ByteArray>) : LowLevelHttpResponse() {
    private val headers = response.headers().map().flatMap { (name, values) -> values.map { name to it } }

    override fun getContent() = response.body().inputStream()
    override fun getContentEncoding(): String? = response.headers().firstValue("Content-Encoding").orElse(null)
    override fun getContentLength(): Long = response.body().size.toLong()
    override fun getContentType(): String? = response.headers().firstValue("Content-Type").orElse(null)
    override fun getStatusLine(): String? = null
    override fun getStatusCode(): Int = response.statusCode()
    override fun getReasonPhrase(): String? = null
    override fun getHeaderCount(): Int = headers.size
    override fun getHeaderName(index: Int): String = headers[index].first
    override fun getHeaderValue(index: Int): String = headers[index].second
}
