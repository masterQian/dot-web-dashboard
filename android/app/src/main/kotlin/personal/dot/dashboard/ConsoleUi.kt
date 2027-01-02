package personal.dot.dashboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Window
import android.widget.ImageView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.caverock.androidsvg.SVG
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.R as MaterialR
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors

internal fun Context.px(dp: Int): Int = (dp * resources.displayMetrics.density + .5f).toInt()

internal fun Context.role(attr: Int): Int = MaterialColors.getColor(this, attr, 0)

@Suppress("DEPRECATION")
internal fun immersive(window: Window, dark: Boolean) {
    window.statusBarColor = Color.TRANSPARENT
    window.navigationBarColor = Color.TRANSPARENT
    window.isStatusBarContrastEnforced = false
    window.isNavigationBarContrastEnforced = false
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
}

internal fun Context.actionButton(text: String, image: Int): MaterialButton =
    (LayoutInflater.from(this).inflate(R.layout.console_action_button, null) as MaterialButton).apply {
        this.text = text
        isAllCaps = false
        setIconResource(image)
        iconSize = px(18)
        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        iconPadding = px(7)
    }

internal fun Context.iconButton(image: Int, description: String): MaterialButton =
    (LayoutInflater.from(this).inflate(R.layout.console_icon_button, null) as MaterialButton).apply {
        contentDescription = description
        tooltipText = description
        setIconResource(image)
        iconSize = px(20)
        iconPadding = 0
        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        gravity = Gravity.CENTER
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(0, 0, 0, 0)
        insetTop = 0
        insetBottom = 0
        backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        iconTint = ColorStateList.valueOf(role(MaterialR.attr.colorOnSurfaceVariant))
        rippleColor = ColorStateList.valueOf(role(MaterialR.attr.colorSecondaryContainer))
    }

internal fun Context.filterChip(): Chip =
    LayoutInflater.from(this).inflate(R.layout.console_filter_chip, null) as Chip

internal object AppIcons {
    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newFixedThreadPool(2)
    private val cache = LruCache<String, Bitmap>(64)

    fun bind(image: ImageView, app: AppPackage, size: Int) {
        val context = image.context
        val pixels = context.px(size)
        val file = app.root?.let { File(it, app.icon) }
        val key = (file?.absolutePath ?: app.icon) + "#" + app.iconModifiedAt + "#" + pixels
        image.tag = key
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        image.setPadding(0, 0, 0, 0)
        image.background = if (app.id == GITHUB_APP_ID) android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.WHITE)
            cornerRadius = context.px(4).toFloat()
        } else null
        image.imageTintList = null
        val cached = cache.get(key)
        if (cached != null) {
            image.setImageBitmap(cached)
            return
        }
        image.setImageResource(R.drawable.ic_tab_app)
        image.imageTintList = ColorStateList.valueOf(context.role(MaterialR.attr.colorOnSurfaceVariant))
        val assets = context.assets
        workers.execute {
            val bitmap = runCatching {
                if (app.icon.endsWith(".svg", ignoreCase = true)) {
                    (file?.inputStream() ?: assets.open(app.icon)).use { svg(it, pixels) }
                } else {
                    val source = if (file == null) ImageDecoder.createSource(assets, app.icon)
                    else ImageDecoder.createSource(file)
                    raster(source, pixels)
                }
            }.getOrNull()
            if (bitmap != null) main.post {
                cache.put(key, bitmap)
                if (image.tag == key) {
                    image.imageTintList = null
                    image.setImageBitmap(bitmap)
                }
            }
        }
    }

    fun svg(input: InputStream, size: Int): Bitmap {
        val svg = SVG.getFromInputStream(input)
        if (svg.documentViewBox == null) {
            val width = svg.documentWidth.takeIf { it.isFinite() && it > 0 } ?: size.toFloat()
            val height = svg.documentHeight.takeIf { it.isFinite() && it > 0 } ?: size.toFloat()
            svg.setDocumentViewBox(0f, 0f, width, height)
        }
        svg.setDocumentWidth("100%")
        svg.setDocumentHeight("100%")
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            svg.renderToCanvas(Canvas(this), RectF(0f, 0f, size.toFloat(), size.toFloat()))
        }
    }

    fun raster(source: ImageDecoder.Source, size: Int): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val scale = size.toDouble() / maxOf(info.size.width, info.size.height)
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
            decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()),
                maxOf(1, (info.size.height * scale).toInt()))
        }
}

internal fun RecyclerView.reorderOnHold(
    directions: Int,
    enabled: () -> Boolean,
    move: (Int, Int) -> Unit,
    drop: () -> Unit
) {
    ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(directions, 0) {
        private var changed = false

        override fun isLongPressDragEnabled(): Boolean = enabled()

        override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(holder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                changed = false
                holder?.itemView?.animate()?.scaleX(1.045f)?.scaleY(1.045f)?.setDuration(100)?.start()
            }
        }

        override fun onMove(view: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            val source = from.bindingAdapterPosition
            val target = to.bindingAdapterPosition
            if (source == RecyclerView.NO_POSITION || target == RecyclerView.NO_POSITION || source == target) return false
            move(source, target)
            changed = true
            return true
        }

        override fun clearView(view: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(view, holder)
            holder.itemView.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            if (changed) {
                changed = false
                drop()
            }
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
    }).attachToRecyclerView(this)
}
