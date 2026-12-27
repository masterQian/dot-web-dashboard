package personal.dot.dashboard

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import com.google.android.material.R as MaterialR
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
    private lateinit var webDownloads: WebDownloads
    private lateinit var builtIns: BuiltInApps
    private lateinit var consoleTheme: ConsoleTheme
    private lateinit var dialogs: ConsoleDialogs
    private lateinit var content: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var tabStrip: BrowserTabs
    private lateinit var homeView: DashboardPage
    private lateinit var runningDir: File
    private val tabs = ArrayList<Tab>()
    private var tabLoading = false
    private var libraryReady = false
    private var requestedTab: Tab? = null
    private var activeTab: Tab? = null

    private val currentView: View get() = activeTab?.page ?: homeView
    private val currentApp: AppPackage? get() = activeTab?.app
    @Volatile
    private var catalog = emptyList<AppPackage>()
    private var busy = false
    private val imports = ArrayDeque<Incoming>()
    private var pendingImport: BackupStore.Import? = null
    private var modal: JSONObject? = null
    private var modalAction: ((String, Boolean) -> Unit)? = null
    private var modalSerial = 0
    private var modalIcon: Bitmap? = null
    private var websiteProbe: WebsiteProbe? = null
    private var exportId: String? = null
    private var exportData = true
    private var pickerOpen = false
    private var importLinkPending = false
    private var order = emptyList<String>()

    override fun onCreate(state: Bundle?) {
        consoleTheme = ConsoleTheme(this, getPreferences(MODE_PRIVATE))
        consoleTheme.apply()
        super.onCreate(state)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        builtIns = BuiltInApps(this, getPreferences(MODE_PRIVATE), consoleTheme)
        dialogs = ConsoleDialogs(this, consoleTheme.dark, { id -> catalog.firstOrNull { it.id == id } }, ::respondToModal)
        packages = PackageStore(filesDir, builtIns.entries)
        data = DataStore(filesDir)
        backups = BackupStore(packages, data, cacheDir)
        webDownloads = WebDownloads(this, { view -> !pickerOpen && view === currentView },
            { text -> if (currentApp != null) toast(text) },
            state?.getBoolean("webExportPickerOpen") ?: false)
        exportId = state?.getString("exportId")
        exportData = state?.getBoolean("exportData", true) ?: true
        pickerOpen = state?.getBoolean("pickerOpen") ?: false
        importLinkPending = state?.getBoolean("importLinkPending") ?: false
        busy = pickerOpen
        val saved = JSONArray(getPreferences(MODE_PRIVATE).getString("appOrder", "[]"))
        order = List(saved.length()) { saved.optString(it) }
        runningDir = File(File(filesDir, "running"), UUID.randomUUID().toString())
        if (state != null || builtIns.restoreTabs) readTabs()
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
        state.putBoolean("webExportPickerOpen", webDownloads.pickerOpen)
        state.putBoolean("importLinkPending", importLinkPending)
        super.onSaveInstanceState(state)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (consoleTheme.followsNewConfiguration(newConfig)) {
            recreate()
            return
        }
        applyBars()
        (content.parent as View).requestApplyInsets()
        renderTabs()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyBars()
    }

    override fun onDestroy() {
        websiteProbe?.close()
        dialogs.close()
        webDownloads.close()
        pendingImport?.let { preview -> io.execute(preview::close) }
        pendingImport = null
        for (tab in tabs) {
            tab.closed = true
            tab.page?.let(::disposeView)
        }
        disposeView(homeView)
        io.execute { runningDir.deleteRecursively() }
        super.onDestroy()
    }

    @Deprecated("Handled through the Activity back callback on supported versions.")
    override fun onBackPressed() {
        if (currentApp != null) {
            val web = currentView as? WebView
            if (web?.canGoBack() == true) web.goBack() else selectTab(null)
        }
        else if (modal != null) respondToModal(modal?.optInt("token") ?: 0, "cancel", false)
        else if (!busy) super.onBackPressed()
    }

    private fun applyBars() {
        immersive(window, consoleTheme.dark)
    }

    private fun chromeColor(): Int = role(MaterialR.attr.colorSurface)

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(chromeColor())
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(cutout.left, cutout.top, cutout.right, maxOf(cutout.bottom, keyboard.bottom))
            WindowInsetsCompat.CONSUMED
        }
        bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setBackgroundColor(role(MaterialR.attr.colorSurfaceContainer))
        }
        val home = iconButton(R.drawable.ic_toolbar_back, "返回控制台").apply {
            setOnClickListener { selectTab(null) }
        }
        tabStrip = BrowserTabs(this, ::selectById, ::closeTab, ::reorderTabs)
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
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        homeView = DashboardPage(this, version, ::homeAction, ::openApp, { id ->
            if (!busy && modal == null) catalog.firstOrNull { it.id == id }?.let(::appMenu)
        }, ::reorderApps)
        attachPage(homeView)
        homeView.resetSearchFocus()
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
        if (busy || modal != null || catalog.none { it.id == id }) return
        val tab = tabs.firstOrNull { it.id == id } ?: Tab(id).also {
            tabs.add(it)
            saveTabs()
        }
        if (tab.page != null) selectTab(tab)
        else {
            requestedTab = tab
            loadNextTab()
        }
    }

    private fun loadNextTab() {
        if (!libraryReady || tabLoading || busy || isDestroyed) return
        val tab = requestedTab?.takeIf { it.page == null } ?: tabs.firstOrNull { it.page == null } ?: return
        tabLoading = true
        runIo({
            packages.get(tab.id)?.let { app ->
                if (app.builtIn) app else packages.copyForTab(app, File(runningDir, UUID.randomUUID().toString()))
            }
        }, { error ->
            tabLoading = false
            if (!tab.closed) {
                closeTab(tab.id)
                operationFailed("无法打开应用。 " + error)
            }
            loadNextTab()
        }, { app -> app?.root?.deleteRecursively() }) { app ->
            tabLoading = false
            if (app == null || tab.closed) {
                app?.root?.let { root -> io.execute { root.deleteRecursively() } }
                if (!tab.closed) closeTab(tab.id)
                loadNextTab()
                return@runIo
            }
            tab.app = app
            if (app.builtIn) {
                showTabPage(tab, builtIns.createPage(app.id))
                loadNextTab()
                return@runIo
            }
            val local = OfflineWeb(this, app, { text, reply -> storageMessage(tab, text, reply) }, {
                if (!tab.closed) {
                    closeTab(tab.id)
                    operationFailed("「" + app.name + "」的网页渲染进程已退出。")
                }
            }, { url ->
                if (!tab.closed && tab.route != url) {
                    tab.route = url
                    saveTabs()
                }
            }, webDownloads, { toast("当前页面的下载未能由控制台接管。") })
            showTabPage(tab, local.view)
            local.start(tab.route)
            loadNextTab()
        }
    }

    private fun showTabPage(tab: Tab, view: View) {
        tab.page = view
        attachPage(view)
        hidePage(view)
        if (requestedTab === tab && !busy && modal == null) selectTab(tab)
        else {
            renderTabs()
            pushCatalog()
        }
    }

    private fun attachPage(view: View) {
        content.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun hidePage(view: View) {
        view.clearFocus()
        view.visibility = View.INVISIBLE
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun activatePage(view: View) {
        view.bringToFront()
        view.visibility = View.VISIBLE
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (view === homeView) homeView.resetSearchFocus()
    }

    private fun selectById(id: String) {
        tabs.firstOrNull { it.id == id && it.page != null }?.let(::selectTab)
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

    private fun reorderTabs(ids: List<String>) {
        val visible = tabs.filter { it.page != null }.associateBy(Tab::id)
        if (ids.size != visible.size || ids.toSet() != visible.keys) return
        val moved = ids.iterator()
        for (index in tabs.indices) {
            if (tabs[index].id in visible) tabs[index] = visible.getValue(moved.next())
        }
        saveTabs()
        renderTabs()
    }

    private fun closeTab(id: String) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return
        val tab = tabs.removeAt(index)
        if (activeTab === tab) {
            val replacement = tabs.drop(index).firstOrNull { it.page != null }
                ?: tabs.take(index).lastOrNull { it.page != null }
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
        tab.page?.let(::disposeView)
        tab.app?.root?.let { root -> io.execute { root.deleteRecursively() } }
    }

    private fun disposeView(view: View) {
        if (view is WebView) webDownloads.detach(view)
        content.removeView(view)
        if (view is WebView) view.destroy()
    }

    private class Tab(val id: String, var route: String? = null) {
        var app: AppPackage? = null
        var page: View? = null
        @Volatile var closed = false
    }

    private fun homeAction(method: String) {
        if (busy || modal != null) return
        when (method) {
            "import" -> chooseImport(ImportSource.LOCAL)
            "link" -> showLinkDialog()
            "backup" -> chooseExport(null)
            "restore" -> chooseImport(ImportSource.RESTORE)
        }
    }

    private fun reorderApps(ids: List<String>) {
        val installed = catalog.map(AppPackage::id).toSet()
        if (busy || modal != null || ids.size != installed.size || ids.toSet() != installed) return
        order = ids
        getPreferences(MODE_PRIVATE).edit().putString("appOrder", JSONArray(order).toString()).apply()
        pushCatalog()
    }

    private fun pushCatalog() {
        val positions = order.withIndex().associate { it.value to it.index }
        homeView.render(catalog.sortedBy { positions[it.id] ?: Int.MAX_VALUE },
            tabs.filter { it.page != null }.map(Tab::id).toSet(), busy || modal != null)
        dialogs.render(modal, modalIcon)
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
        else sharedFile(intent)?.let { enqueue(it, ImportSource.EXTERNAL) }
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

    private fun chooseImport(source: ImportSource) {
        launchPicker(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
            when (source) {
                ImportSource.LOCAL -> IMPORT_REQUEST
                ImportSource.EXTERNAL -> EXTERNAL_IMPORT_REQUEST
                ImportSource.RESTORE -> RESTORE_REQUEST
            })
    }

    private fun showLinkDialog(input: String = "", error: String? = null) {
        showModal("导入网页", "", "检测网页", urlInput = input, inputError = error)
    }

    private fun probeWebsite(input: String) {
        val url = try {
            AppPackage.website(input)
        } catch (error: IOException) {
            showLinkDialog(input.take(4096), error.message)
            return
        }
        progress("正在检测网页…")
        val probe = WebsiteProbe(this, url) { result ->
            websiteProbe = null
            if (!isDestroyed) {
                busy = false
                result.fold({ website ->
                    val existing = catalog.firstOrNull { it.link == website.url }
                    val details = website.url + "\n\n包名  " + (existing?.id ?: AppPackage.linkId(website.url))
                    val pwa = website.pwa
                    val preview = if (pwa == null) details else "检测到 PWA\n启动地址  " + pwa.start +
                        "\n包名  " + AppPackage.pwaPackageId(pwa.id)
                    showModal(pwa?.title ?: website.title, preview, if (pwa == null) "导入" else "添加为 PWA",
                        extra = if (pwa != null) "作为网页链接" else null, previewIcon = pwa?.icon ?: website.icon) { action, _ ->
                        if (action == "accept") addWebsite(website, pwa != null)
                        if (action == "extra" && pwa != null) addWebsite(website, false)
                    }
                }, { error -> showLinkDialog(url, error.message) })
            }
        }
        websiteProbe = probe
        probe.start()
    }

    private fun addWebsite(website: WebsiteInfo, asPwa: Boolean) {
        progress("正在导入网页…")
        runIo({
            val saved = assets.open("website-link.svg").use { packages.addLink(website, it, data, asPwa) }
            saved.id to packages.list()
        }, ::operationFailed) { (id, apps) ->
            suspendTabs(setOf(id))
            catalog = apps
            finishOperation()
        }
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
        val message = when {
            app == null -> "备份包含已导入的应用包、网页链接和通过 DotStorage 保存的用户数据。"
            app.pwaId != null -> "备份包含 PWA 条目的启动地址和应用信息。"
            app.link != null -> "备份包含网页链接。打开网页仍需联网。"
            else -> "备份包含此应用的完整文件资源。"
        }
        showModal(label, message, "导出", checkbox = exportId != null) { action, checked ->
            if (action == "accept") {
                exportData = exportId == null || checked
                export(uri)
            }
        }
    }

    private fun appMenu(app: AppPackage) {
        if (app.builtIn) {
            showModal(app.name, "", packageInfo = app.details())
            return
        }
        showModal(app.name, "", "导出", extra = "删除", packageInfo = app.details()) { action, _ ->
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
        packageInfo: JSONObject? = null,
        urlInput: String? = null,
        inputError: String? = null,
        previewIcon: Bitmap? = null,
        action: (String, Boolean) -> Unit = { _, _ -> }
    ) {
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("detail", detail)
            .put("accept", accept).put("extra", extra).put("checkbox", checkbox)
            .put("destructive", destructive).put("packageInfo", packageInfo)
            .put("urlInput", urlInput).put("inputError", inputError)
        modalAction = action
        modalIcon = previewIcon
        pushCatalog()
    }

    private fun respondToModal(token: Int, action: String, checked: Boolean, input: String = "") {
        val selected = modal ?: return
        if (selected.optInt("token") != token) return
        val callback = modalAction ?: return
        modal = null
        modalAction = null
        modalIcon = null
        if (action == "accept" && selected.has("urlInput")) probeWebsite(input)
        else callback(action, checked)
        pushCatalog()
        nextImport()
        loadNextTab()
    }

    private fun progress(heading: String) {
        busy = true
        modal = JSONObject().put("token", ++modalSerial).put("heading", heading).put("progress", true)
        modalAction = null
        modalIcon = null
        pushCatalog()
    }

    private fun launchPicker(intent: Intent, code: Int) {
        try {
            if (currentView === homeView) homeView.resetSearchFocus()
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
        if (requestCode == WebDownloads.PICKER_REQUEST) {
            webDownloads.pickerResult(resultCode, result)
            return
        }
        if (requestCode !in setOf(IMPORT_REQUEST, EXPORT_REQUEST, RESTORE_REQUEST, EXTERNAL_IMPORT_REQUEST)) return
        pickerOpen = false
        busy = false
        val uri = result?.data?.takeIf { it.scheme == "content" }
        if (resultCode != RESULT_OK || uri == null) {
            finishOperation()
            return
        }
        when (requestCode) {
            IMPORT_REQUEST -> enqueue(uri, ImportSource.LOCAL)
            EXTERNAL_IMPORT_REQUEST -> enqueue(uri, ImportSource.EXTERNAL)
            RESTORE_REQUEST -> enqueue(uri, ImportSource.RESTORE)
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
        }, ::operationFailed) { finishOperation() }
    }

    private fun enqueue(uri: Uri, source: ImportSource) {
        imports.addLast(Incoming(uri, source))
        nextImport()
    }

    private fun nextImport() {
        if (busy || modal != null) return
        if (imports.isEmpty()) {
            if (importLinkPending) {
                importLinkPending = false
                if (currentApp != null || requestedTab != null) selectTab(null)
                chooseImport(ImportSource.EXTERNAL)
            }
            return
        }
        val incoming = imports.removeFirst()
        if (currentApp != null || requestedTab != null) selectTab(null)
        progress("正在检查导入文件…")
        runIo({ openIncoming(incoming).use { backups.inspect(it, incoming.source == ImportSource.RESTORE) } },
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
        val entry = if (app.link == null) "入口  " + app.entry else "网页链接  " + app.link
        val details = listOf(app.name, version, "应用 ID  " + app.id, entry, "图标文件  " + app.icon).joinToString("\n")
        if (current != null && app.version < current) {
            showModal("无法更新网页应用", details + "\n\n导入版本不能低于已安装版本。") { _, _ ->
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
            showModal("无法恢复备份", detail) { _, _ -> discardImport(preview) }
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
        showModal("无法完成操作", error)
        loadNextTab()
    }

    private fun finishOperation() {
        busy = false
        modal = null
        modalAction = null
        modalIcon = null
        pushCatalog()
        loadNextTab()
        nextImport()
    }

    private enum class ImportSource { LOCAL, EXTERNAL, RESTORE }

    private data class Incoming(val uri: Uri, val source: ImportSource)

    private fun openIncoming(incoming: Incoming): InputStream {
        val uri = incoming.uri
        if (incoming.source != ImportSource.EXTERNAL) return open(uri)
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
        if (name?.endsWith(Formats.EXTENSION, ignoreCase = true) != true) {
            throw IOException("从外部打开或分享时，请选用 .destiny 文件。其他文件可在控制台内选择「导入文件」。")
        }
        return open(uri)
    }

    private fun open(uri: Uri): InputStream =
        contentResolver.openInputStream(uri) ?: throw IOException("无法打开文件")

    private fun <T> runIo(
        task: () -> T,
        failure: (String) -> Unit = ::operationFailed,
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
        private const val EXTERNAL_IMPORT_REQUEST = 105
    }
}
