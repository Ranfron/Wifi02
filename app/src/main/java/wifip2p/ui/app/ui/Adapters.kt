package wifip2p.ui.app.ui

import android.content.res.ColorStateList
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ItemPeerBinding
import wifip2p.ui.app.databinding.ItemTransferBinding
import wifip2p.ui.app.hub.Direction
import wifip2p.ui.app.hub.TransferItem
import wifip2p.ui.app.p2p.P2pPeer
import wifip2p.ui.app.files.FileKind
import wifip2p.ui.app.transfer.FileNames
import wifip2p.ui.app.transfer.FileState
import wifip2p.ui.app.transfer.Formatters
import wifip2p.ui.app.transfer.RiskyFile
import wifip2p.ui.app.transfer.TextShare
import java.io.File

private val PEER_DIFF = object : DiffUtil.ItemCallback<P2pPeer>() {
    override fun areItemsTheSame(oldItem: P2pPeer, newItem: P2pPeer): Boolean = oldItem.address == newItem.address
    override fun areContentsTheSame(oldItem: P2pPeer, newItem: P2pPeer): Boolean = oldItem == newItem
}

private val TRANSFER_DIFF = object : DiffUtil.ItemCallback<TransferItem>() {
    override fun areItemsTheSame(oldItem: TransferItem, newItem: TransferItem): Boolean = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: TransferItem, newItem: TransferItem): Boolean = oldItem == newItem
}

/** The "status" of a remembered phone heard on the network (not a Wi-Fi Direct state). */
const val NEARBY_STATUS = 100

/** The "address" of such a phone starts with this, followed by its device id. */
const val NEARBY_PREFIX = "nearby:"

