package wifip2p.ui.app.ui

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import wifip2p.ui.app.R
import wifip2p.ui.app.databinding.ItemPickHeaderBinding
import wifip2p.ui.app.databinding.ItemPickRowBinding
import wifip2p.ui.app.databinding.ItemPickTileBinding
import wifip2p.ui.app.picker.PickItem
import wifip2p.ui.app.transfer.Formatters

/** What the picker list shows: a section header or a selectable file / app. */
sealed class PickRow {
    class Header(val text: String) : PickRow()
    class Entry(val item: PickItem) : PickRow()
}

/**
 * The list of the picker. [grid] = photo tiles (3+ per row), otherwise one row per file. The adapter does not
 * own the selection: it asks [isSelected] and reports taps through [onToggle].
 */
class PickAdapter(
    private val isSelected: (PickItem) -> Boolean,
    private val onToggle: (PickItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<PickRow> = emptyList()

    var grid: Boolean = false
        private set

    fun submit(newRows: List<PickRow>, asGrid: Boolean) {
        rows = newRows
        grid = asGrid
        notifyDataSetChanged()
    }

    fun isHeader(position: Int): Boolean = rows.getOrNull(position) is PickRow.Header

    /** Redraws only the check marks (after a tap or "select all"). */
    fun refreshSelection() {
        notifyItemRangeChanged(0, rows.size, PAYLOAD_SELECTION)
    }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is PickRow.Header -> TYPE_HEADER
        is PickRow.Entry -> if (grid) TYPE_TILE else TYPE_ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(ItemPickHeaderBinding.inflate(inflater, parent, false))
            TYPE_TILE -> TileHolder(ItemPickTileBinding.inflate(inflater, parent, false))
            else -> RowHolder(ItemPickRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        onBindViewHolder(holder, position, mutableListOf())
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        val row = rows[position]
        val selectionOnly = payloads.isNotEmpty()
        when (holder) {
            is HeaderHolder -> holder.binding.tvHeader.text = (row as PickRow.Header).text
            is TileHolder -> bindTile(holder, (row as PickRow.Entry).item, selectionOnly)
            is RowHolder -> bindRow(holder, (row as PickRow.Entry).item, selectionOnly)
        }
    }

    private fun bindRow(holder: RowHolder, item: PickItem, selectionOnly: Boolean) {
        val b = holder.binding
        if (!selectionOnly) {
            b.tvName.text = item.name
            b.tvInfo.text = info(b.root.context, item)
            bindPicture(b.kindBox, b.ivIcon, b.ivThumb, item)
            b.itemRoot.setOnClickListener { toggle(holder) }
        }
        val selected = isSelected(item)
        b.vSel.show(selected)
        b.cbSelect.isChecked = selected
    }

    private fun bindTile(holder: TileHolder, item: PickItem, selectionOnly: Boolean) {
        val b = holder.binding
        if (!selectionOnly) {
            b.tvBadge.text = Formatters.size(item.size)
            bindPicture(b.itemRoot, b.ivIcon, b.ivThumb, item)
            b.itemRoot.setOnClickListener { toggle(holder) }
        }
        val selected = isSelected(item)
        b.vSel.show(selected)
        b.ivCheck.show(selected)
    }

    private fun bindPicture(box: android.view.View, icon: android.widget.ImageView, thumb: android.widget.ImageView, item: PickItem) {
        val packageName = item.packageName
        val picture = item.thumbnail
        when {
            packageName != null -> KindStyle.showAppIcon(box, icon, thumb, packageName)
            picture != null -> KindStyle.showPicture(box, icon, thumb, picture)
            else -> KindStyle.showIcon(box, icon, thumb, item.kind)
        }
    }

    private fun toggle(holder: RecyclerView.ViewHolder) {
        val position = holder.bindingAdapterPosition
        if (position == RecyclerView.NO_POSITION) {
            return
        }
        val entry = rows.getOrNull(position) as? PickRow.Entry ?: return
        onToggle(entry.item)
        notifyItemChanged(position, PAYLOAD_SELECTION)
    }

    private fun info(context: android.content.Context, item: PickItem): String {
        val size = Formatters.size(item.size)
        val second = item.detail ?: if (item.modifiedMillis > 0) {
            DateUtils.formatDateTime(
                context, item.modifiedMillis,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
            )
        } else {
            null
        }
        return if (second == null) size else context.getString(R.string.join_dot, size, second)
    }

    private class HeaderHolder(val binding: ItemPickHeaderBinding) : RecyclerView.ViewHolder(binding.root)
    private class TileHolder(val binding: ItemPickTileBinding) : RecyclerView.ViewHolder(binding.root)
    private class RowHolder(val binding: ItemPickRowBinding) : RecyclerView.ViewHolder(binding.root)

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ROW = 1
        const val TYPE_TILE = 2
        const val PAYLOAD_SELECTION = "selection"
    }
}
