package wifip2p.ui.app.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import wifip2p.ui.app.R
import wifip2p.ui.app.hub.ChatStore
import wifip2p.ui.app.transferHub

/** A messenger-style chat with the connected phone: bubbles, saved history, delete here or on both. */
class ChatActivity : AppCompatActivity() {
    private lateinit var column: LinearLayout
    private lateinit var scroll: ScrollView
    private val hub get() = transferHub()
    private val thumbs = HashMap<String, android.graphics.Bitmap?>()

    private val picker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        for (uri in uris) {
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        if (uris.isNotEmpty()) hub.enqueueItems(uris.map { wifip2p.ui.app.hub.SendItem(it) })
    }

    /** The small picture of a photo; null until it is read (the list is then drawn again). */
    private fun thumb(location: String): android.graphics.Bitmap? {
        if (location in thumbs) return thumbs[location]
        thumbs[location] = null
        Thread {
            val picture = runCatching {
                fun open() = if (location.startsWith("content:")) {
                    contentResolver.openInputStream(android.net.Uri.parse(location))!!
                } else {
                    java.io.File(location).inputStream()
                }
                val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                open().use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
                options.inSampleSize = maxOf(1, options.outWidth / dp(220))
                options.inJustDecodeBounds = false
                open().use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
            }.getOrNull()
            if (picture != null) {
                runOnUiThread {
                    thumbs[location] = picture
                    show()
                }
            }
        }.start()
        return null
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** The connected phone, or else the one of the newest message. */
    private var chosen: String? = null

    private fun peer() = chosen ?: hub.chatPeer.ifEmpty { ChatStore.all(this).lastOrNull()?.peer.orEmpty() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        chosen = intent.getStringExtra("peer")
        title = getString(R.string.chat_title)
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(this).apply { addView(column) }
        val input = EditText(this).apply {
            setHint(R.string.chat_hint)
            maxLines = 5
        }
        val send = Button(this).apply {
            setText(R.string.chat_send)
            setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setOnClickListener
                if (hub.chatPeer.isEmpty() || hub.chatPeer != peer()) {
                    val who = peer()
                    if (who.isEmpty()) {
                        offline()
                    } else {
                        // shown with a waiting mark and sent when that phone connects again
                        ChatStore.add(context, ChatStore.Msg("wait${System.currentTimeMillis()}", who, true, text, System.currentTimeMillis(), false))
                        input.text.clear()
                    }
                } else {
                    hub.sendText(text)
                    input.text.clear()
                }
            }
        }
        val attach = Button(this).apply {
            text = "\ud83d\udcce"
            setOnClickListener { if (hub.chatPeer.isEmpty() || hub.chatPeer != peer()) offline() else picker.launch(arrayOf("*/*")) }
        }
        val bar = LinearLayout(this).apply {
            addView(attach, LinearLayout.LayoutParams(dp(56), -2))
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(send)
        }
        val clear = Button(this).apply {
            setText(R.string.chat_clear)
            setOnClickListener { askClear() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(LinearLayout(context).apply {
                addView(Button(context).apply {
                    setText(R.string.chat_list)
                    setOnClickListener { choose() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(clear)
            })
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(bar)
        })
    }

    override fun onStart() {
        super.onStart()
        ChatStore.onChange = { runOnUiThread { show() } }
        show()
    }

    override fun onStop() {
        ChatStore.onChange = null
        super.onStop()
    }

    /** Every phone there are messages with; readable without any connection. */
    private fun choose() {
        val last = ChatStore.all(this).associateBy { it.peer }.values.sortedByDescending { it.time }
        val rows = last.map {
            ChatStore.name(this, it.peer) + "\n" + (ChatStore.fileOf(it.text)?.first ?: it.text).take(40)
        }
        AlertDialog.Builder(this).setTitle(R.string.chat_list).setItems(rows.toTypedArray()) { _, i ->
            chosen = last[i].peer
            show()
        }.show()
    }

    private fun show() {
        val who = peer()
        title = if (who.isEmpty()) getString(R.string.chat_title) else ChatStore.name(this, who)
        val time = android.text.format.DateFormat.getTimeFormat(this)
        column.removeAllViews()
        for (m in ChatStore.all(this).filter { it.peer == who }) {
            val mark = if (!m.out) "" else if (m.sent) "  \u2713\u2713" else "  \u23f3"
            val bubble = TextView(this).apply {
                val file = ChatStore.fileOf(m.text)
                if (file != null) {
                    val (name, location) = file
                    if (name.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "heic")) {
                        thumb(location)?.let {
                            val picture = android.graphics.drawable.BitmapDrawable(resources, it)
                            val w = dp(220)
                            picture.setBounds(0, 0, w, w * it.height / maxOf(1, it.width))
                            setCompoundDrawables(null, picture, null, null)
                        }
                    }
                    setOnClickListener { wifip2p.ui.app.storage.FileOpener.open(context, location, name) }
                }
                text = (file?.let { "\ud83d\udcc4 " + it.first } ?: m.text) + "\n" + time.format(java.util.Date(m.time)) + mark
                textSize = 16f
                setTextColor(0xFF111111.toInt())
                setPadding(dp(12), dp(8), dp(12), dp(8))
                maxWidth = resources.displayMetrics.widthPixels * 4 / 5
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor((if (m.out) 0xFFDCF8C6 else 0xFFEDEDED).toInt())
                }
                setOnLongClickListener {
                    menu(m)
                    true
                }
            }
            column.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = if (m.out) Gravity.END else Gravity.START
                topMargin = dp(6)
            })
        }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun offline() = android.widget.Toast.makeText(this, R.string.chat_need_connection, android.widget.Toast.LENGTH_LONG).show()

    private fun menu(m: ChatStore.Msg) {
        val items = arrayOf(getString(R.string.chat_copy), getString(R.string.chat_delete_me), getString(R.string.chat_delete_both))
        AlertDialog.Builder(this).setItems(items) { _, which ->
            when {
                which == 0 -> getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("chat", ChatStore.fileOf(m.text)?.first ?: m.text))
                which == 2 && hub.chatPeer != m.peer -> offline()
                else -> {
                    if (which == 2) hub.sendText(ChatStore.deleteCommand(m))
                    ChatStore.edit(this) { it.remove(m) }
                }
            }
        }.show()
    }

    private fun askClear() {
        val who = peer()
        val items = arrayOf(getString(R.string.chat_delete_me), getString(R.string.chat_delete_both))
        AlertDialog.Builder(this).setTitle(R.string.chat_clear).setItems(items) { _, which ->
            if (which == 1 && hub.chatPeer != who) {
                offline()
            } else {
                if (which == 1) hub.sendText(ChatStore.CLEAR)
                ChatStore.edit(this) { l -> l.removeAll { it.peer == who } }
            }
        }.show()
    }
}
