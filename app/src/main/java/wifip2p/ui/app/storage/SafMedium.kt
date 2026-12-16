package wifip2p.ui.app.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import wifip2p.ui.app.transfer.Medium
import wifip2p.ui.app.util.Settings
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Receives into a folder the person chose (Settings > Save folder): an SD card, a folder in another storage app, anywhere
 * Android's folder picker can reach. Works on the document the picker gave out, by file descriptor, so the bytes go
 * straight to the file - there is no copy at the end: the partial file is only renamed when the file is complete.
 * References to items are document Uri strings and do not depend on the folder still being the chosen one.
 */
class SafMedium(private val context: Context) : Medium {

    private val resolver get() = context.contentResolver

    /** The document of the chosen folder, or null when no folder is chosen or its permission is gone. */
    private fun parent(): Uri? {
        val tree = Settings.saveTree(context) ?: return null
        val treeUri = Uri.parse(tree)
        val permitted = resolver.persistedUriPermissions.any { it.uri == treeUri && it.isWritePermission }
        if (!permitted) {
            return null
        }
        return try {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        } catch (_: Exception) {
            null
        }
    }

    /** True when files can be received into the chosen folder right now. */
    fun available(): Boolean = parent() != null

    @Suppress("DEPRECATION")
    override fun freeSpace(): Long {
        val tree = Settings.saveTree(context) ?: return Long.MAX_VALUE
        // the folders of the phone's own storage can be measured; for anything else the write itself will tell
        return try {
            val id = DocumentsContract.getTreeDocumentId(Uri.parse(tree))
            if (id.startsWith("primary:")) Environment.getExternalStorageDirectory().usableSpace else Long.MAX_VALUE
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    @Throws(IOException::class)
    override fun createPartial(name: String, mimeType: String): String {
        val parent = parent() ?: throw IOException("The chosen save folder is not available any more")
        val partial = ".wifip2p-" + java.lang.Long.toString(System.nanoTime(), 36) + ".part"
        val uri = try {
            DocumentsContract.createDocument(resolver, parent, "application/octet-stream", partial)
        } catch (e: Exception) {
            throw IOException("Cannot create a file in the save folder: ${e.message}", e)
        } ?: throw IOException("Cannot create a file in the save folder")
        return uri.toString()
    }

    override fun storedSize(ref: String): Long = try {
        resolver.query(Uri.parse(ref), arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }

    @Throws(IOException::class)
    override fun readPrefix(ref: String, length: Long, sink: (ByteArray, Int, Int) -> Unit) {
        val input = resolver.openInputStream(Uri.parse(ref)) ?: throw IOException("Cannot read the stored part")
        input.use { stream ->
            val buffer = ByteArray(64 * 1024)
            var left = length
            while (left > 0) {
                val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) {
                    throw IOException("The stored part is shorter than expected")
                }
                sink(buffer, 0, n)
                left -= n
            }
        }
    }

    @Throws(IOException::class)
    override fun openAt(ref: String, offset: Long): OutputStream {
        val uri = Uri.parse(ref)
        val pfd = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (e: Exception) {
            null
        }
        if (pfd == null) {
            // a provider that cannot do "rw" (some cloud folders): only a fresh file is possible
            if (offset != 0L) {
                throw IOException("This folder cannot continue a part of a file")
            }
            return resolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot write to the save folder")
        }
        val out = FileOutputStream(pfd.fileDescriptor)
        try {
            out.channel.truncate(offset)
            out.channel.position(offset)
        } catch (e: Exception) {
            try { out.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
            throw IOException("Cannot position in the save folder: ${e.message}", e)
        }
        return object : OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun close() {
                try {
                    out.close()
                } finally {
                    pfd.close()
                }
            }
        }
    }

    @Throws(IOException::class)
    override fun complete(ref: String, name: String): String {
        val uri = Uri.parse(ref)
        var last: Exception? = null
        for (n in 0..MAX_RENAMES) {
            val candidate = if (n == 0) name else numbered(name, n)
            try {
                val renamed = DocumentsContract.renameDocument(resolver, uri, candidate)
                if (renamed != null) {
                    return renamed.toString()
                }
            } catch (e: Exception) {
                last = e // most often: a file of that name is already there - the next number is tried
            }
        }
        throw IOException("Cannot give the file its name in the save folder: ${last?.message}", last)
    }

    override fun exists(location: String): Boolean = try {
        resolver.query(Uri.parse(location), arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
            it.count > 0
        } ?: false
    } catch (_: Exception) {
        false
    }

    override fun delete(ref: String) {
        try {
            DocumentsContract.deleteDocument(resolver, Uri.parse(ref))
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val MAX_RENAMES = 200

        /** "photo.jpg" + 2 -> "photo (2).jpg". */
        fun numbered(name: String, n: Int): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0 && name.length - dot <= 8) {
                name.substring(0, dot) + " ($n)" + name.substring(dot)
            } else {
                "$name ($n)"
            }
        }
    }
}
