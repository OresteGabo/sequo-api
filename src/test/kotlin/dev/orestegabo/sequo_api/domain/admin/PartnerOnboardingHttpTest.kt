package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.Decoder
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.*
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["server.address=127.0.0.1", "spring.datasource.url=jdbc:h2:mem:partner_onboarding;DB_CLOSE_DELAY=-1", "sequo.security.cors.allowed-origins=https://www.sequoservice.com,https://sequoservice.com,https://admin.sequoservice.com"])
class PartnerOnboardingHttpTest @Autowired constructor(private val users: UserRepository, private val jwt: JwtService, private val auth: AuthService,
    private val applications: PartnerApplicationRepository, private val operations: PartnerOnboardingRepository,
    private val merchants: CommerceMerchantRepository, private val couriers: SettlementCourierRecordRepository, private val points: RelayPointRepository,
    private val storefronts: MerchantStorefrontRepository, private val access: AdminAccessChangeRepository, private val devices: UserDeviceRepository) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun disposablePostgres(registry: DynamicPropertyRegistry) {
            registry.add("sequo.rider.verification.sites-json") {
                """[{"id":"fixture-desk","name":"Synthetic review desk","address":"Fixture address only","hours":"Weekdays","latitude":6.1,"longitude":1.2}]"""
            }
            val port = System.getenv("SEQUO_RIDER_ACCEPTANCE_POSTGRES_PORT")?.toInt() ?: return
            require(port in 1024..65535)
            registry.add("spring.datasource.url") { "jdbc:postgresql://127.0.0.1:$port/sequo_rider_acceptance" }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }

    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var googleVerifier: GoogleTokenVerifier
    private val client = HttpClient.newHttpClient(); private val json = ObjectMapper()
    private fun user(role: RoleCode = RoleCode.SUPER_ADMIN) = users.saveAndFlush(User(email = "${UUID.randomUUID()}@fixture.invalid", name = "Reviewer", roles = mutableSetOf(role)))
    private fun details(kind: String = "RIDER", email: String = "${UUID.randomUUID()}@fixture.invalid"): Map<String, Any?> = mapOf("displayName" to "Applicant", "email" to email,
        "city" to "Lomé", "neighborhood" to "Tokoin", "businessName" to if(kind == "RIDER") null else "Shop ${UUID.randomUUID()}", "vehicleType" to if(kind == "RIDER") "Moto" else null,
        "latitude" to if(kind == "HUB") 6.1725 else null, "longitude" to if(kind == "HUB") 1.2314 else null)
    private fun call(path: String, actor: User? = null, method: String = "GET", body: Any? = null, token: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
        if (actor != null || token != null) builder.header("Authorization", "Bearer ${token ?: jwt.generateAccessToken(auth.accountSession(actor!!))}")
        if (body != null) builder.header("Content-Type", "application/json")
        return client.send(builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    }
    private fun tree(r: HttpResponse<String>) = json.readTree(r.body())
    private fun submit(kind: String, details: Map<String, Any?>) = call("partner-applications", method = "POST", body = mapOf("kind" to kind, "details" to details, "acknowledged" to true, "idempotencyKey" to UUID.randomUUID().toString())).also { assertEquals(200, it.statusCode(), it.body()) }
    private fun preview(actor: User, kind: String, details: Map<String, Any?>) = call("admin/web/onboarding/preview", actor, "POST", mapOf("kind" to kind, "details" to details)).also { assertEquals(200, it.statusCode(), it.body()) }
    private fun request(details: Map<String, Any?>, revision: String? = null) = mutableMapOf<String, Any?>("details" to details, "reason" to "Reviewed application and confirmed identity/contact", "idempotencyKey" to UUID.randomUUID().toString(), "expectedUserUpdatedAt" to revision)
    private val vendorApplication = "partner-applications/vendor/me"
    private val vendorDetails = mapOf("displayName" to "Fixture applicant", "businessName" to "Synthetic shop", "city" to "Lomé",
        "neighborhood" to "Tokoin", "landmark" to "Fixture landmark", "acknowledged" to true)
    private fun vendorSubmit(actor: User, body: Map<String, Any?> = vendorDetails) = call(vendorApplication, actor, "POST", body)
    private val riderApplication = "partner-applications/rider/me"
    private val riderDetails = mapOf("displayName" to "Fixture rider applicant", "city" to "Lomé", "neighborhood" to "Tokoin",
        "landmark" to "Fixture landmark", "vehicleType" to "Moto", "acknowledged" to true)

    private fun respondToReview(path: String, applicant: User, key: String, note: String?,
        photos: List<ByteArray> = emptyList(), evidenceSource: String? = "CAMERA_CAPTURE".takeIf { photos.isNotEmpty() },
        contentType: String = "image/jpeg", token: String? = null): HttpResponse<String> {
        val boundary = UUID.randomUUID().toString()
        val body = java.io.ByteArrayOutputStream().apply {
            mapOf("idempotencyKey" to key, "responseNote" to note, "evidenceSource" to evidenceSource).forEach { (name, value) ->
                if (value != null) write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            photos.forEachIndexed { index, photo ->
                write("--$boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\"fixture-$index.jpg\"\r\nContent-Type: $contentType\r\n\r\n".toByteArray())
                write(photo)
                write("\r\n".toByteArray())
            }
            write("--$boundary--\r\n".toByteArray())
        }
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
            .header("Authorization", "Bearer ${token ?: jwt.generateAccessToken(auth.accountSession(applicant))}")
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun reviewResponsePath(review: JsonNode): String =
        "$riderApplication/review-requests/${review["id"].asText()}/respond"

    @Test
    fun pendingCountsUseTheWholeQueueAndRequireReviewAccess() {
        val path = "admin/web/partner-applications/pending-counts"
        val manager = user(RoleCode.STAFF_MANAGER)
        val owner = user()
        val operations = user(RoleCode.ADMIN)
        assertTrue(call(path).statusCode() in setOf(401, 403))
        assertEquals(403, call(path, operations).statusCode())
        val before = tree(call(path, manager))
        val seeded = List(52) { PartnerApplicationRecord(kind = PartnerKind.RIDER, submittedJson = "{}") } + listOf(
            PartnerApplicationRecord(kind = PartnerKind.VENDOR, submittedJson = "{}"),
            PartnerApplicationRecord(kind = PartnerKind.HUB, submittedJson = "{}", state = PartnerApplicationState.APPROVED),
            PartnerApplicationRecord(kind = PartnerKind.HUB, submittedJson = "{}", state = PartnerApplicationState.REJECTED),
        )
        applications.saveAllAndFlush(seeded)
        try {
            val response = call(path, manager)
            assertEquals(200, response.statusCode())
            assertEquals("no-store", response.headers().firstValue("cache-control").orElse(null))
            val counts = tree(response)
            assertTrue(counts.required("changesAvailable").booleanValue())
            assertEquals(before.required("RIDER").asLong() + 52, counts.required("RIDER").asLong())
            assertEquals(before.required("VENDOR").asLong() + 1, counts.required("VENDOR").asLong())
            assertEquals(before.required("HUB").asLong(), counts.required("HUB").asLong())
            assertEquals(counts, tree(call(path, owner)))
            val reviewed = applications.findById(seeded.first().id).orElseThrow()
            reviewed.state = PartnerApplicationState.APPROVED
            applications.saveAndFlush(reviewed)
            assertEquals(counts.required("RIDER").asLong() - 1, tree(call(path, manager)).required("RIDER").asLong())
        } finally {
            applications.deleteAllByIdInBatch(seeded.map { it.id })
        }
    }

    @Test
    fun kycQueueUsesScopedPagingAndCountsWithoutPublishingPrivateEvidence() {
        val path = "admin/web/kyc-verification"
        val manager = user(RoleCode.STAFF_MANAGER)
        assertTrue(call(path).statusCode() in setOf(401, 403))
        assertEquals(403, call(path, user(RoleCode.ADMIN)).statusCode())
        val before = tree(call(path, manager))["counts"]
        val marker = "Kyc${UUID.randomUUID().toString().take(8)}"
        fun application(kind: PartnerKind, state: PartnerApplicationState) = PartnerApplicationRecord(
            kind = kind,
            state = state,
            submittedJson = json.writeValueAsString(PartnerDetails(
                displayName = "$marker Àfi", email = "hidden@fixture.invalid", phoneNumber = "+22890120234",
                businessName = "Synthetic shop",
            )),
        )
        val seeded = applications.saveAllAndFlush(listOf(
            application(PartnerKind.VENDOR, PartnerApplicationState.PENDING),
            application(PartnerKind.HUB, PartnerApplicationState.PENDING),
            application(PartnerKind.RIDER, PartnerApplicationState.APPROVED),
        ))
        try {
            val response = call("$path?state=PENDING&search=$marker%20afi&limit=1", manager)
            assertEquals(200, response.statusCode(), response.body())
            assertEquals("no-store", response.headers().firstValue("cache-control").orElse(null))
            val snapshot = tree(response)
            assertEquals(2, snapshot["total"].asInt())
            assertEquals(1, snapshot["applications"].size())
            assertEquals(before["pending"].asLong() + 2, snapshot["counts"]["pending"].asLong())
            assertEquals(before["approvedToday"].asLong() + 1, snapshot["counts"]["approvedToday"].asLong())
            val first = snapshot["applications"].single()
            val second = tree(call("$path?state=PENDING&search=$marker&limit=1&page=1", manager))["applications"].single()
            assertNotEquals(first["id"], second["id"])
            assertEquals("APPLICATION_ONLY", first["mode"].asText())
            assertEquals("READY_FOR_REVIEW", first["stage"].asText())
            assertEquals("+22890120234", first["phoneNumber"].asText())
            assertFalse(response.body().contains("hidden@fixture.invalid"))
            assertFalse(first.has("reviewRequests"))
            val result = tree(call("$path?kind=VENDOR&state=PENDING&mode=APPLICATION_ONLY&search=90%2012%2002%2034", manager))
            assertEquals(seeded.first().id, result["applications"].single()["id"].asText())
            assertTrue(tree(call("$path?siteId=fixture-desk&search=$marker", manager))["applications"].isEmpty)
            assertEquals(400, call("$path?limit=101", manager).statusCode())
        } finally {
            applications.deleteAllByIdInBatch(seeded.map { it.id })
        }
    }

    @Test
    fun signedRiderApplicationIsPrivateAndConcurrentSubmissionsResumeOneRecord() {
        val applicant = user(RoleCode.CUSTOMER)
        val outsider = user(RoleCode.CUSTOMER)
        val publicId = tree(submit("RIDER", details("RIDER", requireNotNull(applicant.email))))["id"].asText()
        assertEquals(401, call(riderApplication).statusCode())
        assertEquals(401, call(riderApplication, method = "POST", body = riderDetails).statusCode())
        assertEquals("NEW", tree(call(riderApplication, applicant))["state"].asText())
        assertEquals(400, call(riderApplication, applicant, "POST", riderDetails + ("acknowledged" to false)).statusCode())
        assertEquals(400, call(riderApplication, applicant, "POST", riderDetails - "vehicleType").statusCode())

        val pool = Executors.newFixedThreadPool(2)
        val results = try {
            pool.invokeAll(List(2) { Callable { call(riderApplication, applicant, "POST", riderDetails) } }).map { it.get() }
        } finally { pool.shutdownNow() }
        assertTrue(results.all { it.statusCode() == 200 })
        val first = tree(results.first())
        val id = first["applicationId"].asText()
        assertNotEquals(publicId, id)
        for (result in results) {
            assertEquals(first, tree(result))
            assertEquals("no-store", result.headers().firstValue("cache-control").orElse(null))
            assertFalse(tree(result).has("reviewReason"))
            assertFalse(tree(result).has("email"))
            assertFalse(tree(result).has("phoneNumber"))
        }
        assertEquals("PENDING", first["state"].asText())
        assertFalse(first["canAccessRiderWorkspace"].asBoolean())
        assertEquals("Moto", first["vehicleType"].asText())
        assertEquals("Fixture rider applicant", first["displayName"].asText())
        assertEquals(first, tree(call(riderApplication, applicant)))
        assertEquals(motorizedPhotoKinds, first["reviewRequests"].single()["requiredPhotoKinds"].map { it.asText() })
        val stored = applications.findById(id).orElseThrow()
        assertEquals(applicant.id, stored.applicantUserId)
        assertEquals(PartnerKind.RIDER, stored.kind)
        assertEquals(applicant.email, json.readTree(stored.submittedJson)["email"].asText())
        assertEquals(listOf("SUBMIT"), operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).map { it.action })
        val otherView = tree(call("$riderApplication?applicationId=$id&userId=${applicant.id}", outsider))
        assertEquals("NEW", otherView["state"].asText())
        assertTrue(otherView.path("applicationId").isMissingNode || otherView.path("applicationId").isNull)
        assertFalse(otherView.has("displayName"))
        assertEquals(403, call("admin/web/partner-applications/$id", outsider).statusCode())
        assertEquals(403, call("rider/missions", applicant).statusCode())
    }

    @Test
    fun rejectedRiderCannotWorkOrReadTheReviewAndSuspensionClosesApplicantAccess() {
        val applicant = user(RoleCode.CUSTOMER)
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val token = jwt.generateAccessToken(auth.accountSession(applicant))
        val submitted = call(riderApplication, method = "POST", body = riderDetails, token = token)
        assertEquals(200, submitted.statusCode())
        val id = tree(submitted)["applicationId"].asText()
        val pending = applications.findById(id).orElseThrow()
        val privateNote = "Fixture internal review note"
        val decisionMessage = "Your delivery area is outside the current pilot."
        val rejected = call("admin/web/partner-applications/$id/reject", reviewer, "POST", mapOf(
            "reason" to privateNote, "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedApplicationUpdatedAt" to pending.updatedAt.toString(), "decisionMessage" to decisionMessage,
        ))
        assertEquals(200, rejected.statusCode())
        val status = call(riderApplication, token = token)
        assertEquals("REJECTED", tree(status)["state"].asText())
        assertFalse(tree(status)["canAccessRiderWorkspace"].asBoolean())
        assertFalse(status.body().contains(privateNote))
        assertEquals(decisionMessage, tree(status)["decisionMessage"].asText())
        assertFalse(status.body().contains(requireNotNull(reviewer.id)))
        assertEquals(tree(status), tree(call(riderApplication, method = "POST", body = riderDetails, token = token)))
        assertEquals(listOf("SUBMIT", "REJECT"), operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).map { it.action })
        assertEquals(403, call("rider/missions", token = token).statusCode())

        val current = users.findById(requireNotNull(applicant.id)).orElseThrow()
        current.status = UserStatus.SUSPENDED
        users.saveAndFlush(current)
        assertEquals(401, call(riderApplication, token = token).statusCode())
        assertEquals(401, call(riderApplication, method = "POST", body = riderDetails, token = token).statusCode())
    }

    @Test
    fun riderVisitNeedsCurrentReferenceAndPhysicalCheckBeforeSeparateApproval() {
        val applicant = user(RoleCode.CUSTOMER)
        val other = user(RoleCode.CUSTOMER)
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val operator = user(RoleCode.ADMIN)
        val applicationBody = mapOf("displayName" to "Fixture rider applicant", "vehicleType" to "Bicycle", "acknowledged" to true)
        val submission = call(riderApplication, applicant, "POST", applicationBody)
        assertEquals(200, submission.statusCode(), submission.body())
        val initial = tree(submission)
        assertEquals("IN_APP", initial["verification"]["method"].asText())
        assertEquals("fixture-desk", initial["verificationSites"].single()["id"].asText())
        val id = initial["applicationId"].asText()
        val adminPath = "admin/web/partner-applications/$id"
        val selectPath = "$riderApplication/verification-method"
        val staffPath = "$adminPath/rider-in-person-verification"
        val select = mapOf("method" to "IN_PERSON", "siteId" to "fixture-desk", "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedApplicationUpdatedAt" to initial["updatedAt"].asText())
        assertEquals(401, call(selectPath, method = "POST", body = select).statusCode())
        assertEquals(404, call(selectPath, other, "POST", select).statusCode())
        assertEquals(409, call(selectPath, applicant, "POST", select + ("siteId" to "unknown-office")).statusCode())
        val selected = call(selectPath, applicant, "POST", select)
        assertEquals(200, selected.statusCode(), selected.body())
        assertEquals("no-store", selected.headers().firstValue("cache-control").orElse(null))
        val status = tree(selected)
        assertEquals(status, tree(call(selectPath, applicant, "POST", select)))
        val visit = status["verification"]["visit"]
        val reference = visit["reference"].asText()
        assertTrue(reference.matches(Regex("RV(-[0-9A-HJKMNP-TV-Z]{4}){3}")))
        val lookupPath = "admin/web/partner-applications/verification-lookup"
        val lookupBody = mapOf("visitReference" to reference.lowercase())
        assertTrue(call(lookupPath, method = "POST", body = lookupBody).statusCode() in setOf(401, 403))
        assertEquals(403, call(lookupPath, operator, "POST", lookupBody).statusCode())
        assertEquals(400, call(lookupPath, reviewer, "POST", mapOf("visitReference" to "https://fixture.invalid")).statusCode())
        val lookup = call(lookupPath, reviewer, "POST", lookupBody)
        assertEquals(200, lookup.statusCode(), lookup.body())
        assertEquals("no-store", lookup.headers().firstValue("cache-control").orElse(null))
        assertEquals(json.valueToTree(mapOf("applicationId" to id)), tree(lookup))
        val queuePath = "admin/web/kyc-verification?state=PENDING&mode=IN_PERSON&siteId=fixture-desk&search=$id"
        val queued = call(queuePath, reviewer)
        assertEquals(200, queued.statusCode(), queued.body())
        val queueEntry = tree(queued)["applications"].single()
        assertEquals(id, queueEntry["id"].asText())
        assertEquals("AWAITING_VISIT", queueEntry["stage"].asText())
        assertEquals("fixture-desk", queueEntry["site"]["id"].asText())
        assertTrue(queueEntry["site"]["available"].asBoolean())
        assertFalse(queued.body().contains(reference))
        val rows = visit["qrRows"].map { it.asText() }
        val qrMatrix = BitMatrix(rows.size)
        rows.forEachIndexed { y, row -> row.forEachIndexed { x, module -> if (module == '1') qrMatrix.set(x, y) } }
        assertEquals(reference, Decoder().decode(qrMatrix).text)
        assertEquals("Weekdays", visit["site"]["hours"].asText())
        assertEquals(listOf("IDENTITY_PHOTO", "PROFILE_PHOTO"), visit["requiredOriginalKinds"].map { it.asText() })
        val adminVisit = tree(call(adminPath, reviewer))["verification"]["visit"]
        assertTrue(adminVisit["qrRows"].isEmpty)
        assertFalse(adminVisit.has("reference"))
        assertFalse(call(riderApplication, other).body().contains(reference))
        assertEquals(409, respondToReview(reviewResponsePath(status["reviewRequests"].single()), applicant,
            UUID.randomUUID().toString(), null, List(2) { syntheticRiderReviewJpeg() }).statusCode())

        val switch = mapOf("method" to "IN_APP", "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedApplicationUpdatedAt" to status["updatedAt"].asText())
        val switched = tree(call(selectPath, applicant, "POST", switch))
        assertEquals("IN_APP", switched["verification"]["method"].asText())
        assertFalse(switched["verification"].hasNonNull("visit"))
        assertEquals(404, call(lookupPath, reviewer, "POST", lookupBody).statusCode())
        val inApp = tree(call("admin/web/kyc-verification?mode=IN_APP&search=$id", reviewer))["applications"].single()
        assertEquals("AWAITING_DOCUMENTS", inApp["stage"].asText())
        assertEquals(switched, tree(call(selectPath, applicant, "POST", switch)))
        val next = tree(call(selectPath, applicant, "POST", select + mapOf(
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to switched["updatedAt"].asText(),
        )))
        val newReference = next["verification"]["visit"]["reference"].asText()
        assertNotEquals(reference, newReference)
        val checked = mapOf("visitReference" to newReference, "checkedPhotoKinds" to listOf("PROFILE_PHOTO", "IDENTITY_PHOTO"),
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to next["updatedAt"].asText())
        assertEquals(403, call(staffPath, operator, "POST", checked).statusCode())
        assertEquals(409, call(staffPath, reviewer, "POST", checked + ("visitReference" to reference)).statusCode())
        assertEquals(409, call(staffPath, reviewer, "POST", checked + ("expectedApplicationUpdatedAt" to status["updatedAt"].asText())).statusCode())
        assertEquals(400, call(staffPath, reviewer, "POST", checked + ("checkedPhotoKinds" to listOf("IDENTITY_PHOTO"))).statusCode())

        val adminDetail = tree(call(adminPath, reviewer))
        val saved = adminDetail["details"]
        assertEquals("Lomé", saved["city"].asText())
        assertEquals("", saved["neighborhood"].asText())
        assertFalse(saved.hasNonNull("landmark"))
        val previewPath = "admin/web/onboarding/preview"
        val approvalDetails = mapOf("displayName" to saved["displayName"].asText(), "email" to saved["email"].asText(), "vehicleType" to "Bicycle")
        val previewBody = mapOf("kind" to "RIDER", "details" to approvalDetails, "applicationId" to id)
        assertEquals(400, call(previewPath, reviewer, "POST", previewBody - "applicationId").statusCode())
        assertEquals(400, call(previewPath, reviewer, "POST", previewBody + ("applicationId" to UUID.randomUUID().toString())).statusCode())
        val preview = call(previewPath, reviewer, "POST", previewBody)
        assertEquals(200, preview.statusCode(), preview.body())
        val previewed = tree(preview)
        assertEquals(saved, previewed["details"])
        assertEquals(applicant.id, previewed["existingAccount"]["id"].asText())
        val approval = mapOf("details" to approvalDetails,
            "reason" to "Checked originals in person", "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedUserUpdatedAt" to previewed["existingAccount"]["updatedAt"].asText(), "expectedApplicationUpdatedAt" to adminDetail["updatedAt"].asText())
        assertEquals(409, call("$adminPath/approve", reviewer, "POST", approval).statusCode())
        val recorded = call(staffPath, reviewer, "POST", checked + ("visitReference" to newReference.lowercase()))
        assertEquals(200, recorded.statusCode(), recorded.body())
        val recordedDetail = tree(recorded)
        assertEquals(404, call(lookupPath, reviewer, "POST", mapOf("visitReference" to newReference)).statusCode())
        assertEquals("VERIFIED_IN_PERSON", tree(call(queuePath, reviewer))["applications"].single()["stage"].asText())
        assertEquals(newReference, recordedDetail["verification"]["visit"]["reference"].asText())
        assertEquals(recordedDetail, tree(call(staffPath, reviewer, "POST", checked)))
        assertEquals(409, call(staffPath, reviewer, "POST", checked + ("visitReference" to reference)).statusCode())
        assertEquals("PENDING", recordedDetail["state"].asText())
        val recordedAt = recordedDetail["verification"]["visit"]["verifiedAt"].asText()
        assertEquals(recordedAt, recordedDetail["reviewRequests"].single()["respondedAt"].asText())
        assertTrue(recordedDetail["reviewRequests"].single()["attachments"].isEmpty)
        val audit = recordedDetail["history"].single { it["action"].asText() == "VERIFY_IN_PERSON" }
        assertEquals(reviewer.id, audit["actorUserId"].asText())
        assertFalse(audit.toString().contains(newReference))
        val applicantAfterCheck = tree(call(riderApplication, applicant))
        assertEquals(recordedAt, applicantAfterCheck["verification"]["visit"]["verifiedAt"].asText())
        assertTrue(applicantAfterCheck["verification"]["visit"]["qrRows"].isEmpty)
        assertFalse(applicantAfterCheck["canAccessRiderWorkspace"].asBoolean())

        val finalApproval = approval + ("expectedApplicationUpdatedAt" to recordedDetail["updatedAt"].asText())
        val approved = call("$adminPath/approve", reviewer, "POST", finalApproval)
        assertEquals(200, approved.statusCode(), approved.body())
        assertEquals(saved, tree(approved)["details"])
        assertEquals(tree(approved), tree(call("$adminPath/approve", reviewer, "POST", finalApproval)))
        assertEquals(401, call(riderApplication, applicant).statusCode())
        val refreshed = users.findById(requireNotNull(applicant.id)).orElseThrow()
        assertEquals("APPROVED", tree(call(riderApplication, refreshed))["state"].asText())
    }

    @Test
    fun riderCanSwitchFromAnUnfinishedVisitAndSendCameraPhotos() {
        val applicant = user(RoleCode.CUSTOMER)
        val initial = tree(call(riderApplication, applicant, "POST", riderDetails))
        val selectPath = "$riderApplication/verification-method"
        val visit = call(selectPath, applicant, "POST", mapOf("method" to "IN_PERSON", "siteId" to "fixture-desk",
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to initial["updatedAt"].asText()))
        assertEquals(200, visit.statusCode(), visit.body())
        val switch = call(selectPath, applicant, "POST", mapOf("method" to "IN_APP",
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to tree(visit)["updatedAt"].asText()))
        assertEquals(200, switch.statusCode(), switch.body())
        val cameraResponse = respondToReview(reviewResponsePath(initial["reviewRequests"].single()), applicant,
            UUID.randomUUID().toString(), null, List(4) { syntheticRiderReviewJpeg() })
        assertEquals(200, cameraResponse.statusCode(), cameraResponse.body())
        val completed = tree(cameraResponse)
        assertTrue(completed["verificationSites"].isEmpty)
        assertFalse(completed["verification"].hasNonNull("visit"))
        assertEquals(4, completed["reviewRequests"].single()["attachments"].size())
        assertEquals(409, call(selectPath, applicant, "POST", mapOf("method" to "IN_PERSON", "siteId" to "fixture-desk",
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to completed["updatedAt"].asText())).statusCode())
    }

    @Test
    fun signedRiderCanRespondToReviewWithScopedPrivateEvidenceBeforeApproval() {
        val applicant = user(RoleCode.CUSTOMER)
        val other = user(RoleCode.CUSTOMER)
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val operator = user(RoleCode.ADMIN)
        val firstSubmission = call(riderApplication, applicant, "POST", riderDetails)
        assertEquals(200, firstSubmission.statusCode(), firstSubmission.body())
        val firstStatus = tree(firstSubmission)
        val id = firstStatus["applicationId"].asText()
        val path = "admin/web/partner-applications/$id"
        val otherId = tree(call(riderApplication, other, "POST", riderDetails))["applicationId"].asText()
        val initialDetail = tree(call(path, reviewer))
        val verification = initialDetail["reviewRequests"].single()
        assertEquals(motorizedPhotoKinds, verification["requiredPhotoKinds"].map { it.asText() })
        assertFalse(initialDetail["canRequestInformation"].asBoolean())
        val applicantDetails = json.convertValue(initialDetail["details"], Map::class.java)
        val initialApproval = mapOf("details" to applicantDetails, "reason" to "Verified applicant details", "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedUserUpdatedAt" to applicant.updatedAt.toString(), "expectedApplicationUpdatedAt" to initialDetail["updatedAt"].asText())
        val blockedInitial = call("$path/approve", reviewer, "POST", initialApproval)
        assertEquals(409, blockedInitial.statusCode())
        assertEquals("rider_review_request_open", tree(blockedInitial)["code"].asText())
        val initialPath = reviewResponsePath(verification)
        val initialKey = UUID.randomUUID().toString()
        val fixture = syntheticRiderReviewJpeg()
        val initialPhotos = List(4) { fixture }
        assertEquals(404, respondToReview(initialPath, other, initialKey, null, initialPhotos).statusCode())
        assertEquals(400, respondToReview(initialPath, applicant, initialKey, null, initialPhotos, evidenceSource = null).statusCode())
        assertEquals(400, respondToReview(initialPath, applicant, initialKey, null, initialPhotos.take(3)).statusCode())
        val cameraResponse = respondToReview(initialPath, applicant, initialKey, null, initialPhotos)
        assertEquals(200, cameraResponse.statusCode(), cameraResponse.body())
        assertEquals(tree(cameraResponse), tree(respondToReview(initialPath, applicant, initialKey, null, initialPhotos)))
        val initialAnswer = tree(cameraResponse)["reviewRequests"].single()
        assertEquals(motorizedPhotoKinds, initialAnswer["attachments"].map { it["photoKind"].asText() })
        assertTrue(initialAnswer["attachments"].all { !it.has("bytes") })

        val verifiedRevision = tree(cameraResponse)["updatedAt"].asText()
        val wrongVehicle = call("$path/approve", reviewer, "POST", initialApproval + mapOf(
            "details" to (applicantDetails + ("vehicleType" to "Bicycle")), "expectedApplicationUpdatedAt" to verifiedRevision,
        ))
        assertEquals(409, wrongVehicle.statusCode())
        assertEquals("rider_verification_vehicle_changed", tree(wrongVehicle)["code"].asText())

        val request = mapOf("message" to "Please explain your delivery area and take the requested photo.",
            "attachmentRequired" to true, "expectedApplicationUpdatedAt" to verifiedRevision,
            "idempotencyKey" to UUID.randomUUID().toString())
        assertEquals(403, call("$path/request-information", operator, "POST", request).statusCode())
        val requested = call("$path/request-information", reviewer, "POST", request)
        assertEquals(200, requested.statusCode(), requested.body())
        val requestedDetail = tree(requested)
        val review = requestedDetail["reviewRequests"].last()
        assertEquals(tree(requested), tree(call("$path/request-information", reviewer, "POST", request)))
        assertFalse(requestedDetail["canRequestInformation"].asBoolean())
        assertEquals(review, tree(call(riderApplication, applicant))["reviewRequests"].last())
        assertTrue(tree(call(riderApplication, other))["reviewRequests"].none { it["id"] == review["id"] })
        val approval = mapOf("details" to applicantDetails, "reason" to "Verified applicant details", "idempotencyKey" to UUID.randomUUID().toString(),
            "expectedUserUpdatedAt" to applicant.updatedAt.toString(), "expectedApplicationUpdatedAt" to requestedDetail["updatedAt"].asText())
        val blocked = call("$path/approve", reviewer, "POST", approval)
        assertEquals(409, blocked.statusCode())
        assertEquals("rider_review_request_open", tree(blocked)["code"].asText())
        val replyPath = reviewResponsePath(review)
        val replyKey = UUID.randomUUID().toString()
        assertEquals(404, respondToReview(replyPath, other, replyKey, "Different applicant").statusCode())
        assertEquals(400, respondToReview(replyPath, applicant, replyKey, "Tokoin").statusCode())
        val note = "I can deliver in Tokoin. " + "a".repeat(1050)
        val reply = respondToReview(replyPath, applicant, replyKey, note, listOf(fixture))
        assertEquals(200, reply.statusCode(), reply.body())
        assertEquals(tree(reply), tree(respondToReview(replyPath, applicant, replyKey, note, listOf(fixture))))
        assertEquals(409, respondToReview(replyPath, applicant, replyKey, "Changed response", listOf(fixture)).statusCode())
        val answered = tree(call(path, reviewer))
        assertTrue(answered["canRequestInformation"].asBoolean())
        val answer = answered["reviewRequests"].last()
        assertNotNull(answer["respondedAt"].asText(null))
        assertEquals(note, answer["responseNote"].asText())
        val file = answer["attachments"].single()
        assertEquals("rider-photo-1.jpg", file["fileName"].asText())
        assertFalse(file.hasNonNull("photoKind"))
        val fileId = file["id"].asText()
        val filePath = "$path/review-attachments/$fileId"
        assertEquals(403, call(filePath, applicant).statusCode())
        assertEquals(403, call(filePath, operator).statusCode())
        assertEquals(404, call("admin/web/partner-applications/$otherId/review-attachments/$fileId", reviewer).statusCode())
        val download = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$filePath"))
            .header("Authorization", "Bearer ${jwt.generateAccessToken(auth.accountSession(reviewer))}")
            .GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200, download.statusCode())
        assertEquals("image/jpeg", download.headers().firstValue("Content-Type").orElseThrow())
        assertTrue(download.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment;"))
        assertEquals("no-store", download.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("nosniff", download.headers().firstValue("X-Content-Type-Options").orElseThrow())
        assertEquals(file["byteSize"].asInt(), download.body().size)
        assertEquals(24, javax.imageio.ImageIO.read(download.body().inputStream()).width)
        assertEquals(409, call("$path/approve", reviewer, "POST", approval).statusCode())
        val followUp = call("$path/request-information", reviewer, "POST", mapOf(
            "message" to "Which days can you deliver?", "attachmentRequired" to false,
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to answered["updatedAt"].asText(),
        ))
        assertEquals(200, followUp.statusCode(), followUp.body())
        val followUpId = tree(followUp)["reviewRequests"].last()["id"].asText()
        val finalAnswer = respondToReview("$riderApplication/review-requests/$followUpId/respond", applicant,
            UUID.randomUUID().toString(), "Monday to Friday")
        assertEquals(200, finalAnswer.statusCode(), finalAnswer.body())
        val approved = call("$path/approve", reviewer, "POST", approval + ("expectedApplicationUpdatedAt" to tree(finalAnswer)["updatedAt"].asText()))
        assertEquals(200, approved.statusCode(), approved.body())
        val freshApplicant = users.findById(applicant.id!!).orElseThrow()
        assertEquals("APPROVED", tree(call(riderApplication, freshApplicant))["state"].asText())
    }

    private val motorizedPhotoKinds = listOf("IDENTITY_PHOTO", "DRIVING_LICENCE", "VEHICLE_DOCUMENT", "PROFILE_PHOTO")

    @Test
    fun verifiedGoogleRiderApplicantNeedsStaffApprovalAndFreshAuthenticationForCourierAccess() {
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val other = user(RoleCode.CUSTOMER)
        val subject = UUID.randomUUID().toString()
        val email = "$subject@fixture.invalid"
        val proof = "google-rider-$subject"
        val deviceId = UUID.randomUUID().toString()
        `when`(googleVerifier.verify(proof)).thenReturn(SocialUser(subject, AuthProvider.GOOGLE, email, "Fixture rider", null, true))
        fun signIn() = call("auth/social/GOOGLE", method = "POST", body = mapOf(
            "token" to proof, "device" to mapOf("deviceId" to deviceId, "appSource" to "SEQUO_RIDER"),
        )).also { assertEquals(200, it.statusCode()) }.let(::tree)

        val initialSession = signIn()
        val token = initialSession["accessToken"].asText()
        val account = tree(call("auth/me", token = token))
        val applicantId = account["id"].asText()
        assertEquals(listOf("CUSTOMER"), account["roles"].map { it.asText() })
        assertEquals("NEW", tree(call(riderApplication, token = token))["state"].asText())
        assertEquals(403, call("rider/missions", token = token).statusCode())
        assertEquals(403, call("rider/payouts/summary", token = token).statusCode())
        assertEquals(403, call("rider/missions/availability", method = "PUT",
            body = mapOf("availableForOffers" to true), token = token).statusCode())

        val submitted = call(riderApplication, method = "POST", body = riderDetails, token = token)
        assertEquals(200, submitted.statusCode())
        val id = tree(submitted)["applicationId"].asText()
        val pending = applications.findById(id).orElseThrow()
        assertEquals(applicantId, pending.applicantUserId)
        assertNull(couriers.findByUserId(applicantId))
        val originalDetails = json.readValue(pending.submittedJson, Map::class.java)
        val applicant = users.findById(applicantId).orElseThrow()
        val completedVerification = respondToReview(reviewResponsePath(tree(submitted)["reviewRequests"].single()), applicant,
            UUID.randomUUID().toString(), null, List(4) { syntheticRiderReviewJpeg() }, token = token)
        assertEquals(200, completedVerification.statusCode(), completedVerification.body())
        fun approval(details: Map<*, *>, revision: String) = mapOf("details" to details, "reason" to "Reviewed fixture rider",
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedUserUpdatedAt" to revision,
            "expectedApplicationUpdatedAt" to tree(completedVerification)["updatedAt"].asText())
        val applicantUpdated = users.findById(applicantId).orElseThrow().updatedAt.toString()
        val path = "admin/web/partner-applications/$id/approve"
        assertEquals(403, call(path, method = "POST", body = approval(originalDetails, applicantUpdated), token = token).statusCode())
        val switched = call(path, reviewer, "POST", approval(originalDetails + ("email" to other.email), other.updatedAt.toString()))
        assertEquals(409, switched.statusCode())
        assertEquals("partner_applicant_mismatch", tree(switched)["code"].asText())
        assertNull(couriers.findByUserId(requireNotNull(other.id)))
        assertEquals("PENDING", tree(call(riderApplication, token = token))["state"].asText())

        val approved = call(path, reviewer, "POST", approval(originalDetails, applicantUpdated))
        assertEquals(200, approved.statusCode(), approved.body())
        val courier = assertNotNull(couriers.findByUserId(applicantId))
        assertEquals(courier.id, tree(approved)["entityId"].asText())
        assertEquals(401, call(riderApplication, token = token).statusCode())
        assertNull(auth.refreshTokens(initialSession["refreshToken"].asText(), deviceId))

        val freshToken = signIn()["accessToken"].asText()
        val status = tree(call(riderApplication, token = freshToken))
        assertEquals("APPROVED", status["state"].asText())
        assertTrue(status["canAccessRiderWorkspace"].asBoolean())
        assertEquals(200, call("rider/missions", token = freshToken).statusCode())

        val dispatch = "delivery/missions/couriers"
        val reason = mapOf("courierId" to courier.id, "reason" to "Review fixture complaints", "idempotencyKey" to UUID.randomUUID().toString())
        assertEquals(403, call("$dispatch/pause", method = "POST", body = reason, token = freshToken).statusCode())
        assertEquals(200, call("$dispatch/pause", reviewer, "POST", reason).statusCode())
        val paused = tree(call(riderApplication, token = freshToken))
        assertTrue(paused["dispatchPaused"].asBoolean())
        assertTrue(paused["canAccessRiderWorkspace"].asBoolean())
        assertEquals(200, call("$dispatch/unpause", reviewer, "POST", reason + ("idempotencyKey" to UUID.randomUUID().toString())).statusCode())
        assertEquals(200, call("$dispatch/pause", reviewer, "POST", reason).statusCode())
        assertFalse(tree(call(riderApplication, token = freshToken))["dispatchPaused"].asBoolean())
        val dispatchHistory = tree(call("$dispatch/${courier.id}/admin-actions", reviewer))
        assertEquals(setOf("PAUSE_COURIER", "UNPAUSE_COURIER"), dispatchHistory.map { it["action"].asText() }.toSet())

        courier.status = "INACTIVE"
        couriers.saveAndFlush(courier)
        assertFalse(tree(call(riderApplication, token = freshToken))["canAccessRiderWorkspace"].asBoolean())
    }

    @Test fun signedVendorApplicationIsPrivateAndConcurrentSubmissionsResumeOneRecord() {
        val applicant = user(RoleCode.CUSTOMER)
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val outsider = user(RoleCode.CUSTOMER)
        val legacy = tree(submit("VENDOR", details("VENDOR", applicant.email!!)))["id"].asText()
        assertEquals(401, call(vendorApplication).statusCode())
        assertEquals(401, call(vendorApplication, method = "POST", body = vendorDetails).statusCode())
        val initial = call(vendorApplication, applicant)
        assertEquals(200, initial.statusCode())
        assertEquals("no-store", initial.headers().firstValue("cache-control").orElse(null))
        assertEquals("NEW", tree(initial)["state"].asText())
        assertTrue(tree(initial)["contactAvailable"].asBoolean())
        assertEquals(400, vendorSubmit(applicant, vendorDetails + ("acknowledged" to false)).statusCode())

        val pool = Executors.newFixedThreadPool(2)
        val results = try {
            pool.invokeAll(List(2) { Callable { vendorSubmit(applicant) } }).map { it.get() }
        } finally { pool.shutdownNow() }
        assertTrue(results.all { it.statusCode() == 200 }, results.map { it.body() }.toString())
        val id = tree(results.first())["applicationId"].asText()
        assertNotEquals(legacy, id)
        results.forEach {
            assertEquals(id, tree(it)["applicationId"].asText())
            assertEquals("PENDING", tree(it)["state"].asText())
            assertFalse(tree(it).has("reviewReason"))
        }
        assertEquals(applicant.id, applications.findById(id).orElseThrow().applicantUserId)
        assertEquals(applicant.email, json.readTree(applications.findById(id).orElseThrow().submittedJson)["email"].asText())
        assertEquals(listOf("SUBMIT"), operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).map { it.action })
        assertTrue(auth.accountSession(users.findById(applicant.id!!).orElseThrow()).merchantScopeIds.isEmpty())
        val otherView = tree(call("$vendorApplication?applicationId=$id&userId=${applicant.id}", outsider))
        assertEquals("NEW", otherView["state"].asText())
        assertTrue(otherView.path("applicationId").isMissingNode || otherView.path("applicationId").isNull)
        assertEquals(403, call("admin/web/partner-applications/$id", outsider).statusCode())

        val pending = applications.findById(id).orElseThrow()
        val reject = mapOf("reason" to "Internal reviewer note", "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to pending.updatedAt.toString())
        assertEquals(403, call("admin/web/partner-applications/$id/reject", applicant, "POST", reject).statusCode())
        assertEquals(200, call("admin/web/partner-applications/$id/reject", reviewer, "POST", reject).statusCode())
        val rejected = call(vendorApplication, applicant)
        assertEquals("REJECTED", tree(rejected)["state"].asText())
        assertFalse(rejected.body().contains("Internal reviewer note"))
        assertFalse(rejected.body().contains(reviewer.id!!))
        val repeat = tree(vendorSubmit(applicant, vendorDetails + ("businessName" to "Different details")))
        assertEquals(id, repeat["applicationId"].asText())
        assertEquals("REJECTED", repeat["state"].asText())
        assertEquals(listOf("SUBMIT", "REJECT"), operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).map { it.action })
    }

    @Test fun signedVendorApprovalPinsApplicantAndRequiresReauthenticationForNewShopScope() {
        val reviewer = user(RoleCode.STAFF_MANAGER)
        val applicant = user(RoleCode.CUSTOMER)
        val other = user(RoleCode.CUSTOMER)
        val userId = applicant.id!!
        val device = DeviceBinding(UUID.randomUUID().toString(), AppSource.SEQUO_HUB, fcmToken = null)
        val priorSession = assertNotNull(auth.issueTokensForExistingUser(userId, applicant.provider, device))
        val submitted = call(vendorApplication, method = "POST", body = vendorDetails, token = priorSession.accessToken)
        assertEquals(200, submitted.statusCode(), submitted.body())
        val id = tree(submitted)["applicationId"].asText()
        val application = applications.findById(id).orElseThrow()
        val originalDetails = json.readValue(application.submittedJson, Map::class.java)
        fun approval(details: Map<*, *>, revision: String) = mapOf("details" to details, "reason" to "Confirmed fixture application",
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedUserUpdatedAt" to revision, "expectedApplicationUpdatedAt" to application.updatedAt.toString())
        val approvalPath = "admin/web/partner-applications/$id/approve"
        val substituted = call(approvalPath, reviewer, "POST", approval(originalDetails + ("email" to other.email), other.updatedAt.toString()))
        assertEquals(409, substituted.statusCode(), substituted.body())
        assertEquals("partner_applicant_mismatch", tree(substituted)["code"].asText())
        assertEquals(PartnerApplicationState.PENDING, applications.findById(id).orElseThrow().state)
        assertEquals(setOf(RoleCode.CUSTOMER), users.findById(other.id!!).orElseThrow().roles)

        applicant.email = "${UUID.randomUUID()}@fixture.invalid"
        val updatedApplicant = users.saveAndFlush(applicant)
        val staleContact = call(approvalPath, reviewer, "POST", approval(originalDetails, updatedApplicant.updatedAt.toString()))
        assertEquals(409, staleContact.statusCode(), staleContact.body())
        assertEquals("partner_applicant_mismatch", tree(staleContact)["code"].asText())

        val currentDetails = originalDetails + ("email" to updatedApplicant.email)
        val approved = call(approvalPath, reviewer, "POST", approval(currentDetails, updatedApplicant.updatedAt.toString()))
        assertEquals(200, approved.statusCode(), approved.body())
        assertEquals(userId, tree(approved)["userId"].asText())
        val merchantId = tree(approved)["entityId"].asText()
        assertEquals(401, call(vendorApplication, token = priorSession.accessToken).statusCode())
        assertNull(auth.refreshTokens(priorSession.refreshToken, device.deviceId))

        val nextSession = assertNotNull(auth.issueTokensForExistingUser(userId, applicant.provider, device))
        val account = tree(call("auth/me", token = nextSession.accessToken))
        assertTrue(account["roles"].any { it.asText() == "MERCHANT_OWNER" })
        assertEquals(listOf(merchantId), account["merchantScopeIds"].map { it.asText() })
        assertEquals(applicant.name, account["displayName"].asText())
        val status = tree(call(vendorApplication, token = nextSession.accessToken))
        assertEquals("APPROVED", status["state"].asText())
        assertEquals(id, status["applicationId"].asText())
        assertEquals(merchantId, status["approvedMerchantId"].asText())
        assertEquals(vendorDetails["businessName"], status["businessName"].asText())
        assertEquals("Lomé · Tokoin", status["area"].asText())
        val store = call("merchant/store?merchantId=$merchantId", token = nextSession.accessToken)
        assertEquals(200, store.statusCode(), store.body())
        assertFalse(tree(store)["configured"].asBoolean())
        assertEquals(listOf("SUBMIT", "APPROVE"), operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).map { it.action })
    }

    @Test fun directlyProvisionedVendorUsesExistingAccessWithoutSubmittingAnApplication() {
        val reviewer = user(RoleCode.STAFF_MANAGER)
        fun enroll(applicant: User): User {
            val enrolled = call("admin/web/enrollment/merchants", reviewer, "POST", mapOf(
                "userId" to applicant.id, "name" to "Fixture provisioned shop", "expectedUserUpdatedAt" to applicant.updatedAt.toString(),
                "reason" to "Verified synthetic shop", "idempotencyKey" to UUID.randomUUID().toString(),
            ))
            assertEquals(200, enrolled.statusCode(), enrolled.body())
            return users.findById(applicant.id!!).orElseThrow()
        }
        val applicant = user(RoleCode.MERCHANT_OWNER)
        assertEquals("NEW", tree(call(vendorApplication, applicant))["state"].asText())
        val current = enroll(applicant)
        assertEquals("ALREADY_PROVISIONED", tree(call(vendorApplication, current))["state"].asText())
        assertEquals("ALREADY_PROVISIONED", tree(vendorSubmit(current))["state"].asText())
        assertNull(applications.findByKindAndApplicantUserId(PartnerKind.VENDOR, applicant.id!!))

        val pending = user(RoleCode.MERCHANT_OWNER)
        val pendingId = tree(vendorSubmit(pending))["applicationId"].asText()
        val existing = enroll(pending)
        assertEquals("ALREADY_PROVISIONED", tree(call(vendorApplication, existing))["state"].asText())
        val application = applications.findById(pendingId).orElseThrow()
        val approval = call("admin/web/partner-applications/$pendingId/approve", reviewer, "POST", mapOf(
            "details" to json.readValue(application.submittedJson, Map::class.java), "reason" to "Stale review",
            "idempotencyKey" to UUID.randomUUID().toString(), "expectedUserUpdatedAt" to existing.updatedAt.toString(),
            "expectedApplicationUpdatedAt" to application.updatedAt.toString(),
        ))
        assertEquals(409, approval.statusCode(), approval.body())
        assertEquals("partner_applicant_already_provisioned", tree(approval)["code"].asText())
        assertEquals(1, auth.accountSession(existing).merchantScopeIds.size)
    }

    @Test fun publicFormCorsIsAllowedWithoutOpeningPrivateReviewAccess() {
        fun preflight(origin: String) = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/partner-applications")).method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", origin).header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "content-type").build(), HttpResponse.BodyHandlers.ofString())
        val allowed = preflight("https://www.sequoservice.com")
        assertEquals(200, allowed.statusCode())
        assertEquals("https://www.sequoservice.com", allowed.headers().firstValue("access-control-allow-origin").orElse(""))
        assertEquals(403, preflight("https://unrelated.invalid").statusCode())
    }

    @Test fun publicSubmissionStoresPendingDetailsWithoutCreatingAccountsOrGrantingAuthority() {
        val count = users.count(); val d = details(); val key = UUID.randomUUID().toString()
        val body = mapOf("kind" to "RIDER", "details" to d, "acknowledged" to true, "idempotencyKey" to key)
        val response = call("partner-applications", method = "POST", body = body)
        assertEquals(200, response.statusCode(), response.body())
        val id = tree(response)["id"].asText()
        assertEquals("RECEIVED", tree(response)["state"].asText())
        assertFalse(response.body().contains(d["email"].toString()))
        assertFalse(response.body().contains("roles"))
        assertEquals(count, users.count())
        assertEquals(PartnerApplicationState.PENDING, applications.findById(id).orElseThrow().state)
        assertEquals(id, tree(call("partner-applications", method = "POST", body = body))["id"].asText())
        assertEquals(1, operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).size)
        assertNull(operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).single().actorUserId)
        assertEquals(400, call("partner-applications", method = "POST", body = body + ("acknowledged" to false)).statusCode())
        assertTrue(call("admin/web/partner-applications?kind=RIDER").statusCode() in setOf(401,403))
        assertEquals(403, call("admin/web/partner-applications?kind=RIDER", user(RoleCode.ADMIN)).statusCode())
        assertEquals(200, call("admin/web/partner-applications?kind=RIDER", user(RoleCode.STAFF_MANAGER)).statusCode())
        assertEquals(400, call("partner-applications", method = "POST", body = body + ("kind" to "SUPER_ADMIN")).statusCode())
    }
    @Test fun oneStepRegistrationCreatesAccountRoleAndEachProfileWithExactRetryAndHistory() {
        for ((kind, role) in listOf("VENDOR" to RoleCode.MERCHANT_OWNER, "RIDER" to RoleCode.COURIER, "HUB" to RoleCode.RELAY_PARTNER)) {
            val actor = user(if(kind == "HUB") RoleCode.STAFF_MANAGER else RoleCode.SUPER_ADMIN)
            val d = details(kind); assertTrue(tree(preview(actor, kind, d))["existingAccount"].isNull)
            val body = request(d); val response = call("admin/web/onboarding/$kind", actor, "POST", body)
            assertEquals(200, response.statusCode(), response.body())
            val record = tree(response); val uid = record["userId"].asText(); val entity = record["entityId"].asText()
            assertEquals(setOf(RoleCode.CUSTOMER, role), users.findById(uid).orElseThrow().roles)
            assertEquals(actor.id, record["actorUserId"].asText())
            assertTrue(record["userReference"].asText().length == 11 && record["entityReference"].asText().length == 11)
            assertTrue(access.findTop50ByUserIdOrderByCreatedAtDesc(uid).any { it.actorUserId == actor.id })
            assertTrue(devices.findTop100ByUserIdOrderByCreatedAtDesc(uid).isEmpty())
            when(kind) {
                "VENDOR" -> { assertEquals(uid, merchants.findById(entity).orElseThrow().ownerUserId); assertEquals("Lomé · Tokoin", storefronts.findById(entity).orElseThrow().area) }
                "RIDER" -> assertEquals(uid, couriers.findById(entity).orElseThrow().userId)
                "HUB" -> assertEquals(uid, points.findById(entity).orElseThrow().operatorUserId)
            }
            assertEquals(entity, tree(call("admin/web/onboarding/$kind", actor, "POST", body))["entityId"].asText())
            assertEquals(409, call("admin/web/onboarding/$kind", actor, "POST", body + ("reason" to "Changed intent")).statusCode())
        }
    }
    @Test fun existingAccountsAreMatchedAndIdentityFieldsAreNotOverwritten() {
        val actor = user(RoleCode.STAFF_MANAGER); val target = user(RoleCode.CUSTOMER); val oldToken = jwt.generateAccessToken(auth.accountSession(target))
        val d = details(email = target.email!!); val p = tree(preview(actor, "RIDER", d))["existingAccount"]
        assertEquals(target.id, p["id"].asText())
        val body = request(d, p["updatedAt"].asText())
        val response = call("admin/web/onboarding/RIDER", actor, "POST", body)
        assertEquals(200, response.statusCode(), response.body())
        assertEquals(target.id, tree(response)["userId"].asText())
        val current = users.findById(target.id!!).orElseThrow()
        assertEquals(target.name, current.name)
        assertTrue(RoleCode.COURIER in current.roles)
        assertTrue(call("auth/me", token = oldToken).statusCode() in setOf(401,403))
        assertEquals(409, call("admin/web/onboarding/RIDER", actor, "POST", request(d)).statusCode())
    }
    @Test fun invalidHubApprovalRollsBackUserRoleProfileAndAuditTogether() {
        val actor = user(); val d = details("HUB") + ("latitude" to null) + ("longitude" to null)
        val id = tree(submit("HUB", d))["id"].asText(); val a = applications.findById(id).orElseThrow()
        val body = request(d).apply { put("expectedApplicationUpdatedAt", a.updatedAt.toString()) }
        val usersBefore = users.count(); val pointsBefore = points.count(); val accessBefore = access.count()
        assertEquals(400, call("admin/web/partner-applications/$id/approve", actor, "POST", body).statusCode())
        assertEquals(usersBefore, users.count()); assertEquals(pointsBefore, points.count()); assertEquals(accessBefore, access.count())
        assertEquals(PartnerApplicationState.PENDING, applications.findById(id).orElseThrow().state)
        assertNull(users.findByEmail(d["email"].toString()))
    }
    @Test fun approvalPreservesApplicantSubmissionAndRecordsCorrectionsAndReviewer() {
        val actor = user(RoleCode.STAFF_MANAGER); val d = details(); val id = tree(submit("RIDER", d))["id"].asText()
        val original = applications.findById(id).orElseThrow(); val corrected = d + ("vehicleType" to "Bicycle")
        val body = request(corrected).apply { put("expectedApplicationUpdatedAt", original.updatedAt.toString()) }
        val result = call("admin/web/partner-applications/$id/approve", actor, "POST", body)
        assertEquals(200, result.statusCode(), result.body())
        val app = applications.findById(id).orElseThrow()
        assertEquals(PartnerApplicationState.APPROVED, app.state); assertEquals(actor.id, app.reviewerUserId)
        assertTrue(app.submittedJson.contains("Moto"))
        assertEquals("Bicycle", tree(result)["details"]["vehicleType"].asText())
        assertEquals(tree(result)["id"], tree(call("admin/web/partner-applications/$id/approve", actor, "POST", body))["id"])
        assertEquals(409, call("admin/web/partner-applications/$id/reject", actor, "POST", mapOf("reason" to "Too late", "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to app.updatedAt.toString())).statusCode())
    }
    @Test fun rejectCreatesNoAccountAndAnApprovedOrRejectedApplicationCannotBeReviewedAgain() {
        val actor = user(RoleCode.STAFF_MANAGER); val d = details("VENDOR"); val id = tree(submit("VENDOR", d))["id"].asText()
        val before = users.count(); val app = applications.findById(id).orElseThrow()
        val body = mapOf("reason" to "Outside the launch area", "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to app.updatedAt.toString())
        assertEquals(200, call("admin/web/partner-applications/$id/reject", actor, "POST", body).statusCode())
        assertEquals(before, users.count()); assertEquals(PartnerApplicationState.REJECTED, applications.findById(id).orElseThrow().state)
        assertEquals(200, call("admin/web/partner-applications/$id/reject", actor, "POST", body).statusCode())
        assertEquals(409, call("admin/web/partner-applications/$id/approve", actor, "POST", request(d).apply { put("expectedApplicationUpdatedAt", applications.findById(id).orElseThrow().updatedAt.toString()) }).statusCode())
    }
    @Test fun operationsForgedRolesProtectedTargetsAndIdentityMergesAreDenied() {
        val ops = user(RoleCode.ADMIN); val d = details(); val forged = jwt.generateAccessToken(UserSession(ops.id!!, null, AuthProvider.EMAIL, setOf(RoleCode.SUPER_ADMIN)))
        assertEquals(403, call("admin/web/onboarding/RIDER", ops, "POST", request(d)).statusCode())
        assertEquals(403, call("admin/web/onboarding/RIDER", ops, "POST", request(d), forged).statusCode())
        assertEquals(403, call("admin/web/partner-applications?kind=RIDER", ops, token = forged).statusCode())
        val manager = user(RoleCode.STAFF_MANAGER); val owner = user()
        assertEquals(403, call("admin/web/onboarding/preview", manager, "POST", mapOf("kind" to "RIDER", "details" to details(email = owner.email!!))).statusCode())
        assertEquals(409, call("admin/web/onboarding/preview", owner, "POST", mapOf("kind" to "RIDER", "details" to details(email = owner.email!!))).statusCode())
        val first = user(RoleCode.CUSTOMER); val second = users.saveAndFlush(User(phoneNumber = "+22890123456", name = "Other contact"))
        assertEquals(409, call("admin/web/onboarding/preview", owner, "POST", mapOf("kind" to "RIDER", "details" to (details(email = first.email!!) + ("phoneNumber" to second.phoneNumber)))).statusCode())
        assertEquals(409, call("admin/web/onboarding/preview", owner, "POST", mapOf("kind" to "RIDER", "details" to (details(email = first.email!!) + ("phoneNumber" to "+22890888888")))).statusCode())
    }
    @Test fun concurrentApproveAndRejectProduceOneTerminalDecisionAndNoDuplicateProfile() {
        val actor = user(); val d = details(); val id = tree(submit("RIDER", d))["id"].asText(); val at = applications.findById(id).orElseThrow().updatedAt.toString()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val actions = listOf(Callable { call("admin/web/partner-applications/$id/approve", actor, "POST", request(d).apply { put("expectedApplicationUpdatedAt", at) }) }, Callable { call("admin/web/partner-applications/$id/reject", actor, "POST", mapOf("reason" to "Reviewed alternative decision", "idempotencyKey" to UUID.randomUUID().toString(), "expectedApplicationUpdatedAt" to at)) })
            assertEquals(listOf(200,409), pool.invokeAll(actions).map { it.get().statusCode() }.sorted())
            assertEquals(2, operations.findTop50ByApplicationIdOrderByCreatedAtAsc(id).size)
            assertTrue(applications.findById(id).orElseThrow().state != PartnerApplicationState.PENDING)
        } finally { pool.shutdownNow() }
    }
}
