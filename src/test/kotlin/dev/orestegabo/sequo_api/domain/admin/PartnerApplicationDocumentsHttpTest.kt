package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "sequo.security.cors.allowed-origins=https://www.sequoservice.com",
    "spring.servlet.multipart.max-file-size=8MB",
    "spring.servlet.multipart.max-request-size=9MB",
])
class PartnerApplicationDocumentsHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
    private val auth: AuthService,
) {
    @LocalServerPort private var port = 0
    private val http = HttpClient.newHttpClient()
    private val mapper = ObjectMapper()

    @Test
    fun signedVendorKeepsEvidencePrivateAndServesANormalizedPreview() {
        val applicant = user(RoleCode.CUSTOMER)
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val ordinaryAdmin = user(RoleCode.ADMIN)
        val application = submitVendor(applicant)
        val id = application.required("applicationId").asText()
        val identity = slot(application, "IDENTITY_PHOTO")
        val revision = identity.required("revision").asText()
        assertEquals("MISSING", identity.required("state").asText())
        assertEquals(setOf("IDENTITY_PHOTO", "BUSINESS_REGISTRATION", "PICKUP_SITE_PROOF"), kinds(application))
        assertEquals("AWAITING_DOCUMENTS", queueEntry(id, "VENDOR", reviewer).required("stage").asText())

        val original = jpegWithComment("private fixture camera metadata")
        val uploaded = json(upload("$VendorPath/documents/IDENTITY_PHOTO", revision, original, actor = applicant), 200)
        val received = slot(uploaded, "IDENTITY_PHOTO")
        val currentRevision = received.required("revision").asText()
        assertEquals("RECEIVED", received.required("state").asText())
        assertNotEquals(revision, currentRevision)
        assertFalse(received.hasNonNull("attachment"))

        val retry = json(upload("$VendorPath/documents/IDENTITY_PHOTO", revision, original, actor = applicant), 200)
        assertEquals(currentRevision, slot(retry, "IDENTITY_PHOTO").required("revision").asText())
        val png = fixtureImage("png", width = 2_400, height = 1_600, color = Color.BLUE)
        val businessRevision = slot(uploaded, "BUSINESS_REGISTRATION").required("revision").asText()
        json(upload("$VendorPath/documents/BUSINESS_REGISTRATION", businessRevision, png, "image/png", applicant), 200)

        val applicationDetail = detail(id, reviewer)
        val attachment = slot(applicationDetail, "IDENTITY_PHOTO").required("attachment")
        assertPreview(id, attachment, reviewer, "identity-photo.jpg", expectedWidth = 24, expectedHeight = 16)
        val pngAttachment = slot(applicationDetail, "BUSINESS_REGISTRATION").required("attachment")
        assertPreview(id, pngAttachment, reviewer, "business-registration.jpg", expectedWidth = 2_048, expectedHeight = 1_365)

        val file = attachment.required("id").asText()
        assertTrue(send(request(attachmentPath(id, file))).statusCode() in setOf(401, 403))
        assertEquals(403, send(request(attachmentPath(id, file), ordinaryAdmin)).statusCode())
        assertEquals(403, send(request(attachmentPath(id, file), applicant)).statusCode())
        val otherId = submitVendor(user(RoleCode.CUSTOMER)).required("applicationId").asText()
        assertEquals(404, send(request(attachmentPath(otherId, file), reviewer)).statusCode())

        val approve = mapOf(
            "details" to applicationDetail.required("details"),
            "reason" to "Reviewed fixture documents",
            "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedApplicationUpdatedAt" to applicationDetail.required("updatedAt").asText(),
            "expectedUserUpdatedAt" to applicant.updatedAt.toString(),
        )
        assertEquals(409, postJson("$AdminPath/$id/approve", approve, reviewer).statusCode())
        assertEquals("PENDING", detail(id, reviewer).required("state").asText())

        val pickupRevision = slot(applicationDetail, "PICKUP_SITE_PROOF").required("revision").asText()
        json(upload("$VendorPath/documents/PICKUP_SITE_PROOF", pickupRevision, original, actor = applicant), 200)
        assertEquals("READY_FOR_REVIEW", queueEntry(id, "VENDOR", reviewer).required("stage").asText())
        val complete = detail(id, reviewer)
        val finalApproval = approve + mapOf(
            "expectedApplicationUpdatedAt" to complete.required("updatedAt").asText(),
            "idempotencyKey" to UUID.randomUUID().toString(),
        )
        assertEquals("APPROVE", json(postJson("$AdminPath/$id/approve", finalApproval, reviewer), 200).required("action").asText())
        assertEquals("APPROVED", detail(id, reviewer).required("state").asText())
    }

    @Test
    fun invalidVendorUploadsLeaveTheDocumentAndApplicationRevisionUnchanged() {
        val applicant = user(RoleCode.CUSTOMER)
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val application = submitVendor(applicant)
        val id = application.required("applicationId").asText()
        val before = detail(id, reviewer)
        val revision = slot(application, "IDENTITY_PHOTO").required("revision").asText()
        val path = "$VendorPath/documents/IDENTITY_PHOTO"
        val jpeg = syntheticRiderReviewJpeg()

        assertEquals(401, upload(path, revision, jpeg).statusCode())
        assertEquals(400, upload("$VendorPath/documents/OPERATOR_IDENTITY", revision, jpeg, actor = applicant).statusCode())
        assertEquals(400, upload(path, revision, jpeg, actor = applicant, attachmentCount = 2).statusCode())
        assertEquals(400, upload(path, revision, jpeg, actor = applicant, extraPartName = "unexpected").statusCode())
        assertEquals(400, upload(path, revision, "not an image".encodeToByteArray(), actor = applicant).statusCode())
        assertEquals(400, upload(path, revision, jpeg.copyOf(jpeg.size - 2), actor = applicant).statusCode())
        assertEquals(400, upload(path, revision, jpeg, "image/png", applicant).statusCode())
        assertEquals(400, upload(path, revision, fixtureImage("png"), actor = applicant).statusCode())
        assertEquals(415, upload(path, revision, jpeg, "application/pdf", applicant).statusCode())
        assertEquals(400, upload(path, revision, fixtureImage("jpeg", width = 8_193, height = 1), actor = applicant).statusCode())
        assertEquals(413, upload(path, revision, jpeg.copyOf(8 * 1024 * 1024 + 1), actor = applicant).statusCode())

        val after = detail(id, reviewer)
        assertEquals(before.required("updatedAt"), after.required("updatedAt"))
        assertEquals(slot(before, "IDENTITY_PHOTO"), slot(after, "IDENTITY_PHOTO"))
        assertEquals("MISSING", slot(after, "IDENTITY_PHOTO").required("state").asText())
    }

    @Test
    fun portalHubReplacesOnlyTheRequestedEvidenceAndRejectsStaleRevisions() {
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val ordinaryAdmin = user(RoleCode.ADMIN)
        val access = portalApplication("HUB")
        val other = portalApplication("VENDOR")
        val portal = "$PartnerPath/${access.id}/documents"
        val identityPath = "$portal/OPERATOR_IDENTITY"
        val preflight = send(request(identityPath)
            .header("Origin", "https://www.sequoservice.com")
            .header("Access-Control-Request-Method", "POST")
            .header("Access-Control-Request-Headers", "authorization,content-type")
            .method("OPTIONS", HttpRequest.BodyPublishers.noBody()))
        assertEquals(200, preflight.statusCode())
        assertEquals("https://www.sequoservice.com", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null))
        val allowedHeaders = preflight.headers().firstValue("Access-Control-Allow-Headers").orElse("")
            .split(',').map { it.trim().lowercase() }
        assertTrue(listOf("authorization", "content-type").all { it in allowedHeaders })
        assertEquals(404, send(request(portal)).statusCode())
        assertEquals(404, send(request(portal).header("Authorization", "Application ${other.key}")).statusCode())
        assertEquals(404, upload(identityPath, UUID.randomUUID().toString(), syntheticRiderReviewJpeg(), portalKey = other.key).statusCode())
        val initial = json(send(request(portal).header("Authorization", "Application ${access.key}")), 200)
        assertEquals("PENDING", initial.required("state").asText())
        assertEquals(setOf("OPERATOR_IDENTITY", "SITE_AUTHORIZATION", "RELAY_SITE_PHOTO"), kinds(initial))
        assertEquals("AWAITING_DOCUMENTS", queueEntry(access.id, "HUB", reviewer).required("stage").asText())
        val otherStatus = json(send(request("$PartnerPath/${other.id}/documents").header("Authorization", "Application ${other.key}")), 200)
        assertEquals(setOf("IDENTITY_PHOTO", "BUSINESS_REGISTRATION", "PICKUP_SITE_PROOF"), kinds(otherStatus))
        val identityRevision = slot(initial, "OPERATOR_IDENTITY").required("revision").asText()
        val firstPhoto = syntheticRiderReviewJpeg()
        assertEquals(400, upload(identityPath, identityRevision, firstPhoto, portalKey = access.key,
            extraPartName = "expectedDocumentRevision").statusCode())
        val identityUploaded = json(upload(identityPath, identityRevision, firstPhoto, portalKey = access.key), 200)
        val submittedIdentityRevision = slot(identityUploaded, "OPERATOR_IDENTITY").required("revision").asText()
        val siteRevision = slot(identityUploaded, "RELAY_SITE_PHOTO").required("revision").asText()
        json(upload("$portal/RELAY_SITE_PHOTO", siteRevision, firstPhoto, portalKey = access.key), 200)

        val before = detail(access.id, reviewer)
        val first = slot(before, "OPERATOR_IDENTITY").required("attachment")
        val oldFileId = first.required("id").asText()
        val sibling = slot(before, "RELAY_SITE_PHOTO")
        assertPreview(access.id, first, reviewer, "operator-identity.jpg", expectedWidth = 24, expectedHeight = 16)
        val replacementPath = "$AdminPath/${access.id}/documents/OPERATOR_IDENTITY/request-replacement"
        val message = "Show the entire identity document in a clear photo."
        val replacement = mapOf(
            "message" to message,
            "expectedApplicationUpdatedAt" to before.required("updatedAt").asText(),
            "idempotencyKey" to UUID.randomUUID().toString(),
        )
        assertEquals(403, postJson(replacementPath, replacement, ordinaryAdmin).statusCode())
        assertEquals(409, postJson(replacementPath, replacement + ("expectedApplicationUpdatedAt" to "2000-01-01T00:00:00Z"), reviewer).statusCode())
        val requested = json(postJson(replacementPath, replacement, reviewer), 200)
        val requestedSlot = slot(requested, "OPERATOR_IDENTITY")
        val requestedRevision = requestedSlot.required("revision").asText()
        assertEquals("REPLACEMENT_REQUESTED", requestedSlot.required("state").asText())
        assertNotEquals(submittedIdentityRevision, requestedRevision)
        assertNotEquals(before.required("updatedAt"), requested.required("updatedAt"))
        assertEquals(sibling, slot(requested, "RELAY_SITE_PHOTO"))
        assertEquals("AWAITING_INFORMATION", queueEntry(access.id, "HUB", reviewer).required("stage").asText())
        val replay = json(postJson(replacementPath, replacement, reviewer), 200)
        assertEquals(requested.required("updatedAt"), replay.required("updatedAt"))
        assertEquals(requestedRevision, slot(replay, "OPERATOR_IDENTITY").required("revision").asText())

        val forApplicant = json(send(request(portal).header("Authorization", "Application ${access.key}")), 200)
        val waiting = slot(forApplicant, "OPERATOR_IDENTITY")
        assertEquals(message, waiting.required("replacementReason").asText())
        assertFalse(waiting.hasNonNull("attachment"))
        assertEquals(409, upload(identityPath, identityRevision, firstPhoto, portalKey = access.key).statusCode())
        val correctedPhoto = fixtureImage("jpeg", width = 32, color = Color.BLUE)
        assertEquals(409, upload(identityPath, submittedIdentityRevision, correctedPhoto, portalKey = access.key).statusCode())
        val uploaded = json(upload(identityPath, requestedRevision, correctedPhoto, portalKey = access.key), 200)
        val corrected = slot(uploaded, "OPERATOR_IDENTITY")
        assertEquals("RECEIVED", corrected.required("state").asText())
        assertNotEquals(requestedRevision, corrected.required("revision").asText())
        assertFalse(corrected.hasNonNull("replacementReason"))

        val after = detail(access.id, reviewer)
        val current = slot(after, "OPERATOR_IDENTITY").required("attachment")
        assertNotEquals(oldFileId, current.required("id").asText())
        assertEquals(sibling, slot(after, "RELAY_SITE_PHOTO"))
        assertEquals("MISSING", slot(after, "SITE_AUTHORIZATION").required("state").asText())
        assertEquals("AWAITING_DOCUMENTS", queueEntry(access.id, "HUB", reviewer).required("stage").asText())
        assertEquals(404, send(request(attachmentPath(access.id, oldFileId), reviewer)).statusCode())
        assertPreview(access.id, current, reviewer, "operator-identity.jpg", expectedWidth = 32, expectedHeight = 16)
    }

    private fun user(role: RoleCode): User = users.saveAndFlush(User(
        email = "${UUID.randomUUID()}@fixture.invalid", name = "Fixture reviewer", roles = mutableSetOf(role),
    ))

    private fun submitVendor(applicant: User): JsonNode = json(postJson(VendorPath, mapOf(
        "displayName" to "Fixture applicant", "businessName" to "Fixture vendor", "city" to "Lomé",
        "neighborhood" to "Tokoin", "acknowledged" to true, "documentsRequired" to true,
    ), applicant), 200)

    private data class PortalAccess(val id: String, val key: String)

    private fun portalApplication(kind: String): PortalAccess {
        val key = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "")
        val result = json(postJson(PartnerPath, mapOf(
            "kind" to kind, "acknowledged" to true, "idempotencyKey" to UUID.randomUUID().toString(),
            "documentAccessKey" to key,
            "details" to mapOf(
                "displayName" to "Fixture operator", "email" to "${UUID.randomUUID()}@fixture.invalid",
                "businessName" to "Fixture relay", "city" to "Lomé", "neighborhood" to "Tokoin",
                "latitude" to 6.17, "longitude" to 1.23,
            ),
        )), 200)
        assertTrue(result.required("documentReview").required("required").asBoolean())
        assertFalse(result.toString().contains(key))
        return PortalAccess(result.required("id").asText(), key)
    }

    private fun kinds(application: JsonNode): Set<String> {
        val review = application.required("documentReview")
        assertTrue(review.required("required").asBoolean())
        return review.required("documents").map { it.required("kind").asText() }.toSet()
    }

    private fun slot(application: JsonNode, kind: String): JsonNode =
        application.required("documentReview").required("documents").single { it.required("kind").asText() == kind }

    private fun detail(id: String, reviewer: User): JsonNode = json(send(request("$AdminPath/$id", reviewer)), 200)

    private fun queueEntry(id: String, kind: String, reviewer: User): JsonNode =
        json(send(request("admin/web/kyc-verification?kind=$kind&mode=IN_APP&search=$id", reviewer)), 200)
            .required("applications").single()

    private fun attachmentPath(id: String, fileId: String): String = "$AdminPath/$id/review-attachments/$fileId"

    private fun assertPreview(id: String, attachment: JsonNode, reviewer: User, filename: String, expectedWidth: Int, expectedHeight: Int) {
        assertEquals(filename, attachment.required("fileName").asText())
        assertEquals("image/jpeg", attachment.required("contentType").asText())
        val response = send(request(attachmentPath(id, attachment.required("id").asText()), reviewer))
        assertEquals(200, response.statusCode())
        assertEquals("image/jpeg", response.headers().firstValue("Content-Type").orElse(null))
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null))
        assertEquals(response.body().size, attachment.required("byteSize").asInt())
        assertTrue(response.body().size in 1..1024 * 1024)
        assertFalse(response.body().decodeToString().contains("private fixture camera metadata"))
        val normalized = assertNotNull(ImageIO.read(response.body().inputStream()))
        assertEquals(expectedWidth, normalized.width)
        assertEquals(expectedHeight, normalized.height)
    }

    private fun request(path: String, actor: User? = null): HttpRequest.Builder =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path")).apply {
            if (actor != null) header("Authorization", "Bearer ${jwt.generateAccessToken(auth.accountSession(actor))}")
        }

    private fun send(request: HttpRequest.Builder): HttpResponse<ByteArray> =
        http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun json(response: HttpResponse<ByteArray>, status: Int): JsonNode {
        assertEquals(status, response.statusCode(), response.body().decodeToString())
        return mapper.readTree(response.body())
    }

    private fun postJson(path: String, body: Map<String, Any?>, actor: User? = null): HttpResponse<ByteArray> =
        send(request(path, actor).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))))

    private fun upload(
        path: String,
        revision: String,
        attachment: ByteArray,
        contentType: String = "image/jpeg",
        actor: User? = null,
        portalKey: String? = null,
        attachmentCount: Int = 1,
        extraPartName: String? = null,
    ): HttpResponse<ByteArray> {
        val boundary = UUID.randomUUID().toString()
        val body = ByteArrayOutputStream().apply {
            write(("--$boundary\r\nContent-Disposition: form-data; name=\"expectedDocumentRevision\"\r\n\r\n" +
                "$revision\r\n").encodeToByteArray())
            repeat(attachmentCount) {
                write(("--$boundary\r\nContent-Disposition: form-data; name=\"attachment\"; filename=\"private-name.bin\"\r\n" +
                    "Content-Type: $contentType\r\n\r\n").encodeToByteArray())
                write(attachment)
                write("\r\n".encodeToByteArray())
            }
            if (extraPartName != null) {
                write(("--$boundary\r\nContent-Disposition: form-data; name=\"$extraPartName\"\r\n\r\n" +
                    "unexpected value\r\n").encodeToByteArray())
            }
            write("--$boundary--\r\n".encodeToByteArray())
        }
        val request = request(path, actor).header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
        if (portalKey != null) request.header("Authorization", "Application $portalKey")
        return send(request)
    }

    private fun jpegWithComment(comment: String): ByteArray {
        val jpeg = syntheticRiderReviewJpeg()
        val text = comment.encodeToByteArray()
        val segment = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, (text.size + 2).toByte()) + text
        return jpeg.copyOfRange(0, 2) + segment + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun fixtureImage(format: String, width: Int = 24, height: Int = 16, color: Color = Color.BLACK): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = color
            graphics.fillRect(0, 0, width, height)
        } finally {
            graphics.dispose()
        }
        return ByteArrayOutputStream().use { output ->
            check(ImageIO.write(image, format, output))
            output.toByteArray()
        }
    }

    private companion object {
        const val PartnerPath = "partner-applications"
        const val VendorPath = "$PartnerPath/vendor/me"
        const val AdminPath = "admin/web/partner-applications"
    }
}
