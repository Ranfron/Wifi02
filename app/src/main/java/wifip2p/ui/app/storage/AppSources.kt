package wifip2p.ui.app.storage

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import wifip2p.ui.app.transfer.FileNames
import wifip2p.ui.app.transfer.SendSource
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The address of one APK of an installed app: wifip2p-apk://<package>/<index>. Index 0 is the base APK, the
 * following ones are the split APKs of an app bundle. The file itself is looked up through the PackageManager
 * when the file is sent, so such an address can only ever lead to the APK of an installed app.
 */
object ApkUri {
    const val SCHEME = "wifip2p-apk"

    fun build(packageName: String, index: Int): Uri =
        Uri.Builder().scheme(SCHEME).authority(packageName).appendPath(index.toString()).build()

    /** (package name, index), or null when [uri] is not an app address. */
    fun parse(uri: Uri): Pair<String, Int>? {
        if (uri.scheme != SCHEME) {
            return null
        }
        val packageName = uri.authority ?: return null
        val index = uri.pathSegments.firstOrNull()?.toIntOrNull() ?: return null
        return packageName to index
    }
}

/** A plain file on the phone (the APK of an installed app), streamed directly. */
class FileSendSource(
    private val file: File,
    override val name: String,
    override val key: String,
    override val mimeType: String
) : SendSource {

    override val size: Long = file.length()
    override val lastModified: Long = file.lastModified()

    @Throws(IOException::class)
    override fun open(): InputStream = FileInputStream(file)
}

object ApkSources {

    const val APK_MIME = "application/vnd.android.package-archive"

    /** The APK files of an installed app: the base APK first, then its splits. Empty when it is not installed. */
    fun filesOf(context: Context, packageName: String): List<File> {
        val info = try {
            context.packageManager.getApplicationInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return emptyList()
        }
        val files = ArrayList<File>()
        files.add(File(info.sourceDir))
        info.splitSourceDirs?.forEach { files.add(File(it)) }
        return files
    }

    @Throws(IOException::class)
    fun create(context: Context, uri: Uri, key: String?, relativeName: String?): SendSource {
        val (packageName, index) = ApkUri.parse(uri) ?: throw IOException("Unsupported file location")
        val file = filesOf(context, packageName).getOrNull(index)
            ?: throw IOException("This app is not installed any more")
        if (!file.isFile) {
            throw IOException("The app file is not readable")
        }
        val name = FileNames.sanitizePath(relativeName ?: "$packageName.apk")
        // the same app version gives the same key every time, so a resume (or a duplicate) is recognised
        val fileKey = key ?: "apk|$packageName|$index|${file.length()}|${file.lastModified()}"
        return FileSendSource(file, name, fileKey, APK_MIME)
    }
}
