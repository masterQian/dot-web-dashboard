package personal.dot.dashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.os.SystemClock
import android.view.DragEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebView
import com.google.android.material.R as MaterialR

internal class TabContent(
    context: Context,
    initialFraction: Float,
    private val onFocusPane: (right: Boolean) -> Unit,
    private val onResize: (Float) -> Unit,
    private val onSinglePane: () -> Unit,
    private val dropPlan: (String, Boolean) -> DropHint?,
    private val onDropTab: (String, Boolean) -> Unit
) : ViewGroup(context) {
    data class DropHint(val right: Boolean, val title: String, val fullWidth: Boolean = false)
    private var left: View? = null
    private var right: View? = null
    private var split = false
    private var fraction = initialFraction.takeIf(Float::isFinite)?.coerceIn(.2f, .8f) ?: .5f
    private var splitX = 0
    private var dragStart = 0f
    private var dragSplitX = 0
    private var dividerPreview: Float? = null
    private var lastTap = 0L
    private var hint: DropHint? = null
    private val overlay = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = context.role(androidx.appcompat.R.attr.colorPrimary)
        strokeWidth = context.px(2).toFloat()
        pathEffect = DashPathEffect(floatArrayOf(context.px(6).toFloat(), context.px(4).toFloat()), 0f)
    }
    private val hintText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.role(MaterialR.attr.colorOnPrimaryContainer)
        textAlign = Paint.Align.CENTER
        textSize = context.px(16).toFloat()
    }
    private val divider = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            if (dividerPreview != null) return
            val center = width / 2f
            paint.color = context.role(MaterialR.attr.colorOutlineVariant)
            canvas.drawRect(center - 1f, 0f, center + 1f, height.toFloat(), paint)
            paint.color = context.role(MaterialR.attr.colorOutline)
            val halfGrip = context.px(20).toFloat()
            val radius = context.px(2).toFloat()
            canvas.drawRoundRect(center - radius, height / 2f - halfGrip,
                center + radius, height / 2f + halfGrip, radius, radius, paint)
        }
    }.apply {
        visibility = GONE
        contentDescription = "拖动调整左右栏宽度，双击退出双栏"
        isFocusable = true
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStart = event.rawX
                    dragSplitX = splitX
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val paneWidth = this@TabContent.width.coerceAtLeast(1)
                    val minimum = minimumFraction(paneWidth)
                    val target = (dragSplitX + event.rawX - dragStart)
                        .coerceIn(paneWidth * minimum, paneWidth * (1f - minimum))
                    dividerPreview = target
                    invalidate()
                    this@TabContent.invalidate()
                }
                MotionEvent.ACTION_UP -> {
                    val paneWidth = this@TabContent.width.coerceAtLeast(1)
                    val moved = kotlin.math.abs(event.rawX - dragStart) > ViewConfiguration.get(context).scaledTouchSlop
                    clearDividerPreview()
                    if (moved) {
                        lastTap = 0L
                        resize((dragSplitX + event.rawX - dragStart) / paneWidth)
                        onResize(fraction)
                    } else {
                        val now = SystemClock.uptimeMillis()
                        if (lastTap != 0L && now - lastTap <= ViewConfiguration.getDoubleTapTimeout()) {
                            lastTap = 0L
                            onSinglePane()
                        } else lastTap = now
                    }
                }
                MotionEvent.ACTION_CANCEL -> clearDividerPreview()
            }
            true
        }
        setOnKeyListener { _, key, event ->
            if (event.action != android.view.KeyEvent.ACTION_DOWN) false
            else when (key) {
                android.view.KeyEvent.KEYCODE_ENTER -> { onSinglePane(); true }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    resize(fraction + if (key == android.view.KeyEvent.KEYCODE_DPAD_LEFT) -.05f else .05f)
                    onResize(fraction)
                    true
                }
                else -> false
            }
        }
    }

    init {
        addView(divider, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    override fun dispatchDragEvent(event: DragEvent): Boolean {
        val drag = event.localState as? BrowserTabs.DraggedTab ?: return super.dispatchDragEvent(event)
        when (event.action) {
            DragEvent.ACTION_DRAG_LOCATION -> showHint(dropPlan(drag.id, event.x >= splitX))
            DragEvent.ACTION_DROP -> {
                val side = event.x >= splitX
                showHint(null)
                if (dropPlan(drag.id, side) != null) onDropTab(drag.id, side)
            }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> showHint(null)
        }
        return true
    }

    private fun clearDividerPreview() {
        dividerPreview = null
        divider.invalidate()
        invalidate()
    }

    private fun showHint(value: DropHint?) {
        if (hint == value) return
        hint = value
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        dividerPreview?.let { x ->
            overlay.color = context.role(androidx.appcompat.R.attr.colorPrimary)
            val thickness = context.px(2).toFloat()
            canvas.drawRect(x - thickness, 0f, x + thickness, height.toFloat(), overlay)
        }
        val target = hint ?: return
        val boundary = if (split) splitX.toFloat() else width / 2f
        val left = if (target.right && !target.fullWidth) boundary else 0f
        val right = if (target.right || target.fullWidth) width.toFloat() else boundary
        val primary = context.role(androidx.appcompat.R.attr.colorPrimary)
        overlay.color = primary
        overlay.alpha = 63
        canvas.drawRect(left, 0f, right, height.toFloat(), overlay)
        overlay.color = context.role(MaterialR.attr.colorPrimaryContainer)
        val centerX = (left + right) / 2
        val centerY = height / 2f
        val margin = context.px(12).toFloat()
        val halfWidth = minOf(context.px(125).toFloat(), (right - left) / 2 - margin).coerceAtLeast(0f)
        val halfHeight = minOf(context.px(36).toFloat(), centerY - margin).coerceAtLeast(0f)
        val radius = context.px(10).toFloat()
        canvas.drawRoundRect(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight,
            radius, radius, overlay)
        canvas.drawRoundRect(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight,
            radius, radius, hintOutline)
        val title = TextUtils.ellipsize(target.title, hintText, (2 * (halfWidth - margin)).coerceAtLeast(0f), TextUtils.TruncateAt.END)
        canvas.drawText(title.toString(), centerX, centerY - (hintText.ascent() + hintText.descent()) / 2, hintText)
    }

    fun attach(page: View) {
        page.visibility = GONE
        page.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        (page as? WebView)?.onPause()
        addView(page, childCount - 1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun show(left: View?, right: View?, split: Boolean) {
        if (this.left === left && this.right === right && this.split == split) return
        val previous = listOfNotNull(this.left, this.right)
        val next = listOfNotNull(left, right)
        previous.filter { it !in next }.forEach { display(it, false) }
        this.left = left
        this.right = right
        this.split = split
        next.filter { it !in previous }.forEach { display(it, true) }
        divider.visibility = if (split) VISIBLE else GONE
        requestLayout()
    }

    fun isShowing(page: View): Boolean = page === left || page === right

    private fun display(page: View, visible: Boolean) {
        if (!visible) page.clearFocus()
        page.visibility = if (visible) VISIBLE else GONE
        page.importantForAccessibility = if (visible) IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (page is WebView && page.parent === this) {
            if (visible) page.onResume() else page.onPause()
        }
    }

    private fun resize(value: Float) {
        val minimum = minimumFraction(width)
        val changed = value.coerceIn(minimum, 1f - minimum)
        if (fraction == changed) return
        fraction = changed
        requestLayout()
    }

    private fun minimumFraction(width: Int): Float =
        (context.px(180).toFloat() / width.coerceAtLeast(1)).coerceIn(.2f, .45f)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (split && event.actionMasked == MotionEvent.ACTION_DOWN &&
            (event.x < divider.left || event.x >= divider.right)) onFocusPane(event.x >= splitX)
        return super.dispatchTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val minimum = minimumFraction(width)
        splitX = if (split) (width * fraction.coerceIn(minimum, 1f - minimum)).toInt() else width
        val exactHeight = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        left?.measure(MeasureSpec.makeMeasureSpec(splitX, MeasureSpec.EXACTLY), exactHeight)
        right?.measure(MeasureSpec.makeMeasureSpec(width - splitX, MeasureSpec.EXACTLY), exactHeight)
        if (split) divider.measure(MeasureSpec.makeMeasureSpec(context.px(16), MeasureSpec.EXACTLY), exactHeight)
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        left?.layout(0, 0, splitX, height)
        right?.layout(splitX, 0, width, height)
        if (split) {
            val start = splitX - divider.measuredWidth / 2
            divider.layout(start, 0, start + divider.measuredWidth, height)
        }
    }
}
