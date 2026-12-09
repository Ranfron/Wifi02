package wifip2p.ui.app.hub

import android.net.Uri

/**
 * One file to send. [name] is the path the receiver will use: a plain file name, or a relative path
 * ("Trip/day1/a.jpg") when the file belongs to a folder that is being sent. null = use the file's own name.
 */
data class SendItem(val uri: Uri, val name: String? = null)
