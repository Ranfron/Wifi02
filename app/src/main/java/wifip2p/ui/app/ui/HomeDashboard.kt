package wifip2p.ui.app.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import wifip2p.ui.app.R
import wifip2p.ui.app.hub.ChatStore
import wifip2p.ui.app.hub.Phase
import wifip2p.ui.app.hub.Role
import wifip2p.ui.app.storage.FileOpener
import wifip2p.ui.app.transfer.LiveStats
import wifip2p.ui.app.transferHub
import java.util.Locale

/** Top of the home screen: the link to the other phone, then everything that works without one. */
class HomeDashboard(private val activity: MainActivity, private val openSession: () -> Unit) {

    val view = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var shown = ""

    private val tick = object : Runnable {
        override fun run() {
            // while a file moves the screen stays on, so that Wi-Fi keeps its full-speed mode
            val moving = LiveStats.out.fresh || LiveStats.incoming.fresh
            if (moving) {
                activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            render()
            view.postDelayed(this, 1_000)
        }
    }

    fun start() {
        shown = ""
        view.removeCallbacks(tick)
        tick.run()
    }

    fun stop() {
        activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view.removeCallbacks(tick)
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun text(value: CharSequence, size: Float, bold: Boolean = false, color: Int? = null) = TextView(activity).apply {
        text = value
        textSize = size
        if (bold) typeface = Typeface.DEFAULT_BOLD
        color?.let { setTextColor(it) }
    }

    private fun box(fill: IntArray, radius: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR, fill).apply {
        cornerRadius = dp(radius).toFloat()
    }

    /** A see-through grey that sits well on light and dark themes. */
    private fun quiet() = box(intArrayOf(0x18808080, 0x18808080), 16)

    private fun add(child: View, top: Int = 12, parent: LinearLayout = view) {
        parent.addView(child, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun row(title: String, detail: String, onTap: () -> Unit) {
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = quiet()
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { onTap() }
        }
        line.addView(text(title, 15f, true))
        line.addView(text(detail, 13f).apply { maxLines = 1 })
        add(line, 6)
    }

    private fun chats(peer: String?) =
        activity.startActivity(Intent(activity, ChatActivity::class.java).putExtra("peer", peer))

    private fun render() {
        val hub = activity.transferHub()
        val state = hub.state.value
        val all = ChatStore.all(activity)
        val connected = state.phase == Phase.CONNECTED
        val peer = hub.chatPeer.let { if (it.isEmpty()) "" else ChatStore.name(activity, it) }
        val speed = listOf("\u2b06" to LiveStats.out, "\u2b07" to LiveStats.incoming)
            .filter { it.second.fresh }
            .joinToString("   ") { String.format(Locale.US, "%s %.1f MB/s", it.first, it.second.rates.sum()) }
        val paired = hub.rememberedPhones()
        val last = LiveStats.recent().firstOrNull()
        val signature = "$connected ${state.role} $peer $speed ${all.hashCode()} ${paired.size} $last"
        if (signature == shown) return
        shown = signature
        view.removeAllViews()

        // the status card
        val waiting = !connected && state.role != Role.NONE
        val colors = when {
            connected -> intArrayOf(0xFF06574F.toInt(), 0xFF0E8C7A.toInt())
            waiting -> intArrayOf(0xFF7A4B00.toInt(), 0xFFA96A08.toInt())
            else -> intArrayOf(0xFF1F2A44.toInt(), 0xFF37476B.toInt())
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = box(colors, 28)
            setPadding(dp(22), dp(20), dp(22), dp(20))
            if (state.role != Role.NONE) setOnClickListener { openSession() }
        }
        val title = if (connected) R.string.home_connected else if (waiting) R.string.home_connecting else R.string.home_offline
        add(text(activity.getString(title), 26f, true, Color.WHITE), 0, card)
        val link = if (connected) "\u25cf\u2501\u2501\u2501\u2501\u2501\u25cf  $peer" else "\u25cf\u2508\u2508\u2508\u2508\u2508\u25cb  " + activity.getString(R.string.home_no_phone)
        add(text(activity.getString(R.string.home_this_phone) + "  " + link, 14f, false, Color.WHITE), 10, card)
        if (speed.isNotEmpty()) add(text(speed, 30f, true, Color.WHITE), 10, card)
        val hint = when {
            state.role != Role.NONE -> R.string.home_open
            hub.rememberedPhones().isNotEmpty() -> R.string.home_auto_hint
            else -> R.string.home_offline_hint
        }
        add(text(activity.getString(hint), 13f, false, 0xCCFFFFFF.toInt()), 10, card)
        if (state.role != Role.NONE) {
            val end = text("\u2715  " + activity.getString(R.string.home_end), 14f, true, Color.WHITE).apply {
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = box(intArrayOf(0x33FFFFFF, 0x33FFFFFF), 20)
                setOnClickListener { hub.end() }
            }
            add(end, 14, card)
        }
        add(card, 0)

        // three shortcuts
        val tiles = LinearLayout(activity)
        fun tile(count: Int?, label: Int, onTap: () -> Unit) {
            val t = text((count?.toString() ?: "\u2197") + "\n" + activity.getString(label), 14f, true).apply {
                gravity = android.view.Gravity.CENTER
                background = quiet()
                setPadding(dp(6), dp(14), dp(6), dp(14))
                setOnClickListener { onTap() }
            }
            tiles.addView(t, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(6) })
        }
        tile(all.map { it.peer }.distinct().size, R.string.chat_list) { chats(null) }
        tile(null, R.string.home_history) { activity.startActivity(Intent(activity, HistoryActivity::class.java)) }
        tile(paired.size, R.string.home_paired) {
            val dialog = AlertDialog.Builder(activity).setTitle(R.string.home_paired)
            if (paired.isEmpty()) dialog.setMessage(R.string.rejoin_none) else dialog.setItems(paired.map { it.name }.toTypedArray(), null)
            dialog.show()
        }
        add(tiles)
        if (last != null) add(text(activity.getString(R.string.home_last_speed, last), 13f))

        // readable without any connection
        val talks = all.associateBy { it.peer }.values.sortedByDescending { it.time }.take(3)
        if (talks.isNotEmpty()) add(text(activity.getString(R.string.home_recent_chats), 17f, true), 20)
        for (m in talks) {
            row(ChatStore.name(activity, m.peer), ChatStore.fileOf(m.text)?.first ?: m.text) { chats(m.peer) }
        }
        val files = all.filter { ChatStore.fileOf(it.text) != null }.takeLast(4).reversed()
        if (files.isNotEmpty()) add(text(activity.getString(R.string.home_recent_files), 17f, true), 20)
        for (m in files) {
            val (name, location) = ChatStore.fileOf(m.text) ?: continue
            row(name, (if (m.out) "\u2b06 " else "\u2b07 ") + ChatStore.name(activity, m.peer)) {
                FileOpener.open(activity, location, name)
            }
        }
        if (all.isEmpty()) add(text(activity.getString(R.string.home_empty), 14f), 20)
    }
}
