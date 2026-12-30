package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.api.ApiInputException
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockMultipartFile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class RiderApplicationReviewEvidenceTest {
    @Test
    fun usesTheFileSignatureAndNormalizesDownloadNames() {
        val files = validateRiderApplicationReviewAttachments(listOf(
            pdf("C:\\Documents\\Attestation 2026.bin"),
            MockMultipartFile("files", "photo.png", "application/octet-stream", byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1)),
            MockMultipartFile("files", "reference.png", null, byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)),
        ))

        assertEquals(listOf("Attestation 2026.pdf", "photo.jpg", "reference.png"), files.map { it.fileName })
        assertEquals(listOf("application/pdf", "image/jpeg", "image/png"), files.map { it.contentType })
        assertEquals(listOf(8, 4, 8), files.map { it.byteSize })
        assertEquals(files[0].sha256, validateRiderApplicationReviewAttachments(listOf(pdf("renamed.pdf"))).single().sha256)
        assertNotEquals(files[0].sha256, files[1].sha256)
    }

    @Test
    fun rejectsUnsupportedContentAndFilesOverEachLimit() {
        assertFailsWith<ApiInputException> {
            validateRiderApplicationReviewAttachments(listOf(MockMultipartFile("files", "letter.pdf", "application/pdf", "letter".encodeToByteArray())))
        }
        assertFailsWith<ApiInputException> { validateRiderApplicationReviewAttachments(List(4) { pdf() }) }
        assertFailsWith<ApiInputException> { validateRiderApplicationReviewAttachments(listOf(pdf(size = 5 * Mib + 1))) }
        assertFailsWith<ApiInputException> {
            validateRiderApplicationReviewAttachments(listOf(pdf(size = 5 * Mib), pdf(size = 3 * Mib + 1)))
        }
        assertEquals(8 * Mib, validateRiderApplicationReviewAttachments(listOf(pdf(size = 5 * Mib), pdf(size = 3 * Mib))).sumOf { it.byteSize })
    }

    private fun pdf(name: String = "letter.pdf", size: Int = 8): MockMultipartFile = MockMultipartFile(
        "files", name, "application/octet-stream", ByteArray(size).also { "%PDF-".encodeToByteArray().copyInto(it) },
    )

    private companion object {
        const val Mib = 1024 * 1024
    }
}
