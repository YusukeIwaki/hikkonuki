package app.hikkonuki.android.platform

import androidx.exifinterface.media.ExifInterface
import app.hikkonuki.android.core.CameraDetector
import app.hikkonuki.android.core.CameraKind
import app.hikkonuki.android.core.CaptureDateResolver
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** Records the capture offset in the exported copy before MediaStore scans it. */
internal object DjiPhotoMetadata {
    private val exifDate = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val exifOffset = DateTimeFormatter.ofPattern("xxx", Locale.ROOT)

    fun stamp(file: File, displayName: String, zone: ZoneId) {
        val extension = displayName.substringAfterLast('.').lowercase()
        if (extension != "jpg" && extension != "jpeg") return
        val exif = ExifInterface(file)
        val make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty().trim()
        val djiMake = make.equals("DJI", ignoreCase = true) || make.startsWith("DJI ", ignoreCase = true)
        if (!djiMake && CameraDetector.fromFileName(displayName) != CameraKind.DJI) return

        val original = readDate(exif, ExifInterface.TAG_DATETIME_ORIGINAL)
        val originalOffset = readOffset(exif, ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
        if (original != null && originalOffset != null && originalOffset != ZoneOffset.UTC) return

        val modified = readDate(exif, ExifInterface.TAG_DATETIME)
        val recorded = original ?: modified
        val offset = originalOffset.takeIf { original != null }
            ?: readOffset(exif, ExifInterface.TAG_OFFSET_TIME).takeIf { recorded == modified }

        val named = CaptureDateResolver.localDateTimeFromFileName(displayName)
        val namedInZone = named?.atZone(zone)
        val namedInUtc = namedInZone?.withZoneSameInstant(ZoneOffset.UTC)?.toLocalDateTime()
        // Compare with the camera's filename before reinterpreting an explicit UTC offset.
        val capture = when {
            recorded == null -> namedInZone?.toOffsetDateTime() ?: return
            offset != null && offset != ZoneOffset.UTC -> recorded.atOffset(offset)
            namedInZone != null && recorded == namedInUtc -> namedInZone.toOffsetDateTime()
            offset == null || recorded == named -> recorded.atZone(zone).toOffsetDateTime()
            else -> recorded.atOffset(offset)
        }
        val encodedOffset = exifOffset.format(capture)
        if (original == capture.toLocalDateTime() &&
            exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL) == encodedOffset
        ) return

        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, exifDate.format(capture))
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, encodedOffset)
        exif.saveAttributes()
    }

    private fun readDate(exif: ExifInterface, tag: String): LocalDateTime? =
        exif.getAttribute(tag)?.let { runCatching { LocalDateTime.parse(it, exifDate) }.getOrNull() }

    private fun readOffset(exif: ExifInterface, tag: String): ZoneOffset? =
        exif.getAttribute(tag)?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
}
