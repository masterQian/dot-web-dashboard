package personal.dot.dashboard

import android.app.Activity
import android.graphics.Bitmap
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR
import org.json.JSONObject

internal class ConsoleDialogs(
    private val context: Activity,
    private val dark: Boolean,
    private val app: (String) -> AppPackage?,
    private val respond: (Int, String, String) -> Unit
) {
    private var current: AlertDialog? = null
    private var token: Int? = null

    fun render(model: JSONObject?, previewIcon: Bitmap? = null) {
        val next = model?.optInt("token")
        if (next == token) return
        current?.dismiss()
        current = null
        token = next
        if (model == null || next == null) return

        val progress = model.optBoolean("progress")
        val top = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.px(24), context.px(14), context.px(12), 0)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.px(24), context.px(4), context.px(24), context.px(14))
        }
        val input = TextInputEditText(context)
        val github = model.optJSONObject("githubConfig")
        var credential: TextInputEditText? = null
        val submit: (String) -> Unit = { action ->
            val value = input.text?.toString().orEmpty()
            val submitted = if (github != null && action == "accept") {
                JSONObject().put("repository", value).put("token", credential?.text?.toString().orEmpty()).toString()
            } else value
            credential?.text?.clear()
            respond(next, action, submitted)
        }
        val pkg = model.optJSONObject("packageInfo")?.optJSONObject("manifest")
        val found = pkg?.optString("id")?.let(app)
        if (found != null || previewIcon != null) {
            val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            top.addView(icon, LinearLayout.LayoutParams(context.px(44), context.px(44)).apply {
                marginEnd = context.px(10)
            })
            if (previewIcon != null) icon.setImageBitmap(previewIcon) else AppIcons.bind(icon, requireNotNull(found), 44)
        }
        top.addView(label(model.optString("heading"), MaterialR.style.TextAppearance_Material3_TitleLarge),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (!progress) {
            top.addView(context.iconButton(R.drawable.ic_toolbar_close, "关闭").apply {
                setOnClickListener { submit("cancel") }
            }, LinearLayout.LayoutParams(context.px(48), context.px(48)))
        }
        val detail = model.optString("detail")
        if (detail.isNotEmpty()) body.addView(label(detail, MaterialR.style.TextAppearance_Material3_BodyMedium).apply {
            if (model.optBoolean("selectableDetail")) {
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
        })
        if (pkg != null) {
            val known = linkedMapOf("name" to "应用名称", "id" to "包名", "version" to "应用版本",
                "manifestVersion" to "清单版本", "entry" to "入口文件", "icon" to "图标文件",
                "url" to "网页链接", "pwaId" to "PWA 标识", "pwaScope" to "PWA 作用域", "implementation" to "实现方式")
            val fields = known.keys.filter(pkg::has) + pkg.keys().asSequence().filter { it !in known }.toList()
            for (key in fields) {
                body.addView(label(known[key] ?: key, MaterialR.style.TextAppearance_Material3_LabelMedium).apply {
                    setPadding(0, context.px(8), 0, 0)
                })
                body.addView(label(pkg.opt(key)?.toString().orEmpty(), MaterialR.style.TextAppearance_Material3_BodyMedium).apply {
                    setTextIsSelectable(true)
                })
            }
        }
        val urlInput = model.has("urlInput")
        if (urlInput || model.has("nameInput")) {
            input.inputType = InputType.TYPE_CLASS_TEXT or (if (urlInput) InputType.TYPE_TEXT_VARIATION_URI else 0)
            val imeAction = if (urlInput) EditorInfo.IME_ACTION_GO else EditorInfo.IME_ACTION_DONE
            input.imeOptions = imeAction
            input.setSingleLine()
            input.setText(model.optString(if (urlInput) "urlInput" else "nameInput"))
            if (!urlInput && !model.has("inputError")) input.selectAll()
            input.setOnEditorActionListener { _, action, _ ->
                if (action != imeAction) false else {
                    submit("accept")
                    true
                }
            }
            body.addView(TextInputLayout(context).apply {
                hint = if (urlInput) "网页链接" else "应用名称"
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                if (urlInput) placeholderText = "https://example.com/"
                addView(input)
                if (model.has("inputError")) error = model.optString("inputError")
            })
        }
        if (github != null) {
            input.setText(github.optString("repository"))
            body.addView(field("私有仓库（所有者/仓库）", input))
            credential = TextInputEditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }.also { key ->
                body.addView(field("Fine-grained personal access token", key).apply {
                    helperText = if (github.optBoolean("saved")) "留空保留已保存的令牌" else "令牌需要此仓库的 Contents 权限"
                })
            }
        }
        model.optJSONArray("sections")?.let { sections ->
            val wide = context.resources.configuration.screenWidthDp >= 720
            val columns = LinearLayout(context).apply {
                orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            for (index in 0 until sections.length()) {
                val section = sections.getJSONObject(index)
                val group = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, context.px(12), if (wide && index == 0) context.px(12) else 0, 0)
                    addView(label(section.getString("heading"), MaterialR.style.TextAppearance_Material3_TitleMedium))
                    section.optString("status").takeIf(String::isNotBlank)?.let {
                        addView(label(it, MaterialR.style.TextAppearance_Material3_BodyMedium))
                    }
                    section.optJSONArray("rows")?.let { rows ->
                        for (row in 0 until rows.length()) addView(transferRow(rows.getJSONObject(row), submit))
                    }
                    val items = section.getJSONArray("items")
                    for (item in 0 until items.length()) {
                        val entry = items.getJSONObject(item)
                        addView(context.actionButton(entry.getString("label"), R.drawable.ic_manage).apply {
                            setOnClickListener { submit(entry.getString("action")) }
                        })
                    }
                }
                columns.addView(group, if (wide) LinearLayout.LayoutParams(0, -2, if (index == 0) 1.25f else 1f)
                    else LinearLayout.LayoutParams(-1, -2))
            }
            body.addView(columns)
        }
        if (progress) body.addView(LinearProgressIndicator(context).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.px(18)))

        val builder = MaterialAlertDialogBuilder(context)
            .setCustomTitle(top)
            .setView(ScrollView(context).apply { addView(body) })
            .setCancelable(!progress)
            .setOnCancelListener { submit("cancel") }
        if (!progress && model.has("accept")) builder.setPositiveButton(model.optString("accept"), null)
        if (!progress && model.has("extra")) builder.setNeutralButton(model.optString("extra"), null)
        if (!progress && model.has("negative")) builder.setNegativeButton(model.optString("negative"), null)
        val dialog = builder.create()
        // Keep the activity in control of the system bars until the dialog's flags are applied.
        val window = dialog.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        window?.let { immersive(it, dark) }
        dialog.show()
        window?.let {
            immersive(it, dark)
            it.decorView.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
                if (focused) immersive(it, dark)
            }
            it.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        current = dialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { submit("accept") }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { submit("extra") }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { submit("negative") }
        if (model.optBoolean("destructive")) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(context.role(android.R.attr.colorError))
        }
        if (model.optString("extra") == "删除") {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(context.role(android.R.attr.colorError))
        }
        if (model.optString("negative") == "删除") {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(context.role(android.R.attr.colorError))
        }
    }

    fun close() {
        current?.dismiss()
        current = null
        token = null
    }

    private fun transferRow(row: JSONObject, submit: (String) -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, context.px(5), 0, context.px(5))
        val title = row.getString("label")
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, MaterialR.style.TextAppearance_Material3_TitleSmall))
            addView(label(row.getString("extension"), MaterialR.style.TextAppearance_Material3_BodySmall))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        for ((key, text) in listOf("import" to "导入", "export" to "导出")) {
            addView(MaterialButton(context, null, MaterialR.attr.materialButtonOutlinedStyle).apply {
                this.text = text
                contentDescription = text + title
                minWidth = 0
                minimumWidth = 0
                setPadding(context.px(7), 0, context.px(7), 0)
                setOnClickListener { submit(row.getString(key)) }
            }, LinearLayout.LayoutParams(-2, context.px(48)).apply {
                marginStart = context.px(4)
            })
        }
    }

    private fun field(title: String, input: TextInputEditText) = TextInputLayout(context).apply {
        hint = title
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        setPadding(0, context.px(10), 0, 0)
        input.setSingleLine()
        addView(input)
    }

    private fun label(value: String, style: Int) = MaterialTextView(context).apply {
        text = value
        setTextAppearance(style)
    }
}
