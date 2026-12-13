package dev.orestegabo.sequo_api.config

import com.google.api.client.http.ByteArrayContent
import com.google.api.client.http.GenericUrl
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OutboundHttpTest {
    @Test
    fun deadlineIncludesAResponseBodyThatStallsAfterHeaders() {
        val chunkSent = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = localServer()
        server.createContext("/stall") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { body ->
                body.write(byteArrayOf(1))
                body.flush()
                chunkSent.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val request = HttpRequest.newBuilder(server.uri("/stall")).timeout(Duration.ofSeconds(4)).GET().build()
            assertFailsWith<HttpTimeoutException> { http().sendWithinDeadline(request, Duration.ofSeconds(1)) }
            assertEquals(0L, chunkSent.count)
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun rejectsOversizeChunkedBodiesAndPreservesOrdinarySdkRequests() {
        val server = localServer()
        server.createContext("/fixture") { exchange ->
            val incoming = exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("X-SDK-Method", exchange.requestMethod)
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(if (incoming.isEmpty()) ByteArray(12) else incoming) }
        }
        server.start()
        try {
            val uri = server.uri("/fixture")
            val client = http()
            val deadline = Duration.ofSeconds(2)
            val request = HttpRequest.newBuilder(uri).timeout(deadline).GET().build()
            assertFailsWith<IOException> { client.sendWithinDeadline(request, deadline, maxResponseBytes = 8) }

            val transport = BoundedGoogleTransport(client, deadline)
            val sdkRequest = transport.createRequestFactory().buildPostRequest(
                GenericUrl(uri), ByteArrayContent.fromString("application/json", "{}"),
            )
            val response = sdkRequest.execute()
            try {
                assertEquals(200, response.statusCode)
                assertEquals("POST", response.headers.getFirstHeaderStringValue("X-SDK-Method"))
                assertEquals("{}", response.parseAsString())
            } finally {
                response.disconnect()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun localServer(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    private fun HttpServer.uri(path: String): URI = URI.create("http://127.0.0.1:${address.port}$path")

    private fun http(): HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
}
