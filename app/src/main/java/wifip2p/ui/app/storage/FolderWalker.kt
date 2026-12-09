package wifip2p.ui.app.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import wifip2p.ui.app.hub.SendItem
import wifip2p.ui.app.transfer.FileNames
import java.io.IOException

/**
 * Lists every file of a folder the user picked with the system folder picker (a "tree" Uri), together with
 * its path inside that folder. The receiver rebuilds the same folders. Hidden entries (names starting with
 * a dot) are skipped; empty folders are not sent (the protocol carries files only).
 */
object FolderWalker {

    class Scan(val rootName: String, val items: List<SendItem>, val truncated: Boolean)

    const val MAX_FILES = 20_000

    private val COLUMNS = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )

    /** Blocking: call it from a worker thread. */
    @Throws(IOException::class)
    fun scan(context: Context, tree: Uri, maxFiles: Int = MAX_FILES): Scan {
        val resolver = context.contentResolver
        val rootId = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (e: IllegalArgumentException) {
            throw IOException("This is not a folder", e)
        }
        val rootName = FileNames.sanitize(
            displayName(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, rootId)) ?: "Folder"
        )
        val items = ArrayList<SendItem>()
        var truncated = false
        // depth first, without recursion: (document id of a folder, its path)
        val pending = ArrayList<Pair<String, String>>()
        pending.add(rootId to rootName)
        while (pending.isNotEmpty() && !truncated) {
            val (folderId, folderPath) = pending.removeAt(pending.lastIndex)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
            val cursor = try {
                resolver.query(children, COLUMNS, null, null, null)
            } catch (_: Exception) {
                null
            } ?: continue
            cursor.use { rows ->
                while (rows.moveToNext()) {
                    val documentId = rows.getString(0) ?: continue
                    val name = rows.getString(1) ?: continue
                    if (name.startsWith(".")) {
                        continue
                    }
                    val path = folderPath + "/" + FileNames.sanitize(name)
                    if (rows.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        pending.add(documentId to path)
                    } else if (items.size >= maxFiles) {
                        truncated = true
                        break
                    } else {
                        items.add(SendItem(DocumentsContract.buildDocumentUriUsingTree(tree, documentId), path))
                    }
                }
            }
        }
        return Scan(rootName, items.sortedBy { it.name }, truncated)
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { rows ->
            if (rows.moveToFirst()) rows.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }
}