class PeerAdapter(
    private val onClick: (P2pPeer) -> Unit
) : ListAdapter<P2pPeer, PeerAdapter.Holder>(PEER_DIFF) {

    class Holder(val binding: ItemPeerBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(ItemPeerBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val peer = getItem(position)
        val binding = holder.binding
        binding.tvPeerName.text = peer.name
        val initial = peer.name.trim()
        binding.tvPeerAvatar.text = if (initial.isEmpty()) "?" else String(Character.toChars(initial.codePointAt(0))).uppercase()
        binding.tvPeerStatus.setText(
            when (peer.status) {
                WifiP2pDevice.AVAILABLE -> R.string.peer_available
                WifiP2pDevice.CONNECTED -> R.string.peer_connected
                WifiP2pDevice.INVITED -> R.string.peer_invited
                WifiP2pDevice.FAILED -> R.string.peer_failed
                NEARBY_STATUS -> R.string.peer_nearby
                else -> R.string.peer_unavailable
            }
        )
        binding.root.setOnClickListener {
            val index = holder.bindingAdapterPosition
            if (index != RecyclerView.NO_POSITION) {
                onClick(getItem(index))
            }
        }
    }
}

class TransferAdapter(
    private val onOpen: (TransferItem) -> Unit
) : ListAdapter<TransferItem, TransferAdapter.Holder>(TRANSFER_DIFF) {

    /** Long press on a row. */
    var onHold: ((TransferItem) -> Unit)? = null

    class Holder(val binding: ItemTransferBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(ItemTransferBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        val binding = holder.binding
        val context = binding.root.context
        binding.root.setOnLongClickListener {
            onHold?.invoke(item)
            true
        }
        val outgoing = item.direction == Direction.OUT
        val size = Formatters.size(item.size)

        val icon: Int
        val color: Int
        val info: String
        when (item.state) {
            FileState.QUEUED -> {
                icon = R.drawable.ic_schedule
                color = R.color.status_neutral
                info = context.getString(R.string.state_waiting, size)
            }

            FileState.ACTIVE -> {
                icon = if (outgoing) R.drawable.ic_upload else R.drawable.ic_download
                color = if (outgoing) R.color.dir_send else R.color.dir_receive
                info = context.getString(if (outgoing) R.string.state_sending else R.string.state_receiving, size)
            }

            FileState.DONE -> {
                icon = R.drawable.ic_check_circle
                color = R.color.status_ok
                info = context.getString(if (outgoing) R.string.state_sent else R.string.state_saved, size)
            }

            FileState.FAILED -> {
                icon = R.drawable.ic_error
                color = R.color.status_error
                info = item.message ?: context.getString(R.string.state_failed)
            }

            FileState.INTERRUPTED -> {
                icon = R.drawable.ic_schedule
                color = R.color.status_neutral
                info = context.getString(R.string.state_interrupted)
            }

            FileState.CANCELLED -> {
                icon = R.drawable.ic_close
                color = R.color.status_neutral
                info = context.getString(R.string.state_cancelled)
            }
        }
        // The design of a row: violet for a file this phone sends, green for a file it receives - a strip (patti)
        // on the left, a tinted card, and an arrow badge on the file icon.
        val direction = ContextCompat.getColor(context, if (outgoing) R.color.dir_send else R.color.dir_receive)
        val onDirection = ContextCompat.getColor(context, if (outgoing) R.color.on_dir_send else R.color.on_dir_receive)
        binding.vStrip.setBackgroundColor(direction)
        binding.root.setCardBackgroundColor(
            ContextCompat.getColor(context, if (outgoing) R.color.dir_send_card else R.color.dir_receive_card)
        )
        binding.ivDirection.setImageResource(if (outgoing) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down)
        binding.ivDirection.backgroundTintList = ColorStateList.valueOf(direction)
        ImageViewCompat.setImageTintList(binding.ivDirection, ColorStateList.valueOf(onDirection))
        binding.tvInfo.setTextColor(
            when (item.state) {
                FileState.FAILED -> ContextCompat.getColor(context, R.color.status_error)
                FileState.INTERRUPTED, FileState.CANCELLED -> ContextCompat.getColor(context, R.color.status_neutral)
                else -> direction
            }
        )

        // a file of a sent folder is named "Trip/day1/a.jpg": the name is the title, the folder goes to the info line
        val folder = FileNames.dirOf(item.name)
        binding.tvName.text = FileNames.leafOf(item.name)
        var infoText = if (folder.isEmpty()) info else context.getString(R.string.join_dot, folder, info)
        // rows are reused: a file name is one line, cut in the middle (a text row sets its own below)
        binding.tvName.maxLines = 1
        binding.tvName.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE

        // A file that can run something (APK, exe, script) gets a note in amber. Nothing is asked and nothing is
        // blocked - a connected phone sends whatever it likes - the note only keeps nobody from installing by accident.
        val leaf = FileNames.leafOf(item.name)
        val risky = if (outgoing) null else RiskyFile.kindOf(leaf)
        if (risky != null) {
            val note = when {
                RiskyFile.hasDoubleExtension(leaf) -> R.string.risky_disguised
                risky == RiskyFile.Kind.APP -> R.string.risky_app
                risky == RiskyFile.Kind.PROGRAM -> R.string.risky_program
                else -> R.string.risky_script
            }
            infoText = context.getString(R.string.join_dot, context.getString(note), infoText)
            if (item.state == FileState.DONE || item.state == FileState.ACTIVE) {
                binding.tvInfo.setTextColor(ContextCompat.getColor(context, R.color.warn_accent))
            }
        }
        // A text or link sent with "Send text": its first line is the title, and the row says what it is.
        if (TextShare.isShared(item.name)) {
            val preview = item.preview.orEmpty()
            val label = context.getString(
                if (TextShare.kindOf(preview) == TextShare.Kind.LINK) R.string.row_link else R.string.row_text
            )
            binding.tvName.text = preview.ifEmpty { label }
            // like a message in a chat: up to four lines
            binding.tvName.maxLines = 4
            binding.tvName.ellipsize = android.text.TextUtils.TruncateAt.END
            infoText = if (!outgoing && item.state == FileState.DONE) {
                context.getString(R.string.join_dot, label, context.getString(R.string.row_tap_copy))
            } else {
                context.getString(R.string.join_dot, label, info)
            }
        }
        binding.tvInfo.text = infoText

        // the kind of file; a received photo or video shows itself
        val kind = FileKind.of(item.name)
        val location = item.location
        val showPicture = !outgoing && item.state == FileState.DONE && location != null &&
            (kind == FileKind.IMAGE || kind == FileKind.VIDEO)
        if (showPicture && location != null) {
            KindStyle.showPicture(binding.kindBox, binding.ivKind, binding.ivThumb, pictureOf(location))
        } else {
            KindStyle.showIcon(binding.kindBox, binding.ivKind, binding.ivThumb, kind)
        }

        binding.ivStatus.setImageResource(icon)
        ImageViewCompat.setImageTintList(
            binding.ivStatus, ColorStateList.valueOf(ContextCompat.getColor(context, color))
        )

        val openable = !outgoing && item.state == FileState.DONE && item.location != null
        // setOnClickListener() makes the view clickable, so the flag must be set afterwards
        binding.root.setOnClickListener(if (openable) View.OnClickListener { onOpen(item) } else null)
        binding.root.isClickable = openable
    }
}

/** A stored location is a content Uri (MediaStore) or a path / file:// Uri (Downloads folder). */
private fun pictureOf(location: String): Any {
    val uri = Uri.parse(location)
    return when (uri.scheme) {
        null -> File(location)
        "file" -> File(uri.path ?: location)
        else -> uri
    }
}
