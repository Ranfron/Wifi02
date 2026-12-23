package wifip2p.ui.app.ui

import wifip2p.ui.app.transfer.Formatters
import wifip2p.ui.app.transfer.FileState
import wifip2p.ui.app.hub.HubState
import wifip2p.ui.app.hub.Direction
import kotlinx.coroutines.launch
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import wifip2p.ui.app.R
import wifip2p.ui.app.hub.ChatStore
import wifip2p.ui.app.hub.SendItem
import wifip2p.ui.app.storage.FileOpener
import wifip2p.ui.app.transferHub
import java.io.File
import java.util.Date

/** A messenger-style chat: bubbles by day, saved history, readable offline, delete here or on both. */
class ChatActivity : AppCompatActivity() {
    private lateinit var column: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var name: TextView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private val hub get() = transferHub()
    private val thumbs = HashMap<String, Bitmap?>()
    private var chosen: String? = null
    private var shownStatus = ""

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        for (uri in uris) {
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        if (uris.isNotEmpty()) hub.enqueueItems(uris.map { SendItem(it) })
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = online().toString()
            if (now != shownStatus) show()
            scroll.postDelayed(this, 1_000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** The connected phone, or else the one of the newest message. */
    private fun peer() = chosen ?: hub.chatPeer.ifEmpty { ChatStore.all(this).lastOrNull()?.peer.orEmpty() }

    private fun online() = hub.chatPeer.isNotEmpty() && hub.chatPeer == peer()

    private fun quiet(radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(getColor(R.color.card_bg))
    }

    private fun flat(label: String, onTap: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { onTap() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { hub.state.collect { renderLive(it) } } }
        chosen = intent.getStringExtra("peer")
        name = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
        }
        status = TextView(this).apply { textSize = 13f }
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = getDrawable(R.drawable.bg_header)
            setPadding(dp(12), dp(10), dp(8), dp(10))
            addView(avatar, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(name)
                addView(status)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(flat(getString(R.string.chat_list)) { choose() }.apply { setTextColor(getColor(R.color.action_fg)) })
            addView(flat(getString(R.string.chat_clear)) { askClear() }.apply { setTextColor(getColor(R.color.action_fg)) })
        }
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(12))
        }
        scroll = ScrollView(this).apply {
            addView(column)
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(getColor(R.color.chat_sheet))
            }
            clipToOutline = true
        }
        input = EditText(this).apply {
            maxLines = 5
            background = null
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val attach = flat("\ud83d\udcce") { if (online()) picker.launch(arrayOf("*/*")) else offline() }
        val send = TextView(this).apply {
            text = "\u27a4"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.action_bg))
            }
            setOnClickListener { sendNow() }
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = quiet(30) // one capsule for clip, text and send
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(attach)
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(send, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(8) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(head)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })
            addView(resumeBar)
            addView(bar)
        })
    }

    private fun sendNow() {
        val text = input.text.toString().trim()
        val who = peer()
        if (text.isEmpty()) return
        if (online()) {
            hub.sendText(text)
        } else if (who.isNotEmpty()) {
            // kept with a waiting mark, and sent when that phone is connected again
            ChatStore.add(this, ChatStore.Msg("wait${System.nanoTime()}", who, true, text, System.currentTimeMillis(), false))
        } else {
            offline()
            return
        }
        input.text.clear()
    }

    override fun onStart() {
        super.onStart()
        ChatStore.onChange = { runOnUiThread { show() } }
        hub.flushChat()
        show()
        scroll.post(tick)
    }

    override fun onStop() {
        ChatStore.onChange = null
        scroll.removeCallbacks(tick)
        super.onStop()
    }

    private fun day(time: Long): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = time }
        val today = java.util.Calendar.getInstance()
        val yesterday = (today.clone() as java.util.Calendar).apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
        fun same(a: java.util.Calendar, b: java.util.Calendar) =
            a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)
        return when {
            same(cal, today) -> getString(R.string.chat_today)
            same(cal, yesterday) -> getString(R.string.chat_yesterday)
            else -> DateUtils.formatDateTime(this, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR)
        }
    }

    private val resumeBar by lazy {
        com.google.android.material.button.MaterialButton(this).apply {
            isAllCaps = false
            visibility = View.GONE
        }
    }

    /** Files for this phone that stopped half way: they continue from where they were. */
    private fun refreshResume() {
        hub.loadRecords { records ->
            val name = ChatStore.name(this, peer())
            val stopped = records.unfinished.filter {
                it.outgoing && it.state != wifip2p.ui.app.transfer.FileState.ACTIVE &&
                    it.state != wifip2p.ui.app.transfer.FileState.QUEUED &&
                    (if (online()) !it.ownedByOtherPhone else it.peerName == name)
            }
            resumeBar.visibility = if (stopped.isEmpty()) View.GONE else View.VISIBLE
            resumeBar.text = "\u21bb Resume (${stopped.size})"
            resumeBar.setOnClickListener {
                AlertDialog.Builder(this).setTitle("Resume").setItems(stopped.map { it.name }.toTypedArray()) { _, i ->
                    if (online()) hub.resume(stopped[i].key) else offline()
                }.show()
            }
        }
    }

    private var shownCount = -1
    private val avatar by lazy {
        TextView(this).apply {
            textSize = 19f
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.action_fg))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.action_badge))
            }
        }
    }

    private fun show() {
        refreshResume()
        val who = peer()
        val on = online()
        shownStatus = on.toString()
        name.text = if (who.isEmpty()) getString(R.string.chat_title) else ChatStore.name(this, who)
        avatar.text = name.text.toString().take(1).uppercase()
        name.typeface = android.graphics.Typeface.DEFAULT_BOLD
        name.setTextColor(getColor(R.color.action_fg))
        status.text = if (on) "\u25cf " + getString(R.string.chat_status_on) else "\u25cb " + getString(R.string.chat_status_off)
        status.setTextColor(if (on) 0xFF7CFFCB.toInt() else 0xCCFFFFFF.toInt())
        input.hint = getString(if (on) R.string.chat_hint else R.string.chat_hint_off)
        column.removeAllViews()
        (live.parent as? android.view.ViewGroup)?.removeView(live)
        val time = DateFormat.getTimeFormat(this)
        var lastDay = ""
        val messages = ChatStore.all(this).filter { it.peer == who }
        if (messages.isEmpty()) {
            column.addView(TextView(this).apply {
                text = getString(R.string.chat_empty)
                gravity = Gravity.CENTER
                setPadding(0, dp(48), 0, 0)
            })
        }
        var previous: Boolean? = null
        for (m in messages) {
            val d = day(m.time)
            if (d != lastDay) {
                lastDay = d
                column.addView(TextView(this).apply {
                    text = d
                    textSize = 12f
                    gravity = Gravity.CENTER
                    background = quiet(12)
                    setPadding(dp(12), dp(3), dp(12), dp(3))
                }, LinearLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(10)
                })
            }
            column.addView(bubble(m, time.format(Date(m.time)), on), LinearLayout.LayoutParams(-2, -2).apply {
                gravity = if (m.out) Gravity.END else Gravity.START
                topMargin = dp(if (previous == m.out) 3 else 10) // one sender's run stays together
                if (m.out) marginStart = dp(48) else marginEnd = dp(48)
            })
            previous = m.out
        }
        // only a message that just arrived pops in
        if (shownCount in 0 until messages.size) column.getChildAt(column.childCount - 1)?.apply {
            scaleX = 0.85f
            scaleY = 0.85f
            animate().scaleX(1f).scaleY(1f).setInterpolator(android.view.animation.OvershootInterpolator()).start()
        }
        shownCount = messages.size
        column.addView(live)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private val live by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
    private val liveRows = HashMap<Long, Triple<LinearLayout, TextView, android.widget.ProgressBar>>()

    /** Files on their way, shown in the chat itself with progress and cancel. */
    private fun renderLive(state: HubState) {
        val items = if (!online()) emptyList() else state.items.filter {
            it.preview == null && (it.state == FileState.QUEUED || it.state == FileState.ACTIVE)
        }
        liveRows.keys.filter { id -> items.none { it.id == id } }.forEach { id -> liveRows.remove(id)?.let { live.removeView(it.first) } }
        var added = false
        for (item in items) {
            val out = item.direction == Direction.OUT
            val row = liveRows.getOrPut(item.id) { added = true; liveRow(item.id, out) }
            val active = (if (out) state.activeOut else state.activeIn)?.takeIf { it.itemId == item.id }
            val percent = if (active != null && active.fileSize > 0) (active.fileBytes * 100 / active.fileSize).toInt() else 0
            val detail = if (active != null) "$percent% \u00b7 ${Formatters.speed(active.bytesPerSecond)}" else "\u2026"
            row.second.text = (if (out) "\u2191 " else "\u2193 ") + item.name + "\n" + detail
            row.third.progress = percent
        }
        if (added) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun liveRow(id: Long, out: Boolean): Triple<LinearLayout, TextView, android.widget.ProgressBar> {
        val label = TextView(this).apply {
            textSize = 14f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val stop = TextView(this).apply {
            text = "\u2715"
            textSize = 20f
            setPadding(dp(16), dp(12), dp(4), dp(12))
            contentDescription = getString(android.R.string.cancel)
            setOnClickListener {
                val state = hub.state.value
                val running = (if (out) state.activeOut else state.activeIn)?.itemId == id
                if (out && !running) hub.cancelQueued(id) else if (out) hub.cancelOut() else hub.cancelIn()
            }
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(label)
        info.addView(bar, LinearLayout.LayoutParams(-1, -2))
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(10), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(getColor(R.color.card_bg))
                setStroke(dp(1), getColor(R.color.card_stroke))
            }
        }
        row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(stop)
        live.addView(row, LinearLayout.LayoutParams(dp(280), -2).apply {
            gravity = if (out) Gravity.END else Gravity.START
            topMargin = dp(6)
        })
        return Triple(row, label, bar)
    }

    private fun bubble(m: ChatStore.Msg, clock: String, on: Boolean): View {
        val file = ChatStore.fileOf(m.text)
        val ink = if (m.out) 0xFFFFFFFF.toInt() else null
        val body = TextView(this).apply {
            textSize = 16f
            ink?.let { setTextColor(it) }
            text = file?.let { "\ud83d\udcc4 " + it.first } ?: m.text
            if (file != null) {
                val (fileName, location) = file
                if (fileName.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "heic")) {
                    thumb(location)?.let {
                        val picture = BitmapDrawable(resources, it)
                        val w = dp(220)
                        picture.setBounds(0, 0, w, w * it.height / maxOf(1, it.width))
                        setCompoundDrawables(null, picture, null, null)
                    }
                }
                setOnClickListener { FileOpener.open(context, location, fileName) }
            }
        }
        val mark = when {
            !m.out -> ""
            m.sent -> "  \u2713\u2713"
            on -> "  \u23f3 ${getString(R.string.chat_queued)}"
            else -> "  \u23f3 ${getString(R.string.chat_waiting)}"
        }
        val meta = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.END
            text = clock + mark
            if (ink != null) setTextColor(0xB3FFFFFF.toInt()) else alpha = 0.65f
        }
        val big = dp(22).toFloat()
        val small = dp(6).toFloat()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(9), dp(14), dp(7))
            background = GradientDrawable().apply {
                cornerRadii = if (m.out) floatArrayOf(big, big, big, big, small, small, big, big) else floatArrayOf(big, big, big, big, big, big, small, small)
                setColor(getColor(if (m.out) R.color.action_bg else R.color.card_bg))
                if (!m.out) setStroke(dp(1), getColor(R.color.card_stroke))
            }
            addView(body)
            addView(meta)
            setOnLongClickListener {
                menu(m)
                true
            }
        }
    }

    /** The small picture of a photo; null until it is read (the list is then drawn again). */
    private fun thumb(location: String): Bitmap? {
        if (location in thumbs) return thumbs[location]
        thumbs[location] = null
        Thread {
            val picture = runCatching {
                fun open() = if (location.startsWith("content:")) {
                    contentResolver.openInputStream(Uri.parse(location))!!
                } else {
                    File(location).inputStream()
                }
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                open().use { BitmapFactory.decodeStream(it, null, options) }
                options.inSampleSize = maxOf(1, options.outWidth / dp(220))
                options.inJustDecodeBounds = false
                open().use { BitmapFactory.decodeStream(it, null, options) }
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

    private fun offline() = Toast.makeText(this, R.string.chat_need_connection, Toast.LENGTH_LONG).show()

    /** Every phone there are messages with; readable without any connection. */
    private fun choose() {
        val last = ChatStore.all(this).associateBy { it.peer }.values.sortedByDescending { it.time }
        val rows = last.map { ChatStore.name(this, it.peer) + "\n" + (ChatStore.fileOf(it.text)?.first ?: it.text).take(40) }
        AlertDialog.Builder(this).setTitle(R.string.chat_list).setItems(rows.toTypedArray()) { _, i ->
            chosen = last[i].peer
            show()
        }.show()
    }

    private fun menu(m: ChatStore.Msg) {
        val items = arrayOf(getString(R.string.chat_copy), getString(R.string.chat_delete_me), getString(R.string.chat_delete_both))
        AlertDialog.Builder(this).setItems(items) { _, which ->
            when {
                which == 0 -> getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("chat", ChatStore.fileOf(m.text)?.first ?: m.text))
                which == 2 && !(hub.chatPeer == m.peer) -> offline()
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
