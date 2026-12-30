package dev.orestegabo.sequo_api.domain.media

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.catalog.normalizeJpeg
import org.springframework.http.MediaType
import org.springframework.web.multipart.MultipartFile
import java.io.IOException
import java.security.MessageDigest

internal const val MaxRiderCameraPhotoBytes = 1024 * 1024

internal class RiderCameraPhoto(val bytes: ByteArray, val originalDigest: String)

internal fun requireRiderCameraCapture(evidenceSource: String?) {
    // The marker describes the in-app flow. It cannot certify the origin of a JPEG.
    requireApiInput(evidenceSource == "CAMERA_CAPTURE") { "Take the photos with the camera in Sequo Rider." }
}

internal fun readRiderCameraPhoto(file: MultipartFile): RiderCameraPhoto {
    requireApiInput(file.size in 1..MaxRiderCameraPhotoBytes.toLong()) { "Each photo must be 1 MiB or smaller." }
    requireApiInput(file.contentType == MediaType.IMAGE_JPEG_VALUE) { "Take a JPEG photo in Sequo Rider." }
    val original = try {
        file.inputStream.use { it.readNBytes(file.size.toInt() + 1) }
    } catch (_: IOException) {
        throw ApiInputException("The photo could not be read. Take it again.")
    }
    requireApiInput(original.size.toLong() == file.size) { "The photo is incomplete. Take it again." }
    val jpeg = try {
        normalizeJpeg(original, requireCompleteImage = true)
    } catch (_: IllegalArgumentException) {
        throw ApiInputException("The photo is unreadable or has oversized dimensions. Take it again.")
    }
    requireApiInput(jpeg.size <= MaxRiderCameraPhotoBytes) { "Each processed photo must be 1 MiB or smaller." }
    return RiderCameraPhoto(jpeg, MessageDigest.getInstance("SHA-256").digest(original).toHexString())
}
