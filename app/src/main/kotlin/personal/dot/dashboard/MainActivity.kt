package personal.dot.dashboard

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.webkit.JavaScriptReplyProxy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var packages: PackageStore
    private lateinit var data: DataStore
    private lateinit var backups: BackupStore
    private lateinit var content: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var tabStrip: BrowserTabs
    private lateinit var homeView: WebView
    private lateinit var runningDir: File
    private val tabs = ArrayList<Tab>()
    private var tabLoading = false
    private var libraryReady = false
    private var requestedTab: Tab? = null
    private var activeTab: Tab? = null

    private val currentView: WebView get() = activeTab?.web?.view ?: homeView
    private val currentApp: AppPackage? get() = activeTab?.app
    @Volatile
    private var catalog = emptyList<AppPackage>()
    private var busy = false
    private var status = ""
    private var statusError = false
    private val imports = ArrayDeque<Incoming>()
    private var pendingImport: BackupStore.Import? = null
    private var modal: JSONObject? = null
    private var modalAction: ((String, Boolean) -> Unit)? = null
    private var modalSerial = 0
    private var exportId: String? = null
    private var exportData = true
    private var pickerOpen = false
    private var importLinkPending = false
    private var order = emptyList<String>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        packages = PackageStore(filesDir)
        data = DataStore(filesDir)
        backups = BackupStore(packages, data, cacheDir)
        exportId = state?.getString("exportId")
        exportData = state?.getBoolean("exportData", true) ?: true
        pickerOpen = state?.getBoolean("pickerOpen") ?: false
        importLinkPending = state?.getBoolean("importLinkPending") ?: false
        busy = pickerOpen
        val saved = JSONArray(getPreferences(MODE_PRIVATE).getString("appOrder", "[]"))
        order = List(saved.length()) { saved.optString(it) }
        runningDir = File(File(filesDir, "running"), UUID.randomUUID().toString())
        readTabs()
        buildLayout()
        applyBars()
        initializeHome()
        if (state == null) acceptIncomingIntent(intent)
        else requestedTab = tabs.firstOrNull { it.id == state.getString("app") }
        nextImport()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIncomingIntent(intent)
    }

    override fun onSaveInstanceState(state: Bundle) {
        state.putString("app", currentApp?.id)
        state.putString("exportId", exportId)
        state.putBoolean("exportData", exportData)
        state.putBoolean("pickerOpen", pickerOpen)
        state.putBoolean("importLinkPending", importLinkPending)
        super.onSaveInstanceState(state)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyBars()
        (content.parent as View).apply {
            setBackgroundColor(chromeColor())
            requestApplyInsets()
        }
        renderTabs()
        (bar.getChildAt(0) as ImageButton).imageTintList = ColorStateList.valueOf(getColor(R.color.console_foreground))
        homeView.setBackgroundColor(chromeColor())
        tabs.forEach { it.web?.view?.setBackgroundColor(chromeColor()) }
    }

    override fun onDestroy() {
        pendingImport?.let { preview -> io.execute(preview::close) }
        pendingImport = null
        for (tab in tabs) {
            tab.closed = true
            tab.web?.view?.let(::disposeView)
        }
        disposeView(homeView)
        io.execute { runningDir.deleteRecursively() }
        super.onDestroy()
    }

    @Deprecated("Handled through the Activity back callback on supported versions.")
    override fun onBackPressed() {
        if (currentApp != null) {
            if (currentView.canGoBack()) currentView.goBack() else selectTab(null)
        }
        else if (modal != null) respondToModal(modal?.optInt("token") ?: 0, "cancel", false)
        else if (!busy) super.onBackPressed()
    }

    private fun applyBars() {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 30) {
            val flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.decorView.windowInsetsController?.setSystemBarsAppearance(if (night) 0 else flags, flags)
        }
        else {
            window.statusBarColor = chromeColor()
            window.navigationBarColor = chromeColor()
        }
    }

    private fun chromeColor(): Int = getColor(R.color.console_background)

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(chromeColor())
        }
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val system = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(system.left, system.top, system.right, maxOf(system.bottom, keyboard.bottom))
                WindowInsets.CONSUMED
            }
        }
        bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
        }
        val home = ImageButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            setImageResource(R.drawable.ic_toolbar_back)
            imageTintList = ColorStateList.valueOf(getColor(R.color.console_foreground))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "返回控制台"
            tooltipText = contentDescription
            setOnClickListener { selectTab(null) }
        }
        tabStrip = BrowserTabs(this, ::selectById, ::closeTab, ::moveTab)
        bar.addView(home, LinearLayout.LayoutParams(dp(48), dp(52)))
        bar.addView(tabStrip, LinearLayout.LayoutParams(0, dp(52), 1f))
        bar.visibility = View.GONE
        content = FrameLayout(this)
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun initializeHome() {
        createHome()
        runIo({
            if (!runningRootPrepared) {
                File(filesDir, "running").deleteRecursively()
                runningRootPrepared = true
            }
            packages.recover(data)
            packages.list()
        }) { apps ->
            catalog = apps
            libraryReady = true
            pushCatalog()
            loadNextTab()
        }
    }

    private fun createHome() {
        val local = OfflineWeb(this, null, { catalog }, ::homeMessage, {
            disposeView(homeView)
            createHome()
        })
        homeView = local.view
        attachPage(homeView)
        if (activeTab == null) activatePage(homeView) else hidePage(homeView)
        local.start()
    }

    private fun readTabs() {
        val saved = getPreferences(MODE_PRIVATE).getString("openTabs", null) ?: return
        val entries = try {
            JSONArray(saved)
        }
        catch (_: org.json.JSONException) {
            return
        }
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (id.isBlank() || tabs.any { it.id == id }) continue
            tabs.add(Tab(id, item.optString("url").ifBlank { null }))
        }
    }

    private fun saveTabs() {
        val entries = JSONArray()
        for (tab in tabs) entries.put(JSONObject().put("id", tab.id).put("url", tab.route))
        getPreferences(MODE_PRIVATE).edit().putString("openTabs", entries.toString()).apply()
    }

    private fun openApp(id: String) {
        if (busy || catalog.none { it.id == id }) return
        val tab = tabs.firstOrNull { it.id == id } ?: Tab(id).also {
            tabs.add(it)
            saveTabs()
        }
        if (tab.web != null) selectTab(tab)
        else {
            requestedTab = tab
            loadNextTab()
        }
    }

    private fun loadNextTab() {
        if (!libraryReady || tabLoading || busy || isDestroyed) return
        val tab = requestedTab?.takeIf { it.web == null } ?: tabs.firstOrNull { it.web == null } ?: return
        tabLoading = true
        runIo({
            packages.get(tab.id)?.let { packages.copyForTab(it, File(runningDir, UUID.randomUUID().toString())) }
        }, { error ->
            tabLoading = false
            if (!tab.closed) {
                closeTab(tab.id)
                updateStatus("无法打开网页应用。 " + error, true)
            }
            loadNextTab()
        }, { app -> app?.root?.deleteRecursively() }) { app ->
            tabLoading = false
            if (app == null || tab.closed) {
                if (app != null) io.execute { app.root.deleteRecursively() }
                if (!tab.closed) closeTab(tab.id)
                loadNextTab()
                return@runIo
            }
            tab.app = app
            val local = OfflineWeb(this, app, { emptyList() }, { text, reply -> storageMessage(tab, text, reply) }, {
                if (!tab.closed) {
                    closeTab(tab.id)
                    updateStatus("「" + app.name + "」的网页渲染进程已退出。", true)
                }
            }, { url ->
                if (!tab.closed && tab.route != url) {
                    tab.route = url
                    saveTabs()
                }
            })
            tab.web = local
            attachPage(local.view)
            hidePage(local.view)
            if (requestedTab === tab && !busy && modal == null) selectTab(tab)
            else {
                renderTabs()
                pushCatalog()
            }
            local.start(tab.route)
            loadNextTab()
        }
    }

    private fun attachPage(view: WebView) {
        content.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun hidePage(view: WebView) {
        view.clearFocus()
        view.visibility = View.INVISIBLE
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun activatePage(view: WebView) {
        view.bringToFront()
        view.visibility = View.VISIBLE
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun selectById(id: String) {
        tabs.firstOrNull { it.id == id && it.web != null }?.let(::selectTab)
    }

    private fun selectTab(tab: Tab?) {
        requestedTab = null
        if (activeTab !== tab) {
            hidePage(currentView)
            activeTab = tab
            activatePage(currentView)
        }
        bar.visibility = if (tab == null) View.GONE else View.VISIBLE
        renderTabs()
        pushCatalog()
    }

    private fun renderTabs() {
        if (bar.visibility == View.VISIBLE) tabStrip.render(tabs.mapNotNull(Tab::app), activeTab?.id)
    }

    private fun moveTab(id: String, target: String) {
        val from = tabs.indexOfFirst { it.id == id }
        val to = tabs.indexOfFirst { it.id == target }
        if (from < 0 || to < 0 || from == to) return
        val tab = tabs.removeAt(from)
        tabs.add(to, tab)
        saveTabs()
        renderTabs()
    }

    private fun closeTab(id: String) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return
        val tab = tabs.removeAt(index)
        if (activeTab === tab) {
            val replacement = tabs.drop(index).firstOrNull { it.web != null }
                ?: tabs.take(index).lastOrNull { it.web != null }
            selectTab(replacement)
        }
        stopTab(tab)
        saveTabs()
        renderTabs()
        pushCatalog()
    }

    private fun suspendTabs(ids: Set<String>): List<Tab> {
        val replacements = ArrayList<Tab>()
        for (index in tabs.indices) {
            val previous = tabs[index]
            if (previous.id !in ids) continue
            if (activeTab === previous) selectTab(null)
            val replacement = Tab(previous.id, previous.route)
            tabs[index] = replacement
            replacements.add(replacement)
            stopTab(previous)
        }
        if (replacements.isNotEmpty()) {
            renderTabs()
            pushCatalog()
        }
        return replacements
    }

    private fun stopTab(tab: Tab) {
        tab.closed = true
        if (requestedTab === tab) requestedTab = null
        tab.web?.view?.let(::disposeView)
        tab.app?.root?.let { root -> io.execute { root.deleteRecursively() } }
    }

    private fun disposeView(view: WebView) {
        content.removeView(view)
        view.destroy()
    }

    private class Tab(val id: String, var route: String? = null) {
        var app: AppPackage? = null
        var web: OfflineWeb? = null
        @Volatile var closed = false
    }

    private fun homeMessage(text: String, reply: JavaScriptReplyProxy) {
        val request = try {
            if (text.length > 512 * 1024) throw IOException("无效控制台操作")
            Formats.json(text.toByteArray())
        }
        catch (_: Exception) {
            return
        }
        val method = request.optString("method")
        if (method == "catalog") {
            reply.postMessage(homeModel().toString())
            return
        }
        if (method == "dialog") {
            respondToModal(request.optInt("token"), request.optString("action"), request.optBoolean("checked"))
            return
        }
        if (busy || modal != null) return
        when (method) {
            "open" -> request.optString("id").takeIf { it.isNotEmpty() }?.let(::openApp)
            "import" -> chooseImport(false)
            "backup" -> chooseExport(null)
            "restore" -> chooseImport(true)
            "menu" -> catalog.firstOrNull { it.id == request.optString("id") }?.let(::appMenu)
            "order" -> {
                val ids = request.optJSONArray("ids") ?: return
                val next = List(ids.length()) { ids.optString(it) }
                val installed = catalog.map(AppPackage::id).toSet()
                if (next.size == installed.size && next.toSet() == installed) {
                    order = next
                    getPreferences(MODE_PRIVATE).edit().putString("appOrder", JSONArray(order).toString()).apply()
                    pushCatalog()
                }
            }
        }
    }

    private fun homeModel(): JSONObject {
        val positions = order.withIndex().associate { it.value to it.index }
        val entries = JSONArray()
        catalog.sortedBy { positions[it.id] ?: Int.MAX_VALUE }.forEach { app -> entries.put(app.summary().put("running", tabs.any { it.id == app.id && it.web != null })) }
        return JSONObject().put("apps", entries).put("status", status).put("error", statusError)
            .put("busy", busy).put("modal", modal ?: JSONObject.NULL)
            .put("version", packageManager.getPackageInfo(packageName, 0).versionName.orEmpty())
    }

    private fun pushCatalog() {
        homeView.evaluateJavascript("window.dotHomeRender?.(" + homeModel() + ")", null)
    }

    private fun storageMessage(tab: Tab, text: String, reply: JavaScriptReplyProxy) {
        io.execute {
            if (tab.closed) return@execute
            val response = JSONObject()
            try {
                if (text.length > DataStore.APP_LIMIT + 1024) throw IOException("请求超过大小限制")
                val request = Formats.json(text.toByteArray())
                response.put("id", request.getInt("id"))
                response.put("value", data.perform(tab.id, request))
                response.put("ok", true)
            }
            catch (e: Exception) {
                response.put("error", message(e))
            }
            runOnUiThread {
                if (!isDestroyed && !tab.closed) {
                    try {
                        reply.postMessage(response.toString())
                    }
                    catch (_: RuntimeException) {
                    }
                }
            }
        }
    }

    private fun acceptIncomingIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW && intent.dataString in setOf("dotconsole://import/destiny", "dotconsole://import", "dotconsole://import/")) {
            importLinkPending = true
            nextImport()
        }
        else sharedFile(intent)?.let { enqueue(it, mimeType = intent.type) }
    }

    private fun sharedFile(intent: Intent): Uri? {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                val stream = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                }
                stream ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            }
            else -> null
        }
        return uri?.takeIf { it.scheme == "content" }
    }

    private fun chooseImport(restore: Boolean) {
        launchPicker(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
            if (restore) RESTORE_REQUEST else IMPORT_REQUEST)
    }

    private fun chooseExport(app: AppPackage?) {
        exportId = app?.id
        val date = java.time.LocalDate.now()
        val name = (app?.id ?: "dot-backup") + "-" + date + Formats.EXTENSION
        launchPicker(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(Formats.MIME_TYPE).putExtra(Intent.EXTRA_TITLE, name), EXPORT_REQUEST)
    }

    private fun confirmExport(uri: Uri) {
        val app = exportId?.let { id -> catalog.firstOrNull { it.id == id } }
        val label = if (app == null) "确认导出全部应用" else "确认导出「" + app.name + "」"
        val message = if (app == null) "备份包含所有已安装应用的文件资源和通过 DotStorage 保存的用户数据。"
            else "备份包含此应用的完整文件资源。"
        showModal(label, message, "导出", checkbox = exportId != null) { action, checked ->
            if (action == "accept") {
                exportData = exportId == null || checked
                export(uri)
            }
        }
    }

    private fun appMenu(app: AppPackage) {
        showModal(app.name, "版本 " + app.version, "导出", extra = "删除") { action, _ ->
            when (action) {
                "accept" -> chooseExport(app)
                "extra" -> showModal("删除「" + app.name + "」", "该应用的标签页会关闭，应用文件和通过 DotStorage 保存的用户数据将被删除。", "删除", destructive = true) { confirm, _ ->
                    if (confirm == "accept") {
                        closeTab(app.id)
                        progress("正在删除应用…")
                        runIo({
                            packages.delete(app.id, data)
                            packages.list()
                        }, ::operationFailed) { apps ->
                            order = order.filter { it != app.id }
                            getPreferences(MODE_PRIVATE).edit().putString("appOrder", JSONArray(order).toString()).apply()
                            catalog = apps
                            finishOperation()
                        }
                    }
                }
            }
        }
    }

    private fun showModal(
        heading: String,
        detail: String,
        accept: String? = null,
        checkbox: Boolean = false,
        destructive: Boolean = false,
        extra: String? = null,
        cancel: String = "取消",
        action: (String, Boolean) -> Unit = { _, _ -> }
    ) {
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("detail", detail)
            .put("accept", accept).put("extra", extra).put("checkbox", checkbox).put("cancel", cancel)
            .put("destructive", destructive)
        modalAction = action
        pushCatalog()
    }

    private fun respondToModal(token: Int, action: String, checked: Boolean) {
        if (modal?.optInt("token") != token) return
        val callback = modalAction ?: return
        modal = null
        modalAction = null
        callback(action, checked)
        pushCatalog()
        nextImport()
        loadNextTab()
    }

    private fun progress(heading: String) {
        busy = true
        updateStatus("", false)
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("progress", true)
        modalAction = null
        pushCatalog()
    }

    private fun launchPicker(intent: Intent, code: Int) {
        try {
            requestedTab = null
            pickerOpen = true
            busy = true
            @Suppress("DEPRECATION")
            startActivityForResult(intent, code)
        }
        catch (_: android.content.ActivityNotFoundException) {
            pickerOpen = false
            operationFailed("设备上没有可用的系统文件选择器。")
        }
    }

    @Deprecated("Uses the framework document picker without additional dependencies.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, result: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, result)
        if (requestCode != IMPORT_REQUEST && requestCode != EXPORT_REQUEST && requestCode != RESTORE_REQUEST) return
        pickerOpen = false
        busy = false
        val uri = result?.data?.takeIf { it.scheme == "content" }
        if (resultCode != RESULT_OK || uri == null) {
            finishOperation()
            return
        }
        when (requestCode) {
            IMPORT_REQUEST -> enqueue(uri, mimeType = result.type)
            RESTORE_REQUEST -> enqueue(uri, restore = true, mimeType = result.type)
            EXPORT_REQUEST -> confirmExport(uri)
        }
    }

    private fun export(uri: Uri) {
        val id = exportId
        val includeData = exportData
        progress("正在生成 .destiny 文件…")
        runIo({
            val output = contentResolver.openOutputStream(uri, "wt") ?: throw IOException("无法写入备份文件")
            output.use { backups.write(it, id, includeData) }
        }, ::operationFailed) {
            busy = false
            showModal("已导出 .destiny 文件", "文件已保存到你选择的位置。", cancel = "关闭")
        }
    }

    private fun enqueue(uri: Uri, restore: Boolean = false, mimeType: String? = null) {
        imports.addLast(Incoming(uri, restore, mimeType))
        nextImport()
    }

    private fun nextImport() {
        if (busy || modal != null) return
        if (imports.isEmpty()) {
            if (importLinkPending) {
                importLinkPending = false
                if (currentApp != null || requestedTab != null) selectTab(null)
                chooseImport(false)
            }
            return
        }
        val incoming = imports.removeFirst()
        if (currentApp != null || requestedTab != null) selectTab(null)
        progress("正在检查导入文件…")
        runIo({ openIncoming(incoming).use { backups.inspect(it, incoming.restore) } },
            ::operationFailed, BackupStore.Import::close) { preview ->
            pendingImport = preview
            when (preview) {
                is BackupStore.Install -> confirmInstall(preview)
                is BackupStore.Restore -> confirmRestore(preview)
            }
        }
    }

    private fun confirmInstall(preview: BackupStore.Install) {
        val app = preview.pending.app
        val current = preview.pending.installedVersion
        val version = if (current == null) "版本 " + app.version else "当前版本 " + current + " · 导入版本 " + app.version
        val details = listOf(app.name, version, "应用 ID  " + app.id, "入口  " + app.entry, "图标文件  " + app.icon).joinToString("\n")
        if (current != null && app.version < current) {
            showModal("无法更新网页应用", details + "\n\n导入版本不能低于已安装版本。", cancel = "关闭") { _, _ ->
                discardImport(preview)
            }
            return
        }
        val action = when (current) {
            null -> "安装"
            app.version -> "覆盖"
            else -> "更新"
        }
        showModal("确认" + action + "网页应用", details, action) { choice, _ ->
            if (choice == "accept") {
                pendingImport = null
                progress("正在" + action + "网页应用…")
                val restart = if (current == null) emptyList() else suspendTabs(setOf(app.id))
                runIo({
                    preview.use { packages.install(it.pending, data) }
                    packages.list()
                }, ::operationFailed) { apps ->
                    catalog = apps
                    restart.forEach { it.route = null }
                    if (restart.isNotEmpty()) saveTabs()
                    finishOperation()
                }
            }
            else discardImport(preview)
        }
    }

    private fun confirmRestore(preview: BackupStore.Restore) {
        val older = preview.apps.firstOrNull { it.installedVersion?.let { version -> it.app.version < version } == true }
        if (older != null) {
            val detail = older.app.name + "在备份中的版本是 " + older.app.version +
                "，低于已安装版本 " + older.installedVersion + "。此备份无法恢复。"
            showModal("无法恢复备份", detail, cancel = "关闭") { _, _ -> discardImport(preview) }
            return
        }
        val count = preview.apps.size
        val dataCount = preview.values.length()
        val detail = "备份包含 " + count + " 个应用的文件资源和 " + dataCount + " 个应用的数据记录。同一 ID 的内容会按备份覆盖。"
        showModal("确认恢复备份", detail, "恢复") { action, _ ->
            if (action == "accept") {
                pendingImport = null
                progress("正在恢复备份…")
                val restoredIds = preview.apps.map { it.app.id }.toSet()
                val restart = suspendTabs(restoredIds + preview.values.keys().asSequence().toSet())
                runIo({
                    preview.use { packages.restore(it.apps, data, it.values) }
                    packages.list()
                }, ::operationFailed) { apps ->
                    catalog = apps
                    restart.filter { it.id in restoredIds }.forEach { it.route = null }
                    if (restart.isNotEmpty()) saveTabs()
                    finishOperation()
                }
            }
            else discardImport(preview)
        }
    }

    private fun discardImport(preview: BackupStore.Import) {
        pendingImport = null
        io.execute(preview::close)
        finishOperation()
    }

    private fun operationFailed(error: String) {
        busy = false
        showModal("无法完成操作", error, cancel = "关闭")
        loadNextTab()
    }

    private fun finishOperation() {
        busy = false
        modal = null
        modalAction = null
        updateStatus("", false)
        pushCatalog()
        loadNextTab()
        nextImport()
    }

    private data class Incoming(val uri: Uri, val restore: Boolean, val mimeType: String?)

    private fun openIncoming(incoming: Incoming): InputStream {
        val uri = incoming.uri
        val displayName = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column < 0) null else cursor.getString(column)
                }
                else null
            }
        }
        catch (_: UnsupportedOperationException) {
            null
        }
        catch (_: IllegalArgumentException) {
            null
        }
        val name = displayName?.trim()?.takeIf(String::isNotEmpty)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        val hasExtension = name?.endsWith(Formats.EXTENSION, ignoreCase = true) == true
        val legacyBackup = incoming.restore && name?.endsWith(".json", ignoreCase = true) == true
        val knownType = incoming.mimeType in setOf(Formats.MIME_TYPE, Formats.ALTERNATE_MIME_TYPE) ||
            contentResolver.getType(uri) in setOf(Formats.MIME_TYPE, Formats.ALTERNATE_MIME_TYPE)
        if (!hasExtension && !legacyBackup && !knownType) {
            throw IOException("请选用 .destiny 文件")
        }
        return open(uri)
    }

    private fun open(uri: Uri): InputStream =
        contentResolver.openInputStream(uri) ?: throw IOException("无法打开文件")

    private fun updateStatus(next: String, error: Boolean = false) {
        status = next
        statusError = error
        if (currentApp == null) {
            homeView.evaluateJavascript("window.dotHomeStatus?.(" + JSONObject.quote(next) + "," + error + "," + busy + ")", null)
        }
        else toast(next)
    }

    private fun <T> runIo(
        task: () -> T,
        failure: (String) -> Unit = { updateStatus(it, true) },
        abandoned: ((T) -> Unit)? = null,
        success: (T) -> Unit
    ) {
        io.execute {
            try {
                val value = task()
                runOnUiThread {
                    if (!isDestroyed) success(value)
                    else if (abandoned != null) io.execute { abandoned(value) }
                }
            }
            catch (e: Exception) {
                runOnUiThread { if (!isDestroyed) failure(message(e)) }
            }
        }
    }

    private fun message(e: Exception): String = when (e) {
        is java.util.zip.ZipException -> "文件不是有效的 .destiny 容器"
        is SecurityException -> "系统没有授予此文件的读取或写入权限"
        is IOException -> if (e.message?.contains('/') == true) "文件读写失败" else e.message ?: "文件读写失败"
        else -> "无法完成此操作，文件格式可能有误"
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun dp(size: Int): Int = (size * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private val io = Executors.newSingleThreadExecutor()
        private var runningRootPrepared = false
        private const val IMPORT_REQUEST = 101
        private const val EXPORT_REQUEST = 102
        private const val RESTORE_REQUEST = 103
    }
}
