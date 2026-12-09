package wifip2p.ui.app.picker

import android.net.Uri
import wifip2p.ui.app.files.FileKind
import wifip2p.ui.app.hub.SendItem

/** The tabs of the file picker. */
enum class PickCategory { RECENT, PHOTOS, VIDEOS, AUDIO, DOCUMENTS, APPS, APKS, ARCHIVES }

/**
 * One selectable row of the picker: a file of the phone, or an installed app. [parts] is what is sent when it
 * is selected: one file, or several for an app that consists of split APKs.
 */
data class PickItem(
    /** Unique and stable (used to remember the selection while the user changes tabs). */
    val id: String,
    val name: String,
    val size: Long,
    val modifiedMillis: Long,
    val kind: FileKind,
    /** Where the thumbnail comes from: the media Uri of a photo or video. null = show the icon of [kind]. */
    val thumbnail: Uri?,
    val parts: List<SendItem>,
    /** Second line of an app row (its version). */
    val detail: String? = null,
    /** Package name of an app row (its icon is loaded with it). */
    val packageName: String? = null,
    /** An app that came with the phone (listed after the apps the user installed). */
    val system: Boolean = false
)
