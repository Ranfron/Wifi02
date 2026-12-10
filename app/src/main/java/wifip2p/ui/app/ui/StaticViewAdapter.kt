package wifip2p.ui.app.ui

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * A list with exactly one row: an existing view. Put in front of another adapter with a ConcatAdapter it makes
 * that view the HEADER of the list, which scrolls together with the rows. The view is taken out of its old parent
 * (the layout file only declares it there).
 */
class StaticViewAdapter(private val view: View) : RecyclerView.Adapter<StaticViewAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view)

    init {
        // Taken out right now, while the screen is being created. Doing it later - while the list is laid out -
        // would remove a child of the parent in the middle of its own layout pass.
        (view.parent as? ViewGroup)?.removeView(view)
    }

    override fun getItemCount(): Int = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        (view.parent as? ViewGroup)?.removeView(view)
        view.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        // nothing to bind: the activity changes the view itself
    }
}
