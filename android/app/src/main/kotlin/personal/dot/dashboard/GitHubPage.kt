package personal.dot.dashboard

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

internal class GitHubPage(
    context: Context,
    configure: () -> Unit,
    private val load: (GitHubPage, Int) -> Unit,
    open: (String) -> Unit
) : LinearLayout(context) {
    private val status = MaterialTextView(context)
    private val apps = ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, ArrayList())
    private var revision = 0

    init {
        orientation = VERTICAL
        setPadding(context.px(16), context.px(12), context.px(16), context.px(12))
        setBackgroundColor(context.role(MaterialR.attr.colorSurface))
        addView(MaterialTextView(context).apply {
            text = "GitHub"
            setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleLarge)
        })
        addView(LinearLayout(context).apply {
            addView(context.actionButton("配置私有仓库", R.drawable.ic_manage).apply {
                setOnClickListener { configure() }
            })
            addView(context.actionButton("刷新", R.drawable.ic_backup_in).apply {
                setOnClickListener { refresh() }
            })
        })
        addView(status)
        addView(ListView(context).apply {
            adapter = apps
            setOnItemClickListener { _, _, position, _ -> apps.getItem(position)?.let(open) }
        }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun refresh() {
        val request = ++revision
        render(request, "正在读取仓库…", emptyList())
        load(this, request)
    }

    fun render(request: Int, message: String, ids: List<String>) {
        if (revision != request) return
        status.text = message
        apps.setNotifyOnChange(false)
        apps.clear()
        apps.addAll(ids)
        apps.notifyDataSetChanged()
    }
}
