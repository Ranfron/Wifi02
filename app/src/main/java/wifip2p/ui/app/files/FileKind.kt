package wifip2p.ui.app.files

import wifip2p.ui.app.transfer.FileNames
import java.util.Locale

/**
 * What a file is, for the icon and colour in the lists and for the categories of the picker.
 * Pure Kotlin (no Android classes), so it is unit-tested on the JVM.
 */
enum class FileKind {
    IMAGE, VIDEO, AUDIO, DOCUMENT, APK, ARCHIVE,

    /** An installed app (its APK is sent). */
    APP,
    OTHER;

    companion object {
        val APK_EXTENSIONS = setOf("apk", "xapk", "apks", "apkm")
        val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz")
        val DOCUMENT_EXTENSIONS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "rtf", "odt", "ods", "odp", "epub"
        )
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp")
        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "3gp", "avi", "mov", "m4v")
        private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")

        /** The kind of a file from its name (a path is fine) and, when known, its MIME type. */
        fun of(name: String, mime: String? = null): FileKind {
            val extension = FileNames.extensionOf(FileNames.leafOf(name))
            val type = (mime ?: "").lowercase(Locale.ROOT)
            return when {
                extension in APK_EXTENSIONS || type == "application/vnd.android.package-archive" -> APK
                extension in ARCHIVE_EXTENSIONS || type == "application/zip" -> ARCHIVE
                extension in DOCUMENT_EXTENSIONS || type == "application/pdf" || type.startsWith("text/") -> DOCUMENT
                type.startsWith("image/") || extension in IMAGE_EXTENSIONS -> IMAGE
                type.startsWith("video/") || extension in VIDEO_EXTENSIONS -> VIDEO
                type.startsWith("audio/") || extension in AUDIO_EXTENSIONS -> AUDIO
                else -> OTHER
            }
        }
    }
}
