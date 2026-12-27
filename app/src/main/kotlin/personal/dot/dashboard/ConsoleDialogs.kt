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
import com.google.android.material.checkbox.MaterialCheckBox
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
    private val respond: (Int, String, Boolean, String) -> Unit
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
        val checked = MaterialCheckBox(context).apply {
            text = "包含用户数据"
            isChecked = true
        }
        val submit: (String) -> Unit = { action -> respond(next, action, checked.isChecked, input.text?.toString().orEmpty()) }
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
        if (detail.isNotEmpty()) body.addView(label(detail, MaterialR.style.TextAppearance_Material3_BodyMedium))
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
        if (model.has("urlInput")) {
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            input.imeOptions = EditorInfo.IME_ACTION_GO
            input.setSingleLine()
            input.setText(model.optString("urlInput"))
            input.setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_GO) false else {
                    submit("accept")
                    true
                }
            }
            body.addView(TextInputLayout(context).apply {
                hint = "网页链接"
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                placeholderText = "https://example.com/"
                addView(input)
                if (model.has("inputError")) error = model.optString("inputError")
            })
        }
        if (model.optBoolean("checkbox")) body.addView(checked)
        if (progress) body.addView(LinearProgressIndicator(context).apply { isIndeterminate = true },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.px(18)))

        val builder = MaterialAlertDialogBuilder(context)
            .setCustomTitle(top)
            .setView(ScrollView(context).apply { addView(body) })
            .setCancelable(!progress)
            .setOnCancelListener { submit("cancel") }
        if (!progress && model.has("accept")) builder.setPositiveButton(model.optString("accept"), null)
        if (!progress && model.has("extra")) builder.setNeutralButton(model.optString("extra"), null)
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
        if (model.optBoolean("destructive")) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(context.role(android.R.attr.colorError))
        }
        if (model.optString("extra") == "删除") {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(context.role(android.R.attr.colorError))
        }
    }

    fun close() {
        current?.dismiss()
        current = null
        token = null
    }

    private fun label(value: String, style: Int) = MaterialTextView(context).apply {
        text = value
        setTextAppearance(style)
    }
}
