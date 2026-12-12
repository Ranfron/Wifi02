package wifip2p.ui.app.util

import android.content.Context

/** The few user preferences of the app. */
object Settings {
    private const val FILE = "settings"
    private const val KEY_FAST_MODE = "fast_mode"
    private const val KEY_TURBO = "turbo"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_DEVICE_ID = "device_id"

    /** The language tags the app knows. English is the default, whatever the phone says. */
    const val LANGUAGE_ENGLISH = "en"
    const val LANGUAGE_HINDI = "hi"
    const val LANGUAGE_HINGLISH = "hi-Latn"

    /**
     * A random id of this installation, made on first use. It is sent to the phone we connect to so that
     * files which belong to one phone are never sent to another (two phones can have the same name).
     */
    fun deviceId(context: Context): String {
        val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        preferences.getString(KEY_DEVICE_ID, null)?.takeIf { it.length in 8..40 }?.let { return it }
        val fresh = java.util.UUID.randomUUID().toString()
        preferences.edit().putString(KEY_DEVICE_ID, fresh).apply()
        return fresh
    }

    fun language(context: Context): String {
        val saved = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_LANGUAGE, LANGUAGE_ENGLISH)
        return if (saved == LANGUAGE_HINDI || saved == LANGUAGE_HINGLISH) saved else LANGUAGE_ENGLISH
    }

    fun setLanguage(context: Context, tag: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_LANGUAGE, tag).apply()
    }

    /**
     * Receiver: ask for a Wi-Fi Direct group on the 5 GHz band (Android 10+). It is several times
     * faster than 2.4 GHz, but an old phone that only supports 2.4 GHz cannot join it - switching
     * this off ("compatibility mode") lets such a phone connect.
     */
    fun fastMode(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_FAST_MODE, true)
    }

    fun setFastMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_FAST_MODE, enabled).apply()
    }

    /**
     * Turbo: big files go over several connections at once, and over a USB cable when USB tethering is on.
     * On by default; it only takes effect when both phones have it (a phone without it simply stays on one connection).
     */
    fun turbo(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_TURBO, true)
    }

    fun setTurbo(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_TURBO, enabled).apply()
    }
}
