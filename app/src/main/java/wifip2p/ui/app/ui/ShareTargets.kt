package wifip2p.ui.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import wifip2p.ui.app.R
import wifip2p.ui.app.lan.PhoneBooks

/** Remembered phones by name in the system Share sheet (Android 10 and newer). */
object ShareTargets {

    fun publish(context: Context) {
        if (Build.VERSION.SDK_INT < 29) return
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        runCatching {
            val shortcuts = PhoneBooks.of(context.applicationContext).all().take(3).map { phone ->
                val builder = ShortcutInfo.Builder(context, phone.deviceId)
                    .setShortLabel(phone.name.ifBlank { "WifiP2P" })
                    .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                    .setCategories(setOf("wifip2p.ui.app.category.SHARE"))
                    .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                if (Build.VERSION.SDK_INT >= 30) builder.setLongLived(true)
                builder.build()
            }
            manager.dynamicShortcuts = shortcuts
        }
    }
}
