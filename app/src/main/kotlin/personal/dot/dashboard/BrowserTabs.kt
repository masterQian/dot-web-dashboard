package personal.dot.dashboard

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

internal class BrowserTabs(
    context: Context,
    private val select: (String) -> Unit,
    private val close: (String) -> Unit,
    private val reorder: (List<String>) -> Unit
) : RecyclerView(context) {
    private val cards = Cards()
    private val row = LinearLayoutManager(context, HORIZONTAL, false)
    private var active: String? = null
    private var left: String? = null
    private var right: String? = null

    init {
        layoutManager = row
        adapter = cards
        itemAnimator = null
        isHorizontalScrollBarEnabled = true
        clipToPadding = false
        setPadding(context.px(2), 0, context.px(8), 0)
        reorderOnHold(ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, { true }, { from, to ->
            cards.items.add(to, cards.items.removeAt(from))
            cards.notifyItemMoved(from, to)
        }, { reorder(cards.items.map(AppPackage::id)) })
    }

    fun render(apps: List<AppPackage>, active: String?, left: String?, right: String?) {
        val previousActive = this.active
        val affected = setOfNotNull(previousActive, active, this.left, this.right, left, right)
        val stateChanged = previousActive != active || this.left != left || this.right != right
        this.active = active
        this.left = left
        this.right = right
        if (cards.items != apps) {
            val previous = cards.items.toList()
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = apps.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    previous[oldItemPosition].id == apps[newItemPosition].id
                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    previous[oldItemPosition] == apps[newItemPosition]
            })
            cards.items.clear()
            cards.items.addAll(apps)
            diff.dispatchUpdatesTo(cards)
        }
        if (stateChanged) apps.forEachIndexed { index, app ->
            if (app.id in affected) cards.notifyItemChanged(index, PANE_STATE)
        }
        if (previousActive == active) return
        val selected = apps.indexOfFirst { it.id == active }
        if (selected >= 0) post {
            if (this.active == active && cards.items.getOrNull(selected)?.id == active &&
                selected !in row.findFirstCompletelyVisibleItemPosition()..row.findLastCompletelyVisibleItemPosition()) {
                smoothScrollToPosition(selected)
            }
        }
    }

    private inner class Cards : Adapter<Tab>() {
        val items = ArrayList<AppPackage>()
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tab =
            Tab(MaterialCardView(context).apply {
                radius = context.px(20).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                isClickable = true
                isFocusable = true
                layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.px(44)).apply {
                    setMargins(0, context.px(4), context.px(5), context.px(4))
                }
            })
        override fun onBindViewHolder(holder: Tab, position: Int) = holder.bind(items[position])
        override fun onBindViewHolder(holder: Tab, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PANE_STATE }) holder.bindPane(items[position])
            else holder.bind(items[position])
        }
    }

    private inner class Tab(private val card: MaterialCardView) : ViewHolder(card) {
        private val icon = ImageView(context)
        private val title = MaterialTextView(context).apply {
            setTextAppearance(MaterialR.style.TextAppearance_Material3_LabelLarge)
            setPadding(context.px(7), 0, 0, 0)
            maxWidth = context.px(152)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val dismiss = context.iconButton(R.drawable.ic_toolbar_close, "关闭标签页")

        init {
            val strip = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.px(12), 0, context.px(2), 0)
                addView(icon, LinearLayout.LayoutParams(context.px(20), context.px(20)))
                addView(title)
                addView(dismiss, LinearLayout.LayoutParams(context.px(44), context.px(44)))
            }
            card.addView(strip)
        }

        fun bind(app: AppPackage) {
            bindPane(app)
            AppIcons.bind(icon, app, 20)
            dismiss.contentDescription = "关闭 " + app.name
            card.setOnClickListener { select(app.id) }
            dismiss.setOnClickListener { close(app.id) }
        }

        fun bindPane(app: AppPackage) {
            val selected = app.id == active
            val pane = when (app.id) {
                left -> "左"
                right -> "右"
                else -> null
            }
            card.isSelected = selected
            card.setCardBackgroundColor(context.role(if (selected) MaterialR.attr.colorSecondaryContainer
                else if (pane != null) MaterialR.attr.colorSurfaceContainerHighest else MaterialR.attr.colorSurfaceContainer))
            title.setTextColor(context.role(if (selected) MaterialR.attr.colorOnSecondaryContainer
                else MaterialR.attr.colorOnSurface))
            title.text = if (pane == null) app.name else "$pane · ${app.name}"
        }
    }

    private companion object {
        const val PANE_STATE = "paneState"
    }
}
