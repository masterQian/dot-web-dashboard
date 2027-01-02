package personal.dot.dashboard

import android.content.ClipData
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.text.TextUtils
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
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
    data class DraggedTab(val id: String)

    private val cards = Cards()
    private val row = LinearLayoutManager(context, HORIZONTAL, false)
    private var active: String? = null
    private var left: String? = null
    private var right: String? = null
    private var sortTarget: View? = null
    private val sortOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.role(androidx.appcompat.R.attr.colorPrimary)
        style = Paint.Style.STROKE
        strokeWidth = context.px(2).toFloat()
        pathEffect = DashPathEffect(floatArrayOf(context.px(5).toFloat(), context.px(4).toFloat()), 0f)
    }

    init {
        layoutManager = row
        adapter = cards
        itemAnimator = null
        isHorizontalScrollBarEnabled = true
        clipToPadding = false
        setPadding(context.px(2), 0, context.px(8), 0)
        setOnDragListener { _, event ->
            val drag = event.localState as? DraggedTab ?: return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_LOCATION -> {
                    val edge = context.px(24)
                    if (event.x < edge) scrollBy(-context.px(12), 0)
                    if (event.x > width - edge) scrollBy(context.px(12), 0)
                    val target = nearestTab(event.x)
                    setSortTarget(target?.takeUnless {
                        cards.items.getOrNull(getChildAdapterPosition(it))?.id == drag.id
                    })
                }
                DragEvent.ACTION_DROP -> {
                    val from = cards.items.indexOfFirst { it.id == drag.id }
                    val to = nearestTab(event.x)?.let(::getChildAdapterPosition) ?: NO_POSITION
                    if (from >= 0 && to in cards.items.indices && from != to) {
                        val ids = cards.items.map(AppPackage::id).toMutableList()
                        ids.add(to, ids.removeAt(from))
                        reorder(ids)
                    }
                    setSortTarget(null)
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> setSortTarget(null)
            }
            true
        }
    }

    private fun nearestTab(x: Float): View? = (0 until childCount).asSequence()
        .map(::getChildAt).minByOrNull { kotlin.math.abs(x - (it.left + it.right) / 2f) }

    private fun setSortTarget(view: View?) {
        if (sortTarget === view) return
        sortTarget = view
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val target = sortTarget ?: return
        if (target.parent !== this) return
        val inset = sortOutline.strokeWidth
        val radius = context.px(18).toFloat()
        canvas.drawRoundRect(target.left + inset, target.top + inset, target.right - inset,
            target.bottom - inset, radius, radius, sortOutline)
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
        private var dragId: String? = null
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
            card.setOnLongClickListener { startDrag() }
            var mouseDownX = 0f
            var mouseDownY = 0f
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            card.setOnTouchListener { _, event ->
                if (event.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        mouseDownX = event.x
                        mouseDownY = event.y
                        card.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> if (kotlin.math.hypot(event.x - mouseDownX, event.y - mouseDownY) > slop) {
                        card.cancelLongPress()
                        return@setOnTouchListener startDrag()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> card.parent.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }

        private fun startDrag(): Boolean {
            val id = dragId ?: return false
            return card.startDragAndDrop(ClipData.newPlainText("Dot 标签", id), View.DragShadowBuilder(card), DraggedTab(id), 0)
        }

        fun bind(app: AppPackage) {
            dragId = app.id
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
            card.setCardBackgroundColor(context.role(if (selected) androidx.appcompat.R.attr.colorPrimary
                else MaterialR.attr.colorSurfaceContainer))
            title.setTextColor(context.role(if (selected) MaterialR.attr.colorOnPrimary
                else MaterialR.attr.colorOnSurface))
            dismiss.iconTint = android.content.res.ColorStateList.valueOf(context.role(
                if (selected) MaterialR.attr.colorOnPrimary else MaterialR.attr.colorOnSurfaceVariant))
            title.text = if (pane == null) app.name else "$pane · ${app.name}"
        }
    }

    private companion object {
        const val PANE_STATE = "paneState"
    }
}
