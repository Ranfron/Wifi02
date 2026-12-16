package wifip2p.ui.app.lan

import android.content.Context
import java.io.File

/** The one book of this app, shared by the hub and the settings screen (so that "forget" is seen at once). */
object PhoneBooks {
    @Volatile
    private var instance: PhoneBook? = null

    fun of(context: Context): PhoneBook =
        instance ?: synchronized(this) {
            instance ?: PhoneBook(File(context.applicationContext.filesDir, "phones.log")).also { instance = it }
        }
}
