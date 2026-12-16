package wifip2p.ui.app.util

import android.content.Context

/** The few user preferences of the app. */
object Settings {
    private const val FILE = "settings"
    private const val KEY_FAST_MODE = "fast_mode"
    private const val KEY_TURBO = "turbo"
    private const val KEY_AUTO_COPY_TEXT = "auto_copy_text"
    private const val KEY_SECURE_LAN = "secure_lan"
    private const val KEY_REMEMBER_PHONES = "remember_phones"
    private const val KEY_STRIP_LOCATION = "strip_location"
    private const val KEY_SAVE_TREE = "save_tree"
    private const val KEY_AUTO_JOIN = "auto_join_nearby"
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

    /**
     * A text or link sent by the other phone goes to this phone's clipboard by itself. On by default: that is the
     * point of "send text"; switch it off and the text only appears in the list (tap it to copy).
     */
    fun autoCopyText(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_COPY_TEXT, true)
    }

    fun setAutoCopyText(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_COPY_TEXT, enabled).apply()
    }

    /**
     * Same-network mode (hotspot / same Wi-Fi / cable): encrypt the connections (TLS, the QR code pins the host's
     * certificate). Off by default: a Wi-Fi Direct group is already encrypted, and encryption costs some CPU, which a
     * fast link can feel. It only matters on a network that other people can listen to.
     */
    fun secureLan(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_SECURE_LAN, false)
    }

    fun setSecureLan(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_SECURE_LAN, enabled).apply()
    }

    /**
     * Remember the phones this phone connects to (by QR code), so that they show up as "nearby" on the same network and
     * join with one tap. On by default; the list can be cleared in the settings.
     */
    fun rememberPhones(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_REMEMBER_PHONES, true)
    }

    fun setRememberPhones(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_REMEMBER_PHONES, enabled).apply()
    }

    /**
     * Photos (JPEG) go without the place they were taken: its GPS bytes are overwritten with zeros while the photo is sent,
     * so the size is the same and nothing is copied. Off by default (a photo sent to your own phone usually keeps its place).
     */
    fun stripLocation(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_STRIP_LOCATION, false)
    }

    fun setStripLocation(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_STRIP_LOCATION, enabled).apply()
    }

    /** The folder (a document tree Uri string) chosen to receive files in, or null for the default Downloads/WifiP2P. */
    fun saveTree(context: Context): String? {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_SAVE_TREE, null)?.takeIf { it.isNotBlank() }
    }

    fun setSaveTree(context: Context, tree: String?) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_SAVE_TREE, tree.orEmpty()).apply()
    }

    /**
     * Join a remembered phone that is waiting nearby without a tap, when it is the only one. Off by default: the person
     * decides whether the phone may connect by itself.
     */
    fun autoJoinNearby(context: Context): Boolean {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_JOIN, false)
    }

    fun setAutoJoinNearby(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_JOIN, enabled).apply()
    }
}
