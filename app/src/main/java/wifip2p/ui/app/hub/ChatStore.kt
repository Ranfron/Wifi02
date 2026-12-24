package wifip2p.ui.app.hub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Chat messages, kept on this phone until the person deletes them. */
object ChatStore {
    data class Msg(val id: String, val peer: String, val out: Boolean, val text: String, val time: Long, val sent: Boolean)

    const val DELETE = "::wfp-del:"
    const val CLEAR = "::wfp-clear:"

    private const val FILE = "::file:"
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var saving = false
    private var list: MutableList<Msg>? = null

    /** A photo or file bubble: the name, then where it is on this phone. */
    fun fileText(name: String, location: String) = "$FILE$name\n$location"

    /** Name and location, or null for an ordinary message. */
    fun fileOf(text: String): Pair<String, String>? =
        if (!text.startsWith(FILE)) null else text.removePrefix(FILE).substringBefore('\n') to text.substringAfter('\n')

    /** The part of a message that is the same on both phones. */
    private fun shared(text: String) = fileOf(text)?.first ?: text

    /** Called (on any thread) after a change. */
    @Volatile
    var onChange: (() -> Unit)? = null

    private fun file(c: Context) = File(c.filesDir, "chat.json")

    @Synchronized
    fun all(c: Context): List<Msg> = ArrayList(load(c))

    private fun load(c: Context): MutableList<Msg> = list ?: runCatching {
        val a = JSONArray(file(c).readText())
        MutableList(a.length()) {
            val o = a.getJSONObject(it)
            Msg(o.getString("i"), o.getString("p"), o.getBoolean("o"), o.getString("t"), o.getLong("d"), o.getBoolean("s"))
        }
    }.getOrDefault(mutableListOf()).also { list = it }

    @Synchronized
    fun edit(c: Context, change: (MutableList<Msg>) -> Unit) {
        val items = load(c)
        change(items)
        while (items.size > 1000) items.removeAt(0)
        // written off the transfer threads, many changes at once, so that files are not slowed down
        if (!saving) {
            saving = true
            io.execute { save(c.applicationContext) }
        }
        onChange?.invoke()
    }

    private fun save(c: Context) {
        runCatching { Thread.sleep(300) }
        val copy = synchronized(this) {
            saving = false
            ArrayList(load(c))
        }
        val a = JSONArray()
        for (m in copy) a.put(JSONObject().put("i", m.id).put("p", m.peer).put("o", m.out).put("t", m.text).put("d", m.time).put("s", m.sent))
        runCatching { file(c).writeText(a.toString()) }
    }

    private fun names(c: Context) = c.getSharedPreferences("chat_names", Context.MODE_PRIVATE)

    fun setName(c: Context, peer: String, name: String) = names(c).edit().putString(peer, name).apply()

    fun name(c: Context, peer: String): String = names(c).getString(peer, null) ?: peer

    fun add(c: Context, m: Msg) = edit(c) { it.add(m) }

    /** A message that failed becomes a waiting one, to be sent again. */
    fun retag(c: Context, id: String) = edit(c) { l ->
        val i = l.indexOfLast { it.id == id && it.out && !it.sent }
        if (i >= 0) l[i] = l[i].copy(id = "wait" + System.nanoTime())
    }

    fun markSent(c: Context, id: String) = edit(c) { l ->
        val i = l.indexOfLast { it.id == id }
        if (i >= 0) l[i] = l[i].copy(sent = true)
    }

    /** What to send so the other phone deletes its copy of [m]. */
    fun deleteCommand(m: Msg) = DELETE + (if (m.out) "0:" else "1:") + shared(m.text).hashCode()

    /** True if [text] was a delete command from [peer] (and has been carried out). */
    private fun erase(c: Context, location: String) {
        runCatching {
            val uri = android.net.Uri.parse(location)
            if (uri.scheme != "content") {
                java.io.File(uri.path ?: location).delete()
            } else if (android.provider.DocumentsContract.isDocumentUri(c, uri)) {
                android.provider.DocumentsContract.deleteDocument(c.contentResolver, uri)
            } else {
                c.contentResolver.delete(uri, null, null)
            }
            Unit
        }
    }

    fun obey(c: Context, peer: String, text: String): Boolean {
        if (text.startsWith(CLEAR)) {
            edit(c) { l -> l.removeAll { it.peer == peer } }
            return true
        }
        if (!text.startsWith(DELETE)) return false
        val parts = text.removePrefix(DELETE).split(':')
        edit(c) { l ->
            val i = l.indexOfLast {
                it.peer == peer && it.out == (parts.getOrNull(0) == "1") && shared(it.text).hashCode().toString() == parts.getOrNull(1)
            }
            if (i >= 0) {
                val gone = l.removeAt(i)
                // "delete for both": the file that was received from that phone goes too
                if (!gone.out) fileOf(gone.text)?.let { erase(c, it.second) }
            }
        }
        return true
    }
}
