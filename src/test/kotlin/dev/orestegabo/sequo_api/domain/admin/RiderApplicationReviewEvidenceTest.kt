package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.domain.delivery.DeliveryVehicleType
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockMultipartFile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RiderApplicationReviewEvidenceTest {
    @Test
    fun usesVehicleSpecificPhotoSlotsInCaptureOrder() {
        assertEquals(listOf("IDENTITY_PHOTO", "PROFILE_PHOTO"), requiredRiderVerificationPhotos(DeliveryVehicleType.Bicycle))
        val motorized = listOf("IDENTITY_PHOTO", "DRIVING_LICENCE", "VEHICLE_DOCUMENT", "PROFILE_PHOTO")
        assertEquals(motorized, requiredRiderVerificationPhotos(DeliveryVehicleType.Moto))
        assertEquals(motorized, requiredRiderVerificationPhotos(DeliveryVehicleType.Car))
        assertEquals(motorized, requiredRiderVerificationPhotos(DeliveryVehicleType.Van))
    }

    @Test
    fun decodesPhotosAndDropsSourceFileNamesAndMetadata() {
        val original = syntheticRiderReviewJpeg()
        val comment = "Fixture camera comment"
        val jpegComment = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, (comment.length + 2).toByte()) + comment.encodeToByteArray()
        val withMetadata = original.copyOfRange(0, 2) + jpegComment + original.copyOfRange(2, original.size)
        val photo = validateRiderApplicationReviewAttachments(listOf(upload(withMetadata)), CameraSource).single()

        assertEquals("rider-photo-1.jpg", photo.fileName)
        assertEquals("image/jpeg", photo.contentType)
        assertEquals(24, ImageIO.read(photo.bytes.inputStream()).width)
        assertFalse(photo.bytes.decodeToString().contains(comment))
        assertEquals(photo.sha256, validateRiderApplicationReviewAttachments(listOf(upload(withMetadata, "other.jpg")), CameraSource).single().sha256)
    }

    @Test
    fun requiresCaptureIntentAndEveryInitialPhotoAndRejectsUnreadableOrOversizedFiles() {
        val photo = upload(syntheticRiderReviewJpeg())
        assertFailsWith<ApiInputException> { validateRiderApplicationReviewAttachments(listOf(photo), null) }
        assertFailsWith<ApiInputException> { validateRiderApplicationReviewAttachments(List(3) { photo }, CameraSource, requiredPhotoCount = 4) }
        assertFailsWith<ApiInputException> { validateRiderApplicationReviewAttachments(List(4) { photo }, CameraSource) }
        assertFailsWith<ApiInputException> { validateRiderApplicationReviewAttachments(emptyList(), null, requiredPhotoCount = 2) }
        assertFailsWith<ApiInputException> {
            validateRiderApplicationReviewAttachments(listOf(upload("%PDF-fixture".encodeToByteArray())), CameraSource)
        }
        assertFailsWith<ApiInputException> {
            validateRiderApplicationReviewAttachments(listOf(upload(syntheticRiderReviewJpeg().copyOf(1024 * 1024 + 1))), CameraSource)
        }
        assertEquals(2, validateRiderApplicationReviewAttachments(List(2) { photo }, CameraSource, requiredPhotoCount = 2).size)
        assertEquals(4, validateRiderApplicationReviewAttachments(List(4) { photo }, CameraSource, requiredPhotoCount = 4).size)
        assertEquals(emptyList(), validateRiderApplicationReviewAttachments(emptyList(), null))
    }

    private fun upload(bytes: ByteArray, name: String = "original-device-name.jpg"): MockMultipartFile =
        MockMultipartFile("files", name, "image/jpeg", bytes)

    private companion object {
        const val CameraSource = "CAMERA_CAPTURE"
    }
}

internal fun syntheticRiderReviewJpeg(): ByteArray = ByteArrayOutputStream().use { output ->
    val fixture = BufferedImage(24, 16, BufferedImage.TYPE_INT_RGB)
    check(ImageIO.write(fixture, "jpeg", output))
    output.toByteArray()
}
