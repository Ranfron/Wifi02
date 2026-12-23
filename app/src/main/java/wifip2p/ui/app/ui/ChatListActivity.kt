package wifip2p.ui.app.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import wifip2p.ui.app.R
import wifip2p.ui.app.hub.ChatStore

/** Every phone this one has talked to, newest first, like a messenger. */
class ChatListActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout
    private var shown: Int? = null
    private val tick = object : Runnable {
        override fun run() {
            show()
            list.postDelayed(this, 1_500)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(value: CharSequence, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        root.addView(text(getString(R.string.chat_list), 26f, true).apply {
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = getDrawable(R.drawable.bg_header)
            setTextColor(getColor(R.color.action_fg))
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), dp(6), dp(10), dp(6)) })
        root.addView(ScrollView(this).apply { addView(list) })
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        list.removeCallbacks(tick)
        super.onPause()
    }

    private fun show() {
        val talks = ChatStore.all(this).groupBy { it.peer }.map { it.value.last() }.sortedByDescending { it.time }
        if (talks.hashCode() == shown) return
        shown = talks.hashCode()
        list.removeAllViews()
        if (talks.isEmpty()) {
            list.addView(text(getString(R.string.no_chats) + "\n" + getString(R.string.no_chats_hint), 16f).apply {
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(64), dp(24), 0)
            })
        }
        for (m in talks) list.addView(row(m))
    }

    private fun row(m: ChatStore.Msg): LinearLayout {
        val line = LinearLayout(this)
        line.gravity = Gravity.CENTER_VERTICAL
        line.setPadding(dp(16), dp(10), dp(16), dp(10))
        val ripple = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        line.setBackgroundResource(ripple.resourceId)
        val who = ChatStore.name(this, m.peer)
        line.addView(text(who.take(1).uppercase(), 20f, true).apply {
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_avatar)
            setTextColor(getColor(R.color.brand_on_primary))
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        val mark = if (!m.out) "" else if (m.sent) "\u2713 " else "\u2026 "
        val last = ChatStore.fileOf(m.text)?.first?.let { "\ud83d\udcce $it" } ?: m.text
        val middle = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        middle.addView(text(who, 16f, true))
        middle.addView(text(mark + last, 14f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        line.addView(middle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14); marginEnd = dp(8) })
        line.addView(text(DateUtils.getRelativeTimeSpanString(m.time), 12f))
        line.setOnClickListener { startActivity(Intent(this, ChatActivity::class.java).putExtra("peer", m.peer)) }
        line.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle(who).setMessage(R.string.chat_delete_me)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    ChatStore.edit(this) { all -> all.removeAll { it.peer == m.peer } }
                    show()
                }
                .setNegativeButton(android.R.string.cancel, null).show()
            true
        }
        line.springPress()
        return line
    }
}
