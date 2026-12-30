package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.api.requireApiInput
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Semaphore
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt
import org.springframework.http.HttpStatus
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

private const val MaxInputBytes = 8 * 1024 * 1024
internal const val MaxPartnerDocumentBytes = 1024 * 1024
private const val MaxInputPixels = 12_000_000L
private const val MaxInputEdge = 8192
private val documentImageWorkers = Semaphore(2)

internal fun normalizePartnerDocument(file: MultipartFile): ByteArray {
    if (file.size > MaxInputBytes) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
    requireApiInput(!file.isEmpty) { "Choose a JPEG or PNG document photo." }
    val format = when (file.contentType?.lowercase()) {
        "image/jpeg" -> "JPEG"
        "image/png" -> "PNG"
        else -> throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Choose a JPEG or PNG document photo.")
    }
    if (!documentImageWorkers.tryAcquire()) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Image processing is busy. Please retry.")
    }
    try {
        val bytes = file.inputStream.use { it.readNBytes(MaxInputBytes + 1) }
        if (bytes.size > MaxInputBytes) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
        requireApiInput(matchesImageSignature(bytes, format)) { "The file does not match its declared image format." }
        val reader = ImageIO.getImageReadersByFormatName(format).next()
        var warning = false
        reader.addIIOReadWarningListener { _, _ -> warning = true }
        val image = try {
            MemoryCacheImageInputStream(bytes.inputStream()).use { stream ->
                reader.setInput(stream, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                requireApiInput(width in 1..MaxInputEdge && height in 1..MaxInputEdge &&
                    width.toLong() * height <= MaxInputPixels) { "The document photo dimensions are too large." }
                reader.read(0)
            }
        } finally {
            reader.dispose()
        }
        try {
            requireApiInput(!warning) { "The document photo is incomplete or damaged." }
            return compressDocument(image)
        } finally {
            image.flush()
        }
    } catch (failure: IOException) {
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Could not read the document photo.", failure)
    } finally {
        documentImageWorkers.release()
    }
}

private fun matchesImageSignature(bytes: ByteArray, format: String): Boolean {
    val signature = if (format == "JPEG") intArrayOf(0xff, 0xd8, 0xff)
        else intArrayOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    return bytes.size >= signature.size && signature.indices.all { (bytes[it].toInt() and 0xff) == signature[it] }
}

private fun compressDocument(source: BufferedImage): ByteArray {
    val image = documentRgb(source, 2048)
    try {
        for (quality in floatArrayOf(0.86f, 0.74f, 0.64f)) {
            val encoded = encodeDocumentJpeg(image, quality)
            if (encoded.size <= MaxPartnerDocumentBytes) return encoded
        }
        val reduced = documentRgb(image, 1600)
        try {
            val encoded = encodeDocumentJpeg(reduced, 0.64f)
            if (encoded.size <= MaxPartnerDocumentBytes) return encoded
        } finally {
            reduced.flush()
        }
    } finally {
        image.flush()
    }
    throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Choose a smaller, readable document photo.")
}

private fun documentRgb(source: BufferedImage, maxEdge: Int): BufferedImage {
    val scale = minOf(1.0, maxEdge.toDouble() / maxOf(source.width, source.height))
    val target = BufferedImage((source.width * scale).roundToInt().coerceAtLeast(1),
        (source.height * scale).roundToInt().coerceAtLeast(1), BufferedImage.TYPE_INT_RGB)
    val canvas = target.createGraphics()
    try {
        canvas.color = Color.WHITE
        canvas.fillRect(0, 0, target.width, target.height)
        canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        canvas.drawImage(source, 0, 0, target.width, target.height, null)
    } finally {
        canvas.dispose()
    }
    return target
}

private fun encodeDocumentJpeg(image: BufferedImage, quality: Float): ByteArray {
    val output = ByteArrayOutputStream()
    val writer = ImageIO.getImageWritersByFormatName("JPEG").next()
    try {
        MemoryCacheImageOutputStream(output).use { stream ->
            writer.output = stream
            val parameters = writer.defaultWriteParam
            parameters.compressionMode = ImageWriteParam.MODE_EXPLICIT
            parameters.compressionQuality = quality
            writer.write(null, IIOImage(image, null, null), parameters)
        }
    } finally {
        writer.dispose()
    }
    return output.toByteArray()
}
