package wifip2p.ui.app.ui

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.bumptech.glide.Glide
import wifip2p.ui.app.R
import wifip2p.ui.app.files.FileKind
import java.util.concurrent.Executors

/**
 * How a kind of file looks in the lists: an icon on a tinted tile (the same colours in the picker and in the
 * transfer list), or - for photos and videos - the picture itself.
 */
object KindStyle {

    fun icon(kind: FileKind): Int = when (kind) {
        FileKind.IMAGE -> R.drawable.ic_kind_image
        FileKind.VIDEO -> R.drawable.ic_kind_video
        FileKind.AUDIO -> R.drawable.ic_kind_audio
        FileKind.DOCUMENT -> R.drawable.ic_kind_document
        FileKind.APK -> R.drawable.ic_kind_apk
        FileKind.ARCHIVE -> R.drawable.ic_kind_archive
        FileKind.APP -> R.drawable.ic_kind_app
        FileKind.OTHER -> R.drawable.ic_file
    }

    private fun container(kind: FileKind): Int = when (kind) {
        FileKind.IMAGE -> R.color.kind_image_bg
        FileKind.VIDEO -> R.color.kind_video_bg
        FileKind.AUDIO -> R.color.kind_audio_bg
        FileKind.DOCUMENT -> R.color.kind_document_bg
        FileKind.APK, FileKind.APP -> R.color.kind_apk_bg
        FileKind.ARCHIVE -> R.color.kind_archive_bg
        FileKind.OTHER -> R.color.kind_other_bg
    }

    private fun foreground(kind: FileKind): Int = when (kind) {
        FileKind.IMAGE -> R.color.kind_image_fg
        FileKind.VIDEO -> R.color.kind_video_fg
        FileKind.AUDIO -> R.color.kind_audio_fg
        FileKind.DOCUMENT -> R.color.kind_document_fg
        FileKind.APK, FileKind.APP -> R.color.kind_apk_fg
        FileKind.ARCHIVE -> R.color.kind_archive_fg
        FileKind.OTHER -> R.color.kind_other_fg
    }

    /** The kind's icon on its coloured tile. [box] is the tile, [icon] the small icon, [thumb] the picture layer. */
    fun showIcon(box: View, icon: ImageView, thumb: ImageView, kind: FileKind) {
        clearThumb(thumb)
        val context = box.context
        icon.show(true)
        icon.setImageResource(icon(kind))
        ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(ContextCompat.getColor(context, foreground(kind))))
        box.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, container(kind)))
    }

    /** Shows [model] (a Uri or a File) as a picture filling the tile. */
    fun showPicture(box: View, icon: ImageView, thumb: ImageView, model: Any) {
        AppIcons.forget(thumb)
        icon.show(false)
        thumb.show(true)
        thumb.setPadding(0, 0, 0, 0)
        thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        box.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(box.context, R.color.kind_other_bg))
        Glide.with(thumb).load(model).centerCrop().into(thumb)
    }

    /** The icon of an installed app, filling the tile with a little room around it. */
    fun showAppIcon(box: View, icon: ImageView, thumb: ImageView, packageName: String) {
        Glide.with(thumb).clear(thumb)
        icon.show(false)
        thumb.show(true)
        val pad = (6 * box.resources.displayMetrics.density + 0.5f).toInt()
        thumb.setPadding(pad, pad, pad, pad)
        thumb.scaleType = ImageView.ScaleType.FIT_CENTER
        box.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(box.context, R.color.kind_other_bg))
        AppIcons.load(thumb, packageName)
    }

    /** Stops a pending picture load and hides the picture layer (the view is about to show something else). */
    fun clearThumb(thumb: ImageView) {
        AppIcons.forget(thumb)
        Glide.with(thumb).clear(thumb)
        thumb.setImageDrawable(null)
        thumb.show(false)
    }
}

/** Loads the launcher icons of installed apps off the main thread and remembers the recent ones. */
object AppIcons {

    private val cache = LruCache<String, Drawable>(200)
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, packageName: String) {
        view.tag = packageName
        val cached = cache.get(packageName)
        if (cached != null) {
            view.setImageDrawable(cached)
            return
        }
        view.setImageDrawable(null)
        val manager = view.context.applicationContext.packageManager
        executor.execute {
            val icon = try {
                manager.getApplicationIcon(packageName)
            } catch (_: Exception) {
                null
            }
            if (icon != null) {
                cache.put(packageName, icon)
                main.post {
                    // the row may have been reused for another app in the meantime
                    if (view.tag == packageName) {
                        view.setImageDrawable(icon)
                    }
                }
            }
        }
    }

    /** The view no longer shows an app icon: a late result must not be applied to it. */
    fun forget(view: ImageView) {
        view.tag = null
    }
}
