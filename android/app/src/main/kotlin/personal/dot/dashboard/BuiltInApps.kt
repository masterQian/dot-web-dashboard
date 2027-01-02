package personal.dot.dashboard

import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

internal const val GITHUB_APP_ID = "dot.builtin.github"

internal class BuiltInApps(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val theme: ConsoleTheme,
    githubPage: () -> View
) {
    private val host = context.packageManager.getPackageInfo(context.packageName, 0)
    private val registration = listOf(
        Entry(AppPackage.native("dot.builtin.settings", "设置", host.longVersionCode.toInt(), "settings-icon.svg")) {
            SettingsPage(context, host.versionName.orEmpty(), host.longVersionCode, restoreTabs, theme) { enabled ->
                preferences.edit().putBoolean(RESTORE_TABS, enabled).apply()
            }
        },
        Entry(AppPackage.native(GITHUB_APP_ID, "GitHub", host.longVersionCode.toInt(), "github-icon.png"), githubPage)
    )
    val entries: List<AppPackage> = registration.map(Entry::app) +
        AppPackage.native("dot.builtin.chatgpt", "ChatGPT", host.longVersionCode.toInt(), "chatgpt-icon.png")
            .copy(link = "https://chatgpt.com/")
    val restoreTabs: Boolean get() = preferences.getBoolean(RESTORE_TABS, true)

    fun createPage(id: String): View = registration.first { it.app.id == id }.create()

    private class Entry(val app: AppPackage, val create: () -> View)

    private companion object {
        const val RESTORE_TABS = "restoreTabsOnStartup"
    }
}

private class SettingsPage(
    context: Context,
    version: String,
    build: Long,
    restoreTabs: Boolean,
    theme: ConsoleTheme,
    onRestoreTabsChanged: (Boolean) -> Unit
) : ScrollView(context) {
    private val columns = LinearLayout(context)
    private val sidebar = column()
    private val settings = column()

    init {
        isFillViewport = true
        setBackgroundColor(context.role(MaterialR.attr.colorSurface))
        val inset = context.px(18)
        columns.setPadding(inset, inset, inset, inset)
        addView(columns, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        columns.addView(sidebar)
        columns.addView(settings)
        val introductory = section(sidebar, R.drawable.ic_info, "设置", highlighted = true)
        introductory.addView(text("Dot 控制台", MaterialR.style.TextAppearance_Material3_HeadlineSmall))
        introductory.addView(text("管理本地网页应用、在线网页和控制台外观。", MaterialR.style.TextAppearance_Material3_BodyMedium))
        val versions = section(sidebar, R.drawable.ic_tab_app, "版本信息")
        infoRow(versions, "控制台版本", version + "（" + build + "）")
        val webView = WebView.getCurrentWebViewPackage()
        infoRow(versions, "系统 WebView", webView?.versionName ?: "未知")
        webView?.packageName?.let { infoRow(versions, "WebView 提供程序", it) }
        val about = section(sidebar, R.drawable.ic_info, "关于")
        infoRow(about, "作者", "masterQian")
        about.addView(text("GitHub", MaterialR.style.TextAppearance_Material3_LabelLarge).apply { top(9) })
        val profile = "https://github.com/masterQian"
        about.addView(text(profile, MaterialR.style.TextAppearance_Material3_BodyLarge).apply {
            text = SpannableString(profile).apply {
                setSpan(URLSpan(profile), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setLinkTextColor(context.role(androidx.appcompat.R.attr.colorPrimary))
            movementMethod = LinkMovementMethod.getInstance()
        })

        val look = section(settings, R.drawable.ic_appearance, "外观")
        look.addView(text("显示模式", MaterialR.style.TextAppearance_Material3_TitleSmall).apply { top(10) })
        look.addView(group(listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色"), theme.mode, theme::setMode))
        look.addView(text("主题配色", MaterialR.style.TextAppearance_Material3_TitleSmall).apply { top(10) })
        look.addView(group(listOf("violet" to "紫罗兰", "blue" to "湖蓝", "green" to "青绿", "rose" to "玫瑰"),
            theme.palette, theme::setPalette,
            mapOf("violet" to 0xFF65548F.toInt(), "blue" to 0xFF365AA3.toInt(),
                "green" to 0xFF226B58.toInt(), "rose" to 0xFF934C71.toInt())))
        val startup = section(settings, R.drawable.ic_startup, "启动")
        startup.addView(MaterialSwitch(context).apply {
            text = "启动时恢复上次标签页"
            minHeight = context.px(52)
            isChecked = restoreTabs
            setOnCheckedChangeListener { _, checked -> onRestoreTabsChanged(checked) }
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == oldw) return
        val wide = w >= context.px(680)
        columns.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        sidebar.layoutParams = if (wide) LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, .8f).apply {
            marginEnd = context.px(14)
        } else LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        settings.layoutParams = if (wide) LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.2f)
            else LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }

    private fun group(
        labels: List<Pair<String, String>>, selected: String, select: (String) -> Unit,
        colors: Map<String, Int> = emptyMap()
    ) = ChipGroup(context).apply {
        isSingleSelection = true
        isSelectionRequired = true
        for ((key, label) in labels) {
            addView(context.filterChip().apply {
                id = View.generateViewId()
                text = label
                tag = key
                isCheckable = true
                isChecked = key == selected
                colors[key]?.let { color ->
                    chipIcon = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        setSize(context.px(16), context.px(16))
                    }
                    isChipIconVisible = true
                }
            })
        }
        setOnCheckedStateChangeListener { parent, checked ->
            checked.firstOrNull()?.let { parent.findViewById<Chip>(it)?.tag as? String }?.let(select)
        }
    }

    private fun section(host: LinearLayout, image: Int, name: String, highlighted: Boolean = false): LinearLayout {
        val inset = context.px(18)
        val block = column().apply { setPadding(inset, inset, inset, inset) }
        val heading = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(context.iconButton(image, name).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(context.px(34), context.px(34)))
            addView(text(name, MaterialR.style.TextAppearance_Material3_TitleLarge).apply {
                isAccessibilityHeading = true
            })
        }
        block.addView(heading)
        host.addView(MaterialCardView(context).apply {
            cardElevation = 0f
            radius = context.px(24).toFloat()
            strokeWidth = 0
            setCardBackgroundColor(context.role(if (highlighted) MaterialR.attr.colorSecondaryContainer
                else MaterialR.attr.colorSurfaceContainer))
            addView(block)
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.px(12)
        })
        return block
    }

    private fun infoRow(host: LinearLayout, label: String, value: String) {
        host.addView(text(label, MaterialR.style.TextAppearance_Material3_LabelLarge).apply { top(9) })
        host.addView(text(value, MaterialR.style.TextAppearance_Material3_BodyLarge))
    }

    private fun text(value: String, style: Int) = MaterialTextView(context).apply {
        text = value
        setTextAppearance(style)
    }

    private fun MaterialTextView.top(dp: Int) = setPadding(0, context.px(dp), 0, 0)
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
}
