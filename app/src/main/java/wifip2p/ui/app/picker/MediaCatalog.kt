package wifip2p.ui.app.picker

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import wifip2p.ui.app.files.FileKind
import wifip2p.ui.app.hub.SendItem
import wifip2p.ui.app.transfer.FileNames
import java.util.Locale

/**
 * The files of the phone sorted into the picker's tabs, read from the MediaStore index (fast, newest first). The
 * app has "All files access", so the index also lists documents, APKs and archives, not only media.
 */
object MediaCatalog {

    private const val MAX_RECENT = 300
    private const val MAX_MEDIA = 6_000
    private const val MAX_OTHER = 3_000

    /** Never worth offering: temporary and half-downloaded files. */
    private val JUNK_EXTENSIONS = setOf("tmp", "temp", "part", "crdownload", "download", "cache", "nomedia")

    private val PROJECTION = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.MIME_TYPE,
        MediaStore.Files.FileColumns.DATE_MODIFIED,
        MediaStore.Files.FileColumns.MEDIA_TYPE
    )

    /** Blocking: call it from a worker thread. Throws SecurityException when the storage permission is missing. */
    fun load(context: Context, category: PickCategory): List<PickItem> {
        if (category == PickCategory.APPS) {
            return AppCatalog.load(context)
        }
        val args = ArrayList<String>()
        val selection = StringBuilder("${MediaStore.Files.FileColumns.SIZE} > 0")
        val limit: Int
        when (category) {
            PickCategory.RECENT -> {
                selection.append(" AND ${MediaStore.Files.FileColumns.DISPLAY_NAME} NOT LIKE '.%'")
                limit = MAX_RECENT
            }

            PickCategory.PHOTOS -> {
                selection.append(" AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}")
                limit = MAX_MEDIA
            }

            PickCategory.VIDEOS -> {
                selection.append(" AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}")
                limit = MAX_MEDIA
            }

            PickCategory.AUDIO -> {
                selection.append(" AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO}")
                limit = MAX_MEDIA
            }

            PickCategory.DOCUMENTS -> {
                selection.append(" AND ").append(extensionClause(FileKind.DOCUMENT_EXTENSIONS, args))
                limit = MAX_OTHER
            }

            PickCategory.APKS -> {
                selection.append(" AND ").append(extensionClause(FileKind.APK_EXTENSIONS, args))
                limit = MAX_OTHER
            }

            PickCategory.ARCHIVES -> {
                selection.append(" AND ").append(extensionClause(FileKind.ARCHIVE_EXTENSIONS, args))
                limit = MAX_OTHER
            }

            PickCategory.APPS -> limit = 0
        }

        val collection = MediaStore.Files.getContentUri("external")
        val result = ArrayList<PickItem>()
        val cursor = context.contentResolver.query(
            collection, PROJECTION, selection.toString(), args.toTypedArray(),
            "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
        ) ?: return result
        cursor.use { rows ->
            while (rows.moveToNext() && result.size < limit) {
                val id = rows.getLong(0)
                val name = rows.getString(1) ?: continue
                if (name.startsWith(".") || FileNames.extensionOf(name) in JUNK_EXTENSIONS) {
                    continue
                }
                val size = rows.getLong(2)
                val mime = rows.getString(3)
                val modified = rows.getLong(4) * 1000L
                val kind = when (rows.getInt(5)) {
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> FileKind.IMAGE
                    MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> FileKind.VIDEO
                    MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> FileKind.AUDIO
                    else -> FileKind.of(name, mime)
                }
                val uri: Uri = ContentUris.withAppendedId(collection, id)
                result.add(
                    PickItem(
                        id = "m:$id",
                        name = name,
                        size = size,
                        modifiedMillis = modified,
                        kind = kind,
                        thumbnail = if (kind == FileKind.IMAGE || kind == FileKind.VIDEO) uri else null,
                        parts = listOf(SendItem(uri))
                    )
                )
            }
        }
        return result
    }

    /** `(name LIKE '%.pdf' OR name LIKE '%.docx' ...)`; SQLite's LIKE ignores the case of ASCII letters. */
    private fun extensionClause(extensions: Collection<String>, args: MutableList<String>): String {
        val column = MediaStore.Files.FileColumns.DISPLAY_NAME
        return extensions.joinToString(" OR ", "(", ")") { extension ->
            args.add("%." + extension.lowercase(Locale.ROOT))
            "$column LIKE ?"
        }
    }
}
