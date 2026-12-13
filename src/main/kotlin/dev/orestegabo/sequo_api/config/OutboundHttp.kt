package dev.orestegabo.sequo_api.config

import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.slf4j.LoggerFactory

/** Wait for the complete, size-limited response, even when headers arrived before the deadline. */
internal fun HttpClient.sendWithinDeadline(
    request: HttpRequest,
    deadline: Duration,
    maxResponseBytes: Long = 256 * 1024L,
): HttpResponse<ByteArray> {
    require(!deadline.isZero && !deadline.isNegative && maxResponseBytes > 0)
    val exchange = sendAsync(request) { CappedResponseBody(maxResponseBytes) }
    return try {
        exchange.get(deadline.toNanos(), TimeUnit.NANOSECONDS)
    } catch (_: TimeoutException) {
        exchange.cancel(true)
        throw HttpTimeoutException("Upstream HTTP response deadline exceeded.")
    } catch (failure: InterruptedException) {
        exchange.cancel(true)
        Thread.currentThread().interrupt()
        throw failure
    } catch (failure: ExecutionException) {
        throw (failure.cause as? IOException ?: IOException("Upstream HTTP exchange failed.", failure.cause))
    }
}

private class CappedResponseBody(private var remaining: Long) : HttpResponse.BodySubscriber<ByteArray> {
    private val delegate = HttpResponse.BodySubscribers.ofByteArray()
    private lateinit var subscription: Flow.Subscription
    private var done = false

    override fun getBody() = delegate.body

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        delegate.onSubscribe(subscription)
    }

    override fun onNext(items: List<ByteBuffer>) {
        if (done) return
        remaining -= items.sumOf { it.remaining().toLong() }
        if (remaining < 0) {
            done = true
            subscription.cancel()
            delegate.onError(IOException("Upstream HTTP response exceeded the size limit."))
        } else {
            delegate.onNext(items)
        }
    }

    override fun onError(error: Throwable) {
        if (done) return
        done = true
        delegate.onError(error)
    }

    override fun onComplete() {
        if (done) return
        done = true
        delegate.onComplete()
    }
}

private val outboundLogger = LoggerFactory.getLogger("dev.orestegabo.sequo_api.outbound")

internal fun Throwable.outboundFailureOutcome() = when (this) {
    is HttpTimeoutException -> "timeout"
    is InterruptedException -> "interrupted"
    is IOException -> "transport_error"
    else -> "invalid_response"
}

/** Use fixed operation/outcome names and vetted identifiers. Never attach upstream exceptions or responses. */
internal fun reportOutboundFailure(
    dependency: String,
    operation: String,
    outcome: String,
    status: Int? = null,
    failure: Throwable? = null,
    notificationId: String? = null,
) {
    outboundLogger.atWarn()
        .addKeyValue("dependency", dependency)
        .addKeyValue("operation", operation)
        .addKeyValue("outcome", outcome)
        .addKeyValue("status", status)
        .addKeyValue("errorType", failure?.javaClass?.simpleName)
        .addKeyValue("requestId", ApiRequestContext.currentId())
        .addKeyValue("notificationId", notificationId)
        .log("Outbound request failed")
}
