package personal.dot.dashboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import com.google.android.material.R as MaterialR

internal class TabContent(
    context: Context,
    initialFraction: Float,
    private val onFocusPane: (right: Boolean) -> Unit,
    private val onResize: (Float) -> Unit
) : ViewGroup(context) {
    private var left: View? = null
    private var right: View? = null
    private var split = false
    private var fraction = initialFraction.takeIf(Float::isFinite)?.coerceIn(.2f, .8f) ?: .5f
    private var splitX = 0
    private var dragStart = 0f
    private var dragSplitX = 0
    private val divider = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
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
        contentDescription = "拖动调整左右栏宽度"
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
                    translationX = target - splitX
                }
                MotionEvent.ACTION_UP -> {
                    val paneWidth = this@TabContent.width.coerceAtLeast(1)
                    translationX = 0f
                    resize((dragSplitX + event.rawX - dragStart) / paneWidth)
                    onResize(fraction)
                }
                MotionEvent.ACTION_CANCEL -> translationX = 0f
            }
            true
        }
        setOnKeyListener { _, key, event ->
            if (event.action != android.view.KeyEvent.ACTION_DOWN) false
            else when (key) {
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
