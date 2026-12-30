package dev.orestegabo.sequo_api.config

import dev.orestegabo.sequo_api.api.ApiInputPolicy.MAX_WEBHOOK_BODY_BYTES
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.web.filter.OncePerRequestFilter

internal const val MAX_JSON_BODY_BYTES = 256 * 1024

class ApiContentTypeFilter : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (!request.isApiRequest() || request.method !in BODY_METHODS || request.contentLengthLong == 0L || isMultipartUpload(request)) {
            filterChain.doFilter(request, response)
            return
        }
        if (!isJson(request.contentType)) {
            if (request.contentLengthLong < 0 && request.inputStream.read() == -1) {
                filterChain.doFilter(request, response)
                return
            }
            ApiBoundaryErrors.respond(
                response, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                message = "Request bodies must use application/json.",
            )
            return
        }
        val path = request.requestURI.removePrefix(request.contextPath)
        val limit = if (path.startsWith("/api/payments/webhooks/") || path == "/api/payments/kkiapay/webhook") {
            MAX_WEBHOOK_BODY_BYTES
        } else MAX_JSON_BODY_BYTES
        if (request.contentLengthLong > limit) {
            rejectOversize(response)
            return
        }
        // Servlet requests can arrive without a Content-Length (for example via HTTP/2 or chunked transfer).
        val body = request.inputStream.readNBytes(limit + 1)
        if (body.size > limit) {
            rejectOversize(response)
            return
        }
        filterChain.doFilter(BoundedJsonRequest(request, body), response)
    }

    private fun isMultipartUpload(request: HttpServletRequest): Boolean =
        request.method == HttpMethod.POST.name() &&
            MULTIPART_UPLOAD_PATHS.any { it.matches(request.requestURI.removePrefix(request.contextPath)) } &&
            request.contentType?.substringBefore(';')?.trim()?.equals("multipart/form-data", ignoreCase = true) == true

    private fun isJson(contentType: String?): Boolean {
        if (contentType == null) return false
        return runCatching {
            val mediaType = MediaType.parseMediaType(contentType)
            mediaType.type.equals("application", ignoreCase = true) && !mediaType.isWildcardSubtype &&
                (mediaType.subtype.equals("json", ignoreCase = true) || mediaType.subtype.endsWith("+json", ignoreCase = true)) &&
                (mediaType.charset == null || mediaType.charset == Charsets.UTF_8)
        }.getOrDefault(false)
    }

    private fun rejectOversize(response: HttpServletResponse) = ApiBoundaryErrors.respond(
        response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
        code = "request_too_large", message = "The request body exceeds the size limit.",
    )

    private companion object {
        val MULTIPART_UPLOAD_PATHS = listOf(
            Regex("/api/merchant/catalog/products/[^/]+/(?:gallery/)?photos/camera"),
            Regex("/api/admin/web/catalog/packaged-items/[^/]+/images"),
            Regex("/api/admin/web/catalog/products/[^/]+/media/photos/(camera|generic)"),
            Regex("/api/merchant/storefront/profile/images/(logo|cover)"),
            Regex("/api/partner-applications/rider/me/review-requests/[^/]+/respond"),
            Regex("/api/partner-applications/(?:vendor/me|[a-f0-9-]{36})/documents/[^/]+"),
            Regex("/api/rider/missions/[^/]+/problem"),
        )
        val BODY_METHODS = setOf(
            HttpMethod.POST.name(),
            HttpMethod.PUT.name(),
            HttpMethod.PATCH.name(),
            HttpMethod.DELETE.name(),
        )
    }
}

private class BoundedJsonRequest(request: HttpServletRequest, body: ByteArray) : HttpServletRequestWrapper(request) {
    private val source = ByteArrayInputStream(body)
    private val stream = object : ServletInputStream() {
        override fun read(): Int = source.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length)
        override fun isFinished(): Boolean = source.available() == 0
        override fun isReady(): Boolean = true
        override fun setReadListener(listener: ReadListener) {
            throw IllegalStateException("This API uses synchronous request body reads.")
        }
    }

    override fun getInputStream(): ServletInputStream = stream

    override fun getReader() = stream.bufferedReader(characterEncoding?.let(Charset::forName) ?: Charsets.UTF_8)
}
