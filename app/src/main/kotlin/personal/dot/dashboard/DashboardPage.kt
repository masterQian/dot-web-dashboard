package personal.dot.dashboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR
import java.text.Normalizer
import java.util.Locale

internal class DashboardPage(
    context: Context,
    version: String,
    action: (String) -> Unit,
    private val open: (String) -> Unit,
    private val info: (String) -> Unit,
    private val reorder: (List<String>) -> Unit
) : LinearLayout(context) {
    private val layout = GridLayoutManager(context, 2)
    private val grid = RecyclerView(context)
    private val adapter = Cards()
    private val count = MaterialTextView(context)
    private val heading = LinearLayout(context)
    private val toolRow = LinearLayout(context)
    private val search = TextInputEditText(context)
    private val keyboard = SoftwareKeyboardControllerCompat(search)
    private val searchField = TextInputLayout(context)
    private val chips = ChipGroup(context)
    private val controls = listOf(
        Triple("导出备份", R.drawable.ic_backup_out, "backup"),
        Triple("恢复备份", R.drawable.ic_backup_in, "restore"),
        Triple("导入文件", R.drawable.ic_file_add, "import"),
        Triple("导入网页", R.drawable.ic_link_add, "link")
    ).map { (text, icon, key) ->
        context.actionButton(text, icon).apply {
            setOnClickListener {
                resetSearchFocus()
                action(key)
            }
        }
    }
    private var catalog = emptyList<AppPackage>()
    private var running = emptySet<String>()
    private var blocked = true
    private var filter = ""

    init {
        orientation = VERTICAL
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS
        defaultFocusHighlightEnabled = false
        val spacing = context.px(16)
        setPadding(spacing, context.px(8), spacing, 0)
        setBackgroundColor(context.role(MaterialR.attr.colorSurface))
        heading.gravity = Gravity.CENTER_VERTICAL
        val name = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(R.mipmap.ic_launcher)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(context.px(34), context.px(34)).apply { marginEnd = context.px(9) })
            addView(label("Dot控制台", MaterialR.style.TextAppearance_Material3_HeadlineSmall))
            addView(label("v" + version, MaterialR.style.TextAppearance_Material3_LabelLarge).apply {
                setPadding(context.px(8), 0, context.px(12), 0)
            })
        }
        val actions = LinearLayout(context).apply {
            gravity = Gravity.END
            for (button in controls) addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, context.px(46)).apply {
                marginStart = context.px(4)
            })
        }
        heading.addView(name)
        heading.addView(scrollRow(actions).apply { isFillViewport = true })
        addView(heading, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        toolRow.gravity = Gravity.CENTER_VERTICAL
        val section = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("我的应用", MaterialR.style.TextAppearance_Material3_TitleLarge).apply {
                isAccessibilityHeading = true
            })
            count.setTextAppearance(MaterialR.style.TextAppearance_Material3_LabelLarge)
            count.setPadding(context.px(8), 0, 0, 0)
            addView(count)
        }
        searchField.apply {
            hint = "搜索应用"
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setStartIconDrawable(R.drawable.ic_search)
            search.setSingleLine()
            search.showSoftInputOnFocus = false
            search.setOnClickListener {
                if (search.hasFocus() || search.requestFocus()) {
                    search.post {
                        if (search.hasFocus() && search.isShown) {
                            keyboard.show()
                        }
                    }
                }
            }
            addView(search)
        }
        toolRow.addView(section, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        toolRow.addView(searchField, LayoutParams(context.px(270), LayoutParams.WRAP_CONTENT))
        addView(toolRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        chips.isSingleSelection = true
        chips.isSelectionRequired = true
        chips.isSingleLine = true
        for ((key, label) in listOf("" to "全部", "package" to "网页应用", "link" to "网页链接", "pwa" to "PWA", "builtIn" to "内置应用")) {
            val chip = context.filterChip().apply {
                id = View.generateViewId()
                text = label
                tag = key
                isCheckable = true
                isChecked = key.isEmpty()
            }
            chips.addView(chip)
        }
        chips.setOnCheckedStateChangeListener { group, ids ->
            resetSearchFocus()
            filter = ids.firstOrNull()?.let { group.findViewById<Chip>(it)?.tag as? String }.orEmpty()
            updateCards()
        }
        addView(scrollRow(chips), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        grid.layoutManager = layout
        grid.adapter = adapter
        grid.setPadding(0, 0, 0, context.px(16))
        grid.clipToPadding = false
        addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        grid.reorderOnHold(ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            { !blocked }, { from, to ->
                adapter.items.add(to, adapter.items.removeAt(from))
                adapter.notifyItemMoved(from, to)
            }, {
                val ids = adapter.items.map(AppPackage::id)
                val visible = ids.toHashSet()
                val ordered = ids.iterator()
                reorder(catalog.map { if (it.id in visible) ordered.next() else it.id })
            })
        search.doAfterTextChanged { updateCards() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw && w > paddingLeft + paddingRight) {
            val available = w - paddingLeft - paddingRight
            searchField.layoutParams = LayoutParams(minOf(context.px(270), available * 58 / 100), LayoutParams.WRAP_CONTENT)
        }
        val wide = w >= context.px(700)
        val desired = if (wide) HORIZONTAL else VERTICAL
        if (heading.orientation != desired || oldw == 0) {
            heading.orientation = desired
            heading.gravity = if (wide) Gravity.CENTER_VERTICAL else Gravity.START
            heading.getChildAt(1).layoutParams =
                if (wide) LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                else LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        layout.spanCount = ((w - paddingLeft - paddingRight) / context.px(150)).coerceIn(2, 8)
    }

    fun resetSearchFocus() {
        val hadSearchFocus = search.hasFocus()
        requestFocus()
        if (hadSearchFocus) {
            keyboard.hide()
        }
    }

    fun render(apps: List<AppPackage>, activeTabs: Set<String>, busy: Boolean) {
        val changed = catalog != apps
        val previousRunning = running
        if (!changed && previousRunning == activeTabs && blocked == busy) return
        catalog = apps
        running = activeTabs
        blocked = busy
        controls.forEach { it.isEnabled = !busy }
        if (changed) updateCards()
        if (previousRunning != activeTabs) adapter.items.forEachIndexed { position, app ->
            if ((app.id in previousRunning) != (app.id in activeTabs)) adapter.notifyItemChanged(position)
        }
    }

    private fun updateCards() {
        val query = searchable(search.text?.toString().orEmpty().trim())
        val visible = catalog.filter {
            (filter.isEmpty() || it.kind == filter) &&
                (searchable(it.name).contains(query) || searchable(it.link.orEmpty()).contains(query))
        }
        count.text = if (visible.size == catalog.size) catalog.size.toString() + " 个"
            else visible.size.toString() + " / " + catalog.size + " 个"
        if (adapter.items != visible) {
            adapter.items.clear()
            adapter.items.addAll(visible)
            adapter.notifyDataSetChanged()
        }
    }

    private fun searchable(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun label(value: String, appearance: Int) = MaterialTextView(context).apply {
        text = value
        setTextAppearance(appearance)
    }

    private fun scrollRow(view: View) = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(view, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private inner class Cards : RecyclerView.Adapter<Card>() {
        val items = ArrayList<AppPackage>()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Card =
            Card(MaterialCardView(context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.px(128)).apply {
                    setMargins(context.px(4), context.px(4), context.px(4), context.px(4))
                }
                radius = context.px(22).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(context.role(MaterialR.attr.colorSurfaceContainer))
                rippleColor = ColorStateList.valueOf(context.role(MaterialR.attr.colorSecondaryContainer))
                isClickable = true
                isFocusable = true
            })
        override fun getItemCount() = items.size
        override fun onBindViewHolder(holder: Card, position: Int) = holder.bind(items[position])
    }

    private inner class Card(private val card: MaterialCardView) : RecyclerView.ViewHolder(card) {
        private val icon = ImageView(context)
        private val title = label("", MaterialR.style.TextAppearance_Material3_TitleSmall)
        private val category = badge("", MaterialR.attr.colorTertiaryContainer, MaterialR.attr.colorOnTertiaryContainer)
        private val runningBadge = badge("运行中", MaterialR.attr.colorSecondaryContainer, MaterialR.attr.colorOnSecondaryContainer)
        private val showInfo = context.iconButton(R.drawable.ic_info, "应用信息")

        init {
            val content = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(context.px(8), context.px(8), context.px(8), context.px(8))
                addView(icon, LayoutParams(context.px(46), context.px(46)))
                addView(title.apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.px(6)
                })
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    addView(category)
                    addView(runningBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.px(5)
                    })
                }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.px(6)
                })
            }
            card.addView(content, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            card.addView(showInfo, FrameLayout.LayoutParams(context.px(44), context.px(44), Gravity.END or Gravity.TOP))
        }

        fun bind(app: AppPackage) {
            AppIcons.bind(icon, app, 46)
            title.text = app.name
            val active = app.id in running
            category.text = when (app.kind) {
                "builtIn" -> "内置应用"
                "link" -> "网页链接"
                "pwa" -> "PWA"
                else -> "网页应用"
            }
            runningBadge.visibility = if (active) View.VISIBLE else View.GONE
            card.strokeColor = context.role(androidx.appcompat.R.attr.colorPrimary)
            card.strokeWidth = if (active) context.px(2) else 0
            card.contentDescription = app.name + "，" + category.text + if (active) "，运行中" else ""
            card.setOnClickListener {
                if (!blocked) {
                    resetSearchFocus()
                    open(app.id)
                }
            }
            showInfo.contentDescription = app.name + "的信息"
            showInfo.setOnClickListener {
                if (!blocked) {
                    resetSearchFocus()
                    info(app.id)
                }
            }
        }
    }

    private fun badge(value: String, fill: Int, ink: Int) =
        label(value, MaterialR.style.TextAppearance_Material3_LabelMedium).apply {
            gravity = Gravity.CENTER
            setSingleLine()
            setPadding(context.px(7), context.px(2), context.px(7), context.px(2))
            setTextColor(context.role(ink))
            background = GradientDrawable().apply {
                cornerRadius = context.px(12).toFloat()
                setColor(context.role(fill))
            }
        }
}
