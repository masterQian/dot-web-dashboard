package personal.dot.dashboard

import android.content.ClipData
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

internal class BrowserTabs(
    context: Context,
    private val select: (String) -> Unit,
    private val close: (String) -> Unit,
    private val move: (String, String) -> Unit
) : HorizontalScrollView(context) {
    private val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(4), dp(8), dp(4))
    }

    init {
        isHorizontalScrollBarEnabled = false
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        row.setOnDragListener { _, event -> handleDrag(event) }
    }

    fun render(apps: List<AppPackage>, active: String?) {
        row.removeAllViews()
        val ink = context.getColor(R.color.console_foreground)
        val accent = context.getColor(R.color.console_accent)
        for (app in apps) {
            val selected = app.id == active
            val tab = LinearLayout(context).apply {
                tag = app.id
                gravity = Gravity.CENTER_VERTICAL
                isSelected = selected
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor((accent and 0x00ffffff) or if (selected) 0x28000000 else 0x10000000)
                    if (selected) setStroke(dp(1), accent)
                }
            }
            val label = TextView(context).apply {
                text = app.name
                textSize = 15f
                maxLines = 1
                maxWidth = dp(136)
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(6), 0)
                setTextColor(ink)
                if (selected) setTypeface(typeface, Typeface.BOLD)
                contentDescription = app.name
                isFocusable = true
                setOnClickListener { select(app.id) }
                setOnLongClickListener {
                    it.startDragAndDrop(ClipData.newPlainText("标签页", app.id), DragShadowBuilder(tab), app.id, 0)
                }
            }
            val closeButton = ImageButton(context, null, android.R.attr.borderlessButtonStyle).apply {
                setImageResource(R.drawable.ic_toolbar_close)
                imageTintList = ColorStateList.valueOf(ink)
                contentDescription = "关闭 " + app.name
                tooltipText = contentDescription
                setOnClickListener { close(app.id) }
            }
            tab.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
            tab.addView(closeButton, LinearLayout.LayoutParams(dp(44), dp(44)))
            row.addView(tab, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                marginEnd = dp(6)
            })
        }
        if (active != null && isShown) {
            post {
                val selected = row.findViewWithTag<View>(active) ?: return@post
                if (selected.left < scrollX) smoothScrollTo(selected.left, 0)
                else if (selected.right > scrollX + width) smoothScrollTo(selected.right - width, 0)
            }
        }
    }

    private fun handleDrag(event: DragEvent): Boolean {
        val source = event.localState as? String ?: return false
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> return row.findViewWithTag<View>(source) != null
            DragEvent.ACTION_DRAG_LOCATION -> {
                val x = event.x - scrollX
                if (x < dp(28)) scrollBy(-dp(14), 0)
                else if (x > width - dp(28)) scrollBy(dp(14), 0)
                indicate(targetAt(event.x, event.y), source)
            }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> indicate(null, source)
            DragEvent.ACTION_DROP -> {
                val target = targetAt(event.x, event.y)?.tag as? String
                indicate(null, source)
                if (target != null && target != source) move(source, target)
            }
        }
        return true
    }

    private fun targetAt(x: Float, y: Float): View? {
        for (index in 0 until row.childCount) {
            val tab = row.getChildAt(index)
            if (x >= tab.left && x <= tab.right + dp(6) && y >= tab.top && y <= tab.bottom) return tab
        }
        return null
    }

    private fun indicate(target: View?, source: String) {
        for (index in 0 until row.childCount) {
            val tab = row.getChildAt(index)
            tab.alpha = if (tab === target && tab.tag != source) 0.55f else 1f
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
